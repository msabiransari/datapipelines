package co.datapipelines.application.pages

import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.Permission
import co.datapipelines.auth.PermissionResolution
import co.datapipelines.auth.UserRepository
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.auth.WorkspaceRepository
import co.datapipelines.pages.LivePreviewAuthResult
import co.datapipelines.pages.LivePreviewModeAuthorizationPort
import co.datapipelines.pages.PagesChannel
import co.datapipelines.pages.PreviewRecordsMode
import co.datapipelines.pages.WorkingEditorMappingLookup
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import java.util.UUID

/**
 * Production session live-preview authorization adapter (#1354 A3, Roles, P-7).
 *
 * Rechecks the original actor's live user record (`UserRepository.findById`), fresh workspace membership
 * (`WorkspaceRepository.membershipsOf`), active workspace state, `PermissionResolution.resolver.holds`
 * (`PAGE_PREVIEW`, plus `CONTENT_READ` for working records), required `site_exposure_grants` approvals,
 * and active `(site, type)` editor mappings via [editorMappingLookup].
 */
class SessionLivePreviewAuthorizationPort(
    private val userRepository: UserRepository,
    private val workspaceRepository: WorkspaceRepository,
    private val jdbc: JdbcOperations,
    private val editorMappingLookup: WorkingEditorMappingLookup = JdbcWorkingEditorMappingLookup(jdbc),
) : LivePreviewModeAuthorizationPort {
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
        if (actorId == null || sessionId.isNullOrBlank()) return LivePreviewAuthResult.Unauthenticated
        val user = userRepository.findById(actorId)?.takeIf { it.isActive } ?: return LivePreviewAuthResult.Unauthenticated
        val workspace = workspaceRepository.findById(workspaceId)?.takeIf { it.isActive } ?: return LivePreviewAuthResult.NotVisible
        val memberRole = workspaceRepository.membershipsOf(actorId).firstOrNull { it.workspaceId == workspaceId }?.role
        if (memberRole == null && !user.isAdmin) return LivePreviewAuthResult.NotVisible
        val refusal =
            checkPermissionsAndSources(
                workspaceId = workspace.id,
                siteId = siteId,
                memberRole = memberRole,
                superAdmin = user.isAdmin,
                recordsMode = recordsMode,
                requiredTypes = requiredTypes,
                requiredSources = requiredSources,
            )
        if (refusal != null) return refusal
        val canReadDrafts = PermissionResolution.resolver.holds(workspace.id, memberRole, user.isAdmin, Permission.PAGE_EDIT)
        return LivePreviewAuthResult.Admitted(
            actorId = actorId,
            sessionId = sessionId,
            channel = PagesChannel.UI,
            canReadDrafts = canReadDrafts,
            visiblePageNames = null,
        )
    }

    @Suppress("LongParameterList", "ReturnCount")
    private fun checkPermissionsAndSources(
        workspaceId: UUID,
        siteId: UUID,
        memberRole: co.datapipelines.auth.WorkspaceRole?,
        superAdmin: Boolean,
        recordsMode: PreviewRecordsMode,
        requiredTypes: Set<String>,
        requiredSources: Set<String>,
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
        if (requiredSources.isNotEmpty() && !requiredPipelineGrantsApproved(workspaceId, siteId, requiredSources)) {
            return LivePreviewAuthResult.NotVisible
        }
        val missingMapping =
            recordsMode == PreviewRecordsMode.WORKING &&
                requiredTypes.any { type -> !editorMappingLookup.hasActiveMapping(workspaceId, siteId, type) }
        return if (missingMapping) LivePreviewAuthResult.NotVisible else null
    }

    /** Reconstructs a live session principal for `EditorialRecordService.readWorkingPreview`. */
    fun resolveWorkingPrincipal(
        workspaceId: UUID,
        actorId: UUID,
    ): AuthenticatedPrincipal? {
        val user = userRepository.findById(actorId)?.takeIf { it.isActive } ?: return null
        val workspace = workspaceRepository.findById(workspaceId)?.takeIf { it.isActive } ?: return null
        val role = workspaceRepository.membershipsOf(actorId).firstOrNull { it.workspaceId == workspaceId }?.role
        if (role == null && !user.isAdmin) return null
        val context =
            WorkspaceContext(
                id = workspace.id,
                name = workspace.name,
                role = role ?: co.datapipelines.auth.WorkspaceRole.VIEWER,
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
        )
    }

    private fun requiredPipelineGrantsApproved(
        workspaceId: UUID,
        siteId: UUID,
        requiredSources: Set<String>,
    ): Boolean =
        jdbc.execute(
            ConnectionCallback { db ->
                val sql =
                    """
                    SELECT pipeline_pin_json::text
                      FROM site_exposure_grants
                     WHERE workspace_id = ? AND site_id = ? AND enabled = true AND binding_id IS NULL
                    """.trimIndent()
                val approved = mutableSetOf<String>()
                db.prepareStatement(sql).use { st ->
                    st.setObject(1, workspaceId)
                    st.setObject(2, siteId)
                    st.executeQuery().use { rs ->
                        while (rs.next()) {
                            parsePipelineSourceRef(rs.getString(1))?.let { approved += it }
                        }
                    }
                }
                requiredSources.all { it in approved }
            },
        ) == true

    private fun parsePipelineSourceRef(raw: String?): String? {
        val node = raw?.takeIf { it.isNotBlank() }?.let { runCatching { MAPPER.readTree(it) }.getOrNull() } ?: return null
        return when {
            node.isTextual -> {
                node.asText().takeIf { it.isNotBlank() }
            }

            else -> {
                val name = node.get("name")?.takeIf { it.isTextual }?.asText() ?: return null
                val version = node.get("version")?.takeIf { it.isInt }?.asInt()
                if (version != null) "$name@$version" else name
            }
        }
    }

    private companion object {
        val MAPPER = ObjectMapper()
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
