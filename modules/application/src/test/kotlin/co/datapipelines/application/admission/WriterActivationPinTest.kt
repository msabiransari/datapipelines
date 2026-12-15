package co.datapipelines.application.admission

import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.WriterCompatibilityStatus
import co.datapipelines.authorization.WriterLookupOutcome
import co.datapipelines.authorization.WriterSettlementOutcome
import co.datapipelines.typesystem.Dialect
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.verify
import org.junit.jupiter.api.Test
import java.sql.SQLException
import java.time.Instant
import java.util.UUID

/** The registration and identity pins that decide whether a writer may be used at all (#1285 §A.3). */
class WriterActivationPinTest {
    private val digest = Digest32.of(ByteArray(32) { 2 })

    @Test
    fun `an unpinned writer is refused by every protected call without leasing or adopting it`() {
        ScriptedWriter().use { writer ->
            writer.refuses("writer_pin_missing")
            writer.leases.get() shouldBe 0
            writer.refuses("writer_pin_missing")
        }
    }

    @Test
    fun `an explicit identity pin authorizes use without an activation until the activation is closed`() {
        ScriptedWriter().use { writer ->
            writer.answers("not_found")
            writer.binding = writer.binding?.copy(expectedIdentity = writer.identity)
            writer.lookup() shouldBe WriterLookupOutcome.NotFound

            writer.verifies(ScriptedWriter.report(WriterCompatibilityStatus.INCOMPATIBLE, "constraints_mismatch"))
            writer.activationReason() shouldBe "constraints_mismatch"
            writer.refuses("writer_activation_closed")
        }
    }

    @Test
    fun `a failed activation closes the writer, keeps its pin and reopens only for the pinned database`() {
        ScriptedWriter().activated().use { writer ->
            every { writer.pool.leaseConnection() } throws SQLException("down")
            writer.activationReason() shouldBe "writer_pool_unavailable"
            writer.refuses("writer_activation_closed")

            every { writer.pool.leaseConnection() } answers { writer.connection }
            val swapped = writer.identity.copy(databaseOid = 99L)
            writer.verifies(ScriptedWriter.report(WriterCompatibilityStatus.OK, identity = swapped))
            writer.activationReason() shouldBe "writer_identity_pin_conflict"
            verify { writer.verifier.verifyReadOnly(any(), any(), writer.identity) }
            writer.refuses("writer_activation_closed")

            writer.settlement.clearVerifiedCache(AdmissionSamples.DATASOURCE_ID)
            writer.refuses("writer_activation_closed")
            writer.activationReason() shouldBe null
            writer.answers("not_found")
            writer.lookup() shouldBe WriterLookupOutcome.NotFound
        }
    }

    @Test
    fun `a repointed registration or binding is refused before any lease`() {
        ScriptedWriter().activated().use { writer ->
            val original = writer.datasource
            val changes =
                listOf(
                    original.copy(jdbcUrl = "jdbc:postgresql://other/d"),
                    original.copy(username = "someone_else"),
                    original.copy(properties = original.properties.copy(jdbc = mapOf("options" to "-c role=owner"))),
                )
            for (changed in changes) {
                writer.registered = changed
                writer.refuses("writer_registration_changed")
            }
            writer.registered = original
            writer.binding = writer.binding?.copy(expectedIdentity = writer.identity.copy(databaseOid = 5L))
            writer.refuses("writer_identity_pin_conflict")
            writer.binding = writer.binding?.copy(datasourceId = "another", expectedIdentity = null)
            writer.refuses("writer_binding_mismatch")
            writer.registered = null
            writer.binding = writer.binding?.copy(datasourceId = AdmissionSamples.DATASOURCE_ID)
            writer.refuses("writer_registration_not_visible")
            writer.leases.get() shouldBe 0
        }
    }

