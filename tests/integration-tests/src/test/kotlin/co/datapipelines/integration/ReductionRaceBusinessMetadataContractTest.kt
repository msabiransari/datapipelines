package co.datapipelines.integration

import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessAdminOutcome
import co.datapipelines.authorization.BusinessAdminReceipt
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.BusinessPrincipalKind
import co.datapipelines.authorization.WriteAdmissionOutcome
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/** PostgreSQL orders both API calls before the test releases the row holding the leader. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ReductionRaceBusinessMetadataContractTest {
    private val database by lazy { SharedE2e.scratchDatabase("business_reduction_races_1292") }
    private val harness by lazy { BusinessMetadataContractHarness(database) }

    @BeforeAll
    fun startDatabase() {
        harness.provisionAndMigrate()
    }

    @Test
    fun `a reduction checks the authorization revision after it obtains its locks`() {
        harness.inReductionDeployment {
            val person = holder()
            val owner = biz.human(admin)
            val change = BusinessAdminCommand.CreatePrincipal(UUID.randomUUID(), BusinessPrincipalKind.SERVICE, owner)
            provision(person)
            val revision = biz.revision()
            val command = revoke(person.assignmentId)
            val correlation = UUID.randomUUID()
            val stale = ContractSender(admin, revision = revision, correlationId = correlation)

            val (advanced, staleOutcome) =
                harness.race(
                    lockPrincipal(owner),
                    { biz.send(change, ContractSender(admin, revision = revision)) },
                    { biz.send(command, stale, through = second) },
                )

            advanced.shouldBeInstanceOf<BusinessAdminOutcome.Applied>()
            assertRefusedReduction(staleOutcome, command, stale, correlation, "authorization_revision_mismatch")
            assertRevocationApplied(biz.applied(command, admin), person.assignmentId)
        }
    }

    @Test
    fun `a stale source revision cannot close a grant`() {
        harness.inReductionDeployment {
            val person = biz.holder(admin, client, role, sourceRevision = 7L)
            provision(person)
            val correlation = UUID.randomUUID()
            val sender = ContractSender(admin, revision = biz.revision(), correlationId = correlation)
            val stale = revoke(person.assignmentId, sourceRevision = 6L)

            assertRefusedReduction(biz.send(stale, sender), stale, sender, correlation, "stale_source_revision")
            assertRevocationApplied(biz.applied(revoke(person.assignmentId, sourceRevision = 8L), admin), person.assignmentId)
        }
    }

    private fun ReductionContractDeployment.assertRefusedReduction(
        result: BusinessAdminOutcome,
        command: BusinessAdminCommand.RevokeAssignment,
        sender: ContractSender,
        correlation: UUID,
        reason: String,
    ) {
        biz.refusal(result) shouldBe ContractRefusal(BusinessError.CONFLICT, reason)
        biz.grantFence(command.assignmentId) shouldBe (1L to false)
        biz.assignmentState(command.assignmentId) shouldBe "ACTIVE"
        assertNoReceipt(command, sender)
        assertAudit(correlation, "DENIED", reason)
    }

    private fun ReductionContractDeployment.assertRevocationApplied(
        receipt: BusinessAdminReceipt,
        grant: UUID,
    ) {
        biz.grantFence(grant) shouldBe (2L to true)
        biz.assignmentState(grant) shouldBe "REVOKED"
        biz.receiptState(receipt.receiptId) shouldBe "APPLIED"
        val revision = biz.number("SELECT grant_revision FROM business_auth.assignments WHERE id = '$grant'")
        receipt.resultRef shouldBe "assignment:$grant:REVOKED:$revision"
    }

    private fun ReductionContractDeployment.provision(person: ContractHolder) {
        val command = biz.write(person, first)
        first.admissionStore.provisionFences(command.fenceTargets.map(harness.digests::fenceKey))
    }

    @Test
    fun `an admission ordered before its revocation keeps the reduction pending`() {
        harness.inReductionDeployment {
            val person = holder()
            val unrelated = holder()
            val command = biz.write(person, first)
            first.admissionStore.provisionFences(command.fenceTargets.map(harness.digests::fenceKey))
            val sender = ContractSender(admin, revision = biz.revision())

            val (admitted, reduced) =
                harness.race(
                    LOCK_BUSINESS_INSTALLATION,
                    { first.admissionStore.admit(command) },
                    { biz.send(revoke(person.assignmentId), sender, through = second) },
                )

            admitted.shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
            val pending = reduced.shouldBeInstanceOf<BusinessAdminOutcome.Pending>()
            val id = pending.receipt.receiptId
            biz.receiptState(id) shouldBe "PENDING"
            biz.text("SELECT transition_id FROM business_auth.command_receipts WHERE id = ?", id) shouldBe pending.transitionId.toString()
            biz.assignmentState(person.assignmentId) shouldBe "REVOKED"
            biz.admit(person, second) shouldBe WriteAdmissionOutcome.Denied(reason = "fence_closed")
            biz.admit(unrelated, second).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
        }
    }

    @Test
    fun `an admission ordered after its revocation cannot create a write`() {
        harness.inReductionDeployment {
            val person = holder()
            val unrelated = holder()
            val command = biz.write(person, second)
            second.admissionStore.provisionFences(command.fenceTargets.map(harness.digests::fenceKey))
            val sender = ContractSender(admin, revision = biz.revision())

            val (reduced, admission) =
                harness.race(
                    LOCK_BUSINESS_INSTALLATION,
                    { biz.send(revoke(person.assignmentId), sender) },
                    { second.admissionStore.admit(command) },
                )

            reduced.shouldBeInstanceOf<BusinessAdminOutcome.Applied>()
            biz.grantFence(person.assignmentId) shouldBe (2L to true)
            admission shouldBe WriteAdmissionOutcome.Denied(reason = "fence_closed")
            biz.number("SELECT count(*) FROM public.write_admissions WHERE operation_id = '${command.authority.operationId}'") shouldBe 0L
            biz.admit(unrelated, second).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
        }
    }
}
