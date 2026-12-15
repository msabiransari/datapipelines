package co.datapipelines.integration

import co.datapipelines.application.admission.SettledWriteExecutionOutcome
import co.datapipelines.application.admission.SettledWriteTestFixture
import co.datapipelines.application.admission.WriteAdmissionCommitObserver
import co.datapipelines.application.admission.WriterCompatibilityCli
import co.datapipelines.application.admission.WriterSettlementPackage
import co.datapipelines.authorization.CanonicalValue
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.FenceDimension
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.WriteAdmissionCommand
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteAdmissionState
import co.datapipelines.authorization.WriteCallerKind
import co.datapipelines.authorization.WriteChannel
import co.datapipelines.authorization.WriteCloseOutcome
import co.datapipelines.authorization.WriteSubjectKind
import co.datapipelines.authorization.WriterCompatibilityStatus
import co.datapipelines.authorization.WriterSettlementOutcome
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldBeEmpty
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.io.File
import java.sql.DriverManager
import java.sql.SQLException
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Scenario helpers and benchmark runners supporting [WriteAdmissionContractTest]. */
internal class WriteAdmissionContractHelpers(
    contractHarness: WriteAdmissionContractHarness,
) {
    private val harness = contractHarness

    data class FenceCase(
        val name: String,
        val dimension: FenceDimension,
        val acting: Boolean,
    )

    data class FenceCaseContext(
        val tc: FenceCase,
        val actorId: String?,
        val callerId: String,
        val sessionA: UUID,
        val sessionB: UUID,
        val fencesA: Set<FenceTarget>,
        val fencesB: Set<FenceTarget>,
        val targetKey: Digest32,
    )

    fun verifyCloseFirstAndAdmitFirst(tc: FenceCase) {
        val ctx = buildFenceContext(tc)
        seedFenceContext(ctx)

        harness.createApplicationContext().use { spring ->
            spring.store.provisionFences((ctx.fencesA + ctx.fencesB).map(harness.digests::fenceKey))
            val leasesBefore = harness.leaseCounter.get()
            val closed = spring.store.close(UUID.randomUUID(), mapOf(ctx.targetKey to 1L)).shouldBeInstanceOf<WriteCloseOutcome.Closed>()
            closed.unsettledDecisionIds.shouldBeEmpty()
            spring.store.admit(commandForA(ctx, "close-first-${tc.name}")).shouldBeInstanceOf<WriteAdmissionOutcome.Denied>()
            harness.leaseCounter.get() shouldBe leasesBefore
        }
        verifyAdmitFirstWithLockObservation(ctx)
    }

    fun runWriterBarrierScenario(
        retryKey: String,
        settingValue: String,
        forceRollback: Boolean,
    ): Pair<SettledWriteExecutionOutcome, WriterSettlementOutcome> {
        val fences = harness.defaultFences()
        harness.seedLiveGrant(
            grantId = "grant-1",
            subjectId = "user-1",
            sessionId = WriteAdmissionContractHarness.DEFAULT_SESSION_ID,
            fenceTargets = fences,
        )
        return harness.createApplicationContext().use { spring ->
            spring.store.provisionFences(fences.map(harness.digests::fenceKey))
            harness.createWriterFixture(spring).use { writer ->
                val admitted =
                    spring.store
                        .admit(harness.buildCommand(retryKey = retryKey))
                        .shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
                executeBarrierRace(writer, admitted, settingValue, forceRollback)
            }
        }
    }

    fun verifyCompetingAndConflict(
        spring: WriteAdmissionContractHarness.SpringHarness,
        writer: SettledWriteTestFixture,
    ) {
        val cmd = harness.buildCommand(retryKey = "gate6-race", payloadValue = "v1")
        val startLatch = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        val (r1, r2) =
            try {
                val f1 =
                    pool.submit(
                        Callable {
                            startLatch.await()
                            spring.store.admit(cmd)
                        },
                    )
                val f2 =
                    pool.submit(
                        Callable {
                            startLatch.await()
                            spring.store.admit(cmd)
                        },
                    )
                startLatch.countDown()
                f1.get(10, TimeUnit.SECONDS) to f2.get(10, TimeUnit.SECONDS)
            } finally {
                pool.shutdownNow()
                pool.awaitTermination(5, TimeUnit.SECONDS)
            }
        val both = listOf(r1, r2).map { it.shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>() }
        val winner = both.single { !it.replayed }
        val duplicate = both.single { it.replayed }
        duplicate.record.decisionId shouldBe winner.record.decisionId

        val firstExec =
            writer
                .executeBlocking(winner) { conn, rec -> harness.applySettingsChange(conn, rec, "theme", "v1") }
                .shouldBeInstanceOf<SettledWriteExecutionOutcome.Committed>()
        val secondExec =
            writer
                .executeBlocking(duplicate) { _, _ -> error("must replay receipt") }
                .shouldBeInstanceOf<SettledWriteExecutionOutcome.Committed>()
        secondExec.receiptRef shouldBe firstExec.receiptRef
        harness.countWriterTable("domain_audit", "decision_id = '${winner.record.decisionId}'") shouldBe 1L

        val leasesBefore = harness.leaseCounter.get()
        spring.store
            .admit(cmd.copy(payload = CanonicalValue.Obj(mapOf("theme" to CanonicalValue.Text("v2")))))
            .shouldBeInstanceOf<WriteAdmissionOutcome.Conflict>()
        harness.leaseCounter.get() shouldBe leasesBefore
    }

    fun verifyLostCommitAck(
        spring: WriteAdmissionContractHarness.SpringHarness,
        writer: SettledWriteTestFixture,
    ) {
        val attempts = AtomicInteger(0)
        val confirmations = AtomicInteger(0)
        val observer =
            object : WriteAdmissionCommitObserver {
                override fun onAttempt(executionId: UUID) {
                    attempts.incrementAndGet()
                }

                override fun onConfirmed(executionId: UUID) {
                    confirmations.incrementAndGet()
                }
            }
        harness.createWriterFixture(spring, commitObserver = observer, loseCommitAck = true).use { lossyWriter ->
            val command = harness.buildCommand(retryKey = "gate6-lost-ack", payloadValue = "lost")
            val lostAdm = spring.store.admit(command).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
            val decisionId = lostAdm.record.decisionId
            val effects = AtomicInteger(0)
            lossyWriter
                .executeBlocking(lostAdm) { conn, rec ->
                    effects.incrementAndGet()
                    harness.applySettingsChange(conn, rec, "lost_key", "lost")
                }.shouldBeInstanceOf<SettledWriteExecutionOutcome.OutcomeUnknown>()
            attempts.get() shouldBe 1
            confirmations.get() shouldBe 0
            spring.store.findAdmission(decisionId)?.state shouldBe WriteAdmissionState.ADMITTED

            val retry = spring.store.admit(command).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
            retry.replayed.shouldBeTrue()
            val callbackInvocations = AtomicInteger(0)
            val recovered =
                writer
                    .executeBlocking(retry) { _, _ ->
                        callbackInvocations.incrementAndGet()
                        error("a retry never runs the operation")
                    }.shouldBeInstanceOf<SettledWriteExecutionOutcome.Committed>()
            recovered.replayed.shouldBeTrue()
            recovered.decisionId shouldBe decisionId
            harness.readWriterReceipt(decisionId) shouldBe ("committed" to recovered.receiptRef)
            callbackInvocations.get() shouldBe 0
            effects.get() shouldBe 1
            spring.store.findAdmission(decisionId)?.state shouldBe WriteAdmissionState.COMMITTED
        }
    }

    fun verifyContextMutationsAndActingRules(
        spring: WriteAdmissionContractHarness.SpringHarness,
        writer: SettledWriteTestFixture,
        delegatedCmd: WriteAdmissionCommand,
        firstDecisionId: UUID,
        firstReceiptRef: UUID,
        fences1: Set<FenceTarget>,
        fences2: Set<FenceTarget>,
    ) {
        val caller2Cmd =
            harness.buildCommand(
                grantId = "grant-2",
                retryKey = "shared-key",
                callerId = "user-2",
                subjectId = "user-2",
                fenceTargets = fences2,
            )
        val adm2 =
            spring.store
                .admit(caller2Cmd)
                .shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
        (adm2.record.decisionId != firstDecisionId).shouldBeTrue()
        val res2 =
            writer
                .executeBlocking(adm2) { conn, rec -> harness.applySettingsChange(conn, rec, "k2", "v2") }
                .shouldBeInstanceOf<SettledWriteExecutionOutcome.Committed>()
        (res2.receiptRef != firstReceiptRef).shouldBeTrue()

        val mutations =
            listOf(
                delegatedCmd.copy(authority = delegatedCmd.authority.copy(actorId = "actor-2")),
                delegatedCmd.copy(authority = delegatedCmd.authority.copy(subjectId = "user-other")),
                delegatedCmd.copy(authority = delegatedCmd.authority.copy(tenantId = "tenant-2")),
                delegatedCmd.copy(authority = delegatedCmd.authority.copy(sid = UUID.randomUUID())),
                delegatedCmd.copy(authority = delegatedCmd.authority.copy(channel = WriteChannel.MCP)),
                delegatedCmd.copy(authority = delegatedCmd.authority.copy(resourceId = "settings:other")),
            )
        for (mutated in mutations) {
            val outcome = spring.store.admit(mutated)
            (outcome is WriteAdmissionOutcome.Denied || outcome is WriteAdmissionOutcome.Conflict).shouldBeTrue()
        }
        shouldThrow<IllegalArgumentException> {
            harness.buildCommand(
                retryKey = "bad-service-acting",
                callerKind = WriteCallerKind.SERVICE,
                callerId = "svc-1",
                subjectId = "svc-1",
                subjectKind = WriteSubjectKind.SERVICE,
                acting = true,
                actorId = "actor-1",
                sessionId = null,
            )
        }
        val droppedActorCmd =
            harness.buildCommand(
                grantId = "grant-1",
                retryKey = "drop-actor",
                callerKind = WriteCallerKind.DELEGATED,
                callerId = "svc-backend-1",
                subjectId = "user-1",
                acting = false,
                actorId = null,
                fenceTargets = fences1,
            )
        spring.store.admit(droppedActorCmd).shouldBeInstanceOf<WriteAdmissionOutcome.Denied>()
    }

    fun verifyPackagedScriptAndVerifySql() {
        harness.writerRuntimeConnection().use { conn ->
            conn.createStatement().use { stmt -> stmt.execute(WriterSettlementPackage.verifySql()) }
        }
        val validEnv =
            mapOf(
                WriterCompatibilityCli.ENV_JDBC_URL to harness.writerContainer.jdbcUrl,
                WriterCompatibilityCli.ENV_USER to WriteAdmissionContractHarness.WRITER_RUNTIME_USER,
                WriterCompatibilityCli.ENV_PASSWORD to WriteAdmissionContractHarness.WRITER_RUNTIME_PASSWORD,
            )
        val okRes = harness.runPackagedSettlementScript(validEnv)
        okRes.exitCode shouldBe 0
        okRes.stdout shouldBe "OK writer_contract_version=1\n"
        okRes.stderr.shouldBeEmpty()

        val badCases =
            listOf(
                harness.runPackagedSettlementScript(validEnv, args = listOf("--bad")),
                harness.runPackagedSettlementScript(emptyMap()),
                harness.runPackagedSettlementScript(
                    validEnv + (WriterCompatibilityCli.ENV_JDBC_URL to "${harness.writerContainer.jdbcUrl}?password=secret"),
                ),
                harness.runPackagedSettlementScript(
                    validEnv + (WriterCompatibilityCli.ENV_JDBC_URL to "jdbc:postgresql://127.0.0.1:1/nope"),
                ),
                harness.runPackagedSettlementScript(validEnv, jarOverride = File("/nonexistent/datapipelines-app.jar")),
            )
        for (res in badCases) {
            res.exitCode shouldBe 2
            res.stdout.shouldBeEmpty()
            res.stderr shouldBe "UNAVAILABLE\n"
            res.stderr shouldNotContain WriteAdmissionContractHarness.WRITER_RUNTIME_PASSWORD
        }

        harness.writerAdminConnection().use { conn ->
            conn.createStatement().use { it.execute("GRANT SELECT ON dp_settlement.receipts TO dp_settlement_runtime") }
        }
        val driftRes = harness.runPackagedSettlementScript(validEnv)
        driftRes.exitCode shouldBe 1
        driftRes.stdout.shouldBeEmpty()
        driftRes.stderr shouldBe "INCOMPATIBLE\n"
    }

    fun verifyDriftAndIdentitySwap(
        spring: WriteAdmissionContractHarness.SpringHarness,
        writer: SettledWriteTestFixture,
    ) {
        val adm =
            spring.store
                .admit(harness.buildCommand(retryKey = "gate8-drift"))
                .shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
        writer
            .executeBlocking(adm) { conn, rec -> harness.applySettingsChange(conn, rec, "drift", "no") }
            .shouldBeInstanceOf<SettledWriteExecutionOutcome.Unavailable>()
        harness.countWriterTable("app_settings") shouldBe 0L

        harness.reinstallCleanWriterSettlement()
        harness.writerMigratorConnection().use { conn ->
            conn.createStatement().use {
                it.execute(
                    """
                    CREATE OR REPLACE FUNCTION dp_settlement.lookup(p_decision_id UUID, p_command_digest BYTEA)
                    RETURNS TABLE (status TEXT, outcome TEXT, receipt_ref UUID)
                    LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog AS $$
                    BEGIN RETURN QUERY SELECT 'not_found'::TEXT, NULL::TEXT, NULL::UUID; END; $$;
                    """.trimIndent(),
                )
            }
        }
        writer.settlement
            .verifyForActivation(WriteAdmissionContractHarness.DEFAULT_DATASOURCE_ID)
            .compatibility
            .status shouldBe WriterCompatibilityStatus.INCOMPATIBLE

        harness.writerAdminConnection().use { conn ->
            conn.createStatement().use { it.execute("DROP SCHEMA dp_settlement CASCADE") }
        }
        writer.settlement
            .verifyForActivation(WriteAdmissionContractHarness.DEFAULT_DATASOURCE_ID)
            .compatibility
            .status shouldBe WriterCompatibilityStatus.INCOMPATIBLE

        harness.reinstallCleanWriterSettlement()
        writer.settlement.clearVerifiedCache(WriteAdmissionContractHarness.DEFAULT_DATASOURCE_ID)
        val verified = writer.settlement.verifyForActivation(WriteAdmissionContractHarness.DEFAULT_DATASOURCE_ID)
        verified.isCompatible.shouldBeTrue()
        val pinnedIdentity = requireNotNull(verified.identity)

        harness
            .createWriterFixture(
                spring,
                targetContainer = harness.altWriterContainer,
                expectedIdentity = pinnedIdentity,
            ).use { swapped ->
                swapped.settlement
                    .verifyForActivation(WriteAdmissionContractHarness.DEFAULT_DATASOURCE_ID)
                    .compatibility
                    .status shouldBe WriterCompatibilityStatus.INCOMPATIBLE
            }
    }

    fun verifyDatabaseIsolation() {
        shouldThrow<SQLException> {
            DriverManager.getConnection(
                harness.writerContainer.jdbcUrl,
                WriteAdmissionContractHarness.META_RUNTIME_USER,
                WriteAdmissionContractHarness.META_RUNTIME_PASSWORD,
            )
        }
        shouldThrow<SQLException> {
            DriverManager.getConnection(
                harness.metadataContainer.jdbcUrl,
                WriteAdmissionContractHarness.WRITER_RUNTIME_USER,
                WriteAdmissionContractHarness.WRITER_RUNTIME_PASSWORD,
            )
        }
        DriverManager
            .getConnection(
                harness.metadataContainer.jdbcUrl,
                WriteAdmissionContractHarness.AUTHORED_SQL_USER,
                WriteAdmissionContractHarness.AUTHORED_SQL_PASSWORD,
            ).use { conn ->
                conn.createStatement().use { stmt ->
                    shouldThrow<SQLException> { stmt.executeQuery("SELECT * FROM public.write_admissions") }
                    shouldThrow<SQLException> { stmt.executeQuery("SELECT * FROM public.write_fences") }
                }
            }
        DriverManager
            .getConnection(
                harness.writerContainer.jdbcUrl,
                WriteAdmissionContractHarness.AUTHORED_SQL_USER,
                WriteAdmissionContractHarness.AUTHORED_SQL_PASSWORD,
            ).use { conn ->
                conn.createStatement().use { stmt ->
                    shouldThrow<SQLException> { stmt.executeQuery("SELECT * FROM dp_settlement.contract") }
                    shouldThrow<SQLException> { stmt.executeQuery("SELECT * FROM dp_settlement.receipts") }
                    shouldThrow<SQLException> {
                        stmt.executeQuery(
                            "SELECT * FROM dp_settlement.lookup('${UUID.randomUUID()}', decode(repeat('aa', 32), 'hex'))",
                        )
                    }
                }
            }
    }

    fun verifyRevocationAndContextIsolation() {
        val fences1 = harness.defaultFences(subjectId = "user-1", actorId = "actor-1", grantId = "grant-1")
        val fences2 = harness.defaultFences(subjectId = "user-2", grantId = "grant-2")
        harness.seedLiveGrant(
            grantId = "grant-1",
            subjectId = "user-1",
            actorId = "actor-1",
            sessionId = WriteAdmissionContractHarness.DEFAULT_SESSION_ID,
            fenceTargets = fences1,
        )
        harness.seedLiveGrant(
            grantId = "grant-2",
            subjectId = "user-2",
            sessionId = WriteAdmissionContractHarness.DEFAULT_SESSION_ID,
            fenceTargets = fences2,
        )
        val lateAudits = mutableListOf<UUID>()
        harness.createApplicationContext().use { spring ->
            spring.store.provisionFences((fences1 + fences2).map(harness.digests::fenceKey))
            harness
                .createWriterFixture(spring, lateAuditor = { id, _, suppressed -> if (suppressed) lateAudits += id })
                .use { writer ->
                    val delegatedCmd =
                        harness.buildCommand(
                            grantId = "grant-1",
                            retryKey = "shared-key",
                            callerKind = WriteCallerKind.DELEGATED,
                            callerId = "svc-backend-1",
                            subjectId = "user-1",
                            acting = true,
                            actorId = "actor-1",
                            fenceTargets = fences1,
                        )
                    val adm1 =
                        spring.store
                            .admit(delegatedCmd)
                            .shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
                    val res1 =
                        writer
                            .executeBlocking(adm1) { conn, rec -> harness.applySettingsChange(conn, rec, "k1", "v1") }
                            .shouldBeInstanceOf<SettledWriteExecutionOutcome.Committed>()
                    verifyContextMutationsAndActingRules(
                        spring,
                        writer,
                        delegatedCmd,
                        adm1.record.decisionId,
                        res1.receiptRef,
                        fences1,
                        fences2,
                    )
                    verifyMidExecutionRevocation(spring, writer, delegatedCmd, lateAudits)
                }
        }
    }

    private fun verifyMidExecutionRevocation(
        spring: WriteAdmissionContractHarness.SpringHarness,
        writer: SettledWriteTestFixture,
        delegatedCmd: WriteAdmissionCommand,
        lateAudits: MutableList<UUID>,
    ) {
        val adm3 =
            spring.store
                .admit(delegatedCmd.copy(retryKey = "revoke-mid-exec"))
                .shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
        writer
            .executeBlocking(adm3) { conn, rec ->
                harness.updateGrantState("grant-1", active = false)
                harness.applySettingsChange(conn, rec, "k3", "v3")
            }.shouldBeInstanceOf<SettledWriteExecutionOutcome.Denied>()
            .lateCompletionRecorded
            .shouldBeTrue()
        lateAudits shouldContain adm3.record.decisionId
        harness.readWriterReceipt(adm3.record.decisionId)?.first shouldBe "committed"
        harness.countWriterTable("app_settings", "setting_key = 'k3'") shouldBe 1L
        spring.store.findAdmission(adm3.record.decisionId)?.state shouldBe WriteAdmissionState.COMMITTED
        writer
            .executeBlocking(harness.retryOf(spring, adm3)) { _, _ -> error("must not re-run") }
            .shouldBeInstanceOf<SettledWriteExecutionOutcome.Denied>()
    }

    private fun executeBarrierRace(
        writer: SettledWriteTestFixture,
        admitted: WriteAdmissionOutcome.Admitted,
        settingValue: String,
        forceRollback: Boolean,
    ): Pair<SettledWriteExecutionOutcome, WriterSettlementOutcome> {
        val writerPid = AtomicReference<Int>()
        val inWriterTx = CountDownLatch(1)
        val releaseWriter = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val execFuture =
                pool.submit(
                    Callable {
                        writer.executeBlocking(admitted) { conn, rec ->
                            val step =
                                harness.applySettingsChange(conn, rec, "theme", settingValue) { pid ->
                                    writerPid.set(pid)
                                    inWriterTx.countDown()
                                    check(releaseWriter.await(10, TimeUnit.SECONDS))
                                }
                            if (forceRollback) error("forced_rollback_after_effect")
                            step
                        }
                    },
                )
            check(inWriterTx.await(5, TimeUnit.SECONDS))
            val cancelFuture =
                pool.submit(
                    Callable {
                        writer.settlement.settle(
                            admitted.record.decisionId,
                            admitted.record.commandDigest,
                            WriteAdmissionContractHarness.DEFAULT_DATASOURCE_ID,
                            admitted.record.deadlineAt,
                        )
                    },
                )
            val observed = harness.awaitLockWait(harness::writerAdminConnection, writerPid.get())
            observed.waitEventType shouldBe "Lock"
            observed.blockingPids shouldContain writerPid.get()

            releaseWriter.countDown()
            return execFuture.get(10, TimeUnit.SECONDS) to cancelFuture.get(10, TimeUnit.SECONDS)
        } finally {
            pool.shutdownNow()
            pool.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    private fun verifyAdmitFirstWithLockObservation(ctx: FenceCaseContext) {
        harness.resetAllState()
        seedFenceContext(ctx)
        val admitPid = AtomicReference<Int>()
        val inAdmitHook = CountDownLatch(1)
        val releaseAdmit = CountDownLatch(1)
        val hookEnabled = AtomicReference(true)
        var hookJdbcRef: NamedParameterJdbcTemplate? = null

        harness
            .createApplicationContext(
                hook = { _ ->
                    if (hookEnabled.getAndSet(false)) {
                        val pid =
                            requireNotNull(hookJdbcRef).queryForObject(
                                "SELECT pg_catalog.pg_backend_pid()",
                                emptyMap<String, Any>(),
                                Int::class.java,
                            )
                        admitPid.set(pid)
                        inAdmitHook.countDown()
                        check(releaseAdmit.await(10, TimeUnit.SECONDS))
                    }
                },
            ).use { spring ->
                hookJdbcRef = spring.jdbc
                spring.store.provisionFences((ctx.fencesA + ctx.fencesB).map(harness.digests::fenceKey))
                harness.createWriterFixture(spring).use { writer ->
                    runAdmitFirstRace(spring, writer, ctx, admitPid, inAdmitHook, releaseAdmit)
                }
            }
    }

    private fun runAdmitFirstRace(
        spring: WriteAdmissionContractHarness.SpringHarness,
        writer: SettledWriteTestFixture,
        ctx: FenceCaseContext,
        admitPid: AtomicReference<Int>,
        inAdmitHook: CountDownLatch,
        releaseAdmit: CountDownLatch,
    ) {
        val cmdA = commandForA(ctx, "admit-first-${ctx.tc.name}")
        val pool = Executors.newFixedThreadPool(2)
        try {
            val admitFuture = pool.submit(Callable { spring.store.admit(cmdA) })
            check(inAdmitHook.await(5, TimeUnit.SECONDS))

            val closeFuture = pool.submit(Callable { spring.store.close(UUID.randomUUID(), mapOf(ctx.targetKey to 1L)) })
            val lockObs = harness.awaitLockWait(harness::metadataAdminConnection, admitPid.get())
            lockObs.waitEventType shouldBe "Lock"
            lockObs.blockingPids shouldContain admitPid.get()

            val admB =
                spring.store
                    .admit(commandForB(ctx))
                    .shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
            writer
                .executeBlocking(admB) { conn, rec -> harness.applySettingsChange(conn, rec, "unaffected_${ctx.tc.name}", "ok") }
                .shouldBeInstanceOf<SettledWriteExecutionOutcome.Committed>()

            releaseAdmit.countDown()
            val admittedA = admitFuture.get(10, TimeUnit.SECONDS).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>().record
            val closedA = closeFuture.get(10, TimeUnit.SECONDS).shouldBeInstanceOf<WriteCloseOutcome.Closed>()
            closedA.unsettledDecisionIds shouldContainExactly setOf(admittedA.decisionId)

            val leasesBeforeDenied = harness.leaseCounter.get()
            spring.store.admit(cmdA.copy(retryKey = "after-close-${ctx.tc.name}")).shouldBeInstanceOf<WriteAdmissionOutcome.Denied>()
            harness.leaseCounter.get() shouldBe leasesBeforeDenied
        } finally {
            pool.shutdownNow()
            pool.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    private fun buildFenceContext(tc: FenceCase): FenceCaseContext {
        val actorId = if (tc.acting) "actor-${tc.name}" else null
        val callerId = actorId ?: "user-${tc.name}"
        val sessionA = UUID.randomUUID()
        val sessionB = UUID.randomUUID()
        val fencesA =
            harness.defaultFences(
                subjectId = "user-${tc.name}",
                actorId = actorId,
                sessionId = sessionA,
                grantId = "grant-A-${tc.name}",
            )
        val fencesB =
            harness.defaultFences(
                subjectId = "user-other-${tc.name}",
                sessionId = sessionB,
                grantId = "grant-B-${tc.name}",
            )
        val targetKey = harness.digests.fenceKey(fencesA.first { it.dimension == tc.dimension })
        return FenceCaseContext(tc, actorId, callerId, sessionA, sessionB, fencesA, fencesB, targetKey)
    }

    private fun seedFenceContext(ctx: FenceCaseContext) {
        harness.seedLiveGrant(
            grantId = "grant-A-${ctx.tc.name}",
            subjectId = "user-${ctx.tc.name}",
            actorId = ctx.actorId,
            sessionId = ctx.sessionA,
            fenceTargets = ctx.fencesA,
        )
        harness.seedLiveGrant(
            grantId = "grant-B-${ctx.tc.name}",
            subjectId = "user-other-${ctx.tc.name}",
            sessionId = ctx.sessionB,
            fenceTargets = ctx.fencesB,
        )
    }

    private fun commandForA(
        ctx: FenceCaseContext,
        retryKey: String,
    ): WriteAdmissionCommand =
        harness.buildCommand(
            grantId = "grant-A-${ctx.tc.name}",
            retryKey = retryKey,
            callerId = ctx.callerId,
            subjectId = "user-${ctx.tc.name}",
            acting = ctx.tc.acting,
            actorId = ctx.actorId,
            sessionId = ctx.sessionA,
            fenceTargets = ctx.fencesA,
        )

    private fun commandForB(ctx: FenceCaseContext): WriteAdmissionCommand =
        harness.buildCommand(
            grantId = "grant-B-${ctx.tc.name}",
            retryKey = "unaffected-${ctx.tc.name}",
            callerId = "user-other-${ctx.tc.name}",
            subjectId = "user-other-${ctx.tc.name}",
            sessionId = ctx.sessionB,
            fenceTargets = ctx.fencesB,
        )
}