    @Test
    fun `activation refuses a registration that cannot be a protected writer, and never prints its connection`() {
        ScriptedWriter().use { writer ->
            val base = writer.datasource
            val refused =
                mapOf(
                    base.copy(isReadonly = true) to "readonly_writer_registration",
                    base.copy(dialect = Dialect.MYSQL, jdbcUrl = "jdbc:mysql://h/d") to "non_postgresql_dialect",
                    base.copy(jdbcUrl = "jdbc:h2:mem:x") to "invalid_writer_jdbc_url",
                    base.copy(jdbcUrl = "jdbc:postgresql://h/d?password=hunter2") to "invalid_writer_jdbc_url",
                )
            for ((datasource, reason) in refused) {
                writer.registered = datasource
                writer.activationReason() shouldBe reason
            }
            writer.leases.get() shouldBe 0
            val pin =
                WriterRegistrationPin.capture(
                    AdmissionSamples.workspaceId,
                    base.copy(jdbcUrl = "jdbc:postgresql://h/d?password=hunter2"),
                )
            pin.toString() shouldNotContain "hunter2"
            writer.registered = base
            writer.binding = writer.binding?.copy(expectedRegistration = pin)
            writer.activationReason() shouldBe "writer_registration_changed"
        }
    }

    @Test
    fun `a pinned writer answering as another database or version is quarantined, other drift is unavailable`() {
        ScriptedWriter().activated().use { writer ->
            for (reason in listOf("writer_database_identity_changed", "contract_version_mismatch")) {
                writer.verifies(ScriptedWriter.report(WriterCompatibilityStatus.INCOMPATIBLE, reason))
                writer.lookup() shouldBe WriterLookupOutcome.Quarantined(reason)
                writer.settle() shouldBe WriterSettlementOutcome.Quarantined(reason)
                writer.execute(AdmissionSamples.admitted()).let { it as SettledWriteExecutionOutcome.Unavailable }.reason shouldBe reason
            }
            writer.verifies(ScriptedWriter.report(WriterCompatibilityStatus.INCOMPATIBLE, "routine_body_drift"))
            writer.lookup() shouldBe WriterLookupOutcome.WriterUnavailable("routine_body_drift")
            writer.settle() shouldBe WriterSettlementOutcome.WriterUnavailable("routine_body_drift")
        }
    }

    @Test
    fun `each operation leases one connection, and the connection that was verified runs the claim`() {
        ScriptedWriter().activated().use { writer ->
            writer.answers("cancelled", "cancelled")
            writer.settle() shouldBe WriterSettlementOutcome.Cancelled
            writer.leases.getAndSet(0) shouldBe 1
            writer.answers("not_found")
            writer.lookup() shouldBe WriterLookupOutcome.NotFound
            writer.leases.getAndSet(0) shouldBe 1

            writer.answers("claimed")
            val verified = writer.connection
            val receipt = UUID.randomUUID()
            writer.execute(AdmissionSamples.admitted()) { conn, _ ->
                (conn === verified) shouldBe true
                DomainWriteStep.Applied(receipt)
            } as SettledWriteExecutionOutcome.Committed
            writer.leases.get() shouldBe 1
            verify(exactly = 1) { verified.close() }
        }
    }

    @Test
    fun `a writer of another workspace is refused`() {
        ScriptedWriter().activated().use { writer ->
            val admitted = AdmissionSamples.admitted()
            val foreign =
                admitted.record.copy(
                    authority = admitted.record.authority.copy(resourceWorkspaceId = UUID.randomUUID().toString()),
                )
            val outcome = writer.execute(admitted.copy(record = foreign)) as SettledWriteExecutionOutcome.Unavailable
            outcome.reason shouldBe "writer_workspace_mismatch"
            writer.leases.get() shouldBe 0
        }
    }

    private fun ScriptedWriter.activationReason(): String? =
        settlement.verifyForActivation(AdmissionSamples.DATASOURCE_ID).compatibility.reason

    private fun ScriptedWriter.lookup(): WriterLookupOutcome =
        settlement.lookup(UUID.randomUUID(), digest, AdmissionSamples.DATASOURCE_ID, Instant.now().plusSeconds(10))

    private fun ScriptedWriter.settle(): WriterSettlementOutcome =
        settlement.settle(UUID.randomUUID(), digest, AdmissionSamples.DATASOURCE_ID, Instant.now().plusSeconds(10))

    private fun ScriptedWriter.refuses(reason: String) {
        lookup() shouldBe WriterLookupOutcome.WriterUnavailable(reason)
        settle() shouldBe WriterSettlementOutcome.WriterUnavailable(reason)
        val executed = execute(AdmissionSamples.admitted()) as SettledWriteExecutionOutcome.Unavailable
        executed.code shouldBe "application.unavailable"
        executed.reason shouldBe reason
    }
}
