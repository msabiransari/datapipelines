package co.datapipelines.web.ui

import co.datapipelines.auth.AuditEventSink
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineRecord
import co.datapipelines.pipeline.PipelineReleaseService
import co.datapipelines.pipeline.PipelineRestoreResult
import co.datapipelines.pipeline.PipelineService
import co.datapipelines.pipeline.PipelineVersionDetail
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.release.ReleasePlanRequest
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpSession
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.time.Instant
import java.util.UUID

/**
 * The lifecycle dialog POSTs' HTTP contract (ui-screens §4.3d, 102), through MockMvc with the
 * session principal the house partial tests use — the delivery shapes are the whole subject:
 *
 * - happy ⇒ `HX-Redirect` (the workspace reloads; the layout's flash bin renders the toast —
 *   #401 removed the explorer legs, and with them the Shape A re-render and its
 *   `HX-Trigger: lifecycle-changed` payload; #407's cascade names are held ONCE in the
 *   actor's session and asserted here on the session, the markup's render suite);
 * - refusal ⇒ Shape C through [UiExceptionHandler]: the REAL 4xx the catalog assigns, the
 *   `HX-Retarget`/`HX-Reswap` pair, and the §13 code in the toast body;
 * - entity purge ⇒ `HX-Redirect` (the tree must lose the leaf);
 * - typed-confirm mismatch ⇒ 400 with `pipeline.version.confirm_mismatch` and the service
 *   NEVER CALLED — a recording verification, not a strict mock (the MISTAKES entry: a strict
 *   mock makes a missing call unobservable by inverting the double).
 */
class PipelineLifecycleDialogControllerTest {
    private val pipelines = mockk<PipelineService>()
    private val dialogs = mockk<PipelineLifecycleDialogModel>()
    private val audit = RecordingAudit()
    private val releaseFlash = ReleaseFlash()
    private val previews = mockk<ReleasePreviews>(relaxed = true)

    private lateinit var mvc: MockMvc

    @BeforeEach
    fun authenticate() {
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken(
                AuthenticatedPrincipal(
                    userId = USER,
                    email = "probe@test",
                    displayName = "Probe",
                    authMethod = AuthMethod.OIDC,
                    workspace = WorkspaceContext(WORKSPACE, "probe"),
                ),
                null,
                emptyList(),
            )
        mvc =
            MockMvcBuilders
                .standaloneSetup(PipelineLifecycleDialogController(pipelines, dialogs, audit, releaseFlash, previews))
                .setControllerAdvice(UiExceptionHandler())
                .build()
    }

    @AfterEach
    fun clear() {
        SecurityContextHolder.clearContext()
    }

    @Test
    fun `release - the editor surface answers HX-Redirect, and a release that cascaded nothing holds no names`() {
        every { pipelines.findDraft(WORKSPACE, any(), PIPELINE) } returns draftDetail() andThen null
        every { pipelines.release(WORKSPACE, PIPELINE, "h3", USER, null, false, PLAN) } returns
            PipelineReleaseService.Released(record(currentVersion = 3), draftDetail().copy(status = PipelineVersionStatus.RELEASED), "{}")
        val session = MockHttpSession()

        mvc
            .perform(
                post("/partials/pipelines/$PIPELINE/lifecycle/release")
                    .session(session)
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .param("bodyHash", "h3")
                    .param("tree_hash", TREE_HASH)
                    .param("include_dependencies", "n1")
                    .param("include_dependencies", "n2")
                    .header("HX-Request", "true"),
            ).andExpect(header().string("HX-Redirect", "/pipelines/$PIPELINE?ok=released"))

        // #407: no cascade — the flash stays the layout's generic sentence, nothing is held.
        session.getAttribute(ReleaseFlash.SESSION_KEY) shouldBe null
    }

