package co.datapipelines.application.admission

import co.datapipelines.application.SharedPostgres
import co.datapipelines.authorization.CanonicalValue
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.FenceDimension
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.LiveAuthorityVerdict
import co.datapipelines.authorization.LiveWriteAuthority
import co.datapipelines.authorization.WriteAdmissionCommand
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteAdmissionState
import co.datapipelines.authorization.WriteAuthorityContext
import co.datapipelines.authorization.WriteCallerKind
import co.datapipelines.authorization.WriteChannel
import co.datapipelines.authorization.WriteCloseOutcome
import co.datapipelines.authorization.WriteScopeKind
import co.datapipelines.authorization.WriteSubjectKind
import co.datapipelines.authorization.WriterCompatibilityStatus
import co.datapipelines.authorization.WriterLookupOutcome
import co.datapipelines.authorization.WriterSettlementOutcome
import co.datapipelines.datasources.Datasource
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.datasources.pooling.ConnectionPool
import co.datapipelines.executor.ExecutorConfig
import co.datapipelines.executor.ExecutorDispatcher
import co.datapipelines.executor.ExecutorMetrics
import co.datapipelines.typesystem.Dialect
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.EnableTransactionManagement
import java.sql.DriverManager
import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Supplier
import javax.sql.DataSource

/**
 * Module-local PostgreSQL integration suite covering [WriteAdmissionStore], [WriteAdmissionRepository],
 * [WriterSettlementVerifier], [PostgresWriterSettlement], [SettledLocalWriteExecutor], and
 * [WriteAdmissionRuntimeFactory] / [WriteAdmissionFixtureFactory].
 */
class WriteAdmissionStoreIntegrationTest {
    @BeforeEach
    fun cleanState() {
        // #1286 (V73) and #1239 (V81): the recovery, transition and OAuth closure tables reference write_admissions and write_fences.
        SharedPostgres.ownerJdbc.execute(
            "TRUNCATE TABLE oauth_revocation_targets, oauth_write_provenance, write_hold_permits, write_restore_holds, " +
                "write_recovery_work, write_transition_decisions, write_transition_fences, write_transitions, " +
                "write_admission_fences, write_admissions, write_fences",
        )
        DriverManager.getConnection(writerScratch.jdbcUrl, writerScratch.username, writerScratch.password).use { conn ->
            conn.createStatement().use { stmt ->
                stmt.execute("TRUNCATE TABLE dp_settlement.receipts")
            }
        }
        allowAuthority.set(true)
        staleAuthority.set(false)
        authorityUnavailable.set(false)
        disclosureAllowed.set(true)
        hookInvocations.set(0)
        lateAudits.clear()
    }

    @Test
    fun `admit, replay, digest conflict, close, closeJoining, and terminal transitions work over real metadata tx`() {
        createSpringContext().use { appCtx ->
            val store = appCtx.getBean(WriteAdmissionStore::class.java)
            val runtimeFactory = appCtx.getBean(WriteAdmissionRuntimeFactory::class.java)
            runtimeFactory.isAdmissionActive().shouldBeFalse()
            val digests = runtimeFactory.digests

            val fenceKeys = baseFenceTargets.map(digests::fenceKey)
            store.provisionFences(fenceKeys)

            val cmd = sampleCommand(retryKey = "idem-1")
            val first = store.admit(cmd).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
            first.replayed.shouldBeFalse()
            first.record.state shouldBe WriteAdmissionState.ADMITTED
            hookInvocations.get() shouldBe 1

            val replay = store.admit(cmd).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
            replay.replayed.shouldBeTrue()
            replay.record.decisionId shouldBe first.record.decisionId
            hookInvocations.get() shouldBe 1

            val conflictCmd = cmd.copy(payload = CanonicalValue.Obj(mapOf("theme" to CanonicalValue.Text("dark"))))
            store.admit(conflictCmd).shouldBeInstanceOf<WriteAdmissionOutcome.Conflict>()

            store.findAdmission(first.record.decisionId)?.decisionId shouldBe first.record.decisionId

            val sessionKey = digests.fenceKey(sessionFence)
            val transitionId = UUID.randomUUID()
            val joinedIds = mutableListOf<UUID>()
            val joined =
                store.closeJoining(transitionId, mapOf(sessionKey to 1L)) { closed ->
                    joinedIds += closed.unsettledDecisionIds
                }
            val closedResult = joined.shouldBeInstanceOf<WriteCloseOutcome.Closed>()
            closedResult.unsettledDecisionIds shouldContainExactly listOf(first.record.decisionId)
            closedResult.advancedEpochs[sessionKey] shouldBe 2L
            joinedIds shouldContainExactly listOf(first.record.decisionId)

            // Idempotent replay of the same transitionId does not advance epoch twice
            val replayClose = store.close(transitionId, mapOf(sessionKey to 1L)).shouldBeInstanceOf<WriteCloseOutcome.Closed>()
            replayClose.advancedEpochs[sessionKey] shouldBe 2L

            // Conflicting close with another transitionId returns 409 Conflict
            store.close(UUID.randomUUID(), mapOf(sessionKey to 1L)).shouldBeInstanceOf<WriteCloseOutcome.Conflict>()

            val receiptRef = UUID.randomUUID()
            store.recordTerminalOutcome(
                first.record.decisionId,
                first.record.commandDigest,
                WriterSettlementOutcome.Committed(receiptRef),
            )
            store.findAdmission(first.record.decisionId)?.state shouldBe WriteAdmissionState.COMMITTED
            store.verifyKeyPin(digests.keyPin).shouldBeTrue()
            runtimeFactory.keyPinHex() shouldBe digests.keyPinHex()
        }
    }

