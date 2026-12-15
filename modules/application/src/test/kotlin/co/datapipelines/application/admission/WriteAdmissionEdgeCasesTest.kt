package co.datapipelines.application.admission

import co.datapipelines.authorization.CanonicalValue
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.FenceDimension
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.LiveAuthorityVerdict
import co.datapipelines.authorization.LiveWriteAuthority
import co.datapipelines.authorization.WriteAdmissionCommand
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteAdmissionState
import co.datapipelines.authorization.WriteCloseOutcome
import co.datapipelines.authorization.WriteFence
import co.datapipelines.authorization.WriterCompatibilityStatus
import co.datapipelines.authorization.WriterLookupOutcome
import co.datapipelines.authorization.WriterSettlementOutcome
import co.datapipelines.datasources.Datasource
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.datasources.pooling.ConnectionPool
import co.datapipelines.typesystem.Dialect
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.springframework.dao.CannotAcquireLockException
import org.springframework.dao.DataAccessResourceFailureException
import java.sql.Connection
import java.sql.SQLException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/** Unit tests exercising edge, fault, and fail-closed branches across admission, settlement, and verification. */
class WriteAdmissionEdgeCasesTest {
    private val fixedNow = Instant.now()
    private val fixedClock = Clock.fixed(fixedNow, ZoneOffset.UTC)
    private val digests = WriteAdmissionDigests(ByteArray(32) { (it + 3).toByte() })
    private val workspaceId = UUID.fromString("00000000-0000-4000-8000-000000000099")
    private val fenceA = FenceTarget("ns", FenceDimension.SESSION, listOf("s1"))
    private val fenceB = FenceTarget("ns", FenceDimension.GRANT, listOf("g1"))
    private val keyA = digests.fenceKey(fenceA)
    private val keyB = digests.fenceKey(fenceB)

    @Test
    fun `WriteAdmissionStore handles lock timeouts, database outages, fence set drift, and close edge failures`() {
        val repo = mockk<WriteAdmissionRepository>(relaxed = true)
        val authority = mockk<LiveWriteAuthority>(relaxed = true)
        val store = WriteAdmissionStore(repo, digests, authority, fixedClock, WriteAdmissionHook.NOOP)
        every { repo.currentDatabaseTime() } returns fixedNow

        // Lock timeout & generic DataAccessException during admit
        every { repo.applyLocalBudget(any()) } throws CannotAcquireLockException("lock_timeout", SQLException("lock", "55P03"))
        store.admit(sampleCommand()).shouldBeInstanceOf<WriteAdmissionOutcome.Unavailable>().reason shouldBe "lock_timeout"

        every { repo.applyLocalBudget(any()) } throws DataAccessResourceFailureException("db_down")
        store.admit(sampleCommand()).shouldBeInstanceOf<WriteAdmissionOutcome.Unavailable>().reason shouldBe "metadata_unavailable"

        // Fence set drift under lock aborts admission
        every { repo.applyLocalBudget(any()) } returns Unit
        every { repo.lockFencesForShare(any()) } returns
            listOf(WriteFence(keyA, 1L, false, null), WriteFence(keyB, 1L, false, null))
        every { authority.requireCurrent(any(), any()) } returns LiveAuthorityVerdict.Current(setOf(fenceA))
        store.admit(sampleCommand()).shouldBeInstanceOf<WriteAdmissionOutcome.Conflict>().reason shouldBe "fence_set_drift"

        // Close with lock timeout, DB outage, and missing fence
        store.close(UUID.randomUUID(), mapOf(keyA to 1L)).shouldBeInstanceOf<WriteCloseOutcome.Denied>()
        // A spent timeout is refused before any lock is requested, never rounded up to a short wait
        for (spent in listOf(Duration.ZERO, Duration.ofMillis(-1))) {
            store.close(UUID.randomUUID(), mapOf(keyA to 1L), spent) shouldBe WriteCloseOutcome.Unavailable(reason = "deadline_exceeded")
        }
        verify(exactly = 1) { repo.lockFencesForUpdate(any()) }
        every { repo.applyLocalBudget(any()) } throws CannotAcquireLockException("lock", SQLException("lock", "55P03"))
        store.close(UUID.randomUUID(), mapOf(keyA to 1L)).shouldBeInstanceOf<WriteCloseOutcome.Unavailable>()
        every { repo.applyLocalBudget(any()) } throws DataAccessResourceFailureException("down")
        store.close(UUID.randomUUID(), mapOf(keyA to 1L)).shouldBeInstanceOf<WriteCloseOutcome.Unavailable>()
        WriteAdmissionHook.NOOP.onAdmitted(AdmissionSamples.admitted().record)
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

        // A pinned writer whose connection fails mid-operation is unavailable, never cancelled
        ScriptedWriter().activated().use { writer ->
            every { writer.connection.prepareStatement(any()) } throws SQLException("boom")
            val digest = Digest32.of(ByteArray(32) { 7 })
            writer.settlement
                .settle(UUID.randomUUID(), digest, "ds-1", Instant.now().plusSeconds(30))
                .shouldBeInstanceOf<WriterSettlementOutcome.WriterUnavailable>()
            writer.settlement
                .lookup(UUID.randomUUID(), digest, "ds-1", Instant.now().plusSeconds(30))
                .shouldBeInstanceOf<WriterLookupOutcome.WriterUnavailable>()
        }
    }

