package co.datapipelines.web.ui

import co.datapipelines.application.endpoints.CurrentVersion
import co.datapipelines.application.endpoints.EndpointVersionBody
import co.datapipelines.application.endpoints.PublishedEndpoint
import co.datapipelines.application.lens.LensedView
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.pipeline.DashboardPin
import co.datapipelines.pipeline.PipelineRecord
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineService
import co.datapipelines.pipeline.PipelineVersionConsumers
import co.datapipelines.pipeline.PipelineVersionRecord
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.ReadLens
import co.datapipelines.pipeline.TemplatePin
import co.datapipelines.scheduler.MissedRunPolicy
import co.datapipelines.scheduler.Schedule
import co.datapipelines.scheduler.ScheduleService
import co.datapipelines.web.pipelineBrowseModelOver
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.springframework.ui.ExtendedModelMap
import java.time.Instant
import java.util.UUID

/**
 * #320 — the pipeline Usage tab lists the DASHBOARDS whose sources pin a version, from the SAME port
 * `PipelineService.refuseIfPinned` asks and once per version (as the parent half is), through the caller's dashboard
 * lens: a hidden dashboard must not leak through the reverse arrow. A dashboard is refusal evidence, so it counts in
 * [UsageView.total] — the badge is the number of things a discard would be refused over.
 *
 * #727 — the schedule half reads [Schedule.condition], the scheduler's own three-word vocabulary, instead of
 * re-deriving it: blocked wins over paused, and a fourth word or a rename upstream lands here without a second `when`.
 */
class PipelineBrowseModelUsageTest {
    private val repository = mockk<PipelineRepository>()
    private val service = mockk<PipelineService>()
    private val asked = mutableListOf<String>()

    private val dashboards =
        object : PipelineVersionConsumers {
            override fun liveVersionPins(
                workspaceId: UUID,
                pipelineName: String,
                version: Int,
            ): List<DashboardPin> {
                asked += "$pipelineName@$version"
                return when (version) {
                    1 -> listOf(DashboardPin("acme/boards/shown", 3, PipelineVersionStatus.RELEASED))
                    2 -> listOf(DashboardPin("acme/boards/secret", 1, PipelineVersionStatus.DRAFT))
                    else -> emptyList()
                }
            }

            override fun anyVersionPins(
                workspaceId: UUID,
                pipelineName: String,
            ): List<DashboardPin> = error("the Usage tab asks the live exact-pin question per version, never the entity one")
        }

    private val model =
        pipelineBrowseModelOver(
            repository,
            service = service,
            endpoints = mockk { every { findByPipeline(PIPELINE) } returns emptyList() },
            schedules = mockk { every { listByTarget(any(), any(), any()) } returns emptyList() },
            dashboards = dashboards,
        )

    private val record = PipelineRecord(PIPELINE, "acme/p", "P", "", OWNER, 2, T0, T0)

    init {
        every { service.findRecord(WS, any(), PIPELINE) } returns record
        every { repository.listVersions(WS, PIPELINE) } returns
            listOf(
                PipelineVersionRecord(PIPELINE, 1, PipelineVersionStatus.RELEASED, "h1", T0, OWNER),
                PipelineVersionRecord(PIPELINE, 2, PipelineVersionStatus.RELEASED, "h2", T0, OWNER),
            )
        every { repository.findLiveParentsPinningVersion(any(), any(), any()) } returns emptyList()
    }

    private fun usage(view: LensedView): UsageView {
        val page = ExtendedModelMap()
        model.fillUsage(page, WS, view, PIPELINE, mockk<AuthenticatedPrincipal>(relaxed = true))
        return page["usage"] as UsageView
    }

    @Test
    fun `the tab lists every dashboard version pinning a version of the pipeline, asked once per version`() {
        val usage = usage(LensedView.EVERYTHING)

        usage.dashboards shouldBe
            listOf(
                UsageView.DashboardUse("acme/boards/shown", 3, "RELEASED", pinnedVersion = 1),
                UsageView.DashboardUse("acme/boards/secret", 1, "DRAFT", pinnedVersion = 2),
            )
        usage.total shouldBe 2
        asked shouldBe listOf("acme/p@1", "acme/p@2")
    }

