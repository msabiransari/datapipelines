package co.datapipelines.web.ui

import co.datapipelines.pipeline.AuthoringGuard
import co.datapipelines.pipeline.ExclusiveDraftTemplates
import co.datapipelines.pipeline.PageBlockers
import co.datapipelines.pipeline.PageVersionPin
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelinePageReferences
import co.datapipelines.pipeline.PipelineRecord
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineService
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.PipelineVersionStatus.DISCARDED
import co.datapipelines.pipeline.PipelineVersionStatus.DRAFT
import co.datapipelines.pipeline.PipelineVersionStatus.RELEASED
import co.datapipelines.pipeline.TemplateVersionStatuses
import co.datapipelines.scheduler.TargetViewer
import co.datapipelines.templates.TemplateUsageService
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.anonymousActors
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/**
 * The dialog MODELS' guard arms (ui-screens §4.3d, 102) — the deterministic coverage the
 * controller suite's happy paths only touch through mocks: each wrong-shape target raises
 * its catalogued code, the purge-entity's refusal branches carry their own prose, and the
 * switch dialog's eligibility follows the posture flag (D63's own reader).
 */
class PipelineLifecycleDialogModelTest {
    private var references = PageBlockers()
    private val repository = mockk<PipelineRepository>()
    private val templates = mockk<TemplateVersionStatuses>()
    private val exclusive = mockk<ExclusiveDraftTemplates>()
    private val runStats = mockk<PipelineRunStats>()
    private val usage = mockk<TemplateUsageService>()
    private val schedules = mockk<co.datapipelines.scheduler.ScheduleService>()

    /** #320 — the dashboards that pin a version: none unless a case fills [pinnedByDashboards]; the port has no default. */
    private val pinnedByDashboards = mutableListOf<co.datapipelines.pipeline.DashboardPin>()
    private val dashboards =
        object : co.datapipelines.pipeline.PipelineVersionConsumers {
            override fun liveVersionPins(
                workspaceId: java.util.UUID,
                pipelineName: String,
                version: Int,
            ) = pinnedByDashboards.toList()

            override fun anyVersionPins(
                workspaceId: java.util.UUID,
                pipelineName: String,
            ) = pinnedByDashboards.toList()
        }

    /** #786 B.4 — the live API versions pinning a version: none unless a case fills [pinnedByApiVersions]. */
    private val pinnedByApiVersions = mutableListOf<co.datapipelines.pipeline.EndpointVersionPin>()
    private val endpointVersions =
        object : co.datapipelines.pipeline.EndpointVersionConsumers {
            override fun liveVersionPins(
                workspaceId: java.util.UUID,
                pipelineName: String,
                version: Int,
            ) = pinnedByApiVersions.filter { it.pipelineVersion == version }

            override fun anyVersionPins(
                workspaceId: java.util.UUID,
                pipelineName: String,
            ) = pinnedByApiVersions.toList()
        }

    /** #786 B.4 — the live schedules running a version: none unless a case fills [runBySchedules]. */
    private val runBySchedules = mutableListOf<co.datapipelines.pipeline.SchedulePin>()
    private val scheduleConsumers =
        object : co.datapipelines.pipeline.ScheduleConsumers {
            override fun liveVersionPins(
                workspaceId: java.util.UUID,
                pipelineName: String,
                version: Int,
            ) = runBySchedules.filter { it.pipelineVersion == version }

            override fun anyVersionPins(
                workspaceId: java.util.UUID,
                pipelineName: String,
            ) = runBySchedules.toList()

            override fun workspaceVersionPins(workspaceId: java.util.UUID) = error("the dialog asks one pipeline")
        }

    private val model =
        PipelineLifecycleDialogModel(
            repository,
            templates,
            exclusive,
            runStats,
            anonymousActors(),
            AuthoringGuard(enabled = true),
            usage,
            schedules = schedules,
            dashboards = dashboards,
            endpointVersions = endpointVersions,
            scheduleConsumers = scheduleConsumers,
            pages = PipelinePageReferences { _, _, _ -> references },
        )

    @Test
    fun `release - a missing pipeline is the catalogued not-found`() {
        every { repository.findById(any(), any()) } returns null
        val e = shouldThrow<DatapipelinesException> { model.release(WS, ID) }
        e.code shouldBe PipelineErrorCodes.Validation.PIPELINE_NOT_FOUND
    }

    @Test
    fun `release - hasChecks follows the draft body's checks key`() {
        every { repository.findById(any(), any()) } returns recordOf(current = 1)
        every { repository.findDraftDetail(any(), any()) } returns detail(status = DRAFT)
        every { templates.statusOf(any(), any(), any()) } returns RELEASED

        every { repository.findVersionBody(any(), any(), any()) } returns
            """{"name":"test/probe","display_name":"probe","description":"d","nodes":[],"checks":[""" +
            """{"id":"share_matches","name":"Share","datasource":"h2","sql":"SELECT 1","expected":{"kind":"value","value":1}}]}"""
        model.release(WS, ID).hasChecks shouldBe true

        every { repository.findVersionBody(any(), any(), any()) } returns
            """{"name":"test/probe","display_name":"probe","description":"d","nodes":[]}"""
        model.release(WS, ID).hasChecks shouldBe false

        // A body that does not parse is no checks AND no pins — the dialog opens and the
        // POST's re-validation is what answers for the malformed draft.
        every { repository.findVersionBody(any(), any(), any()) } returns "not json"
        model.release(WS, ID).hasChecks shouldBe false
    }