    @Test
    fun `admit returns denied, conflict on stale, and unavailable from live authority without creating rows`() {
        createSpringContext().use { appCtx ->
            val store = appCtx.getBean(WriteAdmissionStore::class.java)
            val digests = appCtx.getBean(WriteAdmissionRuntimeFactory::class.java).digests
            store.provisionFences(baseFenceTargets.map(digests::fenceKey))

            allowAuthority.set(false)
            store.admit(sampleCommand("deny-1")).shouldBeInstanceOf<WriteAdmissionOutcome.Denied>()

            allowAuthority.set(true)
            staleAuthority.set(true)
            store.admit(sampleCommand("stale-1")).shouldBeInstanceOf<WriteAdmissionOutcome.Conflict>()

            staleAuthority.set(false)
            authorityUnavailable.set(true)
            store.admit(sampleCommand("unavail-1")).shouldBeInstanceOf<WriteAdmissionOutcome.Unavailable>()
        }
    }

    @Test
    fun `a retry reads progress and closed fences within its deadline, and replays only what may be disclosed`() {
        createSpringContext().use { appCtx ->
            val store = appCtx.getBean(WriteAdmissionStore::class.java)
            val digests = appCtx.getBean(WriteAdmissionRuntimeFactory::class.java).digests
            store.provisionFences(baseFenceTargets.map(digests::fenceKey))
            val command = sampleCommand("progress-1")
            val id =
                store
                    .admit(command)
                    .shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
                    .record.decisionId
            val later = Instant.now().plusSeconds(20)

            store.readProgress(id, later)?.let { it.record.decisionId to it.anyFenceClosed } shouldBe (id to false)
            store.readProgress(UUID.randomUUID(), later) shouldBe null
            shouldThrow<RuntimeException> { store.readProgress(id, Instant.now()) }
            disclosureAllowed.set(false)
            store.admit(command).shouldBeInstanceOf<WriteAdmissionOutcome.Denied>()

            store.close(UUID.randomUUID(), mapOf(digests.fenceKey(sessionFence) to 1L)).shouldBeInstanceOf<WriteCloseOutcome.Closed>()
            store.readProgress(id, later)?.anyFenceClosed shouldBe true
        }
    }