    @Test
    fun `a dashboard the caller's lens hides is never named on the tab - and does not count`() {
        val narrowed = LensedView(ReadLens.Everything, ReadLens.Everything, dashboards = ReadLens.Only(setOf("acme/boards/shown")))

        val usage = usage(narrowed)

        usage.dashboards.map { it.name } shouldBe listOf("acme/boards/shown")
        usage.total shouldBe 1
    }

    @Test
    fun `a narrowing lens reports RELEASED dashboard versions only - a DRAFT of an ADMITTED dashboard never reaches a promoter`() {
        // The 320 security pass's F1: the lens admits BOTH names, and version 2's pin is a DRAFT version of
        // `acme/boards/secret`. The families' own rule (178b, "a draft never reaches a promoter") keeps it off the tab and
        // out of the badge: a narrowing view reports RELEASED rows only, as every template arm does.
        val narrowed =
            LensedView(
                ReadLens.Everything,
                ReadLens.Everything,
                dashboards = ReadLens.Only(setOf("acme/boards/shown", "acme/boards/secret")),
            )

        val usage = usage(narrowed)

        usage.dashboards shouldBe listOf(UsageView.DashboardUse("acme/boards/shown", 3, "RELEASED", pinnedVersion = 1))
        usage.total shouldBe 1
    }

    @Test
    fun `a narrowing lens reports RELEASED parent versions only - a DRAFT of an ADMITTED parent never reaches a promoter (#340)`() {
        // The parents half's twin of the dashboards case above: the lens admits the parent NAME, and its live pins of
        // version 1 are a RELEASED version 3 and a DRAFT version 4. The tab and the badge keep the released one only;
        // the whole view still lists both, because it is the read `PipelineService.refuseIfPinned` runs.
        every { repository.findLiveParentsPinningVersion(WS, "acme/p", 1) } returns
            listOf(
                TemplatePin(PARENT, "acme/parent", 3, PipelineVersionStatus.RELEASED, "n1", 1),
                TemplatePin(PARENT, "acme/parent", 4, PipelineVersionStatus.DRAFT, "n1", 1),
            )
        val narrowed =
            LensedView(ReadLens.Only(setOf("acme/parent")), ReadLens.Everything, dashboards = ReadLens.Only(setOf("acme/boards/shown")))

        val lensed = usage(narrowed)
        val whole = usage(LensedView.EVERYTHING)

        lensed.parents shouldBe listOf(UsageView.ParentUse(PARENT, "acme/parent", 3, "n1", 1))
        lensed.total shouldBe 2 // the one released parent + the one admitted dashboard
        whole.parents.map { it.pipelineVersion } shouldBe listOf(3, 4)
    }

    @Test
    fun `the tab lists each schedule's condition from the scheduler's own vocabulary - blocked wins over paused (#727)`() {
        val mapper = ObjectMapper()

        fun schedule(
            name: String,
            enabled: Boolean,
            blockedAt: Instant?,
        ): Schedule =
            Schedule(
                id = UUID.randomUUID(),
                workspaceId = WS,
                name = name,
                revision = 1,
                executorId = "pipeline",
                payloadSchemaVersion = 1,
                payload = mapper.readTree("""{"pipeline":"acme/p","version":"current"}"""),
                parameters = mapper.createObjectNode(),
                targetRef = "pipeline:acme/p",
                cron = "0 6 * * *",
                timezone = "UTC",
                missedRunPolicy = MissedRunPolicy.SKIP,
                enabled = enabled,
                blockedReason = blockedAt?.let { "run failed" },
                blockedAt = blockedAt,
                blockedRunId = null,
                nextDueAt = T0,
                createdBy = OWNER,
                updatedBy = OWNER,
                createdAt = T0,
                updatedAt = T0,
                deletedAt = null,
            )
        val listing =
            listOf(
                schedule("blocked-and-paused", enabled = false, blockedAt = T0),
                schedule("paused", enabled = false, blockedAt = null),
                schedule("enabled", enabled = true, blockedAt = null),
            )
        val schedules = mockk<ScheduleService> { every { listByTarget(any(), any(), any()) } returns listing }
        val model =
            pipelineBrowseModelOver(
                repository,
                service = service,
                endpoints = mockk { every { findByPipeline(PIPELINE) } returns emptyList() },
                schedules = schedules,
                dashboards = dashboards,
            )
        val page = ExtendedModelMap()
        model.fillUsage(page, WS, LensedView.EVERYTHING, PIPELINE, mockk<AuthenticatedPrincipal>(relaxed = true))

        val usage = page["usage"] as UsageView

        usage.schedules.associate { it.name to it.state } shouldBe
            mapOf(
                "blocked-and-paused" to "blocked",
                "paused" to "paused",
                "enabled" to "enabled",
            )
    }

