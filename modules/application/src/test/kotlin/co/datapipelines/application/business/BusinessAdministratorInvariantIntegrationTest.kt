package co.datapipelines.application.business

import co.datapipelines.auth.business.BusinessSetupConfirmRequest
import co.datapipelines.auth.business.BusinessSetupException
import co.datapipelines.auth.business.BusinessSetupIssueRequest
import co.datapipelines.auth.business.BusinessSetupIssueResult
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessDefinitionKind
import co.datapipelines.authorization.BusinessPrincipalStatus
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.BusinessSeedPins
import co.datapipelines.authorization.ValidityInterval
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.Duration
import java.util.UUID

/** One definition of a usable administrator, and a way back when there is none (#1292 A5). */
internal class BusinessAdministratorInvariantIntegrationTest : BusinessPortSuite() {
    private val admin by lazy { administrator() }

    private fun issue(target: UUID) = BusinessSetupIssueRequest(target, "op-1", "reviewer-1", "ticket-${UUID.randomUUID()}", "lost_admin")

    private fun recover(target: UUID): BusinessSetupIssueResult = bed.operators.issueRecoveryProof(issue(target))

    private fun refusalOf(block: () -> Unit): String = shouldThrow<BusinessSetupException> { block() }.code

    private fun confirm(issued: BusinessSetupIssueResult) =
        bed.operators.confirmProof(BusinessSetupConfirmRequest(issued.proofToken, issued.targetPrincipalId))

    private fun administrators(): List<UUID> =
        bed.repositories.grants
            .listUsableAdministrators()
            .map { it.principalId }

    private fun moveGrant(
        principalId: UUID,
        assignment: String,
    ) {
        bed.migrator.update("UPDATE business_auth.assignments SET $assignment WHERE principal_id = ?", principalId) shouldBe 1
    }

    private fun setStatus(
        principalId: UUID,
        status: BusinessPrincipalStatus,
    ) {
        bed.migrator.update("UPDATE business_auth.principals SET status = ? WHERE id = ?", status.wire, principalId)
    }

    @Test
    fun `the built in role and its permissions cannot be retired replaced or reselected`() {
        val roleId = BusinessSeedPins.BUSINESS_ADMIN_ROLE_ID
        val immutable = conflict("built_in_definition_immutable")
        val builtIn = BusinessSeedPins.SEEDED_ADMIN_PERMISSIONS.keys.map { BusinessDefinitionKind.PERMISSION to it }
        (builtIn + (BusinessDefinitionKind.STANDARD_ROLE to roleId)).forEach { (kind, id) ->
            biz.refused(BusinessAdminCommand.RetireDefinition(kind, id, "gone"), admin) shouldBe immutable
        }

        val second = biz.role(roleId, emptySet(), BusinessSeedPins.BUSINESS_ADMIN_ROLE_CODE, version = 2)
        biz.stageRefused(second.copy(ownerWorkspaceId = BusinessSeedPins.BUILT_IN_OWNER_WORKSPACE_ID)) shouldBe immutable
        biz.refused(BusinessAdminCommand.ActivateManifest(mapOf((BusinessDefinitionKind.STANDARD_ROLE to roleId) to 2)), admin) shouldBe
            immutable
        biz.count("business_auth.standard_roles", "id = '$roleId' AND retired_at IS NULL") shouldBe 1L
        biz.count("business_auth.permissions", "retired_at IS NOT NULL") shouldBe 0L
    }

    @Test
    fun `a held tenant grant confers no assignment management and an independent administrator can still reduce it`() {
        biz.multiTenant(admin)
        val tenant = biz.tenant(admin)
        val scope = BusinessScope.tenant(tenant)
        val manager = biz.human(admin)
        val managerRole = biz.standardRole(admin, BusinessSeedPins.ASSIGNMENTS_MANAGE_ID)
        biz.member(admin, tenant, manager)
        val appointment = biz.grant(manager, managerRole, scope)
        val id = biz.granted(admin, appointment, approved = true)
        val role = biz.standardRole(admin, biz.ordinaryPermission(admin))
        val beneficiary = biz.human(admin)
        val other = biz.human(admin)
        biz.member(admin, tenant, beneficiary)
        biz.member(admin, tenant, other)
        biz.granted(manager, biz.grant(beneficiary, role, scope), approved = false)

        bed.markLegacyAssignments(id)
        val revision = biz.revision()
        val refused = biz.grant(other, role, scope)
        biz.refused(refused, manager) shouldBe denied("caller_not_authorized")
        biz.count("business_auth.assignments", "id = '${refused.assignmentId}'") shouldBe 0L
        biz.revision() shouldBe revision
        administrators() shouldContainExactly listOf(admin)

        biz.applied(BusinessAdminCommand.DisableAssignment(id, scope, 2L, "reconcile"), admin)
        bed.repositories.grants
            .findAssignment(id)
            ?.status shouldBe "DISABLED"
        administrators() shouldContainExactly listOf(admin)
    }