    @Test
    fun `the verifier names what drifted from the installed contract`() {
        val verifier = WriterSettlementVerifier()
        for ((sql, reason) in WRITER_DRIFTS) {
            onWriter(sql)
            val report = verifier.verifyEndpoint(writerScratch.jdbcUrl, WRITER_RUNTIME_USER, WRITER_RUNTIME_PASSWORD)
            onWriter("DROP SCHEMA IF EXISTS dp_settlement CASCADE", WriterSettlementPackage.installSql())
            withClue(sql) {
                report.compatibility.status shouldBe WriterCompatibilityStatus.INCOMPATIBLE
                report.compatibility.reason.orEmpty() shouldStartWith reason
            }
        }
        val asOwner = verifier.verifyEndpoint(writerScratch.jdbcUrl, writerScratch.username, writerScratch.password)
        asOwner.compatibility.reason shouldBe "not_the_runtime_login"
        verifier.verifyEndpoint(writerScratch.jdbcUrl, WRITER_RUNTIME_USER, WRITER_RUNTIME_PASSWORD).isCompatible.shouldBeTrue()
    }

    private fun onWriter(vararg statements: String) {
        DriverManager.getConnection(writerScratch.jdbcUrl, writerScratch.username, writerScratch.password).use { conn ->
            conn.createStatement().use { stmt -> statements.forEach(stmt::execute) }
        }
    }

    @Test
    fun `verifier, PostgresWriterSettlement, and SettledLocalWriteExecutor settle commit, refusal, and cancel`() {
        runBlocking {
            createSpringContext().use { appCtx ->
                val store = appCtx.getBean(WriteAdmissionStore::class.java)
                val runtimeFactory = appCtx.getBean(WriteAdmissionRuntimeFactory::class.java)
                val digests = runtimeFactory.digests
                store.provisionFences(baseFenceTargets.map(digests::fenceKey))

                val directReport =
                    runtimeFactory.verifier.verifyEndpoint(writerScratch.jdbcUrl, WRITER_RUNTIME_USER, WRITER_RUNTIME_PASSWORD)
                directReport.isCompatible.shouldBeTrue()
                directReport.compatibility.writerContractVersion shouldBe 1

                val registry = writerDatasourceRegistry()
                val bindings = WriterBindingResolver { RegisteredWriterBinding(DATASOURCE_ID, workspaceId, "writer_pg") }
                val settlement = WriteAdmissionFixtureFactory.createSettlement(runtimeFactory, registry, bindings)
                settlement.verifyForActivation(DATASOURCE_ID).compatibility.status shouldBe WriterCompatibilityStatus.OK

                val executor = buildExecutor(store, settlement)

                val adm1 = store.admit(sampleCommand("exec-commit")).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
                val receipt1 = UUID.randomUUID()
                executor
                    .dispatch(adm1) { _, _ -> DomainWriteStep.Applied(receipt1) }
                    .shouldBeInstanceOf<SettledWriteExecutionOutcome.Committed>()
                    .receiptRef shouldBe receipt1
                settlement.lookup(adm1.record.decisionId, adm1.record.commandDigest, DATASOURCE_ID, Instant.now().plusSeconds(30)) shouldBe
                    WriterLookupOutcome.Found(WriterSettlementOutcome.Committed(receipt1))

                executor
                    .dispatch(
                        WriteAdmissionOutcome.Admitted(store.findAdmission(adm1.record.decisionId)!!, replayed = true),
                    ) { _, _ -> error("must not re-run") }
                    .shouldBeInstanceOf<SettledWriteExecutionOutcome.Committed>()
                    .replayed
                    .shouldBeTrue()

                val adm2 = store.admit(sampleCommand("exec-refuse")).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
                val receipt2 = UUID.randomUUID()
                executor
                    .dispatch(adm2) { _, _ -> DomainWriteStep.Refused(receipt2) }
                    .shouldBeInstanceOf<SettledWriteExecutionOutcome.Refused>()
                    .receiptRef shouldBe receipt2

                val adm3 = store.admit(sampleCommand("exec-cancel")).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
                settlement.settle(adm3.record.decisionId, adm3.record.commandDigest, DATASOURCE_ID, adm3.record.deadlineAt) shouldBe
                    WriterSettlementOutcome.Cancelled
                executor
                    .dispatch(adm3) { _, _ -> error("must not run after cancel") }
                    .shouldBeInstanceOf<SettledWriteExecutionOutcome.Cancelled>()
            }
        }
    }

