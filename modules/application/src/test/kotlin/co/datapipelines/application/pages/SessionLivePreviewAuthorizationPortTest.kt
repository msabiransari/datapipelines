package co.datapipelines.application.pages

import co.datapipelines.application.SharedPostgres
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.AuthProviderRow
import co.datapipelines.auth.JwtProperties
import co.datapipelines.auth.JwtService
import co.datapipelines.auth.LiveSessionAuthority
import co.datapipelines.auth.LoginMethod
import co.datapipelines.auth.MfaFactorStatus
import co.datapipelines.auth.MfaRepository
import co.datapipelines.auth.Permission
import co.datapipelines.auth.PermissionResolver
import co.datapipelines.auth.PermissionResolverInstallation
import co.datapipelines.auth.ProviderPin
import co.datapipelines.auth.User
import co.datapipelines.auth.UserKind
import co.datapipelines.auth.UserRepository
import co.datapipelines.auth.Workspace
import co.datapipelines.auth.WorkspaceMembership
import co.datapipelines.auth.WorkspaceRepository
import co.datapipelines.auth.WorkspaceRole
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.datasources.ExpectedDatasourceIncarnation
import co.datapipelines.datasources.ScopedCertificationBatchResult
import co.datapipelines.datasources.ScopedCertificationStatus
import co.datapipelines.pages.DesignPin
import co.datapipelines.pages.LivePreviewAuthResult
import co.datapipelines.pages.PagesChannel
import co.datapipelines.pages.PagesField
import co.datapipelines.pages.PagesType
import co.datapipelines.pages.PipelineBindingDescriptor
import co.datapipelines.pages.PreviewCompiledScope
import co.datapipelines.pages.PreviewRecordsMode
import co.datapipelines.pages.RecordBindingDescriptor
import co.datapipelines.pages.RecordShapePin
import co.datapipelines.pages.WorkingEditorMappingLookup
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate
import java.security.MessageDigest
import java.sql.Timestamp
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.UUID

/**
 * Unit + Postgres verification of [PreviewSessionBinding], [SessionLivePreviewAuthorizationPort],
 * keyless `audit_log` logout cutoff without login resurrection, live MFA/OIDC/grant/mapping checks,
 * and [JdbcWorkingEditorMappingLookup] (#1354-r2.1, #1354-r2.2).
 */