    /** A draft body pinning `t1@1` from two nodes and `t2@1` from a third. */
    private val twoTemplateBody =
        """{"name":"test/probe","display_name":"probe","description":"d","nodes":[""" +
            """{"id":"a","type":"DQL","source":"h2","template":{"id":"test/t1.sql","version":1},"depends_on":[]},""" +
            """{"id":"b","type":"DQL","source":"h2","template":{"id":"test/t1.sql","version":1},"depends_on":[]},""" +
            """{"id":"c","type":"DQL","source":"h2","template":{"id":"test/t2.sql","version":1},"depends_on":[]}]}"""

    private fun pin(
        pipelineId: UUID,
        version: Int = 1,
    ) = co.datapipelines.pipeline.TemplatePin(pipelineId, "test/other", version, DRAFT, "n", 1)

    @Test
    fun `release - 142 - a DRAFT pin is a cascade row with its other-pinner count, not a blocking one`() {
        every { repository.findById(any(), any()) } returns recordOf(current = 1)
        every { repository.findDraftDetail(any(), any()) } returns detail(status = DRAFT)
        every { repository.findVersionBody(any(), any(), any()) } returns twoTemplateBody
        every { templates.statusOf(any(), "test/t1.sql", 1) } returns DRAFT
        every { templates.statusOf(any(), "test/t2.sql", 1) } returns RELEASED
        val other = UUID.randomUUID()
        // t1@1's used-by: THIS pipeline (twice — two nodes) and one other pipeline (twice too).
        every { usage.usedBy(WS, any(), any(), "test/t1.sql", 1) } returns
            TemplateUsageService.UsedBy(
                "test/t1.sql",
                1,
                listOf(pin(ID), pin(ID), pin(other), pin(other)),
                pipelineCount = 2,
            )

        val dialog = model.release(WS, ID)

        // Two nodes, one pin: the list is per VERSION, and the shared pin counts one other pipeline.
        dialog.pins.map { it.label } shouldBe listOf("test/t1.sql@1", "test/t2.sql@1")
        dialog.draftPins.map { it.label } shouldBe listOf("test/t1.sql@1")
        dialog.draftPins.single().otherPinners shouldBe 1
        dialog.blockingPins shouldBe emptyList()
        // The RELEASED pin never asked the used-by service (no count to show).
        dialog.pins.last().otherPinners shouldBe 0
    }

    /**
     * 7e (transform-nodes design §8.2) — the dialog reads the SAME port the release warning does,
     * once for every pin: a pin the port marks carries its retired facts and reads needsReview; a
     * clean pin carries none; neither is a blocking pin (a warning, never a refusal).
     */
    @Test
    fun `release - 7e - the review port's citations land on their pin, which still does not block`() {
        val marks = mockk<co.datapipelines.pipeline.TemplateReviewMarks>()
        val withMarks =
            PipelineLifecycleDialogModel(
                repository,
                templates,
                exclusive,
                runStats,
                anonymousActors(),
                AuthoringGuard(enabled = true),
                usage,
                marks,
                schedules = schedules,
                dashboards = dashboards,
                endpointVersions = endpointVersions,
                scheduleConsumers = scheduleConsumers,
            )
        every { repository.findById(any(), any()) } returns recordOf(current = 1)
        every { repository.findDraftDetail(any(), any()) } returns detail(status = DRAFT)
        every { repository.findVersionBody(any(), any(), any()) } returns twoTemplateBody
        every { templates.statusOf(any(), any(), any()) } returns RELEASED
        val retired = co.datapipelines.pipeline.RetiredFactCitation("fact-old", "superseded", "fact-new")
        every { marks.retiredCitations(WS, any()) } returns
            mapOf(co.datapipelines.pipeline.TemplateRef("test/t2.sql", 1) to listOf(retired))

        val dialog = withMarks.release(WS, ID)

        dialog.needsReviewPins.map { it.label } shouldBe listOf("test/t2.sql@1")
        dialog.needsReviewPins.single().retiredFactsLabel shouldBe "fact-old — superseded by fact-new"
        dialog.pins.first().needsReview shouldBe false
        dialog.blockingPins shouldBe emptyList()
        io.mockk.verify(exactly = 1) { marks.retiredCitations(any(), any()) }
    }