    @Test
    fun `executor suppresses disclosure on late revocation and rolls back cleanly on failure`() {
        runBlocking {
            createSpringContext().use { appCtx ->
                val store = appCtx.getBean(WriteAdmissionStore::class.java)
                val runtimeFactory = appCtx.getBean(WriteAdmissionRuntimeFactory::class.java)
                val digests = runtimeFactory.digests
                store.provisionFences(baseFenceTargets.map(digests::fenceKey))

                val registry = writerDatasourceRegistry()
                val bindings = WriterBindingResolver { RegisteredWriterBinding(DATASOURCE_ID, workspaceId, "writer_pg") }
                val settlement = WriteAdmissionFixtureFactory.createSettlement(runtimeFactory, registry, bindings)
                settlement.verifyForActivation(DATASOURCE_ID).isCompatible.shouldBeTrue()
                val executor = buildExecutor(store, settlement)

                val adm4 = store.admit(sampleCommand("exec-revoke-late")).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
                val receipt4 = UUID.randomUUID()
                val res4 =
                    executor.dispatch(adm4) { _, _ ->
                        disclosureAllowed.set(false)
                        DomainWriteStep.Applied(receipt4)
                    }
                res4.shouldBeInstanceOf<SettledWriteExecutionOutcome.Denied>().lateCompletionRecorded.shouldBeTrue()
                lateAudits.single().first shouldBe adm4.record.decisionId
                lateAudits.single().third.shouldBeTrue()

                disclosureAllowed.set(true)
                val adm5 = store.admit(sampleCommand("exec-fail")).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
                executor
                    .dispatch(adm5) { _, _ -> throw IllegalStateException("boom") }
                    .shouldBeInstanceOf<SettledWriteExecutionOutcome.FailedRolledBack>()
                settlement.lookup(adm5.record.decisionId, adm5.record.commandDigest, DATASOURCE_ID, Instant.now().plusSeconds(30)) shouldBe
                    WriterLookupOutcome.NotFound
            }
        }
    }

    @Test
    fun `createPostgresFixture covers normal execution, commit-ack loss OutcomeUnknown, and binding errors`() {
        createSpringContext().use { appCtx ->
            val store = appCtx.getBean(WriteAdmissionStore::class.java)
            val runtimeFactory = appCtx.getBean(WriteAdmissionRuntimeFactory::class.java)
            store.provisionFences(baseFenceTargets.map(runtimeFactory.digests::fenceKey))

            val spec =
                PostgresWriterFixtureSpec(
                    datasourceId = DATASOURCE_ID,
                    workspaceId = workspaceId,
                    registrationName = "writer_pg",
                    jdbcUrl = writerScratch.jdbcUrl,
                    username = WRITER_RUNTIME_USER,
                    password = WRITER_RUNTIME_PASSWORD,
                    commitObserver = WriteAdmissionCommitObserver.NOOP,
                )
            WriteAdmissionFixtureFactory.createPostgresFixture(runtimeFactory, store, stubAuthority, spec).use { fixture ->
                fixture.resetLeaseCount()
                val adm = store.admit(sampleCommand("fix-ok")).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
                val receipt = UUID.randomUUID()
                fixture
                    .executeBlocking(adm) { _, _ -> DomainWriteStep.Applied(receipt) }
                    .shouldBeInstanceOf<SettledWriteExecutionOutcome.Committed>()
                    .receiptRef shouldBe receipt
                (fixture.leaseCount >= 1).shouldBeTrue()
            }

            WriteAdmissionFixtureFactory
                .createPostgresFixture(runtimeFactory, store, stubAuthority, spec.copy(loseCommitAck = true))
                .use { lossy ->
                    val admLoss = store.admit(sampleCommand("fix-loss")).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
                    lossy
                        .executeBlocking(admLoss) { _, _ -> DomainWriteStep.Applied(UUID.randomUUID()) }
                        .shouldBeInstanceOf<SettledWriteExecutionOutcome.OutcomeUnknown>()
                }
        }
    }