    // ---- level 2: the APIs a lensed reader sees are the API arm's, with a RELEASED pin ---------------------------

    @Test
    fun `a lensed reader sees exactly the admitted route with a RELEASED pin - not the unadmitted one nor the draft-only one`() {
        val admitted = route("/acme/v1/admitted")
        val unadmitted = route("/acme/v1/unadmitted")
        val draftOnly = route("/acme/v1/draft_only")
        val apis = apiModel(listOf(admitted, unadmitted, draftOnly), releasedPinning = setOf(admitted.id, unadmitted.id))
        val narrowed =
            LensedView(
                ReadLens.Everything,
                ReadLens.Everything,
                dashboards = ReadLens.NOTHING,
                endpoints = ReadLens.Only(setOf("/acme/v1/admitted", "/acme/v1/draft_only")),
            )

        val lensed = usage(apis, narrowed)
        lensed.endpoints.map { it.path } shouldBe listOf("/acme/v1/admitted")
        lensed.total shouldBe 1

        val whole = usage(apis, LensedView.EVERYTHING)
        whole.endpoints.map { it.path } shouldBe listOf("/acme/v1/admitted", "/acme/v1/unadmitted", "/acme/v1/draft_only")
        whole.total shouldBe 3 + 2 // the three routes and the two dashboard pins an unlensed reader sees
    }

    @Test
    fun `a pipeline whose ONLY pinning route the arm does not admit - the lensed view has no API and total 0`() {
        val hidden = route("/acme/v1/hidden")
        val apis = apiModel(listOf(hidden), releasedPinning = setOf(hidden.id))
        val narrowed = LensedView(ReadLens.Everything, ReadLens.Everything, dashboards = ReadLens.NOTHING, endpoints = ReadLens.NOTHING)

        val lensed = usage(apis, narrowed)
        lensed.endpoints shouldBe emptyList()
        lensed.total shouldBe 0
    }

    private fun route(path: String) =
        PublishedEndpoint.of(
            id = UUID.randomUUID(),
            workspaceId = WS,
            pathPattern = path,
            isEnabled = true,
            createdBy = OWNER,
            createdAt = T0,
            updatedAt = T0,
            current = CurrentVersion(1, PipelineVersionStatus.RELEASED, EndpointVersionBody("acme/p", 1, 30, "")),
        )

    private fun apiModel(
        routes: List<PublishedEndpoint>,
        releasedPinning: Set<UUID>,
    ) = pipelineBrowseModelOver(
        repository,
        service = service,
        endpoints =
            mockk {
                every { findByPipeline(PIPELINE) } returns routes
                every { findReleasedPinning(PIPELINE) } returns releasedPinning
            },
        schedules = mockk { every { listByTarget(any(), any(), any()) } returns emptyList() },
        dashboards = dashboards,
    )

    private fun usage(
        over: PipelineBrowseModel,
        view: LensedView,
    ): UsageView {
        val page = ExtendedModelMap()
        over.fillUsage(page, WS, view, PIPELINE, mockk<AuthenticatedPrincipal>(relaxed = true))
        return page["usage"] as UsageView
    }

    private companion object {
        val WS: UUID = UUID.fromString("00000000-0000-0000-0000-000000000010")
        val PIPELINE: UUID = UUID.fromString("22222222-2222-2222-2222-222222222222")
        val PARENT: UUID = UUID.fromString("33333333-3333-3333-3333-333333333333")
        val OWNER: UUID = UUID.fromString("00000000-0000-0000-0000-000000000001")
        val T0: Instant = Instant.parse("2026-09-08T10:00:00Z")
    }
}