    @Test
    fun `release - 142 - a MISSING or DISCARDED pin still blocks and offers no cascade`() {
        every { repository.findById(any(), any()) } returns recordOf(current = 1)
        every { repository.findDraftDetail(any(), any()) } returns detail(status = DRAFT)
        every { repository.findVersionBody(any(), any(), any()) } returns twoTemplateBody
        every { templates.statusOf(any(), "test/t1.sql", 1) } returns DRAFT
        every { templates.statusOf(any(), "test/t2.sql", 1) } returns null
        every { usage.usedBy(WS, any(), any(), "test/t1.sql", 1) } returns
            TemplateUsageService.UsedBy("test/t1.sql", 1, listOf(pin(ID)), pipelineCount = 1)

        val missing = model.release(WS, ID)
        missing.blockingPins.map { it.label } shouldBe listOf("test/t2.sql@1")
        missing.draftPins.map { it.label } shouldBe listOf("test/t1.sql@1")
        missing.draftPins.single().otherPinners shouldBe 0

        every { templates.statusOf(any(), "test/t2.sql", 1) } returns DISCARDED
        val discarded = model.release(WS, ID)
        discarded.blockingPins.map { it.statusLabel } shouldBe listOf("DISCARDED")
    }

    @Test
    fun `release - 142 - a used-by miss answers zero other pinners rather than refusing to open`() {
        every { repository.findById(any(), any()) } returns recordOf(current = 1)
        every { repository.findDraftDetail(any(), any()) } returns detail(status = DRAFT)
        every { repository.findVersionBody(any(), any(), any()) } returns twoTemplateBody
        every { templates.statusOf(any(), any(), any()) } returns DRAFT
        every { usage.usedBy(any(), any(), any(), any(), any()) } throws
            DatapipelinesException(PipelineErrorCodes.Template.NOT_FOUND, "gone", emptyMap())

        model.release(WS, ID).draftPins.map { it.otherPinners } shouldBe listOf(0, 0)
    }

    /**
     * 142 review — ONLY the disappearing-template race is a known zero. Any other failure of
     * the used-by lookup (the database, a programming error, a different refusal) must reach
     * the dialog's existing error path rather than be shown as "shared by nobody".
     */
    @Test
    fun `release - 142 - an unexpected used-by failure propagates instead of reading as zero other pinners`() {
        every { repository.findById(any(), any()) } returns recordOf(current = 1)
        every { repository.findDraftDetail(any(), any()) } returns detail(status = DRAFT)
        every { repository.findVersionBody(any(), any(), any()) } returns twoTemplateBody
        every { templates.statusOf(any(), any(), any()) } returns DRAFT

        every { usage.usedBy(any(), any(), any(), any(), any()) } throws IllegalStateException("connection refused")
        shouldThrow<IllegalStateException> { model.release(WS, ID) }.message shouldBe "connection refused"

        every { usage.usedBy(any(), any(), any(), any(), any()) } throws
            DatapipelinesException(PipelineErrorCodes.Validation.PIPELINE_NOT_FOUND, "another refusal", emptyMap())
        shouldThrow<DatapipelinesException> { model.release(WS, ID) }.code shouldBe PipelineErrorCodes.Validation.PIPELINE_NOT_FOUND
    }

    @Test
    fun `462 purge evidence uses any stored dashboard pins only for the sole draft`() {
        every { repository.findByIdAnyStatus(WS, ID) } returns recordOf(current = 1)
        every { repository.findVersionDetail(WS, ID, 1) } returns detail(status = DRAFT)
        every { runStats.runsByVersion(ID) } returns mapOf(1 to 2)
        every { repository.findLiveParentsPinningVersion(WS, any(), 1) } returns
            listOf(
                co.datapipelines.pipeline.TemplatePin(UUID.randomUUID(), "test/parent", 2, DRAFT, "child", 1),
            )
        val scope = mockk<co.datapipelines.pipeline.PipelineVersionConsumers>()
        every { scope.anyVersionPins(WS, any()) } returns
            listOf(
                co.datapipelines.pipeline.DashboardPin("test/historical", 1, co.datapipelines.pipeline.PipelineVersionStatus.DISCARDED),
            )
        every { scope.liveVersionPins(WS, any(), 1) } returns
            listOf(
                co.datapipelines.pipeline.DashboardPin("test/live", 2, DRAFT),
            )
        val scopedModel =
            PipelineLifecycleDialogModel(
                repository,
                templates,
                exclusive,
                runStats,
                anonymousActors(),
                AuthoringGuard(true),
                usage,
                schedules = schedules,
                dashboards = scope,
                endpointVersions = endpointVersions,
                scheduleConsumers = scheduleConsumers,
            )
        every { repository.listVersions(WS, ID) } returns
            listOf(co.datapipelines.pipeline.PipelineVersionRecord(ID, 1, DRAFT, "h1", T0, USER))
        val sole = scopedModel.purge(WS, ID, 1)
        sole.pinnerPipelines.single().pipelineName shouldBe "test/parent"
        sole.pinnerDashboards.single().name shouldBe "test/historical"
        every { repository.listVersions(WS, ID) } returns
            listOf(
                co.datapipelines.pipeline.PipelineVersionRecord(ID, 1, DRAFT, "h1", T0, USER),
                co.datapipelines.pipeline.PipelineVersionRecord(ID, 2, RELEASED, "h2", T0, USER),
            )
        scopedModel
            .purge(WS, ID, 1)
            .pinnerDashboards
            .single()
            .name shouldBe "test/live"
    }

