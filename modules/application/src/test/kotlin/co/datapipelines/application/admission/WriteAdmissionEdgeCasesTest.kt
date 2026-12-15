package co.datapipelines.application.admission

import co.datapipelines.authorization.CanonicalValue
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.FenceDimension
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.LiveAuthorityVerdict
import co.datapipelines.authorization.LiveWriteAuthority
import co.datapipelines.authorization.WriteAdmissionCommand
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteAdmissionRecord
import co.datapipelines.authorization.WriteAdmissionState
import co.datapipelines.authorization.WriteAuthorityContext
import co.datapipelines.authorization.WriteCallerKind
import co.datapipelines.authorization.WriteChannel
import co.datapipelines.authorization.WriteCloseOutcome
import co.datapipelines.authorization.WriteFence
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
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.springframework.dao.CannotAcquireLockException
import org.springframework.dao.DataAccessResourceFailureException
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/** Unit tests exercising edge, fault, and fail-closed branches across admission, settlement, and verification. */
class WriteAdmissionEdgeCasesTest {
    private val fixedNow = Instant.parse("2026-12-15T12:00:00Z")
    private val fixedClock = Clock.fixed(fixedNow, ZoneOffset.UTC)
    private val digests = WriteAdmissionDigests(ByteArray(32) { (it + 3).toByte() })
    private val workspaceId = UUID.fromString("00000000-0000-4000-8000-000000000099")
    private val sessionId = UUID.fromString("40000000-0000-4000-8000-000000000099")
    private val fenceA = FenceTarget("ns", FenceDimension.SESSION, listOf("s1"))
    private val fenceB = FenceTarget("ns", FenceDimension.GRANT, listOf("g1"))
    private val keyA = digests.fenceKey(fenceA)
    private val keyB = digests.fenceKey(fenceB)

    @Test
    fun `WriteAdmissionStore handles lock timeouts, database outages, fence set drift, and close edge failures`() {
        val repo = mockk<WriteAdmissionRepository>(relaxed = true)
        val authority = mockk<LiveWriteAuthority>(relaxed = true)
        val store = WriteAdmissionStore(repo, digests, authority, fixedClock, WriteAdmissionHook.NOOP)

        // Lock timeout & generic DataAccessException during admit
        every { repo.setLocalLockTimeout(any()) } throws CannotAcquireLockException("lock_timeout", SQLException("lock", "55P03"))
        store.admit(sampleCommand()).shouldBeInstanceOf<WriteAdmissionOutcome.Unavailable>().reason shouldBe "lock_timeout"

        every { repo.setLocalLockTimeout(any()) } throws DataAccessResourceFailureException("db_down")
        store.admit(sampleCommand()).shouldBeInstanceOf<WriteAdmissionOutcome.Unavailable>().reason shouldBe "metadata_unavailable"

        // Fence set drift under lock aborts admission
        every { repo.setLocalLockTimeout(any()) } returns Unit
        every { repo.lockFencesForShare(any()) } returns
            listOf(WriteFence(keyA, 1L, false, null), WriteFence(keyB, 1L, false, null))
        every { authority.requireCurrent(any(), any()) } returns LiveAuthorityVerdict.Current(setOf(fenceA))
        store.admit(sampleCommand()).shouldBeInstanceOf<WriteAdmissionOutcome.Conflict>().reason shouldBe "fence_set_drift"

        // Close with lock timeout, DB outage, and missing fence
        store.close(UUID.randomUUID(), mapOf(keyA to 1L), Duration.ZERO).shouldBeInstanceOf<WriteCloseOutcome.Denied>()
        every { repo.setLocalLockTimeout(any()) } throws CannotAcquireLockException("lock", SQLException("lock", "55P03"))
        store.close(UUID.randomUUID(), mapOf(keyA to 1L)).shouldBeInstanceOf<WriteCloseOutcome.Unavailable>()
        every { repo.setLocalLockTimeout(any()) } throws DataAccessResourceFailureException("down")
        store.close(UUID.randomUUID(), mapOf(keyA to 1L)).shouldBeInstanceOf<WriteCloseOutcome.Unavailable>()
        WriteAdmissionHook.NOOP.onAdmitted(sampleRecord(WriteAdmissionState.ADMITTED))
        WriteAdmissionCommitObserver.NOOP.onAttempt(UUID.randomUUID())
        WriteAdmissionCommitObserver.NOOP.onConfirmed(UUID.randomUUID())
    }

