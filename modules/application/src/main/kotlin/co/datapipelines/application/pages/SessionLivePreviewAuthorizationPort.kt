package co.datapipelines.application.pages

import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.JwtService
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
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.pages.LivePreviewAuthResult
import co.datapipelines.pages.LivePreviewModeAuthorizationPort
import co.datapipelines.pages.PreviewCompiledScope
import co.datapipelines.pages.PreviewRecordsMode
import co.datapipelines.pages.WorkingEditorMappingLookup
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import java.time.Clock
import java.util.UUID

/**
 * Production session live-preview authorization adapter (#1354-r2.1, #1354-r2.2, A3, Roles, P-7).
 *
 * Authenticates and revalidates the compact MAC-authenticated [PreviewSessionBinding] (original actor,
 * selected workspace, `UI`/`REST` channel, MFA epoch, server-side sign-in, optional OIDC [AuthProviderRepository] pin,
 * session expiry deadline, and absence of keyless actor `auth.logout` at or after `sessionAuthAtSec`),
 * uncached user/workspace/membership standing, `PAGE_PREVIEW`/`CONTENT_READ`/`PAGE_EDIT` permissions,
 * exact current `site_exposure_grants` identity and datasource incarnations, and active `(site, type)`
 * editor mappings via [editorMappingLookup].
 */
