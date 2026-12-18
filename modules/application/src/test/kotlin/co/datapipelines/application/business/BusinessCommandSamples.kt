package co.datapipelines.application.business

import co.datapipelines.auth.business.BusinessSeedConstants
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessClientAdmissionStatus
import co.datapipelines.authorization.BusinessClientKind
import co.datapipelines.authorization.BusinessCustomRoleStatus
import co.datapipelines.authorization.BusinessDefinitionKind
import co.datapipelines.authorization.BusinessMembershipStatus
import co.datapipelines.authorization.BusinessPrincipalKind
import co.datapipelines.authorization.BusinessPrincipalStatus
import co.datapipelines.authorization.BusinessRoleNamespace
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.BusinessTenantStatus
import java.util.UUID

/**
 * One well-formed command for each place an authority can come from (#1292 R2-D1), keyed by the stored permission, the
 * built-in role or the controlled kind that alone must admit it. The ids need not exist: the caller is verified first.
 */
internal object BusinessCommandSamples {
    const val BUILT_IN_ROLE = "built-in role"
    const val DEFINITION = "definition"
    const val APPROVAL = "approval"
    const val ACTING = "acting"
    const val CACHE_EVICTION = "cache eviction"

    fun bySource(biz: BusinessScenario): Map<String, List<BusinessAdminCommand>> {
        val reason = "sample"
        val id = UUID.randomUUID()
        val custom = BusinessAdminCommand.CreateCustomRole(id, "custom.${id.toString().take(8)}")
        val session = biz.session(id, id, null)
        return mapOf(
            BusinessAdminPolicy.TENANTS_MANAGE to
                listOf(
                    BusinessAdminCommand.SetMultiTenantMode(enabled = true),
                    BusinessAdminCommand.CreateTenant(id, "t-${id.toString().take(8)}", "Tenant"),
                    BusinessAdminCommand.SetTenantStatus(id, BusinessTenantStatus.DISABLED),
                ),
            BusinessAdminPolicy.PRINCIPALS_MANAGE to principalCommands(biz, id, reason) + session,
            BusinessAdminPolicy.CLIENTS_MANAGE to
                listOf(
                    BusinessAdminCommand.RegisterClient(id, "c-${id.toString().take(8)}", BusinessClientKind.BROWSER),
                    BusinessAdminCommand.SetClientEnabled(id, enabled = false, reason = reason),
                    BusinessAdminCommand.UpsertClientAdmission(id, id, id, BusinessScenario.AUDIENCE, BusinessClientAdmissionStatus.ACTIVE),
                ),
            BusinessAdminPolicy.SERVICES_MANAGE to
                listOf(
                    BusinessAdminCommand.UpsertDatasourceBinding(id, id, "logical", "physical"),
                    BusinessAdminCommand.BindServiceClient(id, id),
                ),
            BusinessAdminPolicy.ASSIGNMENTS_MANAGE to
                listOf(
                    biz.adminGrant(id, biz.always()),
                    BusinessAdminCommand.RevokeAssignment(id, BusinessScope.BUSINESS, 1L, reason),
                    BusinessAdminCommand.DisableAssignment(id, BusinessScope.BUSINESS, 1L, reason),
                ),
            BUILT_IN_ROLE to
                listOf(BusinessAdminCommand.RestoreQuarantine(reason = reason), BusinessAdminCommand.PrepareDisable(reason)),
            DEFINITION to definitionCommands(biz, id, reason) + custom,
            APPROVAL to listOf(biz.approval(id, custom, UUID.randomUUID(), pinnedRevision = 1L)),
            ACTING to listOf(session.copy(actorPrincipalId = UUID.randomUUID())),
            CACHE_EVICTION to
                listOf(BusinessAdminCommand.EvictRoleCache(BusinessRoleNamespace.STANDARD, BusinessSeedConstants.ADMIN_ROLE_ID, reason)),
        )
    }

    private fun principalCommands(
        biz: BusinessScenario,
        id: UUID,
        reason: String,
    ): List<BusinessAdminCommand> =
        listOf(
            BusinessAdminCommand.CreatePrincipal(id, BusinessPrincipalKind.HUMAN),
            BusinessAdminCommand.SetPrincipalStatus(id, BusinessPrincipalStatus.DISABLED, reason),
            BusinessAdminCommand.CreatePendingIdentityLink(id, id, "https://idp.example", "sub-$id"),
            BusinessAdminCommand.ActivateIdentityLink(id, 1L),
            BusinessAdminCommand.RevokeIdentityLink(id, 1L, reason),
            BusinessAdminCommand.UpsertMembership(id, id, id, BusinessMembershipStatus.ACTIVE, biz.always()),
        )

    private fun definitionCommands(
        biz: BusinessScenario,
        id: UUID,
        reason: String,
    ): List<BusinessAdminCommand> =
        listOf(
            biz.customVersion(id, setOf(id)),
            BusinessAdminCommand.ActivateCustomRoleVersion(id, 1),
            BusinessAdminCommand.SetCustomRoleStatus(id, BusinessCustomRoleStatus.DISABLED, reason),
            BusinessAdminCommand.ActivateManifest(mapOf((BusinessDefinitionKind.POLICY to id) to 1)),
            BusinessAdminCommand.RetireDefinition(BusinessDefinitionKind.POLICY, id, reason),
        )
}