    @Test
    fun `PostgresWriterSettlement and WriterSettlementVerifier fail closed on dialect, visibility, pool, and endpoint faults`() {
        val verifier = WriterSettlementVerifier()
        verifier.verifyEndpoint("jdbc:h2:mem:bad", "u", "p").compatibility.status shouldBe WriterCompatibilityStatus.UNAVAILABLE
        verifier
            .verifyEndpoint("jdbc:postgresql://127.0.0.1:1/nope", "u", "p", timeoutSeconds = 1)
            .compatibility
            .status shouldBe WriterCompatibilityStatus.UNAVAILABLE

        val registry = mockk<DatasourceRegistry>(relaxed = true)
        val bindings = WriterBindingResolver { RegisteredWriterBinding(it, workspaceId, "reg") }
        val settlement = PostgresWriterSettlement(registry, bindings, verifier, fixedClock)

        // Registration not visible
        every { registry.getVisible("reg", workspaceId) } returns null
        settlement.verifyForActivation("ds-1").compatibility.status shouldBe WriterCompatibilityStatus.UNAVAILABLE

        // Non-PostgreSQL dialect
        val mysqlDs = Datasource(name = "reg", displayName = "reg", dialect = Dialect.MYSQL, jdbcUrl = "jdbc:mysql://h/d")
        every { registry.getVisible("reg", workspaceId) } returns mysqlDs
        settlement.verifyForActivation("ds-1").compatibility.status shouldBe WriterCompatibilityStatus.INCOMPATIBLE

        // Pool throws SQLException and RuntimeException
        val pgDs = Datasource(name = "reg", displayName = "reg", dialect = Dialect.POSTGRES, jdbcUrl = "jdbc:postgresql://h/d")
        val badPool = mockk<ConnectionPool>()
        every { registry.getVisible("reg", workspaceId) } returns pgDs
        every { registry.poolFor(pgDs) } returns badPool
        every { badPool.leaseConnection() } throws SQLException("conn_refused")
        settlement.verifyForActivation("ds-1").compatibility.status shouldBe WriterCompatibilityStatus.UNAVAILABLE
        every { badPool.leaseConnection() } throws IllegalStateException("pool_closed")
        settlement.verifyForActivation("ds-1").compatibility.status shouldBe WriterCompatibilityStatus.UNAVAILABLE

        // Verified pool whose settle/lookup connection throws SQLException or returns unexpected rows
        val verifierMock = mockk<WriterSettlementVerifier>()
        every { verifierMock.verifyConnection(any(), any()) } returns
            WriterVerificationReport(
                co.datapipelines.authorization.WriterCompatibilityResult(WriterCompatibilityStatus.OK, 1),
                WriterDatabaseIdentity("db", 1L, fixedNow),
            )
        val errConn = mockk<Connection>(relaxed = true)
        every { errConn.prepareStatement(any()) } throws SQLException("boom")
        val errPool = mockk<ConnectionPool>(relaxed = true)
        every { errPool.leaseConnection() } returns errConn
        every { registry.poolFor(pgDs) } returns errPool
        val s2 = PostgresWriterSettlement(registry, bindings, verifierMock, fixedClock)
        val digest = Digest32.of(ByteArray(32) { 7 })
        s2
            .settle(UUID.randomUUID(), digest, "ds-1", fixedNow.plusSeconds(30))
            .shouldBeInstanceOf<WriterSettlementOutcome.WriterUnavailable>()
        s2
            .lookup(UUID.randomUUID(), digest, "ds-1", fixedNow.plusSeconds(30))
            .shouldBeInstanceOf<WriterLookupOutcome.WriterUnavailable>()
    }