    @Test
    fun `store, settlement, and executor handle deadlines, closed or missing fences, mismatches, and terminal edges`() {
        runBlocking {
            createSpringContext().use { appCtx ->
                val store = appCtx.getBean(WriteAdmissionStore::class.java)
                val runtimeFactory = appCtx.getBean(WriteAdmissionRuntimeFactory::class.java)
                val digests = runtimeFactory.digests

                // Missing fences deny admission; expired deadline returns Unavailable
                store.admit(sampleCommand("missing-fence")).shouldBeInstanceOf<WriteAdmissionOutcome.Denied>()
                store
                    .admit(sampleCommand("expired-cmd").copy(deadline = Instant.now().minusSeconds(1)))
                    .shouldBeInstanceOf<WriteAdmissionOutcome.Unavailable>()

                // Close validation: empty map / missing fence / stale epoch
                store.close(UUID.randomUUID(), emptyMap()).shouldBeInstanceOf<WriteCloseOutcome.Conflict>()
                val sessionKey = digests.fenceKey(sessionFence)
                store.close(UUID.randomUUID(), mapOf(sessionKey to 1L)).shouldBeInstanceOf<WriteCloseOutcome.Denied>()

                store.provisionFences(baseFenceTargets.map(digests::fenceKey))
                store.close(UUID.randomUUID(), mapOf(sessionKey to 99L)).shouldBeInstanceOf<WriteCloseOutcome.Conflict>()

                val adm = store.admit(sampleCommand("edge-term")).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
                val wrongDigest = Digest32.of(ByteArray(32) { 0x55 })
                store
                    .recordTerminalOutcome(
                        adm.record.decisionId,
                        adm.record.commandDigest,
                        WriterSettlementOutcome.WriterUnavailable("down"),
                    ).shouldBeInstanceOf<TerminalRecordOutcome.StillPending>()
                store
                    .recordTerminalOutcome(adm.record.decisionId, adm.record.commandDigest, WriterSettlementOutcome.Quarantined("bad"))
                    .shouldBeInstanceOf<TerminalRecordOutcome.Quarantined>()
                store
                    .recordTerminalOutcome(adm.record.decisionId, adm.record.commandDigest, WriterSettlementOutcome.Cancelled)
                    .shouldBeInstanceOf<TerminalRecordOutcome.Settled>()
                store
                    .recordTerminalOutcome(adm.record.decisionId, adm.record.commandDigest, WriterSettlementOutcome.Cancelled)
                    .shouldBeInstanceOf<TerminalRecordOutcome.AlreadySettled>()
                store
                    .recordTerminalOutcome(adm.record.decisionId, wrongDigest, WriterSettlementOutcome.Cancelled)
                    .shouldBeInstanceOf<TerminalRecordOutcome.Quarantined>()
                store
                    .recordTerminalOutcome(UUID.randomUUID(), adm.record.commandDigest, WriterSettlementOutcome.Cancelled)
                    .shouldBeInstanceOf<TerminalRecordOutcome.Quarantined>()

                // Closed fence denies subsequent admit
                store.close(UUID.randomUUID(), mapOf(sessionKey to 1L)).shouldBeInstanceOf<WriteCloseOutcome.Closed>()
                store.admit(sampleCommand("after-close")).shouldBeInstanceOf<WriteAdmissionOutcome.Denied>()
            }
        }
    }

