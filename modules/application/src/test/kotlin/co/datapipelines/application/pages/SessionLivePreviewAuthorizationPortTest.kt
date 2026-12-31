package co.datapipelines.application.pages

import co.datapipelines.application.SharedPostgres
import co.datapipelines.auth.User
import co.datapipelines.auth.UserRepository
import co.datapipelines.auth.Workspace
import co.datapipelines.auth.WorkspaceMembership
import co.datapipelines.auth.WorkspaceRepository
import co.datapipelines.auth.WorkspaceRole
import co.datapipelines.pages.LivePreviewAuthResult
import co.datapipelines.pages.PreviewRecordsMode
import co.datapipelines.pages.WorkingEditorMappingLookup
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate
import java.time.Instant
import java.util.UUID

/** Unit + Postgres verification of [SessionLivePreviewAuthorizationPort] and [JdbcWorkingEditorMappingLookup] (#1354). */
class SessionLivePreviewAuthorizationPortTest {
    private val jdbc = JdbcTemplate(SharedPostgres.dataSource())
    private val userRepo = mockk<UserRepository>()
    private val wsRepo = mockk<WorkspaceRepository>()
    private val workspaceId = UUID.randomUUID()
    private val siteId = UUID.randomUUID()
    private val pageId = UUID.randomUUID()
    private val actorId = UUID.randomUUID()
    private val shapeId = UUID.randomUUID()

    @BeforeEach
    fun seedWorkspaceAndSite() {
        jdbc.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Preview Auth')", workspaceId, "pa-$workspaceId")
        jdbc.update(
            "INSERT INTO sites(id, workspace_id, name, enabled, revision, policies_json, branding_json) " +
                "VALUES (?, ?, 'preview-site', false, 1, '{}'::jsonb, '{}'::jsonb)",
            siteId,
            workspaceId,
        )
        jdbc.update("INSERT INTO shapes(id, workspace_id, name, revision) VALUES (?, ?, 'Article', 1)", shapeId, workspaceId)
        jdbc.update(
            "INSERT INTO shape_versions(workspace_id, object_id, version, status, schema_format, body_json, body_hash, " +
                "pins_json, requirements_json, created_by, released_at, released_by) " +
                "VALUES (?, ?, 1, 'RELEASED', 1, '{}'::jsonb, ?, '[]'::jsonb, '[]'::jsonb, ?, now(), ?)",
            workspaceId,
            shapeId,
            "a".repeat(64),
            actorId,
            actorId,
        )
    }

    @Test
    fun `unauthenticated, inactive, missing workspace, non-member, and viewer roles are refused`() {
        val port = SessionLivePreviewAuthorizationPort(userRepo, wsRepo, jdbc)
        port.authorize(workspaceId, siteId, pageId, null, actorId) shouldBe LivePreviewAuthResult.Unauthenticated
        port.authorize(workspaceId, siteId, pageId, "sess", null) shouldBe LivePreviewAuthResult.Unauthenticated

        every { userRepo.findById(actorId) } returns null
        port.authorize(workspaceId, siteId, pageId, "sess", actorId) shouldBe LivePreviewAuthResult.Unauthenticated

        every { userRepo.findById(actorId) } returns user(isActive = false, isAdmin = false)
        port.authorize(workspaceId, siteId, pageId, "sess", actorId) shouldBe LivePreviewAuthResult.Unauthenticated

        every { userRepo.findById(actorId) } returns user(isActive = true, isAdmin = false)
        every { wsRepo.findById(workspaceId) } returns null
        port.authorize(workspaceId, siteId, pageId, "sess", actorId) shouldBe LivePreviewAuthResult.NotVisible

        every { wsRepo.findById(workspaceId) } returns workspace(isActive = false)
        port.authorize(workspaceId, siteId, pageId, "sess", actorId) shouldBe LivePreviewAuthResult.NotVisible

        every { wsRepo.findById(workspaceId) } returns workspace(isActive = true)
        every { wsRepo.membershipsOf(actorId) } returns emptyList()
        port.authorize(workspaceId, siteId, pageId, "sess", actorId) shouldBe LivePreviewAuthResult.NotVisible

        every { wsRepo.membershipsOf(actorId) } returns listOf(membership(WorkspaceRole.VIEWER))
        port.authorize(workspaceId, siteId, pageId, "sess", actorId) shouldBe LivePreviewAuthResult.RoleDenied
    }