    @Test
    fun `SettledLocalWriteExecutor covers dispatch denials and already-terminal disclosure states`() {
        val store = mockk<WriteAdmissionStore>(relaxed = true)
        val authority = mockk<LiveWriteAuthority>(relaxed = true)
        val registry = mockk<DatasourceRegistry>(relaxed = true)
        val bindings = WriterBindingResolver { RegisteredWriterBinding(it, workspaceId, "reg") }
        val settlement = PostgresWriterSettlement(registry, bindings, mockk(), fixedClock)
        val dispatcher = ExecutorDispatcher.forConfig(ExecutorConfig(), maxThreads = 2)
        val executor = buildExecutor(store, authority, registry, bindings, settlement, dispatcher)
        try {
            runBlocking {
                val baseRec = sampleRecord(WriteAdmissionState.ADMITTED)
                every { authority.requireDisclosureAllowed(any(), any()) } returns LiveAuthorityVerdict.Stale("stale_ctx")
                executor.execute(baseRec) { _, _ -> error("no") }.shouldBeInstanceOf<SettledWriteExecutionOutcome.Denied>()
                every { authority.requireDisclosureAllowed(any(), any()) } returns LiveAuthorityVerdict.Denied("revoked")
                executor.execute(baseRec) { _, _ -> error("no") }.shouldBeInstanceOf<SettledWriteExecutionOutcome.Denied>()
                every { authority.requireDisclosureAllowed(any(), any()) } returns LiveAuthorityVerdict.Unavailable("down")
                executor.execute(baseRec) { _, _ -> error("no") }.shouldBeInstanceOf<SettledWriteExecutionOutcome.Unavailable>()

                every { authority.requireDisclosureAllowed(any(), any()) } returns LiveAuthorityVerdict.Current(setOf(fenceA))
                executor
                    .execute(sampleRecord(WriteAdmissionState.CANCELLED, receiptRef = null, settledAt = fixedNow)) { _, _ -> error("no") }
                    .shouldBeInstanceOf<SettledWriteExecutionOutcome.Cancelled>()
                val refId = UUID.randomUUID()
                executor
                    .execute(sampleRecord(WriteAdmissionState.REFUSED, receiptRef = refId, settledAt = fixedNow)) { _, _ -> error("no") }
                    .shouldBeInstanceOf<SettledWriteExecutionOutcome.Refused>()
                    .receiptRef shouldBe refId
            }
        } finally {
            dispatcher.close()
        }
    }

    @Test
    fun `SettledLocalWriteExecutor covers claim digest mismatch and existing terminal outcomes`() {
        val store = mockk<WriteAdmissionStore>(relaxed = true)
        val authority = mockk<LiveWriteAuthority>(relaxed = true)
        val registry = mockk<DatasourceRegistry>(relaxed = true)
        val bindings = WriterBindingResolver { RegisteredWriterBinding(it, workspaceId, "reg") }
        val verifier = mockk<WriterSettlementVerifier>()
        val settlement = PostgresWriterSettlement(registry, bindings, verifier, fixedClock)
        val dispatcher = ExecutorDispatcher.forConfig(ExecutorConfig(), maxThreads = 2)
        val executor = buildExecutor(store, authority, registry, bindings, settlement, dispatcher)
        try {
            runBlocking {
                val baseRec = sampleRecord(WriteAdmissionState.ADMITTED)
                val refId = UUID.randomUUID()
                val pgDs = Datasource(name = "reg", displayName = "reg", dialect = Dialect.POSTGRES, jdbcUrl = "jdbc:postgresql://h/d")
                val pool = mockk<ConnectionPool>(relaxed = true)
                every { registry.getVisible("reg", workspaceId) } returns pgDs
                every { registry.get("reg") } returns pgDs
                every { registry.poolFor(pgDs) } returns pool
                every { authority.requireDisclosureAllowed(any(), any()) } returns LiveAuthorityVerdict.Current(setOf(fenceA))
                every { verifier.verifyConnection(any(), any()) } returns
                    WriterVerificationReport(
                        co.datapipelines.authorization.WriterCompatibilityResult(WriterCompatibilityStatus.OK, 1),
                        WriterDatabaseIdentity("db", 1L, fixedNow),
                    )

                every { pool.leaseConnection() } returns mockClaimConnection("digest_mismatch", null, null)
                executor.execute(baseRec) { _, _ -> error("no") }.shouldBeInstanceOf<SettledWriteExecutionOutcome.Quarantined>()

                every { pool.leaseConnection() } returns mockClaimConnection("existing", "committed", refId)
                executor.execute(baseRec) { _, _ -> error("no") }.shouldBeInstanceOf<SettledWriteExecutionOutcome.Committed>()

                every { pool.leaseConnection() } returns mockClaimConnection("existing", "refused", refId)
                executor.execute(baseRec) { _, _ -> error("no") }.shouldBeInstanceOf<SettledWriteExecutionOutcome.Refused>()

                every { pool.leaseConnection() } returns mockClaimConnection("existing", "cancelled", null)
                executor.execute(baseRec) { _, _ -> error("no") }.shouldBeInstanceOf<SettledWriteExecutionOutcome.Cancelled>()

                every { pool.leaseConnection() } returns mockClaimConnection("existing", "committed", null)
                executor.execute(baseRec) { _, _ -> error("no") }.shouldBeInstanceOf<SettledWriteExecutionOutcome.Quarantined>()

                every { pool.leaseConnection() } returns mockClaimConnection("existing", "cancelled", refId)
                executor.execute(baseRec) { _, _ -> error("no") }.shouldBeInstanceOf<SettledWriteExecutionOutcome.Quarantined>()

                every { pool.leaseConnection() } returns mockClaimConnection("existing", "bogus", null)
                executor.execute(baseRec) { _, _ -> error("no") }.shouldBeInstanceOf<SettledWriteExecutionOutcome.Quarantined>()

                every { pool.leaseConnection() } returns mockClaimConnection("unknown_status", null, null)
                executor.execute(baseRec) { _, _ -> error("no") }.shouldBeInstanceOf<SettledWriteExecutionOutcome.Quarantined>()
            }
        } finally {
            dispatcher.close()
        }
    }