    @Test
    fun `SettledLocalWriteExecutor covers dispatch denials and already-terminal disclosure states`() {
        ScriptedWriter().activated().use { writer ->
            writer.answers("claimed")
            writer.allows(LiveAuthorityVerdict.Stale("stale_ctx"))
            writer.execute(AdmissionSamples.admitted()).shouldBeInstanceOf<SettledWriteExecutionOutcome.Denied>().code shouldBe
                "application.context_changed"
            writer.allows(LiveAuthorityVerdict.Denied("revoked"))
            writer.execute(AdmissionSamples.admitted()).shouldBeInstanceOf<SettledWriteExecutionOutcome.Denied>().code shouldBe
                "application.not_allowed"
            writer.allows(LiveAuthorityVerdict.Unavailable("down"))
            writer.execute(AdmissionSamples.admitted()).shouldBeInstanceOf<SettledWriteExecutionOutcome.Unavailable>().reason shouldBe
                "down"

            writer.allows()
            writer.leases.set(0)
            val refId = UUID.randomUUID()
            writer
                .execute(
                    AdmissionSamples.admitted(WriteAdmissionState.CANCELLED),
                ).shouldBeInstanceOf<SettledWriteExecutionOutcome.Cancelled>()
            writer
                .execute(AdmissionSamples.admitted(WriteAdmissionState.REFUSED, refId))
                .shouldBeInstanceOf<SettledWriteExecutionOutcome.Refused>()
                .receiptRef shouldBe refId
            writer.leases.get() shouldBe 0
        }
    }

    @Test
    fun `SettledLocalWriteExecutor covers claim digest mismatch and existing terminal outcomes`() {
        ScriptedWriter().activated().use { writer ->
            val refId = UUID.randomUUID()

            fun executeWith(
                status: String,
                outcome: String?,
                receiptRef: UUID?,
            ): SettledWriteExecutionOutcome {
                writer.answers(status, outcome, receiptRef)
                return writer.execute(AdmissionSamples.admitted())
            }
            executeWith("digest_mismatch", null, null).shouldBeInstanceOf<SettledWriteExecutionOutcome.Quarantined>()
            executeWith("existing", "committed", refId).shouldBeInstanceOf<SettledWriteExecutionOutcome.Committed>()
            executeWith("existing", "refused", refId).shouldBeInstanceOf<SettledWriteExecutionOutcome.Refused>()
            executeWith("existing", "cancelled", null).shouldBeInstanceOf<SettledWriteExecutionOutcome.Cancelled>()
            executeWith("existing", "committed", null).shouldBeInstanceOf<SettledWriteExecutionOutcome.Quarantined>()
            executeWith("existing", "refused", null).shouldBeInstanceOf<SettledWriteExecutionOutcome.Quarantined>()
            executeWith("existing", "cancelled", refId).shouldBeInstanceOf<SettledWriteExecutionOutcome.Quarantined>()
            executeWith("existing", "bogus", null).shouldBeInstanceOf<SettledWriteExecutionOutcome.Quarantined>()
            executeWith("unknown_status", null, null).shouldBeInstanceOf<SettledWriteExecutionOutcome.Quarantined>()
        }
    }

    @Test
    fun `WriterSettlementVerifier rejects non-Postgres and broken connections, and executor audits late stale or unavailable disclosure`() {
        val mysqlMeta = mockk<java.sql.DatabaseMetaData>()
        every { mysqlMeta.databaseProductName } returns "MySQL"
        val mysqlConn = mockk<Connection>(relaxed = true)
        every { mysqlConn.metaData } returns mysqlMeta
        WriterSettlementVerifier().verifyConnection(mysqlConn).compatibility.status shouldBe WriterCompatibilityStatus.INCOMPATIBLE

        val brokenConn = mockk<Connection>(relaxed = true)
        every { brokenConn.metaData } throws SQLException("broken")
        WriterSettlementVerifier().verifyConnection(brokenConn).compatibility.status shouldBe WriterCompatibilityStatus.UNAVAILABLE

        ScriptedWriter().activated().use { writer ->
            val current = LiveAuthorityVerdict.Current(setOf(fenceA))
            writer.answers("existing", "committed", UUID.randomUUID())
            writer.allows(current, LiveAuthorityVerdict.Stale("ctx_moved"))
            writer
                .execute(
                    AdmissionSamples.admitted(),
                ).shouldBeInstanceOf<SettledWriteExecutionOutcome.Denied>()
                .lateCompletionRecorded shouldBe
                true
            writer.allows(current, LiveAuthorityVerdict.Unavailable("auth_down"))
            writer.execute(AdmissionSamples.admitted()).shouldBeInstanceOf<SettledWriteExecutionOutcome.Unavailable>()
            writer.lateAudits.size shouldBe 2
        }
    }

    private fun sampleCommand(): WriteAdmissionCommand =
        WriteAdmissionCommand(
            authority = AdmissionSamples.authority(),
            retryKey = "edge-key",
            method = "PUT",
            concreteTarget = "/settings/general",
            payload = CanonicalValue.Obj(mapOf("k" to CanonicalValue.Text("v"))),
            deadline = fixedNow.plusSeconds(30),
            fenceTargets = setOf(fenceA, fenceB),
        )
}
