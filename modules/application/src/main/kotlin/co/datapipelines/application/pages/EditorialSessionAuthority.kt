package co.datapipelines.application.pages

import co.datapipelines.auth.AuthCache
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.LiveSessionAssurance
import co.datapipelines.auth.LiveSessionAuthorityOutcome
import co.datapipelines.auth.MfaRepository
import co.datapipelines.auth.UserRepository
import co.datapipelines.auth.WorkspaceRepository
import co.datapipelines.auth.WorkspaceRole
import co.datapipelines.pages.EditorialCapability
import co.datapipelines.pages.EditorialLimits
import co.datapipelines.pages.ScopedActor
import co.datapipelines.typesystem.DatapipelinesException
import java.util.UUID

/**
 * Translates an authenticated SESSION [AuthenticatedPrincipal] into a Pages-owned [ScopedActor] for the
 * exact operation, site and record type (B §8, P5 Roles).
 *
 * Interim P5 session role mapping:
 * - viewer: denied all editorial actions
 * - author / workspace_admin / super_admin (in selected active workspace): read, edit, publish
 * - promoter: denied all editorial actions
 * - all non-session channels (`api_caller`, `promotion_receiver`, `mcp:*`, `dashboard_viewer`, `SYSTEM`): denied
 *
 * When P8 registers `CONTENT_READ`, `CONTENT_EDIT` and `CONTENT_PUBLISH`, this translator replaces the interim
 * role test with `PermissionResolution.resolver.holds(workspaceId, currentRole, currentSuperAdmin, permission)`.
 */
class EditorialSessionAuthority(
    private val userRepository: UserRepository,
    private val workspaceRepository: WorkspaceRepository,
    private val mfaRepository: MfaRepository,
    private val authCache: AuthCache,
) {
    /**
     * Authorizes [principal] for [required] on `(workspaceId, siteId, recordType)`.
     * Compares `principal.workspace?.id == workspaceId` BEFORE lookup, even for super admins
     * (missing or different -> opaque 404 `workspace.not_found`).
     */
    fun authorize(
        principal: AuthenticatedPrincipal,
        workspaceId: UUID,
        siteId: UUID,
        recordType: String,
        required: EditorialCapability,
    ): ScopedActor {
        val (currentRole, isAdmin) = liveRole(principal, workspaceId)
        val capabilities = resolveInterimCapabilities(currentRole, isAdmin)
        if (required !in capabilities) forbidden("Role lacks required editorial capability $required")
        if (required == EditorialCapability.EDIT || required == EditorialCapability.PUBLISH) {
            verifyLiveMfa(principal)
        }
        return ScopedActor(
            workspaceId = workspaceId,
            siteId = siteId,
            recordType = recordType,
            stableActor = principal.userId.toString(),
            channelActorRevision = EditorialLimits.SESSION_CHANNEL_ACTOR_REVISION,
            capabilities = capabilities,
            interactiveHuman = true,
        )
    }

    /** Mapping changes require an active administrator in the selected workspace and a live MFA session. */
    fun authorizeSiteManage(
        principal: AuthenticatedPrincipal?,
        workspaceId: UUID,
    ): AuthenticatedPrincipal {
        if (principal == null) throw DatapipelinesException(AUTH_SESSION_REQUIRED, "Interactive session required")
        val (role, admin) = liveRole(principal, workspaceId)
        if (!admin && role != WorkspaceRole.WORKSPACE_ADMIN) forbidden("Site management requires administrator access")
        verifyLiveMfa(principal)
        return principal
    }

    private fun liveRole(
        principal: AuthenticatedPrincipal,
        workspaceId: UUID,
    ): Pair<WorkspaceRole?, Boolean> {
        requireInteractiveSessionChannel(principal)
        if (principal.workspace?.id != workspaceId) workspaceNotFound()
        val liveUser =
            authCache.user(principal.userId, userRepository::findById)
                ?: forbidden("Authenticated user not found")
        if (!liveUser.isActive) forbidden("Authenticated user is inactive")
        val liveWorkspace =
            authCache.workspaceById(workspaceId, workspaceRepository::findById)
                ?: workspaceNotFound()
        if (!liveWorkspace.isActive) workspaceNotFound()
        val currentRole =
            authCache
                .memberships(principal.userId, workspaceRepository::membershipsOf)
                .firstOrNull { it.workspaceId == workspaceId }
                ?.role
        return currentRole to liveUser.isAdmin
    }

    private fun requireInteractiveSessionChannel(principal: AuthenticatedPrincipal) {
        val isHumanSession =
            principal.authMethod == AuthMethod.OIDC &&
                principal.keyKind == null &&
                principal.keyRole == null
        if (!isHumanSession) {
            throw DatapipelinesException(AUTH_SESSION_REQUIRED, "Editorial operations require an interactive session")
        }
    }

    private fun resolveInterimCapabilities(
        memberRole: WorkspaceRole?,
        isSuperAdmin: Boolean,
    ): Set<EditorialCapability> {
        val allowed =
            isSuperAdmin ||
                memberRole == WorkspaceRole.AUTHOR ||
                memberRole == WorkspaceRole.WORKSPACE_ADMIN
        return if (allowed) {
            setOf(EditorialCapability.READ, EditorialCapability.EDIT, EditorialCapability.PUBLISH)
        } else {
            emptySet()
        }
    }

    private fun verifyLiveMfa(principal: AuthenticatedPrincipal) {
        val outcome = LiveSessionAssurance.check(mfaRepository, principal.userId, principal.mfaEpoch)
        if (outcome !is LiveSessionAuthorityOutcome.Valid) {
            throw DatapipelinesException(AUTH_MFA_REQUIRED, "Live session MFA assurance invalid or revoked")
        }
    }

    private fun workspaceNotFound(): Nothing = throw DatapipelinesException(WORKSPACE_NOT_FOUND, "Workspace not found")

    private fun forbidden(message: String): Nothing = throw DatapipelinesException(AUTH_FORBIDDEN, message)

    companion object {
        const val WORKSPACE_NOT_FOUND = "workspace.not_found"
        const val AUTH_SESSION_REQUIRED = "auth.session.required"
        const val AUTH_FORBIDDEN = "auth.forbidden"
        const val AUTH_MFA_REQUIRED = "auth.mfa.required"
    }
}