class SessionLivePreviewAuthorizationPortTest {
    private val jdbc = JdbcTemplate(SharedPostgres.dataSource())
    private val userRepo = mockk<UserRepository>()
    private val wsRepo = mockk<WorkspaceRepository>()
    private val mfaRepo = mockk<MfaRepository>()
    private val providerRepo = mockk<AuthProviderRepository>()
    private val dsRegistry = mockk<DatasourceRegistry>()
    private val workspaceId = UUID.randomUUID()
    private val siteId = UUID.randomUUID()
    private val siblingSiteId = UUID.randomUUID()
    private val pageId = UUID.randomUUID()
    private val actorId = UUID.randomUUID()
    private val signIn = UUID.randomUUID()
    private val shapeId = UUID.randomUUID()
    private val bindingId = UUID.randomUUID()
    private val shapeCanonicalBody =
        """{"fields":[{"id":"title","label":"Title","nullable":false,"type":"STRING"}],""" +
            """"name":"Article","projections":{"editor":["title"],"public":["title"]}}"""
    private val shapeHash =
        MessageDigest
            .getInstance("SHA-256")
            .digest(shapeCanonicalBody.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    private val dsIncarnation = UUID.randomUUID()
    private val nowSec = 1_800_000_100L
    private var currentMillis = nowSec * 1_000L
    private val testClock: Clock =
        object : Clock() {
            override fun getZone() = ZoneOffset.UTC

            override fun withZone(zone: java.time.ZoneId) = this

            override fun instant(): Instant = Instant.ofEpochMilli(currentMillis)
        }
    private val jwtSecret = Base64.getEncoder().encodeToString(ByteArray(32) { (it + 7).toByte() })
    private val jwtService = JwtService(JwtProperties(secret = jwtSecret), AuthProperties(), testClock)
    private val subkey = PreviewSessionBinding.subkey(jwtService)

    @BeforeEach
    fun seedWorkspaceAndSite() {
        currentMillis = nowSec * 1_000L
        jdbc.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Preview Auth')", workspaceId, "pa-$workspaceId")
        SharedPostgres.insertHumanUser(
            jdbc = jdbc,
            id = actorId,
            email = "author-$actorId@test.local",
            displayName = "Author",
            provider = "local",
            providerSubject = "sub-$actorId",
            isActive = true,
            isAdmin = false,
        )
        jdbc.update(
            "INSERT INTO sites(id, workspace_id, name, enabled, revision, policies_json, branding_json) " +
                "VALUES (?, ?, 'preview-site', false, 1, '{}'::jsonb, '{}'::jsonb)",
            siteId,
            workspaceId,
        )
        jdbc.update(
            "INSERT INTO sites(id, workspace_id, name, enabled, revision, policies_json, branding_json) " +
                "VALUES (?, ?, 'sibling-site', false, 1, '{}'::jsonb, '{}'::jsonb)",
            siblingSiteId,
            workspaceId,
        )
        jdbc.update("INSERT INTO shapes(id, workspace_id, name, revision) VALUES (?, ?, 'Article', 1)", shapeId, workspaceId)
        jdbc.update(
            "INSERT INTO shape_versions(workspace_id, object_id, version, status, schema_format, body_json, body_hash, " +
                "pins_json, requirements_json, created_by, released_at, released_by) " +
                "VALUES (?, ?, 1, 'RELEASED', 1, ?::jsonb, ?, '[]'::jsonb, '[]'::jsonb, ?, now(), ?)",
            workspaceId,
            shapeId,
            shapeCanonicalBody,
            shapeHash,
            actorId,
            actorId,
        )
        jdbc.update(
            "INSERT INTO site_content_stores(workspace_id, binding_id, database_identity, schema_name, schema_level, " +
                "reader_envelope, writer_envelope, credential_generation, epoch) " +
                "VALUES (?, ?, ?, 'public', 1, E'\\\\x01', E'\\\\x02', 1, 1)",
            workspaceId,
            bindingId,
            "db-$bindingId",
        )
        jdbc.update("UPDATE sites SET binding_id = ? WHERE id = ?", bindingId, siteId)
        every { mfaRepo.readLiveSessionAuthority(actorId, signIn, any(), any()) } returns
            LiveSessionAuthority(
                userId = actorId,
                isActive = true,
                isAdmin = false,
                kind = UserKind.HUMAN,
                factorStatus = MfaFactorStatus.ACTIVE,
                factorEpoch = 1,
                holdsDirectoryLogin = true,
                holdsSignIn = true,
            )
    }

    private class PreviewOnlyResolver : PermissionResolver {
        override fun holds(
            workspaceId: UUID?,
            role: WorkspaceRole?,
            superAdmin: Boolean,
            permission: Permission,
        ): Boolean = permission == Permission.PAGE_PREVIEW
    }

    @Test
    fun `unauthenticated, unsigned, inactive, expired, missing workspace, non-member, and viewer roles are refused`() {
        val port = createPort()
        val validSession = bindSession()
        port.authorize(workspaceId, siteId, pageId, null, actorId) shouldBe LivePreviewAuthResult.Unauthenticated
        port.authorize(workspaceId, siteId, pageId, validSession, null) shouldBe LivePreviewAuthResult.Unauthenticated
        // Unsigned raw string (previous round's bug) MUST be refused.
        port.authorize(workspaceId, siteId, pageId, actorId.toString(), actorId) shouldBe LivePreviewAuthResult.Unauthenticated
        port.authorize(workspaceId, siteId, pageId, "sess", actorId) shouldBe LivePreviewAuthResult.Unauthenticated

        every { userRepo.findById(actorId) } returns null
        port.authorize(workspaceId, siteId, pageId, validSession, actorId) shouldBe LivePreviewAuthResult.Unauthenticated

        every { userRepo.findById(actorId) } returns user(isActive = false, isAdmin = false)
        port.authorize(workspaceId, siteId, pageId, validSession, actorId) shouldBe LivePreviewAuthResult.Unauthenticated

        every { userRepo.findById(actorId) } returns user(isActive = true, isAdmin = false)
        every { wsRepo.findById(workspaceId) } returns null
        port.authorize(workspaceId, siteId, pageId, validSession, actorId) shouldBe LivePreviewAuthResult.NotVisible

        every { wsRepo.findById(workspaceId) } returns workspace(isActive = false)
        port.authorize(workspaceId, siteId, pageId, validSession, actorId) shouldBe LivePreviewAuthResult.NotVisible

        every { wsRepo.findById(workspaceId) } returns workspace(isActive = true)
        every { wsRepo.membershipsOf(actorId) } returns emptyList()
        port.authorize(workspaceId, siteId, pageId, validSession, actorId) shouldBe LivePreviewAuthResult.NotVisible

        every { wsRepo.membershipsOf(actorId) } returns listOf(membership(WorkspaceRole.VIEWER))
        port.authorize(workspaceId, siteId, pageId, validSession, actorId) shouldBe LivePreviewAuthResult.RoleDenied
    }

    @Test
    fun `logout cutoff invalidates original session without login resurrection while fresh post-logout session succeeds`() {
        every { userRepo.findById(actorId) } returns user(isActive = true, isAdmin = false)
        every { wsRepo.findById(workspaceId) } returns workspace(isActive = true)
        every { wsRepo.membershipsOf(actorId) } returns listOf(membership(WorkspaceRole.AUTHOR))
        val port = createPort()

        // Session 1 opened at t = nowSec (100), both REST and UI channels preserved.
        val sess1Rest = bindSession(channel = PagesChannel.REST, mfaAtSec = nowSec, jwtIatSec = nowSec)
        val admitted1 = port.authorize(workspaceId, siteId, pageId, sess1Rest, actorId) as LivePreviewAuthResult.Admitted
        admitted1.channel shouldBe PagesChannel.REST
        admitted1.sessionExpiresAtEpochSeconds shouldBe (nowSec + 3600L)

        // Workspace-switch re-stamped iat (nowSec + 25) keeps original mfa_at (nowSec), so sessionAuthAtSec == nowSec.
        val switchedSess1 = bindSession(channel = PagesChannel.UI, mfaAtSec = nowSec, jwtIatSec = nowSec + 25L)

        // Keyless auth.logout at t = nowSec + 10 invalidates both original sess1 and workspace-switched sess1.
        jdbc.update(
            "INSERT INTO audit_log(event, user_id, key_id, timestamp) VALUES ('auth.logout', ?, NULL, ?)",
            actorId,
            Timestamp.from(Instant.ofEpochSecond(nowSec + 10L)),
        )
        port.authorize(workspaceId, siteId, pageId, sess1Rest, actorId) shouldBe LivePreviewAuthResult.Unauthenticated
        port.authorize(workspaceId, siteId, pageId, switchedSess1, actorId) shouldBe LivePreviewAuthResult.Unauthenticated

        // A later login at t = nowSec + 20 NEVER resurrects sess1!
        jdbc.update(
            "INSERT INTO audit_log(event, user_id, key_id, timestamp) VALUES ('auth.login.success', ?, NULL, ?)",
            actorId,
            Timestamp.from(Instant.ofEpochSecond(nowSec + 20L)),
        )
        port.authorize(workspaceId, siteId, pageId, sess1Rest, actorId) shouldBe LivePreviewAuthResult.Unauthenticated
        port.authorize(workspaceId, siteId, pageId, switchedSess1, actorId) shouldBe LivePreviewAuthResult.Unauthenticated

        // Fresh post-logout session issued in a strictly later whole second (nowSec + 20 > nowSec + 10) succeeds cleanly!
        currentMillis = (nowSec + 25L) * 1_000L
        val freshSess2 = bindSession(channel = PagesChannel.UI, mfaAtSec = nowSec + 20L, jwtIatSec = nowSec + 20L)
        val admitted2 = port.authorize(workspaceId, siteId, pageId, freshSess2, actorId) as LivePreviewAuthResult.Admitted
        admitted2.channel shouldBe PagesChannel.UI

        // MFA factor reset (epoch bumped from 1 to 2) immediately invalidates freshSess2.
        every { mfaRepo.readLiveSessionAuthority(actorId, signIn, any(), any()) } returns
            LiveSessionAuthority(
                userId = actorId,
                isActive = true,
                isAdmin = false,
                kind = UserKind.HUMAN,
                factorStatus = MfaFactorStatus.ACTIVE,
                factorEpoch = 2,
                holdsDirectoryLogin = true,
                holdsSignIn = true,
            )
        port.authorize(workspaceId, siteId, pageId, freshSess2, actorId) shouldBe LivePreviewAuthResult.Unauthenticated

        // Session expiry deadline invalidates session immediately.
        every { mfaRepo.readLiveSessionAuthority(actorId, signIn, any(), any()) } returns
            LiveSessionAuthority(
                userId = actorId,
                isActive = true,
                isAdmin = false,
                kind = UserKind.HUMAN,
                factorStatus = MfaFactorStatus.ACTIVE,
                factorEpoch = 1,
                holdsDirectoryLogin = true,
                holdsSignIn = true,
            )
        currentMillis = (nowSec + 3601L) * 1_000L
        port.authorize(workspaceId, siteId, pageId, freshSess2, actorId) shouldBe LivePreviewAuthResult.Unauthenticated
    }

    @Test
    @Suppress("LongMethod")
    fun `OIDC provider pin revocation and compiled scope grants enforce logical site, current incarnations, and working mappings`() {
        every { userRepo.findById(actorId) } returns user(isActive = true, isAdmin = false)
        every { wsRepo.findById(workspaceId) } returns workspace(isActive = true)
        every { wsRepo.membershipsOf(actorId) } returns listOf(membership(WorkspaceRole.AUTHOR))
        val provId = UUID.randomUUID()
        val activeRow = mockk<AuthProviderRow>()
        every { activeRow.isUsableForSystem(any()) } returns true
        every { activeRow.revision } returns 3L
        every { providerRepo.findProviderById(provId) } returns activeRow

        val port = createPort()
        val oidcSess = bindSession(loginMethod = LoginMethod.OIDC, providerPin = ProviderPin(provId, 3L))
        (port.authorize(workspaceId, siteId, pageId, oidcSess, actorId) is LivePreviewAuthResult.Admitted) shouldBe true

        // Provider revision bump refuses OIDC preview session.
        every { activeRow.revision } returns 4L
        port.authorize(workspaceId, siteId, pageId, oidcSess, actorId) shouldBe LivePreviewAuthResult.Unauthenticated
        every { activeRow.revision } returns 3L

        // Compiled scope checks: mismatched sibling siteId refused with NotVisible.
        val titleField = PagesField("title", "Title", PagesType.STRING, nullable = false)
        val pipeDesc =
            PipelineBindingDescriptor(
                id = "p1",
                pipelinePin = DesignPin("pipeline", "analytics/feed", 1, true, "p".repeat(64)),
                shapePin = DesignPin("shape", "Article", 1, true, shapeHash),
                publicFields = listOf(titleField),
                displayedFieldIds = listOf("title"),
                slugFieldIds = emptyList(),
                fields = mapOf("title" to "title"),
                inputs = emptyMap(),
                many = true,
                required = false,
                paging = null,
            )
        val recDesc =
            RecordBindingDescriptor(
                id = "r1",
                recordType = "article",
                shapePin = DesignPin("shape", "Article", 1, true, shapeHash),
                publicFields = listOf(titleField),
                many = true,
                required = true,
                pageSize = 10,
                slugParameter = null,
            )
        val scope = PreviewCompiledScope("preview-site", listOf(pipeDesc), listOf(recDesc))

        seedPipelineAndRecordGrants()
        every { dsRegistry.checkCertifiedSources(workspaceId, any()) } returns
            ScopedCertificationBatchResult.Resolved(
                mapOf(ExpectedDatasourceIncarnation("crm", dsIncarnation) to ScopedCertificationStatus.CERTIFIED),
            )

        // Mismatched sibling siteId -> NotVisible.
        port.authorizeForCompiledScope(
            workspaceId,
            siblingSiteId,
            pageId,
            1,
            "b".repeat(64),
            oidcSess,
            actorId,
            PreviewRecordsMode.PUBLISHED,
            scope,
        ) shouldBe LivePreviewAuthResult.NotVisible

        // Published mode succeeds WITHOUT site_editor_shapes and WITHOUT CONTENT_READ.
        PermissionResolverInstallation(PreviewOnlyResolver()).use {
            val pubAdmitted =
                port.authorizeForCompiledScope(
                    workspaceId,
                    siteId,
                    pageId,
                    1,
                    "b".repeat(64),
                    oidcSess,
                    actorId,
                    PreviewRecordsMode.PUBLISHED,
                    scope,
                )
            (pubAdmitted is LivePreviewAuthResult.Admitted) shouldBe true

            // Working mode without CONTENT_READ -> RoleDenied.
            port.authorizeForCompiledScope(
                workspaceId,
                siteId,
                pageId,
                1,
                "b".repeat(64),
                oidcSess,
                actorId,
                PreviewRecordsMode.WORKING,
                scope,
            ) shouldBe LivePreviewAuthResult.RoleDenied
        }

        // With CONTENT_READ + sibling-only editor mapping -> NotVisible.
        jdbc.update(
            "INSERT INTO site_editor_shapes(workspace_id, site_id, editor_type, shape_id, shape_version) VALUES (?, ?, 'article', ?, 1)",
            workspaceId,
            siblingSiteId,
            shapeId,
        )
        port.authorizeForCompiledScope(
            workspaceId,
            siteId,
            pageId,
            1,
            "b".repeat(64),
            oidcSess,
            actorId,
            PreviewRecordsMode.WORKING,
            scope,
        ) shouldBe LivePreviewAuthResult.NotVisible

        // Add exact site mapping -> Working succeeds!
        jdbc.update(
            "INSERT INTO site_editor_shapes(workspace_id, site_id, editor_type, shape_id, shape_version) VALUES (?, ?, 'article', ?, 1)",
            workspaceId,
            siteId,
            shapeId,
        )
        (
            port.authorizeForCompiledScope(
                workspaceId,
                siteId,
                pageId,
                1,
                "b".repeat(64),
                oidcSess,
                actorId,
                PreviewRecordsMode.WORKING,
                scope,
            ) is LivePreviewAuthResult.Admitted
        ) shouldBe true

        // Same-name datasource replacement (SOURCE_STALE) -> NotVisible!
        every { dsRegistry.checkCertifiedSources(workspaceId, any()) } returns
            ScopedCertificationBatchResult.Resolved(
                mapOf(ExpectedDatasourceIncarnation("crm", dsIncarnation) to ScopedCertificationStatus.SOURCE_STALE),
            )
        port.authorizeForCompiledScope(
            workspaceId,
            siteId,
            pageId,
            1,
            "b".repeat(64),
            oidcSess,
            actorId,
            PreviewRecordsMode.PUBLISHED,
            scope,
        ) shouldBe LivePreviewAuthResult.NotVisible

        // Live working preview grant + mapping callback tracks DB state.
        val workScope =
            WorkingPreviewScope(workspaceId, siteId, "article", RecordShapePin(shapeId, 1, "Article", shapeHash), listOf("title"))
        port.checkWorkingPreviewGrantAndMapping(workspaceId, siteId, workScope) shouldBe true
        jdbc.update("DELETE FROM site_editor_shapes WHERE workspace_id = ? AND site_id = ?", workspaceId, siteId)
        port.checkWorkingPreviewGrantAndMapping(workspaceId, siteId, workScope) shouldBe false
    }

    @Test
    fun `a preview ends with the server-side sign-in of its session`() {
        every { userRepo.findById(actorId) } returns user(isActive = true, isAdmin = false)
        every { wsRepo.findById(workspaceId) } returns workspace(isActive = true)
        every { wsRepo.membershipsOf(actorId) } returns listOf(membership(WorkspaceRole.AUTHOR))
        val port = createPort()
        val session = bindSession()
        port.authorize(workspaceId, siteId, pageId, session, actorId).shouldBeInstanceOf<LivePreviewAuthResult.Admitted>()

        val live = requireNotNull(mfaRepo.readLiveSessionAuthority(actorId, signIn, 1, null))
        every { mfaRepo.readLiveSessionAuthority(actorId, signIn, 1, null) } returns live.copy(holdsSignIn = false)
        port.authorize(workspaceId, siteId, pageId, session, actorId) shouldBe LivePreviewAuthResult.Unauthenticated
    }

    @Test
    fun `resolveWorkingPrincipal preserves session claims and super admin implicit access`() {
        val lookup = WorkingEditorMappingLookup { _, _, _ -> true }
        val port = createPort(lookup)
        val sess = bindSession()
        every { userRepo.findById(actorId) } returns user(isActive = true, isAdmin = true)
        every { wsRepo.findById(workspaceId) } returns workspace(isActive = true)
        every { wsRepo.membershipsOf(actorId) } returns emptyList()

        val superAdmitted = port.authorize(workspaceId, siteId, pageId, sess, actorId) as LivePreviewAuthResult.Admitted
        superAdmitted.canReadDrafts shouldBe true

        val principal = port.resolveWorkingPrincipal(workspaceId, actorId, sess)
        principal shouldNotBe null
        principal?.workspace?.superAdmin shouldBe true
        principal?.workspace?.implicit shouldBe true
        principal?.mfaEpoch shouldBe 1
        principal?.ceremonyId shouldBe signIn
        principal?.sessionExpiresAtMillis shouldBe ((nowSec + 3600L) * 1_000L)

        // Missing/unsigned sessionId returns null.
        port.resolveWorkingPrincipal(workspaceId, actorId, "bad") shouldBe null

        every { userRepo.findById(actorId) } returns user(isActive = true, isAdmin = false)
        port.resolveWorkingPrincipal(workspaceId, actorId, sess) shouldBe null

        every { wsRepo.membershipsOf(actorId) } returns listOf(membership(WorkspaceRole.AUTHOR))
        port.resolveWorkingPrincipal(workspaceId, actorId, sess)?.workspace?.role shouldBe WorkspaceRole.AUTHOR
    }

    private fun createPort(lookup: WorkingEditorMappingLookup = JdbcWorkingEditorMappingLookup(jdbc)): SessionLivePreviewAuthorizationPort =
        SessionLivePreviewAuthorizationPort(
            userRepository = userRepo,
            workspaceRepository = wsRepo,
            jdbc = jdbc,
            mfaRepository = mfaRepo,
            jwtService = jwtService,
            providerRepository = providerRepo,
            datasourceRegistry = dsRegistry,
            authoringEnabled = true,
            editorMappingLookup = lookup,
            clock = testClock,
        )

    private fun bindSession(
        channel: PagesChannel = PagesChannel.UI,
        loginMethod: LoginMethod = LoginMethod.PWD,
        mfaEpoch: Int = 1,
        mfaAtSec: Long = nowSec,
        jwtIatSec: Long = nowSec,
        expMillis: Long = (nowSec + 3600L) * 1_000L,
        providerPin: ProviderPin? = null,
    ): String =
        PreviewSessionBinding.encode(
            PreviewSessionClaims(
                actorId = actorId,
                workspaceId = workspaceId,
                channel = channel,
                loginMethod = loginMethod,
                mfaEpoch = mfaEpoch,
                mfaAtSec = mfaAtSec,
                jwtIatSec = jwtIatSec,
                sessionAuthAtSec = minOf(jwtIatSec, mfaAtSec),
                sessionExpiresAtMillis = expMillis,
                providerPin = providerPin,
                ceremonyId = signIn,
            ),
            subkey,
        )

    private fun seedPipelineAndRecordGrants() {
        jdbc.update(
            "INSERT INTO site_exposure_grants(workspace_id, site_id, grant_id, sources_json, binding_id, shape_id, shape_version, " +
                "fields_json, pipeline_pin_json, predicate_json, audience, enabled, revision) " +
                "VALUES (?, ?, ?, ?::jsonb, NULL, ?, 1, '[\"title\"]'::jsonb, ?::jsonb, '\"all\"'::jsonb, 'public', true, 1)",
            workspaceId,
            siteId,
            UUID.randomUUID(),
            """{"crm":"$dsIncarnation"}""",
            shapeId,
            """{"family":"pipeline","name":"analytics/feed","version":1}""",
        )
        jdbc.update(
            "INSERT INTO site_exposure_grants(workspace_id, site_id, grant_id, sources_json, binding_id, shape_id, shape_version, " +
                "fields_json, pipeline_pin_json, predicate_json, audience, enabled, revision) " +
                "VALUES (?, ?, ?, ?::jsonb, ?, ?, 1, '[\"title\"]'::jsonb, NULL, ?::jsonb, 'public', true, 1)",
            workspaceId,
            siteId,
            UUID.randomUUID(),
            """{"type":"article"}""",
            bindingId,
            shapeId,
            """{"predicate":"published_records","record_type":"article"}""",
        )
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
