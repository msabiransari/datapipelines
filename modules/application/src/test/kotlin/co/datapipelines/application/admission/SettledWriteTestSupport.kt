package co.datapipelines.application.admission

import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.FenceDimension
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.LiveAuthorityVerdict
import co.datapipelines.authorization.LiveWriteAuthority
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteAdmissionRecord
import co.datapipelines.authorization.WriteAdmissionState
import co.datapipelines.authorization.WriteAuthorityContext
import co.datapipelines.authorization.WriteCallerKind
import co.datapipelines.authorization.WriteChannel
import co.datapipelines.authorization.WriteScopeKind
import co.datapipelines.authorization.WriteSubjectKind
import co.datapipelines.authorization.WriterCompatibilityResult
import co.datapipelines.authorization.WriterCompatibilityStatus
import co.datapipelines.authorization.WriterSettlementOutcome
import co.datapipelines.datasources.Datasource
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.datasources.pooling.ConnectionPool
import co.datapipelines.executor.CommitLedger
import co.datapipelines.executor.ExecutorConfig
import co.datapipelines.executor.ExecutorDispatcher
import co.datapipelines.executor.ExecutorMetrics
import co.datapipelines.typesystem.Dialect
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** [SettledLocalWriteExecutor.execute] with the operation last, so tests can pass it as a trailing lambda. */
internal suspend fun SettledLocalWriteExecutor.dispatch(
    admitted: WriteAdmissionOutcome.Admitted,
    operation: SettledDomainOperation,
): SettledWriteExecutionOutcome = execute(admitted, operation)

internal object AdmissionSamples {
    val workspaceId: UUID = UUID.fromString("00000000-0000-4000-8000-000000000099")
    val fence = FenceTarget("ns", FenceDimension.SESSION, listOf("s1"))
    const val DATASOURCE_ID = "ds-1"

    fun admitted(
        state: WriteAdmissionState = WriteAdmissionState.ADMITTED,
        receiptRef: UUID? = null,
        replayed: Boolean = state.isTerminal,
        deadlineAt: Instant = Instant.now().plusSeconds(30),
    ): WriteAdmissionOutcome.Admitted {
        val admittedAt = deadlineAt.minusSeconds(60)
        return WriteAdmissionOutcome.Admitted(
            WriteAdmissionRecord(
                decisionId = UUID.randomUUID(),
                commandId = Digest32.of(ByteArray(32) { 1 }),
                commandDigest = Digest32.of(ByteArray(32) { 2 }),
                admittedAt = admittedAt,
                deadlineAt = deadlineAt,
                state = state,
                receiptRef = receiptRef,
                settledAt = if (state.isTerminal) admittedAt.plusSeconds(1) else null,
                authority = authority(),
                fenceEpochs = mapOf(Digest32.of(ByteArray(32) { 3 }) to 1L),
            ),
            replayed,
        )
    }

    fun authority(): WriteAuthorityContext =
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
            datasourceId = DATASOURCE_ID,
            operationId = "op",
            version = 1,
            resourceId = "res",
            resourceVersion = 1,
            policyId = "pol",
            policyVersion = 1,
            roleId = "role",
            action = "act",
            grantRevision = 1L,
            sid = UUID.fromString("40000000-0000-4000-8000-000000000099"),
            sessionRevision = 1L,
            contextRevision = 1L,
        )

    /** [record] as metadata would store it after [outcome]. */
    fun settled(
        record: WriteAdmissionRecord,
        outcome: WriterSettlementOutcome,
    ): WriteAdmissionRecord {
        val (state, receiptRef) =
            when (outcome) {
                is WriterSettlementOutcome.Committed -> WriteAdmissionState.COMMITTED to outcome.receiptRef
                is WriterSettlementOutcome.Refused -> WriteAdmissionState.REFUSED to outcome.receiptRef
                else -> WriteAdmissionState.CANCELLED to null
            }
        return record.copy(state = state, receiptRef = receiptRef, settledAt = Instant.now())
    }
}

/**
 * A settled write stack whose writer answers are scripted: the JDBC connection, catalog verification, metadata
 * store and authority are doubles; the pins, lease handoff, deadline supervision and outcome mapping are real.
 */