    @Test
    fun `purge - a released target is last_release and a missing one is not-found`() {
        recordOf(current = 1)
        every { repository.findByIdAnyStatus(any(), any()) } returns recordOf(current = 1)
        every { repository.findVersionDetail(any(), any(), any()) } returns
            detail(status = RELEASED)
        shouldThrow<DatapipelinesException> { model.purge(WS, ID, 1) }.code shouldBe
            PipelineErrorCodes.Versioning.LAST_RELEASE

        every { repository.findVersionDetail(any(), any(), any()) } returns null
        shouldThrow<DatapipelinesException> { model.purge(WS, ID, 9) }.code shouldBe
            PipelineErrorCodes.Validation.PIPELINE_VERSION_NOT_FOUND
    }

    @Test
    fun `discard - a draft target is not_released and the fallback preview follows the versions`() {
        every { repository.findByIdAnyStatus(any(), any()) } returns recordOf(current = 2)
        every { repository.findVersionDetail(any(), any(), any()) } returns detail(status = DRAFT)
        shouldThrow<DatapipelinesException> { model.discard(WS, ID, 2, TargetViewer.EVERYONE) }.code shouldBe
            PipelineErrorCodes.Versioning.NOT_RELEASED
    }

    @Test
    fun `discard - discarding the current release with no survivor names the 503 shape`() {
        every { repository.findByIdAnyStatus(any(), any()) } returns recordOf(current = 1)
        every { repository.findVersionDetail(any(), any(), any()) } returns detail(status = RELEASED)
        every { repository.findLiveParentsPinningVersion(any(), any(), any()) } returns emptyList()
        every { repository.listVersions(any(), any()) } returns emptyList()
        every { schedules.listByTarget(any(), any(), any()) } returns emptyList()

        val dialog = model.discard(WS, ID, 1, TargetViewer.EVERYONE)
        dialog.isCurrent shouldBe true
        dialog.fallback!!.contains("503") shouldBe true
        dialog.schedules shouldBe emptyList()
    }

    /**
     * #273 — the schedules that run the pipeline are the dialog's evidence, from the SAME
     * by-target read the Usage tab makes (`pipeline:<name>`), the caller's lens riding along:
     * name, condition (the Usage tab's vocabulary) and the stored next occurrence, rendered
     * label included; a schedule with no next run (paused) renders "—".
     */
    @Test
    fun `discard - the schedules that run the pipeline are evidence, by name, state and next run`() {
        every { repository.findByIdAnyStatus(any(), any()) } returns recordOf(current = 1)
        every { repository.findVersionDetail(any(), any(), any()) } returns detail(status = RELEASED)
        every { repository.findLiveParentsPinningVersion(any(), any(), any()) } returns emptyList()
        every { repository.listVersions(any(), any()) } returns emptyList()
        every { schedules.listByTarget(WS, "pipeline:test/probe", TargetViewer.EVERYONE) } returns
            listOf(
                schedule("reports/nightly", enabled = true, nextDueAt = T0),
                schedule("reports/backfill", enabled = false, nextDueAt = null),
            )

        val dialog = model.discard(WS, ID, 1, TargetViewer.EVERYONE)
        dialog.schedules.map { it.name } shouldBe listOf("reports/nightly", "reports/backfill")
        dialog.schedules[0].state shouldBe "enabled"
        dialog.schedules[0].nextRunLabel shouldBe RelativeTime.absolute(T0)
        dialog.schedules[1].state shouldBe "paused"
        dialog.schedules[1].nextRunLabel shouldBe null
    }

    /**
     * #320 — the dashboards whose sources pin the version are the discard's evidence, from the SAME port
     * `PipelineService.refuseIfPinned` asks: a dialog that listed none while the POST refused would be a lie.
     */
    @Test
    fun `discard - the dashboards whose sources pin the version are listed, from the port the service's guard asks (320)`() {
        every { repository.findByIdAnyStatus(any(), any()) } returns recordOf(current = 2)
        every { repository.findVersionDetail(any(), any(), any()) } returns detail(status = RELEASED)
        every { repository.findLiveParentsPinningVersion(any(), any(), any()) } returns emptyList()
        every { repository.listVersions(any(), any()) } returns emptyList()
        every { schedules.listByTarget(any(), any(), any()) } returns emptyList()
        pinnedByDashboards += co.datapipelines.pipeline.DashboardPin("acme/boards/revenue", 4, RELEASED)

        val dialog = model.discard(WS, ID, 1, TargetViewer.EVERYONE)

        dialog.pinnerPipelines shouldBe emptyList()
        dialog.pinnerDashboards shouldBe listOf(co.datapipelines.pipeline.DashboardPin("acme/boards/revenue", 4, RELEASED))
    }

