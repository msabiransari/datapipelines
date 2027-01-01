package co.datapipelines.web.ui.pages

import co.datapipelines.application.lens.LensedView
import co.datapipelines.application.lens.PromoterLens
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.LiveSessionAssurance
import co.datapipelines.auth.LiveSessionAuthorityOutcome
import co.datapipelines.auth.MfaRepository
import co.datapipelines.auth.Permission
import co.datapipelines.auth.WorkspaceRepository
import co.datapipelines.web.api.currentPrincipal
import java.time.Instant
import java.util.UUID

/** A cached selection can outlive membership. Never use an earlier role to widen the release view. */
class PrivatePageAccess(
    private val workspaces: WorkspaceRepository,
    private val factors: MfaRepository,
    private val providers: AuthProviderRepository,
    private val lens: PromoterLens,
) {
    fun view(
        workspace: UUID,
        permission: Permission = Permission.PAGE_READ,
    ): LensedView? {
        val principal = currentPrincipal()
        val eligible =
            principal.workspace?.id == workspace &&
                principal.authMethod == AuthMethod.OIDC &&
                liveSession(principal)
        val fresh = if (eligible) freshPrincipal(principal, workspace, permission) else null
        return fresh?.let(lens::viewFor)
    }

    private fun liveSession(principal: AuthenticatedPrincipal): Boolean {
        val expires = principal.sessionExpiresAtMillis ?: return false
        val pin = principal.providerPin ?: return expires > System.currentTimeMillis()
        val issuer = providers.findProviderById(pin.id) ?: return false
        return expires > System.currentTimeMillis() && issuer.revision == pin.revision && issuer.isUsableForSystem(Instant.now())
    }

    private fun freshPrincipal(
        principal: AuthenticatedPrincipal,
        workspace: UUID,
        permission: Permission,
    ): AuthenticatedPrincipal? {
        // Pages requires a verified authenticator, so a session that only holds a revocation epoch is never offered as one.
        val session =
            LiveSessionAssurance.check(factors, principal.userId, principal.mfaEpoch, revocationEpoch = null, principal.ceremonyId)
                as? LiveSessionAuthorityOutcome.Valid
        val ws = session?.let { workspaces.findById(workspace)?.takeIf { w -> w.isActive } } ?: return null
        val liveRole = workspaces.roleOf(workspace, principal.userId)
        val liveSuperAdmin = session.authority.isAdmin
        val allowed =
            (liveRole != null || liveSuperAdmin) &&
                co.datapipelines.auth.PermissionResolution.resolver
                    .holds(workspace, liveRole, liveSuperAdmin, permission)
        if (!allowed) return null
        val freshContext =
            co.datapipelines.auth.WorkspaceContext(
                id = ws.id,
                name = ws.name,
                role = liveRole ?: co.datapipelines.auth.WorkspaceRole.VIEWER,
                superAdmin = liveSuperAdmin,
                implicit = liveRole == null && liveSuperAdmin,
            )
        return principal.copy(workspaceName = ws.name, workspace = freshContext, superAdmin = liveSuperAdmin)
    }
}