internal class ScriptedWriter(
    barrier: WriterHandoffBarrier = WriterHandoffBarrier.NOOP,
    commitLedger: CommitLedger = CommitLedger.NONE,
) : AutoCloseable {
    val store = mockk<WriteAdmissionStore>()
    val authority = mockk<LiveWriteAuthority>()
    val verifier = mockk<WriterSettlementVerifier>()
    val registry = mockk<DatasourceRegistry>()
    val pool = mockk<ConnectionPool>(relaxed = true)
    val leases = AtomicInteger()
    val lateAudits = mutableListOf<UUID>()
    val identity = WriterDatabaseIdentity("db", 1L, Instant.parse("2026-12-01T00:00:00Z"))
    val datasource =
        Datasource(name = "reg", displayName = "reg", dialect = Dialect.POSTGRES, jdbcUrl = "jdbc:postgresql://h/d")

    var binding: RegisteredWriterBinding? =
        RegisteredWriterBinding(AdmissionSamples.DATASOURCE_ID, AdmissionSamples.workspaceId, "reg")
    var registered: Datasource? = datasource
    var connection: Connection = mockk(relaxed = true)

    val settlement = PostgresWriterSettlement(registry, { binding }, verifier, Clock.systemUTC(), barrier)
    private val dispatcher = ExecutorDispatcher.forConfig(ExecutorConfig(), maxThreads = 2)
    val executor =
        SettledLocalWriteExecutor(
            admissionStore = store,
            liveAuthority = authority,
            settlement = settlement,
            metrics = ExecutorMetrics.inMemory(),
            dispatcher = dispatcher,
            commitLedger = commitLedger,
            barrier = barrier,
            lateAuditor = { id, _, _ -> lateAudits += id },
        )

    init {
        every { registry.getVisible(any(), any()) } answers { registered }
        every { registry.getVisibleLive(any(), any()) } answers { registered }
        every { registry.poolFor(any()) } returns pool
        every { pool.leaseConnection() } answers {
            leases.incrementAndGet()
            connection
        }
        verifies(report(WriterCompatibilityStatus.OK, identity = identity))
        every { verifier.readVersionAndIdentity(any(), any()) } returns (1 to identity)
        allows()
        every { store.recordTerminalOutcome(any(), any(), any()) } answers {
            TerminalRecordOutcome.Settled(AdmissionSamples.settled(current, thirdArg()))
        }
        every { store.findAdmission(any()) } answers { current }
        every { store.hasAnyClosedFence(any()) } returns false
    }

    /** The admission metadata currently holds. */
    lateinit var current: WriteAdmissionRecord

    fun activated(): ScriptedWriter {
        check(settlement.verifyForActivation(AdmissionSamples.DATASOURCE_ID).isCompatible)
        leases.set(0)
        return this
    }

    fun verifies(report: WriterVerificationReport) {
        every { verifier.verifyReadOnly(any(), any(), any()) } returns report
        every { verifier.verifyInTransaction(any(), any(), any()) } returns report
    }

    fun allows(vararg verdicts: LiveAuthorityVerdict) {
        val script = verdicts.toList().ifEmpty { listOf(LiveAuthorityVerdict.Current(setOf(AdmissionSamples.fence))) }
        every { authority.requireDisclosureAllowed(any(), any()) } returnsMany script
    }

    /** Scripts the row each settlement routine answers with. */
    fun answers(
        status: String?,
        outcome: String? = null,
        receiptRef: UUID? = null,
    ) {
        val rs = mockk<ResultSet>(relaxed = true)
        every { rs.next() } returns (status != null)
        every { rs.getString("status") } returns status
        every { rs.getString("outcome") } returns outcome
        every { rs.getObject("receipt_ref", UUID::class.java) } returns receiptRef
        val stmt = mockk<PreparedStatement>(relaxed = true)
        every { stmt.executeQuery() } returns rs
        connection = mockk(relaxed = true)
        every { connection.prepareStatement(any()) } returns stmt
    }

    fun execute(
        admitted: WriteAdmissionOutcome.Admitted,
        operation: SettledDomainOperation = SettledDomainOperation { _, _ -> error("the domain operation must not run") },
    ): SettledWriteExecutionOutcome {
        current = admitted.record
        return runBlocking { executor.execute(admitted, operation) }
    }

    override fun close() = dispatcher.close()

    companion object {
        fun report(
            status: WriterCompatibilityStatus,
            reason: String? = null,
            identity: WriterDatabaseIdentity? = null,
        ): WriterVerificationReport =
            WriterVerificationReport(
                WriterCompatibilityResult(status, if (status == WriterCompatibilityStatus.OK) 1 else null, reason),
                identity,
            )
    }
}
