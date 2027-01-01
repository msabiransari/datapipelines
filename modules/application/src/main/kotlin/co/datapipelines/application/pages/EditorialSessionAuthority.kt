package co.datapipelines.application.pages

import co.datapipelines.auth.AuthCache
import co.datapipelines.auth.AuthErrorCodes
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.LiveSessionAssurance
import co.datapipelines.auth.LiveSessionAuthorityOutcome
import co.datapipelines.auth.LoginMethod
import co.datapipelines.auth.MfaRepository
import co.datapipelines.auth.Permission
import co.datapipelines.auth.PermissionResolution
import co.datapipelines.auth.UserRepository
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.auth.WorkspaceRepository
import co.datapipelines.auth.WorkspaceRole
import co.datapipelines.pages.EditorialCapability
import co.datapipelines.pages.EditorialLimits
import co.datapipelines.pages.ScopedActor
import co.datapipelines.typesystem.DatapipelinesException
import java.time.Clock
import java.util.UUID

/** Optional observer notified immediately before each uncached primary-PG authority recheck. */
fun interface EditorialRecheckObserver {
    fun beforeRecheck(
        userId: UUID,
        workspaceId: UUID,
        operation: String,
    )
}

/**
 * Translates an authenticated SESSION [AuthenticatedPrincipal] into a Pages-owned [ScopedActor] or
 * freshly revalidated [AuthenticatedPrincipal] for the exact operation, workspace, site and record type
 * (B §8, P8 Roles, #1354-r2.3).
 *
 * Always reads primary PostgreSQL directly (`UserRepository`, `WorkspaceRepository`, `MfaRepository`,
 * and optional `AuthProviderRepository`) — bypassing [AuthCache] so peer role demotions, membership
 * removals, user/workspace deactivations, MFA factor resets, and OIDC provider revocations take effect
 * immediately at admission, writer reservation, pre-effect commit, receipt replay, and final disclosure.
 */