    @Test
    fun `author admission enforces required pipeline grants and working editorial mappings`() {
        every { userRepo.findById(actorId) } returns user(isActive = true, isAdmin = false)
        every { wsRepo.findById(workspaceId) } returns workspace(isActive = true)
        every { wsRepo.membershipsOf(actorId) } returns listOf(membership(WorkspaceRole.AUTHOR))
        val port = SessionLivePreviewAuthorizationPort(userRepo, wsRepo, jdbc)

        val published = port.authorize(workspaceId, siteId, pageId, "sess-1", actorId) as LivePreviewAuthResult.Admitted
        published.canReadDrafts shouldBe true

        // Required pipeline source absent -> NotVisible
        port.authorizeForMode(
            workspaceId,
            siteId,
            pageId,
            "sess-1",
            actorId,
            PreviewRecordsMode.PUBLISHED,
            requiredSources = setOf("analytics/feed@1"),
        ) shouldBe LivePreviewAuthResult.NotVisible

        seedPipelineGrants()
        val withGrant =
            port.authorizeForMode(
                workspaceId,
                siteId,
                pageId,
                "sess-1",
                actorId,
                PreviewRecordsMode.PUBLISHED,
                requiredSources = setOf("analytics/feed@1", "analytics/plain", "analytics/text@2"),
            )
        (withGrant is LivePreviewAuthResult.Admitted) shouldBe true

        // Working mode missing active mapping -> NotVisible; with mapping -> Admitted
        port.authorizeForMode(
            workspaceId,
            siteId,
            pageId,
            "sess-1",
            actorId,
            PreviewRecordsMode.WORKING,
            requiredTypes = setOf("article"),
        ) shouldBe LivePreviewAuthResult.NotVisible

        jdbc.update(
            "INSERT INTO site_editor_shapes(workspace_id, site_id, editor_type, shape_id, shape_version) VALUES (?, ?, 'article', ?, 1)",
            workspaceId,
            siteId,
            shapeId,
        )
        val working =
            port.authorizeForMode(
                workspaceId,
                siteId,
                pageId,
                "sess-1",
                actorId,
                PreviewRecordsMode.WORKING,
                requiredTypes = setOf("article"),
            )
        (working is LivePreviewAuthResult.Admitted) shouldBe true
    }

    @Test
    fun `resolveWorkingPrincipal and super admin implicit access behave cleanly`() {
        val lookup = WorkingEditorMappingLookup { _, _, _ -> true }
        val port = SessionLivePreviewAuthorizationPort(userRepo, wsRepo, jdbc, lookup)
        every { userRepo.findById(actorId) } returns user(isActive = true, isAdmin = true)
        every { wsRepo.findById(workspaceId) } returns workspace(isActive = true)
        every { wsRepo.membershipsOf(actorId) } returns emptyList()

        val superAdmitted = port.authorize(workspaceId, siteId, pageId, "sess", actorId) as LivePreviewAuthResult.Admitted
        superAdmitted.canReadDrafts shouldBe true

        val principal = port.resolveWorkingPrincipal(workspaceId, actorId)
        principal shouldNotBe null
        principal?.workspace?.superAdmin shouldBe true
        principal?.workspace?.implicit shouldBe true

        every { userRepo.findById(actorId) } returns user(isActive = true, isAdmin = false)
        port.resolveWorkingPrincipal(workspaceId, actorId) shouldBe null

        every { wsRepo.membershipsOf(actorId) } returns listOf(membership(WorkspaceRole.AUTHOR))
        port.resolveWorkingPrincipal(workspaceId, actorId)?.workspace?.role shouldBe WorkspaceRole.AUTHOR
    }

    private fun seedPipelineGrants() {
        val pins =
            listOf(
                """{"family":"pipeline","name":"analytics/feed","version":1}""",
                """{"family":"pipeline","name":"analytics/plain"}""",
                """"analytics/text@2"""",
                """{}""",
            )
        pins.forEach { pinJson ->
            jdbc.update(
                "INSERT INTO site_exposure_grants(workspace_id, site_id, grant_id, sources_json, shape_id, shape_version, " +
                    "fields_json, pipeline_pin_json, predicate_json, audience, enabled, revision) " +
                    "VALUES (?, ?, ?, '{}'::jsonb, ?, 1, '[]'::jsonb, ?::jsonb, '\"all\"'::jsonb, 'public', true, 1)",
                workspaceId,
                siteId,
                UUID.randomUUID(),
                shapeId,
                pinJson,
            )
        }
    }

    private fun user(
        isActive: Boolean,
        isAdmin: Boolean,
    ): User =
        User(
            id = actorId,
            email = "author@test.local",
            displayName = "Author",
            provider = "local",
            providerSubject = "author@test.local",
            isActive = isActive,
            isAdmin = isAdmin,
            createdAt = Instant.now(),
            updatedAt = Instant.now(),
        )

    private fun workspace(isActive: Boolean): Workspace =
        Workspace(
            id = workspaceId,
            name = "pa-ws",
            displayName = "Preview Auth",
            isPersonal = false,
            createdBy = actorId,
            isDeleted = false,
            createdAt = Instant.now(),
            deactivatedAt = if (isActive) null else Instant.now(),
        )

    private fun membership(role: WorkspaceRole): WorkspaceMembership =
        WorkspaceMembership(
            workspaceId = workspaceId,
            workspaceName = "pa-ws",
            role = role,
            joinedAt = Instant.now(),
        )
}
