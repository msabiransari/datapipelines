package co.datapipelines.application.pages

import co.datapipelines.auth.AuthCache
import co.datapipelines.auth.AuthErrorCodes
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.LiveSessionAssurance
import co.datapipelines.auth.LiveSessionAuthorityOutcome
import co.datapipelines.auth.MfaRepository
import co.datapipelines.auth.Permission
import co.datapipelines.auth.PermissionResolution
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
 * exact operation, site and record type (B §8, P8 Roles).
 *
 * Derives scoped capabilities from [PermissionResolution.resolver] using the verified workspace ID,
 * current membership role, current super-admin status, and the registered `CONTENT_READ`, `CONTENT_EDIT`,
 * `CONTENT_PUBLISH`, and `SITE_MANAGE` catalog permissions while preserving workspace confinement, active
 * membership/instance authority, live MFA epoch, and human-only publication, withdrawal, archive and site
 * management rules.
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
        val capabilities = resolveCapabilities(workspaceId, currentRole, isAdmin)
        if (required !in capabilities) roleRequired("Role lacks required editorial capability $required")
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

    /** Site management requires an active human session holding `site.manage` in the selected workspace with live MFA. */
    fun authorizeSiteManage(
        principal: AuthenticatedPrincipal?,
        workspaceId: UUID,
    ): AuthenticatedPrincipal {
        if (principal == null) throw DatapipelinesException(AUTH_SESSION_REQUIRED, "Interactive session required")
        val (role, admin) = liveRole(principal, workspaceId)
        if (!holdsPermission(workspaceId, role, admin, Permission.SITE_MANAGE)) {
            roleRequired("Site management requires site.manage permission")
        }
        verifyLiveMfa(principal)
        return principal
    }

    /** Non-throwing verification of `site.manage` + human MFA assurance for pipeline pin disclosure (#1354 A2). */
    fun hasVerifiedSiteManage(
        principal: AuthenticatedPrincipal?,
        workspaceId: UUID,
    ): Boolean =
        try {
            authorizeSiteManage(principal, workspaceId)
            true
        } catch (_: DatapipelinesException) {
            false
        }

    /** Verifies interactive session, workspace confinement, active user/workspace, permission and optional live MFA. */
    fun authorizeWorkspacePermission(
        principal: AuthenticatedPrincipal?,
        workspaceId: UUID,
        permission: Permission,
        requireLiveMfa: Boolean = false,
    ): AuthenticatedPrincipal {
        if (principal == null) throw DatapipelinesException(AUTH_SESSION_REQUIRED, "Interactive session required")
        val (role, admin) = liveRole(principal, workspaceId)
        if (!holdsPermission(workspaceId, role, admin, permission)) {
            roleRequired("Role lacks required permission ${permission.wire}")
        }
        if (requireLiveMfa) verifyLiveMfa(principal)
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
                ?: roleRequired("Authenticated user not found")
        if (!liveUser.isActive) roleRequired("Authenticated user is inactive")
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

    private fun holdsPermission(
        workspaceId: UUID,
        memberRole: WorkspaceRole?,
        isSuperAdmin: Boolean,
        permission: Permission,
    ): Boolean {
        if (memberRole == null && !isSuperAdmin) return false
        return PermissionResolution.resolver.holds(workspaceId, memberRole, isSuperAdmin, permission)
    }

    private fun resolveCapabilities(
        workspaceId: UUID,
        memberRole: WorkspaceRole?,
        isSuperAdmin: Boolean,
    ): Set<EditorialCapability> {
        if (memberRole == null && !isSuperAdmin) return emptySet()
        return buildSet {
            if (holdsPermission(workspaceId, memberRole, isSuperAdmin, Permission.CONTENT_READ)) {
                add(EditorialCapability.READ)
            }
            if (holdsPermission(workspaceId, memberRole, isSuperAdmin, Permission.CONTENT_EDIT)) {
                add(EditorialCapability.EDIT)
            }
            if (holdsPermission(workspaceId, memberRole, isSuperAdmin, Permission.CONTENT_PUBLISH)) {
                add(EditorialCapability.PUBLISH)
            }
        }
    }

    private fun verifyLiveMfa(principal: AuthenticatedPrincipal) {
        val outcome = LiveSessionAssurance.check(mfaRepository, principal.userId, principal.mfaEpoch)
        if (outcome !is LiveSessionAuthorityOutcome.Valid) {
            throw DatapipelinesException(AUTH_MFA_REQUIRED, "Live session MFA assurance invalid or revoked")
        }
    }

    private fun workspaceNotFound(): Nothing = throw DatapipelinesException(WORKSPACE_NOT_FOUND, "Workspace not found")

    private fun roleRequired(message: String): Nothing = throw DatapipelinesException(AUTH_ROLE_REQUIRED, message)

    companion object {
        const val WORKSPACE_NOT_FOUND = "workspace.not_found"
        const val AUTH_SESSION_REQUIRED = "auth.session.required"
        const val AUTH_ROLE_REQUIRED = AuthErrorCodes.ROLE_REQUIRED

        /** Alias kept for compatibility; P8 resolves all denied matrix cells to `auth.role_required` (403). */
        const val AUTH_FORBIDDEN = AuthErrorCodes.ROLE_REQUIRED
        const val AUTH_MFA_REQUIRED = "auth.mfa.required"
    }
}