    /**
     * #786 B.4 — the live API versions and schedules that run the version are BLOCKERS, read through the services' own
     * pin guard: the exact version only (a pin on another version, or a schedule following another CURRENT, is not one).
     */
    @Test
    fun `discard - the API versions and schedules that run the version are blockers, read from the guard's ports (786)`() {
        every { repository.findByIdAnyStatus(any(), any()) } returns recordOf(current = 2)
        every { repository.findVersionDetail(any(), any(), any()) } returns detail(status = RELEASED)
        every { repository.findLiveParentsPinningVersion(any(), any(), any()) } returns emptyList()
        every { repository.listVersions(any(), any()) } returns emptyList()
        every { schedules.listByTarget(any(), any(), any()) } returns emptyList()
        val exact = co.datapipelines.pipeline.EndpointVersionPin("/acme/v1/rides", 3, DRAFT, 2)
        pinnedByApiVersions += exact
        pinnedByApiVersions += co.datapipelines.pipeline.EndpointVersionPin("/acme/v1/older", 1, RELEASED, 1)
        runBySchedules += co.datapipelines.pipeline.SchedulePin("reports/nightly", 2)

        val dialog = model.discard(WS, ID, 2, TargetViewer.EVERYONE)

        dialog.pinnerApiVersions shouldBe listOf(exact)
        dialog.pinnerSchedules shouldBe listOf(co.datapipelines.pipeline.SchedulePin("reports/nightly", 2))
        dialog.blocked shouldBe true
        model.discard(WS, ID, 1, TargetViewer.EVERYONE).pinnerSchedules shouldBe emptyList()
    }

    @Test
    fun `the discard dialog refuses hidden page references and projects each visible address`() {
        every { repository.findByIdAnyStatus(any(), any()) } returns recordOf(current = 2)
        every { repository.findVersionDetail(any(), any(), any()) } returns detail(status = RELEASED)
        every { repository.findLiveParentsPinningVersion(any(), any(), any()) } returns emptyList()
        every { repository.listVersions(any(), any()) } returns emptyList()
        every { schedules.listByTarget(any(), any(), any()) } returns emptyList()
        val pin = PageVersionPin(UUID.randomUUID(), 3)
        model.discard(WS, ID, 1, TargetViewer.EVERYONE).blocked shouldBe false
        references = PageBlockers(listOf(pin))
        val shown = model.discard(WS, ID, 1, TargetViewer.EVERYONE)
        shown.blocked shouldBe true
        shown.pageBlockers.visible shouldBe listOf(pin)
        references = PageBlockers(concealed = true)
        val hidden = model.discard(WS, ID, 1, TargetViewer.EVERYONE)
        hidden.blocked shouldBe true
        hidden.pageBlockers.visible shouldBe emptyList()
        hidden.toString().contains(pin.pageId.toString()) shouldBe false
    }

    @Test
    fun `discard - with no pinner of any family the dialog is not blocked (786)`() {
        every { repository.findByIdAnyStatus(any(), any()) } returns recordOf(current = 2)
        every { repository.findVersionDetail(any(), any(), any()) } returns detail(status = RELEASED)
        every { repository.findLiveParentsPinningVersion(any(), any(), any()) } returns emptyList()
        every { repository.listVersions(any(), any()) } returns emptyList()
        every { schedules.listByTarget(any(), any(), any()) } returns emptyList()

        model.discard(WS, ID, 1, TargetViewer.EVERYONE).blocked shouldBe false
    }

    /** #786 B.4 — a nonsole draft's purge asks the exact version; a sole draft's asks every version (the entity scope). */
    @Test
    fun `purge - a live API version pinning the draft blocks it, exact for a nonsole draft and entity-wide for a sole one (786)`() {
        every { repository.findByIdAnyStatus(WS, ID) } returns recordOf(current = 1)
        every { repository.findVersionDetail(WS, ID, 2) } returns detail(status = DRAFT)
        every { repository.findLiveParentsPinningVersion(any(), any(), any()) } returns emptyList()
        every { runStats.runsByVersion(ID) } returns emptyMap()
        every { repository.listVersions(WS, ID) } returns
            listOf(
                co.datapipelines.pipeline.PipelineVersionRecord(ID, 1, RELEASED, "h1", T0, USER),
                co.datapipelines.pipeline.PipelineVersionRecord(ID, 2, DRAFT, "h2", T0, USER),
            )
        val onDraft = co.datapipelines.pipeline.EndpointVersionPin("/acme/v1/next", 1, DRAFT, 2)
        val onRelease = co.datapipelines.pipeline.EndpointVersionPin("/acme/v1/live", 1, RELEASED, 1)
        pinnedByApiVersions += onDraft
        pinnedByApiVersions += onRelease

        val page = PageVersionPin(UUID.randomUUID(), 6)
        references = PageBlockers(listOf(page))
        model.purge(WS, ID, 2).pageBlockers.visible shouldBe listOf(page)
        references = PageBlockers(concealed = true)
        val hidden = model.purge(WS, ID, 2)
        hidden.blocked shouldBe true
        hidden.pageBlockers.visible shouldBe emptyList()
        hidden.toString().contains(page.pageId.toString()) shouldBe false
        references = PageBlockers()
        model.purge(WS, ID, 2).pinnerApiVersions shouldBe listOf(onDraft)

        every { repository.listVersions(WS, ID) } returns
            listOf(co.datapipelines.pipeline.PipelineVersionRecord(ID, 2, DRAFT, "h2", T0, USER))
        model.purge(WS, ID, 2).pinnerApiVersions shouldBe listOf(onDraft, onRelease)
    }