    @Test
    fun `release - 142 - the editor surface names the cascade in its flash code`() {
        every { pipelines.findDraft(WORKSPACE, any(), PIPELINE) } returns draftDetail() andThen null
        every { pipelines.release(WORKSPACE, PIPELINE, "h3", USER, null, false, PLAN) } returns
            PipelineReleaseService.Released(
                record(currentVersion = 3),
                draftDetail().copy(status = PipelineVersionStatus.RELEASED),
                "{}",
                templatesReleased = listOf(co.datapipelines.pipeline.TemplateRef("test/a.sql", 2)),
            )
        val session = MockHttpSession()

        mvc
            .perform(
                post("/partials/pipelines/$PIPELINE/lifecycle/release")
                    .session(session)
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .param("bodyHash", "h3")
                    .param("tree_hash", TREE_HASH)
                    .param("include_dependencies", "n1")
                    .param("include_dependencies", "n2")
                    .header("HX-Request", "true"),
            ).andExpect(header().string("HX-Redirect", "/pipelines/$PIPELINE?ok=released_with_templates"))

        // #407 — the names are held ONCE for this actor's session, derived from the release's
        // own list; ReleaseFlashAdvice renders them on the next GET of THIS pipeline that
        // carries ok=released_with_templates (ReleaseFlashTest covers the consume, the
        // browser walk the rendered toast). Nothing travels in the redirect URL.
        val held = session.getAttribute(ReleaseFlash.SESSION_KEY) as ReleaseFlash.Held
        held.pipelineId shouldBe PIPELINE
        held.actorId shouldBe USER
        held.templates shouldBe listOf("test/a.sql@2")
    }

    @Test
    fun `release - 416 - a stale dialog hash reaches the service as posted, never the fresh draft's, and answers 409`() {
        // The draft is at h3 NOW; the dialog that was submitted read h2 earlier.
        every { pipelines.findDraft(WORKSPACE, any(), PIPELINE) } returns draftDetail()
        every { pipelines.release(WORKSPACE, PIPELINE, "h2-stale", USER, null, false, PLAN) } throws
            DatapipelinesException(
                code = PipelineErrorCodes.Versioning.VERSION_CONFLICT,
                message = "The draft changed since you loaded it.",
                details = mapOf("current_body_hash" to "h3"),
            )

        val response =
            mvc
                .perform(
                    post("/partials/pipelines/$PIPELINE/lifecycle/release")
                        .session(MockHttpSession())
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("bodyHash", "h2-stale")
                        .param("tree_hash", TREE_HASH)
                        .param("include_dependencies", "n1")
                        .param("include_dependencies", "n2")
                        .header("HX-Request", "true"),
                ).andExpect(status().isConflict)
                .andExpect(header().string("HX-Retarget", "#toast"))
                .andReturn()
                .response.contentAsString

        response shouldContain "pipeline.version.conflict"
        verify(exactly = 1) { pipelines.release(WORKSPACE, PIPELINE, "h2-stale", USER, null, false, PLAN) }
        verify(exactly = 0) { pipelines.release(any(), any(), "h3", any(), any(), any(), any()) }
        audit.events shouldBe emptyList()
    }