@Suppress("LongParameterList", "TooManyFunctions")
class EditorialSessionAuthority
    @JvmOverloads
    constructor(
        private val userRepository: UserRepository,
        private val workspaceRepository: WorkspaceRepository,
        private val mfaRepository: MfaRepository,
        @Suppress("UnusedPrivateProperty")
        private val authCache: AuthCache? = null,
        private val providerRepository: AuthProviderRepository? = null,
        private val clock: Clock = Clock.systemUTC(),
        private val recheckObserver: EditorialRecheckObserver? = null,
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
            insideTransaction: Boolean = false,
        ): ScopedActor {
            recheckObserver?.beforeRecheck(principal.userId, workspaceId, "editorial:${required.name}")
            val state = liveStanding(principal, workspaceId)
            val capabilities = resolveCapabilities(workspaceId, state.memberRole, state.isSuperAdmin)
            if (required !in capabilities) roleRequired("Role lacks required editorial capability $required")
            if (required == EditorialCapability.EDIT || required == EditorialCapability.PUBLISH || principal.mfaEpoch != null) {
                verifyLiveMfa(principal, insideTransaction)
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
            insideTransaction: Boolean = false,
        ): AuthenticatedPrincipal =
            authorizeWorkspacePermission(
                principal = principal,
                workspaceId = workspaceId,
                permission = Permission.SITE_MANAGE,
                requireLiveMfa = true,
                insideTransaction = insideTransaction,
            )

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

        /**
         * Verifies interactive session, workspace confinement, session expiry, live OIDC provider pin,
         * uncached user/workspace/membership standing, [permission], and live MFA assurance; returns a
         * refreshed [AuthenticatedPrincipal] carrying the current live [WorkspaceContext] so downstream
         * promoter-lens evaluations never trust a stale precomputed role.
         */
        fun authorizeWorkspacePermission(
            principal: AuthenticatedPrincipal?,
            workspaceId: UUID,
            permission: Permission,
            requireLiveMfa: Boolean = false,
            insideTransaction: Boolean = false,
        ): AuthenticatedPrincipal {
            if (principal == null) throw DatapipelinesException(AUTH_SESSION_REQUIRED, "Interactive session required")
            recheckObserver?.beforeRecheck(principal.userId, workspaceId, permission.wire)
            val state = liveStanding(principal, workspaceId)
            if (!holdsPermission(workspaceId, state.memberRole, state.isSuperAdmin, permission)) {
                roleRequired("Role lacks required permission ${permission.wire}")
            }
            if (requireLiveMfa || principal.mfaEpoch != null) {
                verifyLiveMfa(principal, insideTransaction)
            }
            val freshContext =
                WorkspaceContext(
                    id = state.workspaceId,
                    name = state.workspaceName,
                    role = state.memberRole ?: WorkspaceRole.VIEWER,
                    superAdmin = state.isSuperAdmin,
                    implicit = if (state.memberRole == null && state.isSuperAdmin) (principal.workspace?.implicit ?: true) else false,
                )
            return principal.copy(
                workspaceName = state.workspaceName,
                workspace = freshContext,
                superAdmin = state.isSuperAdmin,
            )
        }

        private data class LiveStanding(
            val workspaceId: UUID,
            val workspaceName: String,
            val memberRole: WorkspaceRole?,
            val isSuperAdmin: Boolean,
        )

        private fun liveStanding(
            principal: AuthenticatedPrincipal,
            workspaceId: UUID,
        ): LiveStanding {
            requireInteractiveSessionChannel(principal)
            if (principal.workspace?.id != workspaceId) workspaceNotFound()
            verifySessionFreshness(principal)
            val liveUser =
                userRepository.findById(principal.userId)
                    ?: roleRequired("Authenticated user not found")
            if (!liveUser.isActive) roleRequired("Authenticated user is inactive")
            val liveWorkspace =
                workspaceRepository.findById(workspaceId)
                    ?: workspaceNotFound()
            if (!liveWorkspace.isActive) workspaceNotFound()
            val currentRole = workspaceRepository.membershipsOf(principal.userId).firstOrNull { it.workspaceId == workspaceId }?.role
            return LiveStanding(
                workspaceId = liveWorkspace.id,
                workspaceName = liveWorkspace.name,
                memberRole = currentRole,
                isSuperAdmin = liveUser.isAdmin,
            )
        }

        private fun verifySessionFreshness(principal: AuthenticatedPrincipal) {
            val expiresAt = principal.sessionExpiresAtMillis
            if (expiresAt != null && clock.millis() >= expiresAt) {
                throw DatapipelinesException(AuthErrorCodes.SESSION_EXPIRED, "Session expired")
            }
            if (principal.loginMethod == LoginMethod.OIDC && providerRepository != null) {
                val pin = principal.providerPin
                val live = pin?.let { providerRepository.findProviderById(it.id) }
                val active = pin != null && live != null && live.isUsableForSystem(clock.instant()) && live.revision == pin.revision
                if (!active) {
                    throw DatapipelinesException(
                        AuthErrorCodes.SESSION_INVALID,
                        "Identity provider bound to this session is no longer active",
                    )
                }
            }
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

        private fun verifyLiveMfa(
            principal: AuthenticatedPrincipal,
            insideTransaction: Boolean,
        ) {
            // Pages requires a verified authenticator, so a session that only holds a revocation epoch is never offered as one.
            val outcome =
                if (insideTransaction) {
                    LiveSessionAssurance.checkForShare(
                        mfaRepository,
                        principal.userId,
                        principal.mfaEpoch,
                        revocationEpoch = null,
                        principal.ceremonyId,
                    )
                } else {
                    LiveSessionAssurance.check(
                        mfaRepository,
                        principal.userId,
                        principal.mfaEpoch,
                        revocationEpoch = null,
                        principal.ceremonyId,
                    )
                }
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
            const val AUTH_MFA_REQUIRED = AuthErrorCodes.MFA_REQUIRED
        }
    }