    /** #786 B.4 — the entity purge's sole draft: a schedule targeting the pipeline blocks even with no CURRENT. */
    @Test
    fun `purge entity - a schedule targeting the pipeline blocks the sole draft's purge (786)`() {
        every { repository.findByIdAnyStatus(WS, ID) } returns recordOf(current = null)
        every { repository.listVersions(WS, ID) } returns
            listOf(co.datapipelines.pipeline.PipelineVersionRecord(ID, 1, DRAFT, "h1", T0, USER))
        every { runStats.totalRuns(ID) } returns 0
        every { exclusive.exclusiveIds(WS, ID) } returns emptyList()
        every { exclusive.keptIds(WS, ID) } returns emptyList()
        every { repository.findLiveParentsPinningVersion(WS, "test/probe", 1) } returns emptyList()
        runBySchedules += co.datapipelines.pipeline.SchedulePin("reports/waiting", null)

        val pin = PageVersionPin(UUID.randomUUID(), 1)
        references = PageBlockers(listOf(pin))
        model.purgeEntity(WS, ID).pageBlockers.visible shouldBe listOf(pin)
        references = PageBlockers(concealed = true)
        val hidden = model.purgeEntity(WS, ID)
        hidden.blocked shouldBe true
        hidden.pageBlockers.visible shouldBe emptyList()
        hidden.toString().contains(pin.pageId.toString()) shouldBe false
        references = PageBlockers()
        val dialog = model.purgeEntity(WS, ID)

        dialog.pinnerSchedules shouldBe listOf(co.datapipelines.pipeline.SchedulePin("reports/waiting", null))
        dialog.blocked shouldBe true
    }

    /** A `schedules` row with only the fields the evidence read touches (the rest are inert). */
    private fun schedule(
        name: String,
        enabled: Boolean,
        nextDueAt: Instant?,
    ): co.datapipelines.scheduler.Schedule {
        val json = ObjectMapper()
        return co.datapipelines.scheduler.Schedule(
            id = UUID.randomUUID(),
            workspaceId = WS,
            name = name,
            revision = 1,
            executorId = "pipeline",
            payloadSchemaVersion = 1,
            payload = json.readTree("""{"pipeline":"test/probe","version":1}"""),
            parameters = json.readTree("{}"),
            targetRef = "pipeline:test/probe",
            cron = "0 3 1 1 *",
            timezone = "UTC",
            missedRunPolicy = co.datapipelines.scheduler.MissedRunPolicy.SKIP,
            enabled = enabled,
            blockedReason = null,
            blockedAt = null,
            blockedRunId = null,
            nextDueAt = nextDueAt,
            createdBy = USER,
            updatedBy = USER,
            createdAt = T0,
            updatedAt = T0,
            deletedAt = null,
        )
    }

    @Test
    fun `restore - a non-discarded target is not_discarded`() {
        every { repository.findByIdAnyStatus(any(), any()) } returns recordOf(current = 1)
        every { repository.findVersionDetail(any(), any(), any()) } returns detail(status = RELEASED)
        shouldThrow<DatapipelinesException> { model.restore(WS, ID, 1) }.code shouldBe
            PipelineErrorCodes.Versioning.NOT_DISCARDED
    }

    @Test
    fun `purge entity - a non-sole-draft shape is the last_release refusal with no button`() {
        every { repository.findByIdAnyStatus(any(), any()) } returns recordOf(current = 1)
        every { repository.listVersions(any(), any()) } returns
            listOf(
                co.datapipelines.pipeline.PipelineVersionRecord(ID, 1, RELEASED, "h1", T0, USER),
                co.datapipelines.pipeline.PipelineVersionRecord(ID, 2, DRAFT, "h2", T0, USER),
            )
        every { runStats.totalRuns(any()) } returns 0

        val dialog = model.purgeEntity(WS, ID)
        dialog.refusal!!.code shouldBe "pipeline.version.last_release"
        dialog.exclusiveTemplates shouldBe emptyList()
    }