    @Test
    fun `settlement and executor handle unknown bindings, non-postgres dialect, expired deadlines, and digest mismatches`() {
        runBlocking {
            createSpringContext().use { appCtx ->
                val store = appCtx.getBean(WriteAdmissionStore::class.java)
                val runtimeFactory = appCtx.getBean(WriteAdmissionRuntimeFactory::class.java)
                store.provisionFences(baseFenceTargets.map(runtimeFactory.digests::fenceKey))

                val registry = writerDatasourceRegistry()
                val bindings =
                    WriterBindingResolver { dsId ->
                        if (dsId == DATASOURCE_ID) RegisteredWriterBinding(dsId, workspaceId, "writer_pg") else null
                    }
                val settlement = WriteAdmissionFixtureFactory.createSettlement(runtimeFactory, registry, bindings)
                val executor = buildExecutor(store, settlement)

                settlement.verifyForActivation("unknown-ds").compatibility.status shouldBe WriterCompatibilityStatus.UNAVAILABLE
                settlement.verifyForActivation(DATASOURCE_ID).isCompatible.shouldBeTrue()
                settlement.clearVerifiedCache(DATASOURCE_ID)
                settlement
                    .lookup(UUID.randomUUID(), Digest32.of(ByteArray(32)), DATASOURCE_ID, Instant.now().plusSeconds(30)) shouldBe
                    WriterLookupOutcome.WriterUnavailable("writer_pin_missing")
                settlement.verifyForActivation(DATASOURCE_ID).isCompatible.shouldBeTrue()

                val adm = store.admit(sampleCommand("edge-settle")).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
                val expired = Instant.now().minusSeconds(1)
                val future = Instant.now().plusSeconds(30)
                settlement
                    .settle(adm.record.decisionId, adm.record.commandDigest, DATASOURCE_ID, expired)
                    .shouldBeInstanceOf<WriterSettlementOutcome.WriterUnavailable>()
                settlement
                    .lookup(adm.record.decisionId, adm.record.commandDigest, DATASOURCE_ID, expired)
                    .shouldBeInstanceOf<WriterLookupOutcome.WriterUnavailable>()
                settlement
                    .settle(adm.record.decisionId, adm.record.commandDigest, "unknown-ds", future)
                    .shouldBeInstanceOf<WriterSettlementOutcome.WriterUnavailable>()
                settlement
                    .lookup(adm.record.decisionId, adm.record.commandDigest, "unknown-ds", future)
                    .shouldBeInstanceOf<WriterLookupOutcome.WriterUnavailable>()

                val receipt = UUID.randomUUID()
                executor
                    .dispatch(adm) { _, _ -> DomainWriteStep.Applied(receipt) }
                    .shouldBeInstanceOf<SettledWriteExecutionOutcome.Committed>()
                val wrongDigest = Digest32.of(ByteArray(32) { 0x42 })
                settlement
                    .settle(adm.record.decisionId, wrongDigest, DATASOURCE_ID, future)
                    .shouldBeInstanceOf<WriterSettlementOutcome.Quarantined>()
                settlement
                    .lookup(adm.record.decisionId, wrongDigest, DATASOURCE_ID, future)
                    .shouldBeInstanceOf<WriterLookupOutcome.Quarantined>()
                settlement.settle(adm.record.decisionId, adm.record.commandDigest, DATASOURCE_ID, future) shouldBe
                    WriterSettlementOutcome.Committed(receipt)

                val unknownAdm = adm.copy(record = adm.record.copy(authority = adm.record.authority.copy(datasourceId = "unknown-ds")))
                executor.dispatch(unknownAdm) { _, _ -> error("no") }.shouldBeInstanceOf<SettledWriteExecutionOutcome.Unavailable>()
                val expiredAdm = adm.copy(record = adm.record.copy(admittedAt = expired.minusSeconds(1), deadlineAt = expired))
                executor.dispatch(expiredAdm) { _, _ -> error("no") }.shouldBeInstanceOf<SettledWriteExecutionOutcome.Unavailable>()
            }
        }
    }

    private fun buildExecutor(
        store: WriteAdmissionStore,
        settlement: PostgresWriterSettlement,
    ): SettledLocalWriteExecutor =
        WriteAdmissionFixtureFactory.createExecutor(
            store = store,
            liveAuthority = stubAuthority,
            settlement = settlement,
            metrics = ExecutorMetrics.inMemory(),
            dispatcher = testDispatcher,
            clock = Clock.systemUTC(),
            lateAuditor = { id, state, suppressed -> lateAudits += Triple(id, state, suppressed) },
        )

    private fun createSpringContext(): AnnotationConfigApplicationContext {
        val ds = SharedPostgres.dataSource()
        val jdbc = NamedParameterJdbcTemplate(ds)
        val txManager = DataSourceTransactionManager(ds)
        val digests = WriteAdmissionDigests(ByteArray(32) { (it + 7).toByte() })
        val repo = WriteAdmissionRepository(jdbc)
        val runtimeFactory = WriteAdmissionRuntimeFactory(jdbc, digests, repo, WriterSettlementVerifier(), Clock.systemUTC())

        return AnnotationConfigApplicationContext().apply {
            register(TxConfig::class.java)
            registerBean("metadataTransactionManager", PlatformTransactionManager::class.java, Supplier { txManager })
            registerBean(WriteAdmissionRuntimeFactory::class.java, Supplier { runtimeFactory })
            registerBean(
                WriteAdmissionStore::class.java,
                Supplier {
                    WriteAdmissionFixtureFactory.createStore(
                        runtimeFactory = runtimeFactory,
                        liveAuthority = stubAuthority,
                        hook = { _ -> hookInvocations.incrementAndGet() },
                    )
                },
            )
            refresh()
        }
    }