    @Test
    fun `WriterSettlementVerifier rejects non-Postgres and broken connections, and executor audits late stale or unavailable disclosure`() {
        val mysqlMeta = mockk<java.sql.DatabaseMetaData>()
        every { mysqlMeta.databaseProductName } returns "MySQL"
        val mysqlConn = mockk<Connection>(relaxed = true)
        every { mysqlConn.metaData } returns mysqlMeta
        WriterSettlementVerifier().verifyConnection(mysqlConn).compatibility.status shouldBe WriterCompatibilityStatus.INCOMPATIBLE

        val brokenConn = mockk<Connection>()
        every { brokenConn.metaData } throws SQLException("broken")
        WriterSettlementVerifier().verifyConnection(brokenConn).compatibility.status shouldBe WriterCompatibilityStatus.UNAVAILABLE

        val store = mockk<WriteAdmissionStore>(relaxed = true)
        val authority = mockk<LiveWriteAuthority>(relaxed = true)
        val registry = mockk<DatasourceRegistry>(relaxed = true)
        val bindings = WriterBindingResolver { RegisteredWriterBinding(it, workspaceId, "reg") }
        val verifier = mockk<WriterSettlementVerifier>()
        val settlement = PostgresWriterSettlement(registry, bindings, verifier, fixedClock)
        val dispatcher = ExecutorDispatcher.forConfig(ExecutorConfig(), maxThreads = 2)
        val executor = buildExecutor(store, authority, registry, bindings, settlement, dispatcher)
        try {
            runBlocking {
                val baseRec = sampleRecord(WriteAdmissionState.ADMITTED)
                val refId = UUID.randomUUID()
                val pgDs = Datasource(name = "reg", displayName = "reg", dialect = Dialect.POSTGRES, jdbcUrl = "jdbc:postgresql://h/d")
                val pool = mockk<ConnectionPool>(relaxed = true)
                every { registry.getVisible("reg", workspaceId) } returns pgDs
                every { registry.get("reg") } returns pgDs
                every { registry.poolFor(pgDs) } returns pool
                every { verifier.verifyConnection(any(), any()) } returns
                    WriterVerificationReport(
                        co.datapipelines.authorization.WriterCompatibilityResult(WriterCompatibilityStatus.OK, 1),
                        WriterDatabaseIdentity("db", 1L, fixedNow),
                    )
                every { pool.leaseConnection() } returns mockClaimConnection("existing", "committed", refId)
                every { authority.requireDisclosureAllowed(any(), any()) } returnsMany
                    listOf(LiveAuthorityVerdict.Current(setOf(fenceA)), LiveAuthorityVerdict.Stale("ctx_moved"))
                executor.execute(baseRec) { _, _ -> error("no") }.shouldBeInstanceOf<SettledWriteExecutionOutcome.Denied>()

                every { authority.requireDisclosureAllowed(any(), any()) } returnsMany
                    listOf(LiveAuthorityVerdict.Current(setOf(fenceA)), LiveAuthorityVerdict.Unavailable("auth_down"))
                executor.execute(baseRec) { _, _ -> error("no") }.shouldBeInstanceOf<SettledWriteExecutionOutcome.Unavailable>()
            }
        } finally {
            dispatcher.close()
        }
    }