    @Test
    fun `purge entity - a draft-only template a set or a visualization also pins is named as kept with who holds it, not offered (#335)`() {
        every { repository.findByIdAnyStatus(any(), any()) } returns recordOf(current = null)
        every { repository.listVersions(any(), any()) } returns
            listOf(co.datapipelines.pipeline.PipelineVersionRecord(ID, 1, DRAFT, "h1", T0, USER))
        every { runStats.totalRuns(any()) } returns 0
        // #471: the sole draft's pin preview reads the same two ports — unpinned here, so empty.
        every { repository.findLiveParentsPinningVersion(any(), any(), any()) } returns emptyList()
        every { exclusive.exclusiveIds(WS, ID) } returns listOf("test/only_here.sql")
        every { exclusive.keptIds(WS, ID) } returns
            listOf(
                co.datapipelines.pipeline.KeptDraftTemplate(
                    "test/shared.sql",
                    mapOf(
                        "referencing_parameter_sets" to listOf("acme/s/regions"),
                        "referencing_visualizations" to listOf("acme/charts/by_region"),
                    ),
                ),
                co.datapipelines.pipeline.KeptDraftTemplate(
                    "test/set_only.sql",
                    mapOf("referencing_parameter_sets" to listOf("acme/s/a", "acme/s/b")),
                ),
            )

        val dialog = model.purgeEntity(WS, ID)

        // The offer is unchanged: the unpinned exclusive template is still offered, the shared one is not.
        dialog.exclusiveTemplates shouldBe listOf("test/only_here.sql")
        dialog.keptTemplates shouldBe
            listOf(
                PipelineLifecycleDialogModel.KeptTemplate("test/shared.sql", listOf("acme/s/regions"), listOf("acme/charts/by_region")),
                PipelineLifecycleDialogModel.KeptTemplate("test/set_only.sql", listOf("acme/s/a", "acme/s/b"), emptyList()),
            )
    }

    @Test
    fun `purge entity - a pipeline that is not a sole draft names no kept templates and does not ask the port (#335)`() {
        every { repository.findByIdAnyStatus(any(), any()) } returns recordOf(current = 1)
        every { repository.listVersions(any(), any()) } returns
            listOf(co.datapipelines.pipeline.PipelineVersionRecord(ID, 1, RELEASED, "h1", T0, USER))
        every { runStats.totalRuns(any()) } returns 0

        model.purgeEntity(WS, ID).keptTemplates shouldBe emptyList()
    }

    /**
     * #471 — a pinned sole draft's dialog carries the refusal the POST would answer, in the
     * guard's own entity scope: the LIVE exact parent pins of the sole version and
     * `anyVersionPins`' stored dashboard pins (DISCARDED history included), `refusal` still
     * null (the shape IS purgable, the pins are what refuse it).
     */
    @Test
    fun `purge entity - a sole draft pinned by a live parent and a dashboard's discarded-history pin names both (#471)`() {
        every { repository.findByIdAnyStatus(WS, ID) } returns recordOf(current = null)
        every { repository.listVersions(WS, ID) } returns
            listOf(co.datapipelines.pipeline.PipelineVersionRecord(ID, 1, DRAFT, "h1", T0, USER))
        every { runStats.totalRuns(ID) } returns 0
        every { exclusive.exclusiveIds(WS, ID) } returns emptyList()
        every { exclusive.keptIds(WS, ID) } returns emptyList()
        every { repository.findLiveParentsPinningVersion(WS, "test/probe", 1) } returns
            listOf(
                co.datapipelines.pipeline.TemplatePin(UUID.randomUUID(), "test/parent", 2, DRAFT, "child", 1),
            )
        val scope = ScopeSpy(anyPins = listOf(co.datapipelines.pipeline.DashboardPin("test/historical", 1, DISCARDED)))
        val pinnedModel = modelWith(scope)

        val dialog = pinnedModel.purgeEntity(WS, ID)

        dialog.pinnerPipelines.map { it.pipelineName } shouldBe listOf("test/parent")
        dialog.pinnerPipelines.single().nodeId shouldBe "child"
        dialog.pinnerDashboards shouldBe listOf(co.datapipelines.pipeline.DashboardPin("test/historical", 1, DISCARDED))
        dialog.refusal shouldBe null
        // The entity scope: every stored dashboard version asked at once, never the per-version read.
        scope.anyCalls shouldBe listOf("test/probe")
        scope.liveCalls shouldBe emptyList()
    }

    /** #471 — the non-sole shape's answer is the shape refusal; the pin ports are not asked at all (the #335 pattern). */
    @Test
    fun `purge entity - a non-sole shape fills no pinner lists and does not ask the pin ports (#471)`() {
        every { repository.findByIdAnyStatus(WS, ID) } returns recordOf(current = 1)
        every { repository.listVersions(WS, ID) } returns
            listOf(
                co.datapipelines.pipeline.PipelineVersionRecord(ID, 1, RELEASED, "h1", T0, USER),
                co.datapipelines.pipeline.PipelineVersionRecord(ID, 2, DRAFT, "h2", T0, USER),
            )
        every { runStats.totalRuns(ID) } returns 0
        val scope = ScopeSpy()

        val dialog = modelWith(scope).purgeEntity(WS, ID)

        dialog.refusal!!.code shouldBe "pipeline.version.last_release"
        dialog.pinnerPipelines shouldBe emptyList()
        dialog.pinnerDashboards shouldBe emptyList()
        scope.anyCalls shouldBe emptyList()
        scope.liveCalls shouldBe emptyList()
    }