    private fun writerDatasourceRegistry(): DatasourceRegistry {
        val writerDs: DataSource =
            DriverManagerDataSource(writerScratch.jdbcUrl, WRITER_RUNTIME_USER, WRITER_RUNTIME_PASSWORD).apply {
                setDriverClassName(SharedPostgres.postgres.driverClassName)
            }
        val ds =
            Datasource(
                name = "writer_pg",
                displayName = "writer_pg",
                dialect = Dialect.POSTGRES,
                jdbcUrl = writerScratch.jdbcUrl,
                username = WRITER_RUNTIME_USER,
                secret = WRITER_RUNTIME_PASSWORD,
                queryTimeoutSeconds = 5,
            )
        val pool =
            mockk<ConnectionPool>(relaxed = true).also { p ->
                every { p.leaseConnection() } answers { writerDs.connection }
            }
        return mockk<DatasourceRegistry>(relaxed = true).also { reg ->
            every { reg.getVisible("writer_pg", workspaceId) } returns ds
            every { reg.getVisibleLive("writer_pg", workspaceId) } returns ds
            every { reg.get("writer_pg") } returns ds
            every { reg.poolFor(ds) } returns pool
        }
    }

    private fun sampleCommand(retryKey: String): WriteAdmissionCommand =
        WriteAdmissionCommand(
            authority =
                WriteAuthorityContext(
                    callerKind = WriteCallerKind.HUMAN,
                    callerId = "user-1",
                    clientId = "app-client-1",
                    subjectId = "user-1",
                    subjectKind = WriteSubjectKind.HUMAN,
                    acting = false,
                    actorId = null,
                    channel = WriteChannel.REST,
                    audience = "dp:business:1",
                    scope = WriteScopeKind.TENANT,
                    tenantId = "tenant-1",
                    workspaceId = null,
                    resourceWorkspaceId = workspaceId.toString(),
                    datasourceId = DATASOURCE_ID,
                    operationId = "settings.update",
                    version = 1,
                    resourceId = "settings:general",
                    resourceVersion = 1,
                    policyId = "policy-1",
                    policyVersion = 1,
                    roleId = "tenant_editor",
                    action = "settings.write",
                    grantRevision = 1L,
                    sid = sessionId,
                    sessionRevision = 1L,
                    contextRevision = 1L,
                ),
            retryKey = retryKey,
            method = "PUT",
            concreteTarget = "/settings/general",
            payload = CanonicalValue.Obj(mapOf("theme" to CanonicalValue.Text("light"))),
            deadline = Instant.now().plusSeconds(30),
            fenceTargets = baseFenceTargets,
        )

    @EnableTransactionManagement
    open class TxConfig