    @Test
    fun `release - 876 - the bare cascade alias without the plan's tree_hash is plan_required 428 and nothing is released`() {
        every { pipelines.findDraft(WORKSPACE, any(), PIPELINE) } returns draftDetail()

        val response =
            mvc
                .perform(
                    post("/partials/pipelines/$PIPELINE/lifecycle/release")
                        .session(MockHttpSession())
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("bodyHash", "h3")
                        .param("releasePinnedTemplates", "true")
                        .header("HX-Request", "true"),
                ).andExpect(status().`is`(428))
                .andReturn()
                .response.contentAsString

        response shouldContain "pipeline.release.plan_required"
        verify(exactly = 0) { pipelines.release(any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `release - 416 - a missing hash is a 400 at binding and neither the draft read nor the service runs`() {
        mvc
            .perform(
                post("/partials/pipelines/$PIPELINE/lifecycle/release")
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .header("HX-Request", "true"),
            ).andExpect(status().isBadRequest)

        verify(exactly = 0) { pipelines.findDraft(any(), any(), any()) }
        verify(exactly = 0) { pipelines.release(any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `release - 416 - a hostile hash value reaches the service verbatim and is the conflict, never a 500`() {
        val hostile = "'\"; DROP TABLE pipeline_version; --<script>" + "x".repeat(5000)
        every { pipelines.findDraft(WORKSPACE, any(), PIPELINE) } returns draftDetail()
        every { pipelines.release(WORKSPACE, PIPELINE, hostile, USER, null, false, PLAN) } throws
            DatapipelinesException(
                code = PipelineErrorCodes.Versioning.VERSION_CONFLICT,
                message = "The draft changed since you loaded it.",
            )

        val response =
            mvc
                .perform(
                    post("/partials/pipelines/$PIPELINE/lifecycle/release")
                        .session(MockHttpSession())
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("bodyHash", hostile)
                        .param("tree_hash", TREE_HASH)
                        .param("include_dependencies", "n1")
                        .param("include_dependencies", "n2")
                        .header("HX-Request", "true"),
                ).andExpect(status().isConflict)
                .andReturn()
                .response.contentAsString

        response shouldContain "pipeline.version.conflict"
    }

    @Test
    fun `release - 416 - the no-draft refusal is kept and the posted hash releases nothing`() {
        every { pipelines.findDraft(WORKSPACE, any(), PIPELINE) } returns null

        val response =
            mvc
                .perform(
                    post("/partials/pipelines/$PIPELINE/lifecycle/release")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("bodyHash", "h3")
                        .param("tree_hash", TREE_HASH)
                        .param("include_dependencies", "n1")
                        .param("include_dependencies", "n2")
                        .header("HX-Request", "true"),
                ).andExpect(status().is4xxClientError)
                .andReturn()
                .response.contentAsString

        response shouldContain PipelineErrorCodes.Versioning.NOT_DRAFT
        verify(exactly = 0) { pipelines.release(any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `discard - a refusal is Shape C with the REAL status and the §13 code in the toast`() {
        every {
            pipelines.discardVersion(WORKSPACE, PIPELINE, 1, USER)
        } throws
            DatapipelinesException(
                code = PipelineErrorCodes.Versioning.PINNED,
                message = "Version 1 of 'probe' is pinned by 1 live pipeline version(s).",
                details = mapOf("pinned_by" to listOf(mapOf("pipeline" to "nyc/rollup"))),
            )

        val response =
            mvc
                .perform(
                    post("/partials/pipelines/$PIPELINE/lifecycle/discard")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("version", "1")
                        .header("HX-Request", "true"),
                ).andExpect(status().isConflict)
                .andExpect(header().string("HX-Retarget", "#toast"))
                .andExpect(header().string("HX-Reswap", "beforeend"))
                .andReturn()
                .response.contentAsString

        response shouldContain "pipeline.version.pinned"
        // The toast body carries the code + correlation line, and never the button.
        response shouldContain "correlation"
    }

    @Test
    fun `a late hidden page pin blocks every destructive submit with no audit or address disclosure`() {
        val failure =
            DatapipelinesException(
                PipelineErrorCodes.Versioning.PINNED,
                "Version 1 of 'nyc/mobility/probe' is pinned by a protected reference.",
                mapOf("pipeline_id" to PIPELINE.toString(), "version" to 1, "pinned_by" to emptyList<String>()),
            )
        every { pipelines.findRecord(WORKSPACE, any(), PIPELINE) } returns record(currentVersion = null)
        every { pipelines.discardVersion(WORKSPACE, PIPELINE, 1, USER) } throws failure
        every { pipelines.purgeVersion(WORKSPACE, PIPELINE, 1) } throws failure
        every { pipelines.purgeEntity(WORKSPACE, PIPELINE, includeExclusiveDraftTemplates = false) } throws failure
        for (action in listOf("discard", "purge", "purge-entity")) {
            val form =
                post("/partials/pipelines/$PIPELINE/lifecycle/$action")
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .header("HX-Request", "true")
            if (action != "purge-entity") form.param("version", "1")
            if (action == "purge") form.param("confirm", "v1")
            if (action == "purge-entity") form.param("confirm", "nyc/mobility/probe")
            val body =
                mvc
                    .perform(form)
                    .andExpect(status().isConflict)
                    .andReturn()
                    .response.contentAsString
            body shouldContain "pipeline.version.pinned"
            body.contains("referencing_pages") shouldBe false
            body.contains("page_id") shouldBe false
        }
        verify(exactly = 1) { pipelines.discardVersion(WORKSPACE, PIPELINE, 1, USER) }
        verify(exactly = 1) { pipelines.purgeVersion(WORKSPACE, PIPELINE, 1) }
        verify(exactly = 1) { pipelines.purgeEntity(WORKSPACE, PIPELINE, includeExclusiveDraftTemplates = false) }
        audit.events shouldBe emptyList()
    }

    @Test
    fun `purge - a typed-confirm mismatch is a 400 confirm_mismatch and the service was never called`() {
        val response =
            mvc
                .perform(
                    post("/partials/pipelines/$PIPELINE/lifecycle/purge")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("version", "4")
                        .param("confirm", "v3")
                        .header("HX-Request", "true"),
                ).andExpect(status().isBadRequest)
                .andExpect(header().string("HX-Retarget", "#toast"))
                .andReturn()
                .response.contentAsString

        response shouldContain "pipeline.version.confirm_mismatch"
        // The recording check the MISTAKES entry demands: the guard ran BEFORE the service,
        // so a mismatch must leave the service untouched.
        verify(exactly = 0) { pipelines.purgeVersion(any(), any(), any()) }
    }

    @Test
    fun `462 direct purge POST rechecks the service refusal and emits no success audit`() {
        every { pipelines.purgeVersion(WORKSPACE, PIPELINE, 4) } throws
            DatapipelinesException(
                PipelineErrorCodes.Versioning.PINNED,
                "Version 4 is pinned by a pipeline; discard or repoint it first.",
                mapOf("pinned_by" to listOf(mapOf("pipeline" to "test/new_parent", "version" to 1, "node" to "child"))),
            )
        val body =
            mvc
                .perform(
                    post("/partials/pipelines/$PIPELINE/lifecycle/purge")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("version", "4")
                        .param("confirm", "v4")
                        .header("HX-Request", "true"),
                ).andExpect(status().isConflict)
                .andReturn()
                .response.contentAsString
        body shouldContain "pipeline.version.pinned"
        verify(exactly = 1) { pipelines.purgeVersion(WORKSPACE, PIPELINE, 4) }
        audit.events shouldBe emptyList()
    }

    @Test
    fun `purge from the editor - the draft outcome redirects to the canonical workspace with its flash`() {
        // #348 merge follow-up: `/pipelines/{id}/editor` is a compatibility redirect that forwards only
        // `version` and `tab`, so an `ok` sent there was dropped and the toast never rendered.
        every { pipelines.purgeVersion(WORKSPACE, PIPELINE, 4) } returns
            PipelineReleaseService.Purged.Version(executionsDeleted = 0, record = record(currentVersion = 3))

        mvc
            .perform(
                post("/partials/pipelines/$PIPELINE/lifecycle/purge")
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .param("version", "4")
                    .param("confirm", "v4")
                    .header("HX-Request", "true"),
            ).andExpect(header().string("HX-Redirect", "/pipelines/$PIPELINE?ok=draft_purged"))
    }

    @Test
    fun `purge - the entity outcome answers HX-Redirect so the tree loses the leaf`() {
        every { pipelines.purgeVersion(WORKSPACE, PIPELINE, 4) } returns
            PipelineReleaseService.Purged.Entity(executionsDeleted = 2)

        mvc
            .perform(
                post("/partials/pipelines/$PIPELINE/lifecycle/purge")
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .param("version", "4")
                    .param("confirm", "v4")
                    .header("HX-Request", "true"),
            ).andExpect(header().string("HX-Redirect", "/pipelines?ok=entity_purged"))

        audit.events.shouldBe(listOf("pipeline.version.purged"))
    }

    @Test
    fun `purge entity - the offer flag rides the form, the confirm names the pipeline`() {
        every { pipelines.findRecord(WORKSPACE, any(), PIPELINE) } returns record(currentVersion = null)
        every { pipelines.purgeEntity(WORKSPACE, PIPELINE, includeExclusiveDraftTemplates = true) } returns
            PipelineService.EntityPurgeResult(1, listOf("test/only_here.sql"), true)

        mvc
            .perform(
                post("/partials/pipelines/$PIPELINE/lifecycle/purge-entity")
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .param("include_exclusive", "true")
                    .param("confirm", "nyc/mobility/probe")
                    .header("HX-Request", "true"),
            ).andExpect(header().string("HX-Redirect", "/pipelines?ok=entity_purged"))

        audit.events.shouldBe(listOf("pipeline.purged"))
    }

    @Test
    fun `purge entity - a confirm that names anything else never reaches the service`() {
        every { pipelines.findRecord(WORKSPACE, any(), PIPELINE) } returns record(currentVersion = null)
        mvc
            .perform(
                post("/partials/pipelines/$PIPELINE/lifecycle/purge-entity")
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .param("confirm", "some/other_name")
                    .header("HX-Request", "true"),
            ).andExpect(status().isBadRequest)

        verify(exactly = 0) { pipelines.purgeEntity(any(), any(), any()) }
    }

    /**
     * #471 — the dialog only PREVIEWS the pins; the control is the POST's own guard. A pin
     * saved after the dialog opened reaches the service, which refuses
     * `pipeline.version.pinned` as the 409 toast, and no success audit is emitted.
     */
    @Test
    fun `purge entity - the service's pinned refusal surfaces as the 409 envelope and no success audit (#471)`() {
        every { pipelines.findRecord(WORKSPACE, any(), PIPELINE) } returns record(currentVersion = null)
        every { pipelines.purgeEntity(WORKSPACE, PIPELINE, includeExclusiveDraftTemplates = false) } throws
            DatapipelinesException(
                PipelineErrorCodes.Versioning.PINNED,
                "Version 1 of 'nyc/mobility/probe' is pinned by 1 live pipeline version(s) and 1 dashboard version(s).",
                mapOf(
                    "pinned_by" to listOf(mapOf("pipeline" to "test/parent", "version" to 2, "node" to "child")),
                    "referencing_dashboards" to listOf(mapOf("dashboard" to "test/board", "version" to 1, "status" to "DRAFT")),
                ),
            )

        val body =
            mvc
                .perform(
                    post("/partials/pipelines/$PIPELINE/lifecycle/purge-entity")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("confirm", "nyc/mobility/probe")
                        .header("HX-Request", "true"),
                ).andExpect(status().isConflict)
                .andReturn()
                .response.contentAsString

        body shouldContain "pipeline.version.pinned"
        verify(exactly = 1) { pipelines.purgeEntity(WORKSPACE, PIPELINE, includeExclusiveDraftTemplates = false) }
        audit.events shouldBe emptyList()
    }

    @Test
    fun `site manage withdrawal between dialog GET and submit POST conceals site exposure grants on POST (#1354-r2_3)`() {
        val siteAuth = mockk<co.datapipelines.application.pages.EditorialSessionAuthority>()
        val controllerWithSiteAuth = PipelineLifecycleDialogController(pipelines, dialogs, audit, releaseFlash, previews, siteAuth)
        val mvcWithSiteAuth =
            MockMvcBuilders
                .standaloneSetup(controllerWithSiteAuth)
                .setControllerAdvice(UiExceptionHandler())
                .build()

        // GET dialog while site.manage is verified -> showSiteGrants = true passed to dialogs.purgeEntity
        every { siteAuth.hasVerifiedSiteManage(any(), WORKSPACE) } returns true
        every { dialogs.purgeEntity(WORKSPACE, PIPELINE, true) } returns mockk(relaxed = true)
        mvcWithSiteAuth
            .perform(
                org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                    .get("/partials/pipelines/$PIPELINE/lifecycle/purge-entity")
                    .header("HX-Request", "true"),
            ).andExpect(status().isOk)
        verify(exactly = 1) { dialogs.purgeEntity(WORKSPACE, PIPELINE, true) }

        // Withdraw site.manage BEFORE submit POST -> POST re-checks and passes showSiteGrants = false!
        every { siteAuth.hasVerifiedSiteManage(any(), WORKSPACE) } returns false
        every { pipelines.findRecord(WORKSPACE, any(), PIPELINE) } returns record(currentVersion = null)
        every { pipelines.purgeEntity(WORKSPACE, PIPELINE, false, false) } throws
            DatapipelinesException(
                PipelineErrorCodes.Versioning.PINNED,
                "Pipeline is pinned by a protected reference.",
                mapOf("pins_hidden" to true),
            )
        val postBody =
            mvcWithSiteAuth
                .perform(
                    post("/partials/pipelines/$PIPELINE/lifecycle/purge-entity")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("confirm", "nyc/mobility/probe")
                        .header("HX-Request", "true"),
                ).andExpect(status().isConflict)
                .andReturn()
                .response.contentAsString
        postBody shouldContain "pipeline.version.pinned"
        verify(exactly = 1) { pipelines.purgeEntity(WORKSPACE, PIPELINE, false, false) }
    }

    // ------------------------------------------------------------------ #395: the workspace's legs

    @Test
    fun `#395 - discard from the workspace answers HX-Redirect onto its Versions tab, after the same service call and audit`() {
        every { pipelines.discardVersion(WORKSPACE, PIPELINE, 1, USER) } returns
            PipelineService.DiscardResult(record(currentVersion = 1), record(currentVersion = 2), draftDetail())

        mvc
            .perform(
                post("/partials/pipelines/$PIPELINE/lifecycle/discard")
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .param("version", "1")
                    .header("HX-Request", "true"),
            ).andExpect(status().isOk)
            .andExpect(header().string("HX-Redirect", "/pipelines/$PIPELINE?tab=versions&ok=discarded"))
        verify(exactly = 1) { pipelines.discardVersion(WORKSPACE, PIPELINE, 1, USER) }
        audit.events shouldBe listOf("pipeline.version.discarded")
    }

    @Test
    fun `#395 - restore from the workspace answers HX-Redirect onto its Versions tab, auditing the pointer pair (#379)`() {
        every { pipelines.restoreVersion(WORKSPACE, PIPELINE, 1) } returns
            PipelineRestoreResult(record(currentVersion = 2), currentVersionBefore = 1)

        mvc
            .perform(
                post("/partials/pipelines/$PIPELINE/lifecycle/restore")
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .param("version", "1")
                    .header("HX-Request", "true"),
            ).andExpect(status().isOk)
            .andExpect(header().string("HX-Redirect", "/pipelines/$PIPELINE?tab=versions&ok=restored"))
        verify(exactly = 1) { pipelines.restoreVersion(WORKSPACE, PIPELINE, 1) }
        audit.events shouldBe listOf("pipeline.version.restored")
        audit.details.single()["current_version_before"] shouldBe 1
        audit.details.single()["current_version_after"] shouldBe 2
    }

    @Test
    fun `#395 - switch from the workspace answers HX-Redirect onto its Versions tab`() {
        every { pipelines.switchCurrent(WORKSPACE, PIPELINE, 1) } returns record(currentVersion = 1)

        mvc
            .perform(
                post("/partials/pipelines/$PIPELINE/lifecycle/switch")
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .param("version", "1")
                    .header("HX-Request", "true"),
            ).andExpect(header().string("HX-Redirect", "/pipelines/$PIPELINE?tab=versions&ok=switched"))
        verify(exactly = 1) { pipelines.switchCurrent(WORKSPACE, PIPELINE, 1) }
        // #401: the no-`from` POST is the SAME redirect now — the explorer Shape A leg is gone.
    }

    @Test
    fun `#395 - the switch dialog honours from=editor - the Versions tab's link always sent it`() {
        every { dialogs.switch(WORKSPACE, PIPELINE) } returns
            PipelineLifecycleDialogModel.SwitchDialog(
                id = PIPELINE,
                name = "test/pipeline",
                currentVersion = 2,
                options =
                    listOf(
                        PipelineLifecycleDialogModel.SwitchOption(1, PipelineVersionStatus.RELEASED, isCurrent = false, eligible = true),
                    ),
            )

        mvc
            .perform(
                org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                    .get("/partials/pipelines/$PIPELINE/lifecycle/switch")
                    .param("version", "1")
                    .param("from", "editor")
                    .header("HX-Request", "true"),
            ).andExpect(status().isOk)
            .andExpect(
                org.springframework.test.web.servlet.result.MockMvcResultMatchers
                    .model()
                    .attribute("from", "editor"),
            )

        // #401 — no `from` at all is the editor too: the explorer default is gone, and an
        // unknown `from` lands the editor shape rather than a 500.
        mvc
            .perform(
                org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                    .get("/partials/pipelines/$PIPELINE/lifecycle/switch")
                    .param("version", "1")
                    .param("from", "explorer")
                    .header("HX-Request", "true"),
            ).andExpect(status().isOk)
            .andExpect(
                org.springframework.test.web.servlet.result.MockMvcResultMatchers
                    .model()
                    .attribute("from", "editor"),
            )
    }

    // ------------------------------------------------------------------ fixtures

    private fun record(currentVersion: Int?) =
        PipelineRecord(
            id = PIPELINE,
            name = "nyc/mobility/probe",
            displayName = "probe",
            description = "",
            ownerId = USER,
            currentVersion = currentVersion,
            createdAt = Instant.parse("2026-09-08T10:00:00Z"),
            updatedAt = Instant.parse("2026-09-09T10:00:00Z"),
        )

    private fun draftDetail() =
        PipelineVersionDetail(
            pipelineId = PIPELINE,
            version = 3,
            status = PipelineVersionStatus.DRAFT,
            bodyHash = "h3",
            createdAt = Instant.parse("2026-09-08T10:00:00Z"),
            createdBy = USER,
        )

    /** The recording fake the MISTAKES entry asks for: effects asserted, absence observable. */
    internal class RecordingAudit : AuditEventSink {
        val events = mutableListOf<String>()
        val details = mutableListOf<Map<String, Any?>>()

        override fun log(
            event: String,
            userId: UUID?,
            keyId: String?,
            sourceIp: String?,
            userAgent: String?,
            details: Map<String, Any?>,
        ) {
            events.add(event)
            this.details.add(details)
        }
    }

    private companion object {
        val WORKSPACE: UUID = UUID.fromString("00000000-0000-0000-0000-000000000010")
        val PIPELINE: UUID = UUID.fromString("22222222-2222-2222-2222-222222222222")
        val USER: UUID = UUID.fromString("00000000-0000-0000-0000-000000000001")
        const val TREE_HASH = "v1:0123456789abcdef"
        val PLAN = ReleasePlanRequest(TREE_HASH, listOf("n1", "n2"))
    }
}