    @Test
    fun `recovery opens when the only administrator has expired`() {
        moveGrant(admin, "valid_until = clock_timestamp()")
        val target = UUID.randomUUID()
        refusalOf { bed.operators.issueBootstrapProof(issue(target).copy(reviewerId = null)) } shouldBe "already_bootstrapped"

        confirm(recover(target))

        administrators() shouldContainExactly listOf(target)
        biz.human(target)
    }

    @Test
    fun `recovery opens while the only administrator has not started and never stacks a second interval on them`() {
        moveGrant(admin, "valid_from = clock_timestamp() + INTERVAL '1 day'")

        refusalOf { recover(admin) } shouldBe "principal_conflict"

        val target = UUID.randomUUID()
        confirm(recover(target))
        administrators() shouldContainExactly listOf(target)
    }

    @Test
    fun `a target who gains the role between issue and confirm is refused at confirm`() {
        moveGrant(admin, "valid_until = clock_timestamp()")
        val target = UUID.randomUUID()
        val issued = recover(target)
        bed.repositories.identity.insertPrincipal(target, "human")
        bed.repositories.grants.insertAssignment(
            id = UUID.randomUUID(),
            principalId = target,
            roleNamespace = "standard",
            roleId = BusinessSeedPins.BUSINESS_ADMIN_ROLE_ID,
            customRoleVersion = null,
            scope = "business",
            tenantId = null,
            provenance = "planted",
            validFrom = biz.now().plus(Duration.ofDays(1)),
            validUntil = null,
        )

        refusalOf { confirm(issued) } shouldBe "principal_conflict"
        administrators() shouldContainExactly emptyList()
    }

    @ParameterizedTest
    @ValueSource(strings = ["DISABLED", "REVOKED"])
    fun `setup never revives a principal who is not active`(status: String) {
        val target = biz.human(admin)
        moveGrant(admin, "valid_until = clock_timestamp()")
        val ended = BusinessPrincipalStatus.fromWire(status)
        setStatus(target, ended)
        refusalOf { recover(target) } shouldBe "principal_ineligible"

        setStatus(target, BusinessPrincipalStatus.ACTIVE)
        val issued = recover(target)
        setStatus(target, ended)
        refusalOf { confirm(issued) } shouldBe "principal_ineligible"

        biz.count("business_auth.principals", "id = '$target' AND status = '$status'") shouldBe 1L
        administrators() shouldContainExactly emptyList()
    }

    @Test
    fun `bootstrap refuses a disabled target at issue and at confirm`() {
        val target = UUID.randomUUID()
        bed.repositories.identity.insertPrincipal(target, "human")
        setStatus(target, BusinessPrincipalStatus.DISABLED)
        val request = issue(target).copy(reviewerId = null)
        refusalOf { bed.operators.issueBootstrapProof(request) } shouldBe "principal_ineligible"

        setStatus(target, BusinessPrincipalStatus.ACTIVE)
        val issued = bed.operators.issueBootstrapProof(request)
        setStatus(target, BusinessPrincipalStatus.DISABLED)
        refusalOf { confirm(issued) } shouldBe "principal_ineligible"
        biz.count("business_auth.principals", "status = 'DISABLED'") shouldBe 1L
    }

    @Test
    fun `recovery stays closed while one administrator is usable`() {
        refusalOf { recover(biz.human(admin)) } shouldBe "recovery_not_eligible"

        moveGrant(admin, "valid_from = clock_timestamp() + INTERVAL '1 day'")
        val issued = recover(UUID.randomUUID())
        moveGrant(admin, "valid_from = clock_timestamp()")
        refusalOf { confirm(issued) } shouldBe "admin_predicate_failed"
    }

    @Test
    fun `the last administrator stays over every known expiry`() {
        val last = conflict("last_admin_required")
        val grant = biz.assignmentOf(admin)
        val bounded = biz.human(admin)
        val until = biz.now().plus(Duration.ofDays(30))
        biz.appliedWithApproval(biz.adminGrant(bounded, ValidityInterval(biz.now(), until)), admin)

        biz.refused(BusinessAdminCommand.RevokeAssignment(grant, BusinessScope.BUSINESS, 2L, "left"), admin) shouldBe last
        biz.refused(BusinessAdminCommand.DisableAssignment(grant, BusinessScope.BUSINESS, 2L, "left"), admin) shouldBe last
        biz.refused(BusinessAdminCommand.SetPrincipalStatus(admin, BusinessPrincipalStatus.DISABLED, "left"), admin) shouldBe last

        val later = biz.human(admin)
        biz.appliedWithApproval(biz.adminGrant(later, ValidityInterval(until, null)), admin)
        biz.applied(BusinessAdminCommand.RevokeAssignment(grant, BusinessScope.BUSINESS, 2L, "left"), admin)
        administrators() shouldContainExactly listOf(bounded)
    }

    @Test
    fun `a disabled administrator does not count as a survivor`() {
        val second = biz.secondAdmin(admin)
        biz.applied(BusinessAdminCommand.SetPrincipalStatus(second, BusinessPrincipalStatus.DISABLED, "left"), admin)

        biz.refused(BusinessAdminCommand.RevokeAssignment(biz.assignmentOf(admin), BusinessScope.BUSINESS, 2L, "left"), admin) shouldBe
            conflict("last_admin_required")
    }
}
