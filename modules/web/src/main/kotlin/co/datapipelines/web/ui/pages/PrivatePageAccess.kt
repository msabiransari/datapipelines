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
import org.springframework.stereotype.Service
import java.time.Instant
import java.util.UUID

/** A cached selection can outlive membership. Never use an earlier role to widen the release view. */
@Service
class PrivatePageAccess(
    private val workspaces: WorkspaceRepository,
    private val factors: MfaRepository,
    private val providers: AuthProviderRepository,
    private val lens: PromoterLens,
) {
    fun view(workspace: UUID): LensedView? {
        val principal = currentPrincipal()
        val selection = principal.workspace ?: return null
        if (selection.id != workspace || principal.authMethod != AuthMethod.OIDC || !principal.holds(Permission.PAGE_READ)) return null
        if (!liveSession(principal) || !stillSelected(principal, workspace)) return null
        return lens.viewFor(principal)
    }

    private fun liveSession(principal: AuthenticatedPrincipal): Boolean {
        val expires = principal.sessionExpiresAtMillis ?: return false
        val pin = principal.providerPin ?: return expires > System.currentTimeMillis()
        val issuer = providers.findProviderById(pin.id) ?: return false
        return expires > System.currentTimeMillis() && issuer.revision == pin.revision && issuer.isUsableForSystem(Instant.now())
    }

    private fun stillSelected(
        principal: AuthenticatedPrincipal,
        workspace: UUID,
    ): Boolean {
        val session = LiveSessionAssurance.check(factors, principal.userId, principal.mfaEpoch)
        if (session !is LiveSessionAuthorityOutcome.Valid) return false
        if (workspaces.findById(workspace)?.isActive != true) return false
        if (principal.isSuperAdmin) return session.authority.isAdmin
        return workspaces.roleOf(workspace, principal.userId) == principal.workspaceRole
    }
}