    private fun buildExecutor(
        store: WriteAdmissionStore,
        authority: LiveWriteAuthority,
        registry: DatasourceRegistry,
        bindings: WriterBindingResolver,
        settlement: PostgresWriterSettlement,
        dispatcher: ExecutorDispatcher,
    ): SettledLocalWriteExecutor =
        SettledLocalWriteExecutor(
            admissionStore = store,
            liveAuthority = authority,
            registry = registry,
            bindings = bindings,
            settlement = settlement,
            metrics = ExecutorMetrics.inMemory(),
            dispatcher = dispatcher,
            clock = fixedClock,
        )

    private fun mockClaimConnection(
        status: String,
        outcome: String?,
        receiptRef: UUID?,
    ): Connection {
        val conn = mockk<Connection>(relaxed = true)
        val timeoutStmt = mockk<PreparedStatement>(relaxed = true)
        val timeoutRs = mockk<ResultSet>(relaxed = true)
        every { timeoutStmt.executeQuery() } returns timeoutRs

        val claimStmt = mockk<PreparedStatement>(relaxed = true)
        val claimRs = mockk<ResultSet>(relaxed = true)
        every { claimStmt.executeQuery() } returns claimRs
        every { claimRs.next() } returns true
        every { claimRs.getString("status") } returns status
        every { claimRs.getString("outcome") } returns outcome
        every { claimRs.getObject("receipt_ref", UUID::class.java) } returns receiptRef

        every { conn.prepareStatement(match { it.contains("set_config") }) } returns timeoutStmt
        every { conn.prepareStatement(match { it.contains("dp_settlement.claim") }) } returns claimStmt
        return conn
    }

    private fun sampleCommand(): WriteAdmissionCommand =
        WriteAdmissionCommand(
            authority = sampleAuthority(),
            retryKey = "edge-key",
            method = "PUT",
            concreteTarget = "/settings/general",
            payload = CanonicalValue.Obj(mapOf("k" to CanonicalValue.Text("v"))),
            deadline = fixedNow.plusSeconds(30),
            fenceTargets = setOf(fenceA, fenceB),
        )

    private fun sampleRecord(
        state: WriteAdmissionState,
        receiptRef: UUID? = null,
        settledAt: Instant? = null,
    ): WriteAdmissionRecord =
        WriteAdmissionRecord(
            decisionId = UUID.randomUUID(),
            commandId = Digest32.of(ByteArray(32) { 1 }),
            commandDigest = Digest32.of(ByteArray(32) { 2 }),
            admittedAt = fixedNow,
            deadlineAt = fixedNow.plusSeconds(30),
            state = state,
            receiptRef = receiptRef,
            settledAt = settledAt,
            authority = sampleAuthority(),
            fenceEpochs = mapOf(keyA to 1L),
        )

    private fun sampleAuthority(): WriteAuthorityContext =
        WriteAuthorityContext(
            callerKind = WriteCallerKind.HUMAN,
            callerId = "u1",
            clientId = "c1",
            subjectId = "u1",
            subjectKind = WriteSubjectKind.HUMAN,
            acting = false,
            actorId = null,
            channel = WriteChannel.REST,
            audience = "aud",
            scope = WriteScopeKind.TENANT,
            tenantId = "t1",
            workspaceId = null,
            resourceWorkspaceId = workspaceId.toString(),
            datasourceId = "ds-1",
            operationId = "op",
            version = 1,
            resourceId = "res",
            resourceVersion = 1,
            policyId = "pol",
            policyVersion = 1,
            roleId = "role",
            action = "act",
            grantRevision = 1L,
            sid = sessionId,
            sessionRevision = 1L,
            contextRevision = 1L,
        )
}
