package co.datapipelines.integration

import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.LiveAuthorityVerdict
import co.datapipelines.authorization.WriteAdmissionOutcome
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/** What an operator does after the metadata database was restored from a backup (#1292 A10). */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RestoreBusinessMetadataContractTest {
    private val database: SharedE2e.SharedPostgresRef by lazy { SharedE2e.scratchDatabase("business_restore_1292") }
    private val harness by lazy { BusinessMetadataContractHarness(database) }

    @BeforeAll
    fun startDatabase() {
        harness.provisionAndMigrate()
    }

    @BeforeEach
    fun emptyDatabase() {
        harness.reset()
    }

    private fun BusinessContractScenario.epoch() = number("SELECT restore_epoch FROM business_auth.installation")

    private fun BusinessContractScenario.pendingLink(admin: UUID): UUID {
        val link = BusinessAdminCommand.CreatePendingIdentityLink(UUID.randomUUID(), human(admin), "https://idp.example", "waiting")
        applied(link, admin)
        return link.linkId
    }

    private fun BusinessContractScenario.linkState(id: UUID) = text("SELECT status FROM business_auth.identity_links WHERE id = ?", id)

    @Test
    fun `restore quarantine rotates restore_epoch and revokes active sessions`() {
        harness.openReplica().use { replica ->
            val biz = BusinessContractScenario(harness, replica)
            val admin = biz.administrator()
            val person = biz.holder(admin, biz.client(admin), biz.ordinaryRole(admin))
            val linkId = biz.pendingLink(admin)
            val before = biz.epoch()
            biz.sessionState(person.sid) shouldBe "ACTIVE"

            biz.applied(BusinessAdminCommand.RestoreQuarantine(reason = "restored"), admin)

            biz.epoch() shouldBe before + 1
            biz.sessionState(person.sid) shouldBe "REVOKED"
            biz.linkState(linkId) shouldBe "QUARANTINED"

            // Even a session that somehow still reads active is refused, because its epoch is over.
            harness.migrator.update("UPDATE business_auth.sessions SET state = 'ACTIVE' WHERE sid = ?", person.sid)
            replica.runtime.transitionAdapters.liveAuthority
                .requireCurrent(biz.write(person, replica), lockedEpochs = emptyMap())
                .shouldBeInstanceOf<LiveAuthorityVerdict.Denied>()
                .reason shouldBe "session_restore_epoch_stale"
        }
    }

    @Test
    fun `a restored backup does not bring a revoked grant or an old session back`() {
        val before = prepareAndRevoke()
        harness.restore(before.checkpoint)

        harness.openReplica().use { replica ->
            val biz = BusinessContractScenario(harness, replica)
            // The backup knows nothing of the revocation: without the quarantine the old access would be back.
            biz.assignmentState(before.revoked.assignmentId) shouldBe "ACTIVE"
            biz.sessionState(before.revoked.sid) shouldBe "ACTIVE"
            val epoch = biz.epoch()

            val quarantine =
                BusinessAdminCommand.RestoreQuarantine(
                    revokedAssignmentIds = setOf(before.revoked.assignmentId),
                    reason = "restored; revocations from the ticket system",
                )
            biz.applied(quarantine, before.admin)

            biz.epoch() shouldBe epoch + 1
            biz.assignmentState(before.revoked.assignmentId) shouldBe "REVOKED"
            biz.assignmentState(before.unaffected.assignmentId) shouldBe "ACTIVE"
            listOf(before.revoked, before.unaffected).forEach { person ->
                biz.sessionState(person.sid) shouldBe "REVOKED"
                biz.admit(person).shouldBeInstanceOf<WriteAdmissionOutcome.Denied>()
            }
            val again = before.unaffected.copy(sid = biz.sessionOf(before.admin, before.unaffected))
            biz.admit(again).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
        }
    }

    private fun BusinessContractScenario.sessionOf(
        admin: UUID,
        person: ContractHolder,
    ) = session(admin, person.clientId, person.id, person.assignmentId)

    private data class BeforeRestore(
        val admin: UUID,
        val revoked: ContractHolder,
        val unaffected: ContractHolder,
        val checkpoint: String,
    )

    /** Two people with access, a backup, and then the revocation that the backup does not contain. */
    private fun prepareAndRevoke(): BeforeRestore =
        harness.openReplica().use { replica ->
            val biz = BusinessContractScenario(harness, replica)
            val admin = biz.administrator()
            val clientId = biz.client(admin)
            val roleId = biz.ordinaryRole(admin)
            val revoked = biz.holder(admin, clientId, roleId)
            val unaffected = biz.holder(admin, clientId, roleId)
            val checkpoint = harness.checkpoint()
            biz.applied(BusinessAdminCommand.RevokeAssignment(revoked.assignmentId, BusinessScope.BUSINESS, 2L, "left"), admin)
            biz.assignmentState(revoked.assignmentId) shouldBe "REVOKED"
            BeforeRestore(admin, revoked, unaffected, checkpoint)
        }
}