@Suppress("LongParameterList", "TooManyFunctions")
class SessionLivePreviewAuthorizationPort(
    private val userRepository: UserRepository,
    private val workspaceRepository: WorkspaceRepository,
    private val jdbc: JdbcOperations,
    private val mfaRepository: MfaRepository,
    private val jwtService: JwtService,
    private val providerRepository: AuthProviderRepository? = null,
    private val datasourceRegistry: DatasourceRegistry? = null,
    private val graphAdmission: PagesGraphAdmission? = null,
    private val authoringEnabled: Boolean = true,
    private val editorMappingLookup: WorkingEditorMappingLookup = JdbcWorkingEditorMappingLookup(jdbc),
    private val clock: Clock = Clock.systemUTC(),
) : LivePreviewModeAuthorizationPort {
    private val subkey: ByteArray = PreviewSessionBinding.subkey(jwtService)

    override fun authorize(
        workspaceId: UUID,
        siteId: UUID,
        pageId: UUID,
        sessionId: String?,
        actorId: UUID?,
    ): LivePreviewAuthResult =
        authorizeForMode(
            workspaceId = workspaceId,
            siteId = siteId,
            pageId = pageId,
            sessionId = sessionId,
            actorId = actorId,
            recordsMode = PreviewRecordsMode.PUBLISHED,
        )

    @Suppress("LongParameterList", "ReturnCount")
    override fun authorizeForMode(
        workspaceId: UUID,
        siteId: UUID,
        pageId: UUID,
        sessionId: String?,
        actorId: UUID?,
        recordsMode: PreviewRecordsMode,
        requiredTypes: Set<String>,
        requiredSources: Set<String>,
    ): LivePreviewAuthResult {
        val verified = verifySessionAndStanding(workspaceId, sessionId, actorId)
        if (verified is StandingCheck.Denied) return verified.result
        val standing = (verified as StandingCheck.Valid).standing
        val permRefusal = checkPermissions(workspaceId, standing.memberRole, standing.isSuperAdmin, recordsMode)
        if (permRefusal != null) return permRefusal
        val sourcesOk =
            SessionPreviewGrantVerifier.verifyNamedPipelineGrants(jdbc, datasourceRegistry, workspaceId, siteId, requiredSources)
        if (!sourcesOk) return LivePreviewAuthResult.NotVisible
        val missingMapping =
            recordsMode == PreviewRecordsMode.WORKING &&
                requiredTypes.any { type -> !editorMappingLookup.hasActiveMapping(workspaceId, siteId, type) }
        if (missingMapping) return LivePreviewAuthResult.NotVisible
        return toAdmitted(standing, sessionId!!)
    }

    @Suppress("LongParameterList", "ReturnCount")
    override fun authorizeForCompiledScope(
        workspaceId: UUID,
        siteId: UUID,
        pageId: UUID,
        pageVersion: Int,
        bodyHash: String,
        sessionId: String?,
        actorId: UUID?,
        recordsMode: PreviewRecordsMode,
        scope: PreviewCompiledScope,
    ): LivePreviewAuthResult {
        val verified = verifySessionAndStanding(workspaceId, sessionId, actorId)
        if (verified is StandingCheck.Denied) return verified.result
        val standing = (verified as StandingCheck.Valid).standing
        val permRefusal = checkPermissions(workspaceId, standing.memberRole, standing.isSuperAdmin, recordsMode)
        if (permRefusal != null) return permRefusal
        val scopeOk =
            SessionPreviewGrantVerifier.verifyCompiledScopeGrants(
                jdbc = jdbc,
                datasourceRegistry = datasourceRegistry,
                graphAdmission = graphAdmission,
                editorMappingLookup = editorMappingLookup,
                workspaceId = workspaceId,
                siteId = siteId,
                recordsMode = recordsMode,
                scope = scope,
            )
        if (!scopeOk) return LivePreviewAuthResult.NotVisible
        return toAdmitted(standing, sessionId!!)
    }

    /** Live grant + active `(site, type)` mapping recheck used by `EditorialRecordService.readWorkingPreview`. */
    fun checkWorkingPreviewGrantAndMapping(
        workspaceId: UUID,
        siteId: UUID,
        scope: WorkingPreviewScope,
    ): Boolean = SessionPreviewGrantVerifier.verifyWorkingPreviewScope(jdbc, editorMappingLookup, workspaceId, siteId, scope)

    /** Reconstructs a fully assured live session principal from the MAC-authenticated [sessionId] binding. */
    @Suppress("ReturnCount")
    fun resolveWorkingPrincipal(
        workspaceId: UUID,
        actorId: UUID,
        sessionId: String? = null,
    ): AuthenticatedPrincipal? {
        val claims = PreviewSessionBinding.verify(sessionId, subkey) ?: return null
        if (claims.actorId != actorId || claims.workspaceId != workspaceId) return null
        if (clock.millis() >= claims.sessionExpiresAtMillis) return null
        if (SessionPreviewGrantVerifier.hasKeylessLogoutAtOrAfter(jdbc, actorId, claims.sessionAuthAtSec)) return null
        val user = userRepository.findById(actorId)?.takeIf { it.isActive } ?: return null
        val workspace = workspaceRepository.findById(workspaceId)?.takeIf { it.isActive } ?: return null
        val role = workspaceRepository.membershipsOf(actorId).firstOrNull { it.workspaceId == workspaceId }?.role
        if (role == null && !user.isAdmin) return null
        val context =
            WorkspaceContext(
                id = workspace.id,
                name = workspace.name,
                role = role ?: WorkspaceRole.VIEWER,
                superAdmin = user.isAdmin,
                implicit = role == null && user.isAdmin,
            )
        return AuthenticatedPrincipal(
            userId = user.id,
            email = user.email,
            displayName = user.displayName,
            authMethod = AuthMethod.OIDC,
            workspaceName = workspace.name,
            workspace = context,
            loginMethod = claims.loginMethod,
            superAdmin = user.isAdmin,
            sessionExpiresAtMillis = claims.sessionExpiresAtMillis,
            mfaAtEpochSeconds = claims.mfaAtSec,
            mfaEpoch = claims.mfaEpoch,
            providerPin = claims.providerPin,
            ceremonyId = claims.ceremonyId,
        )
    }

    private data class VerifiedStanding(
        val claims: PreviewSessionClaims,
        val workspaceId: UUID,
        val memberRole: WorkspaceRole?,
        val isSuperAdmin: Boolean,
    )

    private sealed interface StandingCheck {
        data class Valid(
            val standing: VerifiedStanding,
        ) : StandingCheck

        data class Denied(
            val result: LivePreviewAuthResult,
        ) : StandingCheck
    }

    @Suppress("ReturnCount")
    private fun verifySessionAndStanding(
        workspaceId: UUID,
        sessionId: String?,
        actorId: UUID?,
    ): StandingCheck {
        if (actorId == null || sessionId.isNullOrBlank()) return StandingCheck.Denied(LivePreviewAuthResult.Unauthenticated)
        val claims = PreviewSessionBinding.verify(sessionId, subkey) ?: return StandingCheck.Denied(LivePreviewAuthResult.Unauthenticated)
        if (claims.actorId != actorId) return StandingCheck.Denied(LivePreviewAuthResult.Unauthenticated)
        if (claims.workspaceId != workspaceId) return StandingCheck.Denied(LivePreviewAuthResult.NotVisible)
        val liveSessionError = verifyLiveSessionAssurance(claims)
        if (liveSessionError != null) return StandingCheck.Denied(liveSessionError)
        val user =
            userRepository.findById(actorId)?.takeIf { it.isActive }
                ?: return StandingCheck.Denied(LivePreviewAuthResult.Unauthenticated)
        val workspace =
            workspaceRepository.findById(workspaceId)?.takeIf { it.isActive }
                ?: return StandingCheck.Denied(LivePreviewAuthResult.NotVisible)
        val memberRole = workspaceRepository.membershipsOf(actorId).firstOrNull { it.workspaceId == workspaceId }?.role
        if (memberRole == null && !user.isAdmin) return StandingCheck.Denied(LivePreviewAuthResult.NotVisible)
        return StandingCheck.Valid(VerifiedStanding(claims, workspace.id, memberRole, user.isAdmin))
    }

    @Suppress("ReturnCount")
    private fun verifyLiveSessionAssurance(claims: PreviewSessionClaims): LivePreviewAuthResult? {
        if (clock.millis() >= claims.sessionExpiresAtMillis) return LivePreviewAuthResult.Unauthenticated
        val mfa = LiveSessionAssurance.check(mfaRepository, claims.actorId, claims.mfaEpoch, revocationEpoch = null, claims.ceremonyId)
        if (mfa !is LiveSessionAuthorityOutcome.Valid) return LivePreviewAuthResult.Unauthenticated
        if (claims.loginMethod == LoginMethod.OIDC && providerRepository != null) {
            val pin = claims.providerPin ?: return LivePreviewAuthResult.Unauthenticated
            val live = providerRepository.findProviderById(pin.id)
            if (live == null || !live.isUsableForSystem(clock.instant()) || live.revision != pin.revision) {
                return LivePreviewAuthResult.Unauthenticated
            }
        }
        if (SessionPreviewGrantVerifier.hasKeylessLogoutAtOrAfter(jdbc, claims.actorId, claims.sessionAuthAtSec)) {
            return LivePreviewAuthResult.Unauthenticated
        }
        return null
    }

    private fun checkPermissions(
        workspaceId: UUID,
        memberRole: WorkspaceRole?,
        superAdmin: Boolean,
        recordsMode: PreviewRecordsMode,
    ): LivePreviewAuthResult? {
        val resolver = PermissionResolution.resolver
        if (!resolver.holds(workspaceId, memberRole, superAdmin, Permission.PAGE_PREVIEW)) {
            return LivePreviewAuthResult.RoleDenied
        }
        if (recordsMode == PreviewRecordsMode.WORKING &&
            !resolver.holds(workspaceId, memberRole, superAdmin, Permission.CONTENT_READ)
        ) {
            return LivePreviewAuthResult.RoleDenied
        }
        return null
    }

    private fun toAdmitted(
        standing: VerifiedStanding,
        sessionId: String,
    ): LivePreviewAuthResult.Admitted {
        val canReadDrafts =
            authoringEnabled &&
                PermissionResolution.resolver.holds(
                    standing.workspaceId,
                    standing.memberRole,
                    standing.isSuperAdmin,
                    Permission.PAGE_EDIT,
                )
        return LivePreviewAuthResult.Admitted(
            actorId = standing.claims.actorId,
            sessionId = sessionId,
            channel = standing.claims.channel,
            canReadDrafts = canReadDrafts,
            visiblePageNames = if (!standing.isSuperAdmin && standing.memberRole == WorkspaceRole.PROMOTER) emptySet() else null,
            sessionExpiresAtEpochSeconds = standing.claims.sessionExpiresAtMillis / MILLIS_PER_SECOND,
        )
    }

    private companion object {
        const val MILLIS_PER_SECOND = 1_000L
    }
}

/** Default PostgreSQL lookup for active `(workspaceId, siteId, editorType)` rows in `site_editor_shapes`. */
class JdbcWorkingEditorMappingLookup(
    private val jdbc: JdbcOperations,
) : WorkingEditorMappingLookup {
    override fun hasActiveMapping(
        workspaceId: UUID,
        siteId: UUID,
        editorType: String,
    ): Boolean =
        jdbc.execute(
            ConnectionCallback { db ->
                val sql = "SELECT COUNT(*) FROM site_editor_shapes WHERE workspace_id = ? AND site_id = ? AND editor_type = ?"
                db.prepareStatement(sql).use { st ->
                    var idx = 1
                    st.setObject(idx++, workspaceId)
                    st.setObject(idx++, siteId)
                    st.setString(idx, editorType)
                    st.executeQuery().use { rs -> rs.next() && rs.getInt(1) == 1 }
                }
            },
        ) == true
}