    companion object {
        private const val WRITER_RUNTIME_USER = "dp_app_writer_rt"
        private const val WRITER_RUNTIME_PASSWORD = "dp_app_writer_rt_pw"
        private const val DATASOURCE_ID = "ds-writer-rev-1"

        private val workspaceId = UUID.fromString("00000000-0000-4000-8000-000000000001")
        private val sessionId = UUID.fromString("40000000-0000-4000-8000-000000000001")

        private val clientFence = FenceTarget("business:1", FenceDimension.CLIENT, listOf("app-client-1"))
        private val principalFence = FenceTarget("business:1", FenceDimension.PRINCIPAL, listOf("user-1"))
        private val sessionFence = FenceTarget("business:1", FenceDimension.SESSION, listOf(sessionId.toString()))
        private val grantFence = FenceTarget("business:1", FenceDimension.GRANT, listOf("grant-1"))
        private val bindingFence = FenceTarget("business:1", FenceDimension.OPERATION_BINDING, listOf("grant-1", "settings.update"))
        private val baseFenceTargets = setOf(clientFence, principalFence, sessionFence, grantFence, bindingFence)

        private val WRITER_DRIFTS =
            listOf(
                "CREATE TABLE dp_settlement.extra (id INT)" to "relations_mismatch",
                "CREATE TYPE dp_settlement.extra AS ENUM ('a')" to "unexpected_objects",
                "GRANT SELECT (outcome) ON dp_settlement.receipts TO $WRITER_RUNTIME_USER" to "columns_mismatch",
                "ALTER TABLE dp_settlement.receipts DROP CONSTRAINT chk_dp_settlement_receipts_digest_len" to "constraints_mismatch",
                "ALTER TABLE dp_settlement.receipts DISABLE TRIGGER USER" to "triggers_mismatch",
                "ALTER FUNCTION dp_settlement.lookup(UUID, BYTEA) SET work_mem = '1MB'" to "routines_meta_mismatch",
                "GRANT INSERT ON dp_settlement.receipts TO $WRITER_RUNTIME_USER" to "runtime_rights:",
                "DROP SCHEMA dp_settlement CASCADE" to "schema_missing",
            )

        private val allowAuthority = AtomicBoolean(true)
        private val staleAuthority = AtomicBoolean(false)
        private val authorityUnavailable = AtomicBoolean(false)
        private val disclosureAllowed = AtomicBoolean(true)
        private val hookInvocations = AtomicInteger(0)
        private val lateAudits = mutableListOf<Triple<UUID, WriteAdmissionState, Boolean>>()

        private val stubAuthority =
            object : LiveWriteAuthority {
                override fun requireCurrent(
                    command: WriteAdmissionCommand,
                    lockedEpochs: Map<Digest32, Long>,
                ): LiveAuthorityVerdict =
                    when {
                        authorityUnavailable.get() -> LiveAuthorityVerdict.Unavailable("auth_down")
                        staleAuthority.get() -> LiveAuthorityVerdict.Stale("context_changed")
                        !allowAuthority.get() -> LiveAuthorityVerdict.Denied("revoked")
                        else -> LiveAuthorityVerdict.Current(baseFenceTargets)
                    }

                override fun requireDisclosureAllowed(
                    authority: WriteAuthorityContext,
                    decisionId: UUID,
                ): LiveAuthorityVerdict =
                    if (disclosureAllowed.get()) {
                        LiveAuthorityVerdict.Current(baseFenceTargets)
                    } else {
                        LiveAuthorityVerdict.Denied("disclosure_revoked")
                    }
            }

        private val writerScratch: SharedPostgres.ScratchRef by lazy {
            SharedPostgres.scratchDatabase("write_admission_app_writer").also { ref ->
                DriverManager.getConnection(ref.jdbcUrl, ref.username, ref.password).use { conn ->
                    conn.createStatement().use { stmt ->
                        stmt.execute(
                            """
                            DO $$
                            BEGIN
                                IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'dp_settlement_runtime') THEN
                                    CREATE ROLE dp_settlement_runtime NOLOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT;
                                END IF;
                                IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = '$WRITER_RUNTIME_USER') THEN
                                    CREATE ROLE $WRITER_RUNTIME_USER LOGIN PASSWORD '$WRITER_RUNTIME_PASSWORD' NOSUPERUSER NOCREATEDB NOCREATEROLE INHERIT;
                                END IF;
                            END
                            $$;
                            """.trimIndent(),
                        )
                        stmt.execute(WriterSettlementPackage.installSql())
                        stmt.execute("REVOKE CREATE ON DATABASE scratch_write_admission_app_writer FROM PUBLIC")
                        stmt.execute("REVOKE CREATE ON SCHEMA public FROM PUBLIC")
                        stmt.execute("GRANT CONNECT ON DATABASE scratch_write_admission_app_writer TO $WRITER_RUNTIME_USER")
                        stmt.execute("GRANT dp_settlement_runtime TO $WRITER_RUNTIME_USER")
                    }
                }
            }
        }

        private val testDispatcher: ExecutorDispatcher by lazy {
            ExecutorDispatcher.forConfig(ExecutorConfig(), maxThreads = 4)
        }

        @JvmStatic
        @BeforeAll
        fun initWriterScratch() {
            writerScratch
        }

        @JvmStatic
        @AfterAll
        fun closeDispatcher() {
            testDispatcher.close()
        }
    }
}