    /**
     * #471 — the scope is the service's own (falsified by the wrong call): for the sole draft
     * the model asks `anyVersionPins` and NEVER `liveVersionPins`, whose narrower answer would
     * let the dialog offer a form the POST refuses (the DISCARDED-history pin would be missed).
     */
    @Test
    fun `purge entity - the sole draft asks anyVersionPins, never liveVersionPins (#471)`() {
        every { repository.findByIdAnyStatus(WS, ID) } returns recordOf(current = null)
        every { repository.listVersions(WS, ID) } returns
            listOf(co.datapipelines.pipeline.PipelineVersionRecord(ID, 1, DRAFT, "h1", T0, USER))
        every { runStats.totalRuns(ID) } returns 0
        every { exclusive.exclusiveIds(WS, ID) } returns emptyList()
        every { exclusive.keptIds(WS, ID) } returns emptyList()
        every { repository.findLiveParentsPinningVersion(WS, "test/probe", 1) } returns emptyList()
        val scope = ScopeSpy()
        scope.failOnLive = true

        modelWith(scope).purgeEntity(WS, ID)

        scope.anyCalls shouldBe listOf("test/probe")
        scope.liveCalls shouldBe emptyList()
    }

    /** #471 — records which port the model asked; [failOnLive] turns the WRONG scope read into a loud failure. */
    private class ScopeSpy(
        private val anyPins: List<co.datapipelines.pipeline.DashboardPin> = emptyList(),
    ) : co.datapipelines.pipeline.PipelineVersionConsumers {
        val anyCalls = mutableListOf<String>()
        val liveCalls = mutableListOf<String>()
        var failOnLive: Boolean = false

        override fun liveVersionPins(
            workspaceId: java.util.UUID,
            pipelineName: String,
            version: Int,
        ): List<co.datapipelines.pipeline.DashboardPin> {
            liveCalls += pipelineName
            if (failOnLive) error("entity purge must ask anyVersionPins, not liveVersionPins")
            return emptyList()
        }

        override fun anyVersionPins(
            workspaceId: java.util.UUID,
            pipelineName: String,
        ): List<co.datapipelines.pipeline.DashboardPin> {
            anyCalls += pipelineName
            return anyPins
        }
    }

    private fun modelWith(scope: co.datapipelines.pipeline.PipelineVersionConsumers) =
        PipelineLifecycleDialogModel(
            repository,
            templates,
            exclusive,
            runStats,
            anonymousActors(),
            AuthoringGuard(true),
            usage,
            schedules = schedules,
            dashboards = scope,
            endpointVersions = endpointVersions,
            scheduleConsumers = scheduleConsumers,
        )

    @Test
    fun `switch - eligibility follows the posture - drafts only under development`() {
        every { repository.findByIdAnyStatus(any(), any()) } returns recordOf(current = 1)
        every { repository.listVersions(any(), any()) } returns
            listOf(
                co.datapipelines.pipeline.PipelineVersionRecord(ID, 2, DRAFT, "h2", T0, USER),
                co.datapipelines.pipeline.PipelineVersionRecord(ID, 1, RELEASED, "h1", T0, USER),
            )

        val dev = model.switch(WS, ID)
        dev.options.first { it.version == 2 }.eligible shouldBe true

        val hardened =
            PipelineLifecycleDialogModel(
                repository,
                templates,
                exclusive,
                runStats,
                anonymousActors(),
                AuthoringGuard(enabled = false),
                usage,
                schedules = schedules,
                dashboards = dashboards,
                endpointVersions = endpointVersions,
                scheduleConsumers = scheduleConsumers,
            )
        val hard = hardened.switch(WS, ID)
        hard.options.first { it.version == 2 }.eligible shouldBe false
        hard.options.first { it.version == 1 }.eligible shouldBe true
    }

    @Test
    fun `switch - a discarded option is never eligible`() {
        every { repository.findByIdAnyStatus(any(), any()) } returns recordOf(current = 1)
        every { repository.listVersions(any(), any()) } returns
            listOf(co.datapipelines.pipeline.PipelineVersionRecord(ID, 3, DISCARDED, "h3", T0, USER))

        model
            .switch(WS, ID)
            .options
            .single()
            .eligible shouldBe false
    }

    private fun recordOf(current: Int?) = PipelineRecord(ID, "test/probe", "probe", "", USER, current, T0, T0)

    private fun detail(status: PipelineVersionStatus) =
        co.datapipelines.pipeline.PipelineVersionDetail(
            pipelineId = ID,
            version = 1,
            status = status,
            bodyHash = "h",
            createdAt = T0,
            createdBy = USER,
        )

    private companion object {
        val WS: UUID = UUID.fromString("00000000-0000-0000-0000-000000000010")
        val ID: UUID = UUID.fromString("22222222-2222-2222-2222-222222222222")
        val USER: UUID = UUID.fromString("00000000-0000-0000-0000-000000000001")
        val T0: Instant = Instant.parse("2026-09-08T10:00:00Z")
    }
}
