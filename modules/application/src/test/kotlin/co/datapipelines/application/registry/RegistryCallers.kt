package co.datapipelines.application.registry

import co.datapipelines.application.business.BusinessScenario
import co.datapipelines.auth.BusinessBrowserPrincipal
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessClientKind
import co.datapipelines.authorization.BusinessControlledAuthorityKind
import co.datapipelines.authorization.BusinessScope
import java.util.UUID

/**
 * Business registry callers backed by stored rows (#1293 round 2, R2-D7): an admission to the operator client and a live
 * session, so the service's own check under the installation lock finds them. The caller value's permission list is
 * deliberately empty; the service never reads it.
 */
internal class RegistryCallers(
    private val biz: BusinessScenario,
) {
    fun live(
        admin: UUID,
        principal: UUID = admin,
        scope: BusinessScope = BusinessScope.BUSINESS,
        assignmentId: UUID? = null,
    ): BusinessBrowserPrincipal {
        val identity = biz.bed.repositories.identity
        if (identity.findClient(BusinessScenario.OPERATOR_CLIENT) == null) {
            biz.applied(
                BusinessAdminCommand.RegisterClient(BusinessScenario.OPERATOR_CLIENT, "operator", BusinessClientKind.BROWSER, true),
                admin,
            )
        }
        if (identity.findClientAdmission(BusinessScenario.OPERATOR_CLIENT, principal, BusinessScenario.AUDIENCE) == null) {
            biz.admitted(admin, BusinessScenario.OPERATOR_CLIENT, principal)
        }
        // A session for the administrator's own principal is a self change: it carries an approval by somebody new.
        val session = biz.session(BusinessScenario.OPERATOR_CLIENT, principal, assignmentId)
        biz.appliedWithApproval(session, admin)
        val sid = session.sid
        val row = requireNotNull(identity.findSession(sid)) { "The session just opened is missing" }
        return BusinessBrowserPrincipal(
            subjectPrincipalId = principal,
            clientId = BusinessScenario.OPERATOR_CLIENT,
            audience = BusinessScenario.AUDIENCE,
            sessionId = sid,
            scopeKind = scope.kind.wire,
            tenantId = scope.tenantId,
            contextRevision = row.contextRevision,
            sessionRevision = row.sessionRevision,
            pageContextDigestHex = "a".repeat(DIGEST_HEX_LENGTH),
            correlationId = UUID.randomUUID(),
            grantedPermissions = emptySet(),
        )
    }

    /** A new person who holds exactly [permissionIds] at [scope], through one standard role granted with an approval. */
    fun holding(
        admin: UUID,
        vararg permissionIds: UUID,
        scope: BusinessScope = BusinessScope.BUSINESS,
    ): BusinessBrowserPrincipal = holder(admin, *permissionIds, scope = scope).caller

    data class Holder(
        val caller: BusinessBrowserPrincipal,
        val role: UUID,
    )

    fun holder(
        admin: UUID,
        vararg permissionIds: UUID,
        scope: BusinessScope,
    ): Holder {
        val person = biz.human(admin)
        scope.tenantId?.let { biz.member(admin, it, person) }
        biz.bed.controlled.give(BusinessControlledAuthorityKind.DEFINITION, admin)
        val role = biz.standardRole(admin, *permissionIds)
        biz.appliedWithApproval(biz.grant(person, role, scope), admin)
        return Holder(live(admin, person, scope), role)
    }

    fun grantAtBusinessScope(
        admin: UUID,
        holder: Holder,
    ): BusinessBrowserPrincipal {
        biz.appliedWithApproval(biz.grant(holder.caller.subjectPrincipalId, holder.role), admin)
        return holder.caller
    }

    private companion object {
        const val DIGEST_HEX_LENGTH = 64
    }
}
