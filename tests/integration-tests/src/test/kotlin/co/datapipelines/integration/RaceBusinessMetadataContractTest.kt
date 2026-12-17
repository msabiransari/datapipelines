package co.datapipelines.integration

import co.datapipelines.auth.business.BusinessSetupConfirmRequest
import co.datapipelines.auth.business.BusinessSetupException
import co.datapipelines.auth.business.BusinessSetupIssueRequest
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessAdminOutcome
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.BusinessPrincipalKind
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.BusinessSeedPins
import co.datapipelines.authorization.ValidityInterval
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/**
 * Two replicas race, and the rule under test decides (#1292 A10). The first command is held inside its transaction by a
 * row lock of the test; the second is submitted with the revision that the first will commit and is seen waiting for it.
 * A stale revision therefore never decides a race, and each race runs a second time with the parts swapped.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RaceBusinessMetadataContractTest {
    private val database: SharedE2e.SharedPostgresRef by lazy { SharedE2e.scratchDatabase("business_races_1292") }
    private val harness by lazy { BusinessMetadataContractHarness(database) }

    @BeforeAll
    fun startDatabase() {
        harness.provisionAndMigrate()
    }

    private fun conflict(reason: String) = ContractRefusal(BusinessError.CONFLICT, reason)

    /** Runs [leader] on one replica, and [follower], at the revision the leader commits, on the other. */
    private fun decide(
        biz: BusinessContractScenario,
        second: BusinessContractReplica,
        leader: Pair<BusinessAdminCommand, ContractSender>,
        follower: Pair<BusinessAdminCommand, ContractSender>,
    ): ContractRefusal {
        val revision = biz.revision()
        val (won, lost) =
            harness.race(
                holdSql = "SELECT id FROM business_auth.principals WHERE id = '${leader.second.caller}' FOR UPDATE",
                first = { biz.send(leader.first, leader.second.copy(revision = revision)) },
                second = { biz.send(follower.first, follower.second.copy(revision = revision + 1), through = second) },
            )
        withClue(leader.first) { won.shouldBeInstanceOf<BusinessAdminOutcome.Applied>() }
        return withClue(follower.first) { biz.refusal(lost) }
    }

    /** Builds a fresh deployment for each order and checks the loser's reason in both. */
    private fun bothOrders(
        firstLoses: ContractRefusal,
        secondLoses: ContractRefusal,
        setUp: BusinessContractScenario.(
            UUID,
        ) -> Pair<Pair<BusinessAdminCommand, ContractSender>, Pair<BusinessAdminCommand, ContractSender>>,
    ) = listOf(false to secondLoses, true to firstLoses).forEach { (swapped, expected) ->
        harness.reset()
        harness.onTwoReplicas { first, second ->
            val biz = BusinessContractScenario(harness, first)
            val (one, other) = biz.setUp(biz.administrator())
            withClue("swapped=$swapped") {
                (if (swapped) decide(biz, second, other, one) else decide(biz, second, one, other)) shouldBe expected
            }
        }
    }

    private fun revokeGrant(assignmentId: UUID) = BusinessAdminCommand.RevokeAssignment(assignmentId, BusinessScope.BUSINESS, 2L, "left")

    @Test
    fun `a setup proof confirms once whichever replica comes first`() {
        listOf(false, true).forEach { recovery ->
            listOf(false, true).forEach { swapped -> raceConfirmations(recovery, swapped) }
        }
    }

    private fun raceConfirmations(
        recovery: Boolean,
        swapped: Boolean,
    ) {
        harness.reset()
        harness.onTwoReplicas { first, second ->
            val biz = BusinessContractScenario(harness, first)
            val target = UUID.randomUUID()
            if (recovery) {
                biz.administrator().also { biz.human(it) }
                harness.migrator.update("UPDATE business_auth.assignments SET valid_until = clock_timestamp()")
            }
            // The winner is held on the target's own row, which exists before either of them starts.
            harness.migrator.update("INSERT INTO business_auth.principals (id, kind, status) VALUES (?, 'human', 'ACTIVE')", target)
            val request = BusinessSetupIssueRequest(target, "op-1", if (recovery) "rev-2" else null, "ticket-race", "race")
            val issued = first.operators.run { if (recovery) issueRecoveryProof(request) else issueBootstrapProof(request) }
            val confirm = BusinessSetupConfirmRequest(issued.proofToken, target)
            val (leader, follower) = if (swapped) second to first else first to second

            val (won, lost) =
                harness.race(
                    holdSql = "SELECT id FROM business_auth.principals WHERE id = '$target' FOR UPDATE",
                    first = { leader.operators.confirmProof(confirm) },
                    second = { runCatching { follower.operators.confirmProof(confirm) }.exceptionOrNull() },
                )

            withClue("recovery=$recovery swapped=$swapped") {
                won.principalId shouldBe target
                (lost as? BusinessSetupException)?.code shouldBe "proof_expired_or_used"
                first.repositories.grants
                    .listUsableAdministrators()
                    .map { it.principalId } shouldBe listOf(target)
            }
        }
    }

    @Test
    fun `the last administrator stays when two holders of the assignment authority remove one each`() {
        val expected = conflict("last_admin_required")
        bothOrders(expected, expected) { admin ->
            val (_, secondGrant) = secondAdministrator(admin)
            val (one, other) = List(2) { assignmentManager(admin) }
            (revokeGrant(assignmentOf(admin)) to ContractSender(one)) to (revokeGrant(secondGrant) to ContractSender(other))
        }
    }

    /** Holds `assignments.manage` and nothing else, so removing an administrator does not remove this caller. */
    private fun BusinessContractScenario.assignmentManager(admin: UUID): UUID {
        val id = human(admin)
        approved(grant(id, standardRole(admin, BusinessSeedPins.ASSIGNMENTS_MANAGE_ID)), admin)
        return id
    }

    @Test
    fun `an administrator who was just removed can not remove the other`() {
        val expected = ContractRefusal(BusinessError.DENIED, "caller_not_authorized")
        bothOrders(expected, expected) { admin ->
            val (second, secondGrant) = secondAdministrator(admin)
            (revokeGrant(secondGrant) to ContractSender(admin)) to (revokeGrant(assignmentOf(admin)) to ContractSender(second))
        }
    }

    @Test
    fun `one issuer and subject belong to one person`() {
        val expected = conflict("identity_link_already_claimed")
        bothOrders(expected, expected) { admin ->
            val (one, other) =
                List(2) { BusinessAdminCommand.CreatePendingIdentityLink(UUID.randomUUID(), human(admin), "https://idp.example", "shared") }
            (one to ContractSender(admin)) to (other to ContractSender(admin))
        }
    }

    @Test
    fun `overlapping grants of one role to one person have one winner with and without a tenant`() {
        val expected = conflict("overlapping_active_assignment")
        listOf(false, true).forEach { inTenant ->
            bothOrders(expected, expected) { admin ->
                val person = human(admin)
                val roleId = ordinaryRole(admin)
                val scope = if (inTenant) BusinessScope.tenant(tenantWith(admin, person)) else BusinessScope.BUSINESS
                val start = now()
                val early = grant(person, roleId, scope, validity = ValidityInterval(start, start.plusSeconds(3_600)))
                val late = grant(person, roleId, scope, validity = ValidityInterval(start.plusSeconds(60), start.plusSeconds(7_200)))
                (early to ContractSender(admin)) to (late to ContractSender(admin))
            }
        }
    }

    private fun BusinessContractScenario.tenantWith(
        admin: UUID,
        person: UUID,
    ): UUID {
        applied(BusinessAdminCommand.SetMultiTenantMode(enabled = true), admin)
        return tenant(admin).also { applied(membership(it, person), admin) }
    }

    @Test
    fun `leaving multi tenant mode and new activity in a tenant exclude each other`() {
        bothOrders(
            firstLoses = conflict("non_default_tenants_have_active_access"),
            secondLoses = conflict("single_tenant_mode_active"),
        ) { admin ->
            val person = human(admin)
            applied(BusinessAdminCommand.SetMultiTenantMode(enabled = true), admin)
            val activity = membership(tenant(admin), person)
            (BusinessAdminCommand.SetMultiTenantMode(enabled = false) to ContractSender(admin)) to (activity to ContractSender(admin))
        }
    }

    @Test
    fun `an approval is worth nothing once its inputs changed`() {
        // Whatever commits first moves the revision the approval was given for.
        bothOrders(
            firstLoses = conflict("approval_revision_mismatch"),
            secondLoses = conflict("approval_revision_mismatch"),
        ) { admin ->
            val (one, other) =
                List(2) { grant(human(admin), BusinessSeedPins.BUSINESS_ADMIN_ROLE_ID) }
            val firstApproval = approvalFor(one, admin, admin)
            val secondApproval = approvalFor(other, admin, admin)
            harness.migrator.update(
                "UPDATE business_auth.approvals SET expected_revisions_json = jsonb_build_object('authorization_revision', ?::bigint)",
                revision(),
            )
            (one to ContractSender(admin, approvalId = firstApproval)) to (other to ContractSender(admin, approvalId = secondApproval))
        }
    }

    @Test
    fun `an approval covers exactly the change it was given for`() {
        harness.reset()
        harness.onTwoReplicas { first, second ->
            val biz = BusinessContractScenario(harness, first)
            val admin = biz.administrator()
            val asked = biz.grant(biz.human(admin), BusinessSeedPins.BUSINESS_ADMIN_ROLE_ID)
            val changed = asked.copy(principalId = biz.human(admin))
            val person = BusinessAdminCommand.CreatePrincipal(UUID.randomUUID(), BusinessPrincipalKind.HUMAN)
            val approvalId = biz.approvalFor(asked, admin, admin)

            val refusal =
                decide(
                    biz,
                    second,
                    leader = person to ContractSender(admin),
                    follower = changed to ContractSender(admin, approvalId = approvalId),
                )

            refusal shouldBe conflict("approval_digest_mismatch")
            biz.text("SELECT status FROM business_auth.approvals WHERE id = ?", approvalId) shouldBe "APPROVED"
        }
    }
}
