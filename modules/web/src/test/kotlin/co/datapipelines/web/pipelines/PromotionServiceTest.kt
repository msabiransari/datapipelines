package co.datapipelines.web.pipelines

import co.datapipelines.application.dependencies.ReleasePlanningWalk
import co.datapipelines.application.dependencies.StatementCeiling
import co.datapipelines.application.endpoints.PublishedEndpointVersionRepository
import co.datapipelines.auth.PromotionProperties
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.GraphSnapshot
import co.datapipelines.dependencies.Lifecycle
import co.datapipelines.dependencies.Node
import co.datapipelines.dependencies.Resolution
import co.datapipelines.logcapture.capturingLogEvents
import co.datapipelines.parameters.ParameterSetRepository
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.release.StoredReleaseRow
import co.datapipelines.pipeline.release.StoredReleaseVersion
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.visualization.DashboardRepository
import co.datapipelines.visualization.VisualizationRepository
import co.datapipelines.web.api.ApiException
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.mockk.verifyOrder
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * [PromotionService] on its two entries (#523 §C). The source repositories are STRICT mocks with only the five
 * projection reads stubbed, so a read beyond them fails the case; the press's order is inventory, R4.1, projection,
 * then any by-name read; the walk receives the caller as actor; a lensed caller learns nothing about a hidden name.
 */
@Suppress("LargeClass") // one class per service entry pair, the level-2 API cases beside the five families they mirror
class PromotionServiceTest {
    private val workspace = UUID.randomUUID()
    private val actor = UUID.randomUUID()
    private val pipelines = mockk<PipelineRepository>()
    private val templates = mockk<TemplateRepository>()
    private val sets = mockk<ParameterSetRepository>()
    private val visualizations = mockk<VisualizationRepository>()
    private val dashboards = mockk<DashboardRepository>()
    private val walk = mockk<ReleasePlanningWalk>()
    private val client = mockk<PromotionTargetClient>()
    private val payloads = mockk<PromotionStepPayloads>()
    private val views = mockk<PromotableViews>()
    private val endpointVersions =
        mockk<PublishedEndpointVersionRepository> { every { findStoredReleases(any(), any()) } returns emptyList() }
    private val stored = PromotionStoredReleases(pipelines, templates, sets, visualizations, dashboards, endpointVersions)

    private val service =
        PromotionService(
            client = client,
            promotionProperties = PromotionProperties(target = PromotionProperties.Target("https://uat.example", "dpk_x.y")),
            deploymentName = "dev",
            views = views,
            sourceReads = PromotionSourceReads(stored, walk, pipelines, templates, sets, visualizations, dashboards, StatementCeiling.NONE),
            payloads = payloads,
            runIds = { "run-1" },
        )

    private fun projection(vararg pipelineRows: StoredReleaseRow) {
        every { templates.findStoredReleases(workspace, any()) } returns emptyList()
        every { sets.findStoredReleases(workspace, any()) } returns emptyList()
        every { pipelines.findStoredReleases(workspace, any()) } returns pipelineRows.toList()
        every { visualizations.findStoredReleases(workspace, any()) } returns emptyList()
        every { dashboards.findStoredReleases(workspace, any()) } returns emptyList()
    }

    private fun inventory(vararg targetPipelines: PromotionWire.StoredRelease) {
        every { client.targetBaseUrl } returns "https://uat.example"
        every { client.invalidate("acme") } returns Unit
        every { client.inventory("acme") } returns
            PromotionWire.Inventory(
                "uat",
                false,
                "acme",
                promotionSteps = 1,
                storedReleases =
                    PromotionWire.StoredReleases(emptyList(), emptyList(), targetPipelines.toList(), emptyList(), emptyList()),
            )
    }

    private fun press(
        lensed: Boolean,
        vararg names: String,
    ) = service.promote(workspace, "acme", actor, lensed, emptyList(), emptyList(), names.toList(), emptyList(), emptyList(), emptyList())

    private fun refusal(
        lensed: Boolean,
        name: String,
    ): ApiException = shouldThrow<ApiException> { press(lensed, name) }

    @Test
    fun `a lensed caller ticking a hidden name - one inventory, the five projection reads only, the family's not-found`() {
        inventory()
        projection()

        val refused = refusal(lensed = true, name = "acme/hidden")

        refused.code shouldBe PromotionFamilies.notFound(FamilyKey.PIPELINE, "acme/hidden").code
        verify(exactly = 1) { client.inventory("acme") }
        verify(exactly = 1) { client.invalidate("acme") }
        // Strict mocks: any by-name or release read would have thrown "no answer found" above.
        verify(exactly = 1) { pipelines.findStoredReleases(workspace, any()) }
    }

    @Test
    fun `four names lensed - one body each, equal but for the name`() {
        inventory(PromotionWire.StoredRelease(NOT_NEWER_ID, "acme/not_newer", 2, "h2", PromotionWire.Pointer.RELEASE, 2))
        projection(
            StoredReleaseRow(DRAFT_ID, "acme/draft_pointer", "D", 1, "h1", StoredReleaseRow.POINTER_OTHER, 2),
            StoredReleaseRow(NOT_NEWER_ID, "acme/not_newer", "N", 2, "h2", StoredReleaseRow.POINTER_RELEASE, 2),
        )

        val bodies =
            listOf("acme/hidden", "acme/draft_pointer", "acme/not_newer", "acme/nonexistent").map { name ->
                val refused = refusal(lensed = true, name = name)
                Triple(refused.code, refused.message!!.replace(name, "<name>"), refused.details.toString().replace(name, "<name>"))
            }

        bodies.distinct().size shouldBe 1
    }

    @Test
    fun `four names not lensed - not_released, not_released, not_newer, absent - three codes`() {
        inventory(PromotionWire.StoredRelease(NOT_NEWER_ID, "acme/not_newer", 2, "h2", PromotionWire.Pointer.RELEASE, 2))
        projection(
            StoredReleaseRow(DRAFT_ID, "acme/draft_pointer", "D", 1, "h1", StoredReleaseRow.POINTER_OTHER, 2),
            StoredReleaseRow(NOT_NEWER_ID, "acme/not_newer", "N", 2, "h2", StoredReleaseRow.POINTER_RELEASE, 2),
        )
        // The hidden one exists here with no RELEASED version; the nonexistent one does not exist.
        every { pipelines.findByNameAnyStatus(workspace, "acme/hidden") } returns mockk()
        every { pipelines.findByNameAnyStatus(workspace, "acme/nonexistent") } returns null

        val categories =
            listOf("acme/hidden", "acme/draft_pointer", "acme/not_newer", "acme/nonexistent").map { name ->
                @Suppress("UNCHECKED_CAST")
                val offender = (refusal(lensed = false, name = name).details["offenders"] as List<Map<String, Any?>>).single()
                offender["category"]
            }

        categories shouldContainExactly listOf("not_released", "not_released", "not_newer", "absent")
        listOf("acme/hidden", "acme/not_newer", "acme/nonexistent")
            .map { refusal(lensed = false, name = it).code }
            .distinct()
            .size shouldBe 3
    }

    @Test
    fun `the order - inventory, the projection, then a by-name read - and the cache cleared at the end`() {
        inventory()
        projection()
        every { pipelines.findByNameAnyStatus(workspace, "acme/x") } returns null

        refusal(lensed = false, name = "acme/x")

        verifyOrder {
            client.inventory("acme")
            pipelines.findStoredReleases(workspace, any())
            pipelines.findByNameAnyStatus(workspace, "acme/x")
            client.invalidate("acme")
        }
    }

    @Test
    fun `R4-1 - a target without promotion_steps is refused with the upgrade sentence before any source read`() {
        every { client.targetBaseUrl } returns "https://uat.example"
        every { client.invalidate("acme") } returns Unit
        every { client.inventory("acme") } returns PromotionWire.Inventory("uat", false, "acme")

        val refused = refusal(lensed = false, name = "acme/p")

        refused.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_STEPS_UNSUPPORTED
        refused.message shouldBe PromotionMessages.UPGRADE
        verify(exactly = 0) { pipelines.findStoredReleases(any(), any()) }
        verify(exactly = 1) { client.invalidate("acme") }
    }

    @Test
    fun `a planned release is walked as the caller, sent as one step with the run id, and the run is completed`() {
        val id = UUID.randomUUID()
        inventory()
        projection(StoredReleaseRow(id.toString(), "acme/p", "P", 1, "h1", StoredReleaseRow.POINTER_RELEASE, 1))
        every { pipelines.findReleasedVersions(workspace, id, any()) } returns listOf(StoredReleaseVersion(1, "h1", "acme/p"))
        every { walk.snapshot(any(), actor, any()) } returns snapshotOfOneReleasedPipeline()
        every { payloads.entryOf(workspace, FamilyKey.PIPELINE, any()) } returns
            JsonNodeFactory.instance
                .objectNode()
                .put("id", id.toString())
                .put("version", 1)
        val sent = slot<PromotionWire.Batch>()
        every { client.push(capture(sent)) } returns
            PromotionTargetClient.Pushed.Applied(
                PromotionWire.Applied(
                    workspace = "acme",
                    sourceEnv = "dev",
                    templates = 0,
                    pipelines = 1,
                    objects =
                        listOf(
                            PromotionWire.AppliedObject(
                                "pipeline",
                                id.toString(),
                                true,
                                null,
                                listOf(PromotionWire.AppliedOutcome(1, "added")),
                            ),
                        ),
                ),
            )

        val run = press(lensed = false, "acme/p")

        run.state shouldBe PromotionRun.STATE_COMPLETED
        run.runId shouldBe "run-1"
        verify(exactly = 1) { walk.snapshot(any(), actor, any()) }
        sent.captured.runId shouldBe "run-1"
        sent.captured.pipelines.size shouldBe 1
        sent.captured.templates shouldBe emptyList()
        sent.captured.sourceEnv shouldBe "dev"
        verify(exactly = 1) { client.invalidate("acme") }
    }

    @Test
    fun `A14 - a slow inventory read and slow planning do not eat the budget - it opens when planning ends`() {
        val clock = MutableClock(Instant.parse("2026-12-02T00:00:00Z"))
        val id = stubOnePipeline()
        // The inventory answer arrives 100 s after the press, the walk takes 15 s (inside the 20 s planning deadline):
        // 115 s in all, more than the 45 s budget — a budget opened at the press would pause before the first step.
        every { client.inventory("acme") } answers {
            clock.advance(Duration.ofSeconds(SLOW_INVENTORY_SECONDS))
            inventoryAnswer()
        }
        every { walk.snapshot(any(), actor, any()) } answers {
            clock.advance(Duration.ofSeconds(SLOW_WALK_SECONDS))
            snapshotOfOneReleasedPipeline()
        }

        val run =
            serviceWith(clock) {
                "run-1"
            }.promote(workspace, "acme", actor, false, emptyList(), emptyList(), listOf("acme/p"), emptyList(), emptyList(), emptyList())

        run.state shouldBe PromotionRun.STATE_COMPLETED
        run.applied
            .single()
            .answer.objects
            ?.single()
            ?.id shouldBe id.toString()
    }

    @Test
    fun `A18 - one run id per press, the same in every step of it, and another for the next press`() {
        stubOnePipeline()
        var minted = 0
        val ids = serviceWith(java.time.Clock.systemUTC()) { "run-${++minted}" }
        val sent = mutableListOf<PromotionWire.Batch>()
        every { client.push(capture(sent)) } answers { appliedFor(sent.last()) }

        val first =
            ids.promote(
                workspace,
                "acme",
                actor,
                false,
                emptyList(),
                emptyList(),
                listOf("acme/p"),
                emptyList(),
                emptyList(),
                emptyList(),
            )
        val second =
            ids.promote(
                workspace,
                "acme",
                actor,
                false,
                emptyList(),
                emptyList(),
                listOf("acme/p"),
                emptyList(),
                emptyList(),
                emptyList(),
            )

        first.runId shouldBe "run-1"
        second.runId shouldBe "run-2"
        sent.map { it.runId } shouldBe listOf("run-1", "run-2")
    }

    @Test
    @Suppress("LongMethod") // two steps' stubs and each step's own lake rows asserted side by side
    fun `#791 per step - a plan of two steps sends each step the lake rows of its own entries and no other`() {
        val other = UUID.randomUUID()
        inventory()
        projection(
            StoredReleaseRow(pipelineId.toString(), "acme/p", "P", 1, "h1", StoredReleaseRow.POINTER_RELEASE, 1),
            StoredReleaseRow(other.toString(), "acme/q", "Q", 1, "h2", StoredReleaseRow.POINTER_RELEASE, 1),
        )
        every { pipelines.findReleasedVersions(workspace, pipelineId, any()) } returns listOf(StoredReleaseVersion(1, "h1", "acme/p"))
        every { pipelines.findReleasedVersions(workspace, other, any()) } returns listOf(StoredReleaseVersion(1, "h2", "acme/q"))
        every { walk.snapshot(any(), actor, any()) } returns snapshotOfOneReleasedPipeline()
        every { payloads.entryOf(workspace, FamilyKey.PIPELINE, any()) } answers {
            val release = thirdArg<PlannedRelease>()
            JsonNodeFactory.instance
                .objectNode()
                .put("id", release.id)
                .put("name", release.name)
                .put("version", release.version)
        }
        val index = mockk<co.datapipelines.application.lake.LakeReferenceIndexRepository>()
        listOf(pipelineId to "read_p", other to "read_q").forEach { (id, node) ->
            every {
                index.references(
                    co.datapipelines.application.lake.ScannedVersion(
                        workspace,
                        co.datapipelines.pipeline.release.ReleaseFamily.PIPELINE,
                        id,
                        1,
                    ),
                )
            } returns listOf(lakeReference(node))
        }
        val sent = mutableListOf<PromotionWire.Batch>()
        every { client.push(capture(sent)) } answers {
            val batch = firstArg<PromotionWire.Batch>()
            val id =
                batch.pipelines
                    .single()
                    .path("id")
                    .asText()
            PromotionTargetClient.Pushed.Applied(
                PromotionWire.Applied(
                    workspace = "acme",
                    sourceEnv = "dev",
                    templates = 0,
                    pipelines = 1,
                    objects =
                        listOf(
                            PromotionWire.AppliedObject("pipeline", id, true, 1, listOf(PromotionWire.AppliedOutcome(1, "added"))),
                        ),
                ),
            )
        }
        val lakeService =
            PromotionService(
                client = client,
                promotionProperties = PromotionProperties(target = PromotionProperties.Target("https://uat.example", "dpk_x.y")),
                deploymentName = "dev",
                views = views,
                sourceReads =
                    PromotionSourceReads(
                        stored,
                        walk,
                        pipelines,
                        templates,
                        sets,
                        visualizations,
                        dashboards,
                        StatementCeiling.NONE,
                    ),
                payloads = payloads,
                lakeReferences = PromotionLakeReferences(index),
                runIds = { "run-1" },
            )

        val run =
            lakeService.promote(
                workspace,
                "acme",
                actor,
                false,
                emptyList(),
                emptyList(),
                listOf("acme/p", "acme/q"),
                emptyList(),
                emptyList(),
                emptyList(),
            )

        run.state shouldBe PromotionRun.STATE_COMPLETED
        sent.size shouldBe 2
        sent.map { batch -> batch.lakeReferences.orEmpty().map { it.name to it.nodeId } } shouldBe
            listOf(listOf("acme/p" to "read_p"), listOf("acme/q" to "read_q"))
    }

    /** One resolved lake position of node [nodeId] (`north.events`). */
    private fun lakeReference(nodeId: String) =
        co.datapipelines.application.lake.LakeTableReference(
            ordinal = 0,
            nodeId = nodeId,
            selector = null,
            templateId = "t/read.sql",
            templateVersion = 1,
            datasourceName = "lake_main",
            writtenCatalog = null,
            writtenSchema = null,
            writtenTable = "events",
            resolved =
                co.datapipelines.application.lake
                    .LakeTableIdentity(listOf("north"), "events"),
            timeTravel = false,
            statementIndex = 0,
        )

    /**
     * Level 2 — R4.1's API clause: an API in the selection against a level-1 target is refused before any source read,
     * with the level it needs and the level reported. The source reads are STUBBED with valid rows, so a read that ran
     * would answer, not throw: the absence of each read is its own assertion.
     */
    @Test
    fun `R4-1's API clause - an API ticked against level 1 is steps_unsupported, required 2, reported 1, and none of the six reads runs`() {
        inventory()
        projection(StoredReleaseRow("id-p", "acme/p", "P", 1, "h", StoredReleaseRow.POINTER_RELEASE, 1))

        val refused =
            shouldThrow<ApiException> {
                service.promote(
                    workspace,
                    "acme",
                    actor,
                    false,
                    emptyList(),
                    emptyList(),
                    emptyList(),
                    emptyList(),
                    emptyList(),
                    listOf("/acme/v1/x"),
                )
            }

        refused.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_STEPS_UNSUPPORTED
        refused.details shouldBe mapOf("required" to 2, "reported" to 1)
        verify(exactly = 0) { templates.findStoredReleases(any(), any()) }
        verify(exactly = 0) { sets.findStoredReleases(any(), any()) }
        verify(exactly = 0) { pipelines.findStoredReleases(any(), any()) }
        verify(exactly = 0) { visualizations.findStoredReleases(any(), any()) }
        verify(exactly = 0) { dashboards.findStoredReleases(any(), any()) }
        verify(exactly = 0) { endpointVersions.findStoredReleases(any(), any()) }
    }

    @Test
    fun `the same selection without the API against level 1 - the six reads run and the plan is #523's`() {
        inventory()
        projection()
        every { pipelines.findByNameAnyStatus(workspace, "acme/nowhere") } returns null

        val refused = refusal(lensed = false, name = "acme/nowhere")

        refused.code shouldBe PromotionFamilies.notFound(FamilyKey.PIPELINE, "acme/nowhere").code
        verify(exactly = 1) { templates.findStoredReleases(workspace, any()) }
        verify(exactly = 1) { sets.findStoredReleases(workspace, any()) }
        verify(exactly = 1) { pipelines.findStoredReleases(workspace, any()) }
        verify(exactly = 1) { visualizations.findStoredReleases(workspace, any()) }
        verify(exactly = 1) { dashboards.findStoredReleases(workspace, any()) }
        verify(exactly = 1) { endpointVersions.findStoredReleases(workspace, any()) }
    }

    /**
     * The plan's level is the snapshot's own, 1 and 2, with ONE inventory request each: the REAL views over the client, so
     * the request counted is the client's own inventory read — one cached read per plan, and no fresh read.
     */
    @Test
    fun `plan's level - targetPromotionSteps is the snapshot's own, 1 and 2, with ONE inventory request each`() {
        every { client.targetBaseUrl } returns "https://uat.example"
        projection()
        val realViews = PromotableViews(stored, client, mockk(), mockk())
        val planner =
            PromotionService(
                client = client,
                promotionProperties = PromotionProperties(target = PromotionProperties.Target("https://uat.example", "dpk_x.y")),
                deploymentName = "dev",
                views = realViews,
                sourceReads =
                    PromotionSourceReads(stored, walk, pipelines, templates, sets, visualizations, dashboards, StatementCeiling.NONE),
                payloads = payloads,
                runIds = { "run-1" },
            )
        listOf(1, 2).forEach { level ->
            withClue("level $level") {
                val inventory =
                    PromotionWire.Inventory(
                        "uat",
                        false,
                        "acme",
                        promotionSteps = level,
                        storedReleases =
                            PromotionWire.StoredReleases(
                                emptyList(),
                                emptyList(),
                                emptyList(),
                                emptyList(),
                                emptyList(),
                                endpoints = if (level >= 2) emptyList() else null,
                            ),
                    )
                clearMocks(client, answers = false, recordedCalls = true, verificationMarks = true)
                every { client.cachedInventory("acme") } returns PromotionTargetClient.CachedInventory.Present(inventory)

                planner.plan(workspace, "acme").targetPromotionSteps shouldBe level
                verify(exactly = 1) { client.cachedInventory(any()) }
                verify(exactly = 0) { client.inventory(any()) }
            }
        }
    }

    @Test
    fun `plan - an older target is R4-1's upgrade sentence, an unreadable one its own code`() {
        every { client.targetBaseUrl } returns "https://uat.example"
        every { views.compute(workspace, "acme") } returns
            PromotableViews.Computed.Unavailable("steps_unsupported", PipelineErrorCodes.Versioning.PROMOTION_STEPS_UNSUPPORTED)
        shouldThrow<ApiException> { service.plan(workspace, "acme") }.message shouldBe PromotionMessages.UPGRADE

        every { views.compute(workspace, "acme") } returns PromotableViews.Computed.Unavailable("connect_refused", "pipeline.promotion.x")
        shouldThrow<DatapipelinesException> { service.plan(workspace, "acme") }.code shouldBe "pipeline.promotion.x"
    }

    @Test
    fun `plan - the five families' rows, the template rows the fifth member`() {
        every { client.targetBaseUrl } returns "https://uat.example"
        val inventory =
            PromotionWire.Inventory(
                "uat",
                false,
                "acme",
                promotionSteps = 1,
                storedReleases = PromotionWire.StoredReleases(emptyList(), emptyList(), emptyList(), emptyList(), emptyList()),
            )
        val view =
            PromotableView.of(
                PromotionStoredReleases.Projection(
                    templates = listOf(StoredReleaseRow("acme/sql/t", "acme/sql/t", "T", 2, "h", StoredReleaseRow.POINTER_RELEASE, 2)),
                    parameterSets = emptyList(),
                    pipelines = listOf(StoredReleaseRow("id-p", "acme/p", "P", 1, "h", StoredReleaseRow.POINTER_RELEASE, 1)),
                    visualizations = emptyList(),
                    dashboards = emptyList(),
                ),
                inventory,
            )
        every { views.compute(workspace, "acme") } returns PromotableViews.Computed.Ready(view, inventory)

        val plan = service.plan(workspace, "acme")

        plan.promotableTemplates.map { it.name } shouldContainExactly listOf("acme/sql/t")
        plan.promotable.map { it.name } shouldContainExactly listOf("acme/p")
        plan.examined shouldBe 1
        plan.targetDeployment shouldBe "uat"
    }

    /**
     * #791 §C at the sender, restored from the base's two cases (r8 D45, base lines 25 and 26): a step's reply with lake
     * warnings logs ONE line whose rows are ONE JSON string from the mapper, so a line break in a name stays escaped; a
     * reply without warnings, with total 0 or not compared, logs no lake line.
     */
    @Test
    fun `#791 a step reply with lake warnings logs ONE line - the rows as one escaped JSON string - and none without`() {
        stubOnePipeline()
        val warning =
            PromotionWire.LakeWarning(
                family = "pipeline",
                name = "acme/p",
                version = 1,
                nodeId = "n0",
                datasource = "lake_main",
                written = PromotionWire.LakeWrittenName(null, null, "ev\nents"),
                sender = PromotionWire.LakeIdentity(listOf("north"), "ev\nents"),
                target = PromotionWire.LakeIdentity(listOf("south"), "ev\nents"),
            )
        val logger = org.slf4j.LoggerFactory.getLogger(PromotionService::class.java) as ch.qos.logback.classic.Logger

        fun lakeLinesOf(warnings: PromotionWire.LakeWarnings?): List<String> {
            every { client.push(any()) } answers {
                val applied = appliedFor(firstArg()) as PromotionTargetClient.Pushed.Applied
                PromotionTargetClient.Pushed.Applied(applied.applied.copy(lakeWarnings = warnings))
            }
            return co.datapipelines.logcapture
                .capturingLogEvents(logger) { press(lensed = false, "acme/p") }
                .map { it.formattedMessage }
                .filter { it.startsWith("event=pipeline.promotion.lake_warnings") }
        }

        val lines = lakeLinesOf(PromotionWire.LakeWarnings(true, 51, listOf(warning)))
        lines.size shouldBe 1
        lines.single() shouldBe
            "event=pipeline.promotion.lake_warnings target=https://uat.example workspace=acme total=51 listed=1 rows=" +
            "[{\"family\":\"pipeline\",\"name\":\"acme/p\",\"version\":1,\"node_id\":\"n0\",\"datasource\":\"lake_main\"," +
            "\"written\":{\"catalog\":null,\"schema\":null,\"table\":\"ev\\nents\"}," +
            "\"sender\":{\"namespace\":[\"north\"],\"table\":\"ev\\nents\"}," +
            "\"target\":{\"namespace\":[\"south\"],\"table\":\"ev\\nents\"}}]"
        lines.single().contains('\n') shouldBe false
        listOf(null, PromotionWire.LakeWarnings(true, 0, emptyList()), PromotionWire.LakeWarnings.NOT_COMPARED).forEach {
            lakeLinesOf(it) shouldBe emptyList()
        }
    }

    /**
     * #791 §B on the wire, restored from the base's two cases (r8 D45, base lines 28 and 46): with the reader a step whose
     * entries have no lake row serializes `lake_references` as an EMPTY ARRAY; built without the reader the member is
     * absent from the serialized step, so an older receiver reads exactly the bytes it read before.
     */
    @Test
    fun `#791 lake_references is an empty array with the reader and no row, and no key at all without the reader`() {
        stubOnePipeline()
        val index = mockk<co.datapipelines.application.lake.LakeReferenceIndexRepository>()
        every { index.references(any()) } returns emptyList()
        val withReader =
            PromotionService(
                client = client,
                promotionProperties = PromotionProperties(target = PromotionProperties.Target("https://uat.example", "dpk_x.y")),
                deploymentName = "dev",
                views = views,
                sourceReads =
                    PromotionSourceReads(
                        stored,
                        walk,
                        pipelines,
                        templates,
                        sets,
                        visualizations,
                        dashboards,
                        StatementCeiling.NONE,
                    ),
                payloads = payloads,
                lakeReferences = PromotionLakeReferences(index),
                runIds = { "run-1" },
            )
        val mapper =
            co.datapipelines.pipeline.PipelineJson
                .objectMapper()

        fun sentBy(promotion: PromotionService): com.fasterxml.jackson.databind.JsonNode {
            val sent = slot<PromotionWire.Batch>()
            every { client.push(capture(sent)) } answers { appliedFor(firstArg()) }
            promotion.promote(
                workspace,
                "acme",
                actor,
                false,
                emptyList(),
                emptyList(),
                listOf("acme/p"),
                emptyList(),
                emptyList(),
                emptyList(),
            )
            return mapper.readTree(mapper.writeValueAsString(sent.captured))
        }

        val read = sentBy(withReader)
        read.has("lake_references") shouldBe true
        read.get("lake_references").isArray shouldBe true
        read.get("lake_references").size() shouldBe 0
        sentBy(service).has("lake_references") shouldBe false
    }

    // ---- r9 §B: the planning deadline from the projection to the complete plan (R11) -----------------------

    /**
     * #523 r9 (R11) — a press of an administrator (not lensed) whose ticked name is not in the projection reads the name
     * on the source; that read runs past the deadline. The press answers the ONE standalone refusal: `plan_limit_exceeded`
     * with exactly `{limit: plan_deadline_seconds, maximum}`, no offender; no run id, no plan-ready event, no push.
     */
    @Test
    fun `r9 B - the deadline passing in the administrator's name lookup is the standalone plan_limit_exceeded`() {
        val clock = MutableClock(Instant.parse("2026-12-02T00:00:00Z"))
        inventory()
        projection()
        every { pipelines.findByNameAnyStatus(workspace, "acme/x") } answers {
            clock.advance(PAST_THE_DEADLINE)
            null
        }

        val pressed = deadlinePress(clock, "acme/x")

        pressed.assertDeadlineRefusal()
        verify(exactly = 1) { pipelines.findByNameAnyStatus(workspace, "acme/x") }
    }

    /**
     * #523 r9 (R11) — the FIRST grouped projection read (templates) runs past the deadline: the same standalone refusal,
     * and none of the four later grouped reads is issued.
     */
    @Test
    fun `r9 B - the deadline passing in a grouped projection read is the standalone plan_limit_exceeded, no later read`() {
        val clock = MutableClock(Instant.parse("2026-12-02T00:00:00Z"))
        inventory()
        projection()
        every { templates.findStoredReleases(workspace, any()) } answers {
            clock.advance(PAST_THE_DEADLINE)
            emptyList()
        }

        val pressed = deadlinePress(clock, "acme/p")

        pressed.assertDeadlineRefusal()
        verify(exactly = 0) { sets.findStoredReleases(any(), any()) }
        verify(exactly = 0) { pipelines.findStoredReleases(any(), any()) }
    }

    /**
     * #523 r9 (R11) — every read of a one-release plan returns in time; the clock passes the deadline right AFTER the
     * walk's own check of its last read (the snapshot), while the planner computes the offenders and the order. The press
     * answers the standalone refusal before any plan is given back: no run id, no plan-ready event, no push.
     */
    @Test
    fun `r9 B - the deadline passing after the last read and before the plan is complete is the standalone plan_limit_exceeded`() {
        stubOnePipeline()
        val clock = CountingClock(Instant.parse("2026-12-02T00:00:00Z"))
        every { walk.snapshot(any(), actor, any()) } answers {
            // The walk reads the clock once more after this read returns (its own check); every read after that is late.
            clock.jumpAt = clock.calls + 2
            snapshotOfOneReleasedPipeline()
        }

        val pressed = deadlinePress(clock, "acme/p")

        pressed.assertDeadlineRefusal()
        verify(exactly = 1) { walk.snapshot(any(), actor, any()) }
    }

    // ---- r9 §C: a step whose body fails on the SOURCE -----------------------------------------------------

    /**
     * #523 r9 (D2, R5–R6) — the planned release is no longer RELEASED on the source when its body is built: the family's
     * catalogued not-found from [PromotionStepPayloads] is the run's stopped step `source_failed`, and no push is made.
     */
    @Test
    fun `r9 C - a catalogued failure building the step's body is the stopped step source_failed and no push`() {
        stubOnePipeline()
        every { payloads.entryOf(workspace, FamilyKey.PIPELINE, any()) } throws PromotionFamilies.notFound(FamilyKey.PIPELINE, "acme/p@1")

        val run = press(lensed = false, "acme/p")

        val stopped = run.asTree()["stopped"] as Map<*, *>
        run.state shouldBe PromotionRun.STATE_STOPPED
        stopped["kind"] shouldBe PromotionRun.KIND_SOURCE_FAILED
        stopped["source_error"] shouldBe
            mapOf("code" to PipelineErrorCodes.Execution.NOT_FOUND, "message" to "Pipeline 'acme/p@1' not found.")
        run.applied shouldBe emptyList()
        verify(exactly = 0) { client.push(any()) }
        verify(exactly = 1) { client.invalidate("acme") }
    }

    /** A deadline press: its refusal (or null), the run ids minted, the plan-ready events logged. */
    private class DeadlinePress(
        val refused: ApiException?,
        val minted: Int,
        val planReady: Int,
        val pushes: Int,
    ) {
        fun assertDeadlineRefusal() {
            io.kotest.assertions.assertSoftly {
                io.kotest.assertions.withClue("the standalone refusal") {
                    refused?.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_PLAN_LIMIT_EXCEEDED
                    refused?.details shouldBe
                        mapOf("limit" to PromotionRefusals.LIMIT_DEADLINE, "maximum" to PromotionProperties().planDeadlineSeconds)
                }
                io.kotest.assertions.withClue("no run id, no plan-ready event, no push") {
                    listOf(minted, planReady, pushes) shouldBe listOf(0, 0, 0)
                }
            }
        }
    }

    private fun deadlinePress(
        clock: java.time.Clock,
        name: String,
    ): DeadlinePress {
        var pushes = 0
        every { client.push(any()) } answers {
            pushes++
            appliedFor(firstArg())
        }
        var minted = 0
        val service = serviceWith(clock) { "run-${++minted}" }
        val logger = org.slf4j.LoggerFactory.getLogger(PromotionService::class.java) as ch.qos.logback.classic.Logger
        var refused: ApiException? = null
        val events =
            capturingLogEvents(logger) {
                refused =
                    try {
                        service.promote(
                            workspace,
                            "acme",
                            actor,
                            false,
                            emptyList(),
                            emptyList(),
                            listOf(name),
                            emptyList(),
                            emptyList(),
                            emptyList(),
                        )
                        null
                    } catch (e: ApiException) {
                        e
                    }
            }
        val planReady = events.count { it.formattedMessage.startsWith("event=pipeline.promotion.plan_ready") }
        return DeadlinePress(refused, minted, planReady, pushes)
    }

    /** A clock that stands still until [jumpAt] reads have been made, then reads an hour later; [calls] counts the reads. */
    private class CountingClock(
        private val start: Instant,
    ) : java.time.Clock() {
        var calls = 0
        var jumpAt = Int.MAX_VALUE

        override fun getZone(): java.time.ZoneId = java.time.ZoneOffset.UTC

        override fun withZone(zone: java.time.ZoneId): java.time.Clock = this

        override fun instant(): Instant {
            calls++
            return if (calls >= jumpAt) start.plus(PAST_THE_DEADLINE) else start
        }
    }

    /** One RESOLVED, RELEASED pipeline root with no edge: a plan of one release. */
    private val pipelineId: UUID = UUID.randomUUID()

    /** One released pipeline `acme/p` at 1 on an empty target, its payload and an applied answer. */
    private fun stubOnePipeline(): UUID {
        inventory()
        projection(StoredReleaseRow(pipelineId.toString(), "acme/p", "P", 1, "h1", StoredReleaseRow.POINTER_RELEASE, 1))
        every { pipelines.findReleasedVersions(workspace, pipelineId, any()) } returns listOf(StoredReleaseVersion(1, "h1", "acme/p"))
        every { walk.snapshot(any(), actor, any()) } returns snapshotOfOneReleasedPipeline()
        every { payloads.entryOf(workspace, FamilyKey.PIPELINE, any()) } returns
            JsonNodeFactory.instance
                .objectNode()
                .put("id", pipelineId.toString())
                .put("version", 1)
        every { client.push(any()) } answers { appliedFor(firstArg()) }
        return pipelineId
    }

    private fun inventoryAnswer() =
        PromotionWire.Inventory(
            "uat",
            false,
            "acme",
            promotionSteps = 1,
            storedReleases = PromotionWire.StoredReleases(emptyList(), emptyList(), emptyList(), emptyList(), emptyList()),
        )

    private fun appliedFor(batch: PromotionWire.Batch): PromotionTargetClient.Pushed =
        PromotionTargetClient.Pushed.Applied(
            PromotionWire.Applied(
                workspace = "acme",
                sourceEnv = "dev",
                templates = 0,
                pipelines = batch.pipelines.size,
                objects =
                    listOf(
                        PromotionWire.AppliedObject(
                            "pipeline",
                            pipelineId.toString(),
                            true,
                            1,
                            listOf(PromotionWire.AppliedOutcome(1, "added")),
                        ),
                    ),
            ),
        )

    private fun serviceWith(
        clock: java.time.Clock,
        runIds: () -> String,
    ) = PromotionService(
        client = client,
        promotionProperties = PromotionProperties(target = PromotionProperties.Target("https://uat.example", "dpk_x.y")),
        deploymentName = "dev",
        views = views,
        sourceReads = PromotionSourceReads(stored, walk, pipelines, templates, sets, visualizations, dashboards, StatementCeiling.NONE),
        payloads = payloads,
        clock = clock,
        runIds = runIds,
    )

    private class MutableClock(
        private var now: Instant,
    ) : java.time.Clock() {
        fun advance(by: Duration) {
            now = now.plus(by)
        }

        override fun getZone(): java.time.ZoneId = java.time.ZoneOffset.UTC

        override fun withZone(zone: java.time.ZoneId): java.time.Clock = this

        override fun instant(): Instant = now
    }

    private fun snapshotOfOneReleasedPipeline(): GraphSnapshot {
        val root =
            mockk<Node>(relaxed = true) {
                every { nodeId } returns "n1"
                every { family } returns FamilyKey.PIPELINE
                every { resolution } returns Resolution.RESOLVED
                every { lifecycle } returns Lifecycle.RELEASED
            }
        return mockk(relaxed = true) {
            every { roots } returns listOf("n1")
            every { node("n1") } returns root
            every { nodes } returns listOf(root)
            every { edges } returns emptyList()
            every { diagnostics } returns emptyList()
        }
    }

    private companion object {
        val DRAFT_ID = UUID.randomUUID().toString()
        val NOT_NEWER_ID = UUID.randomUUID().toString()
        const val SLOW_INVENTORY_SECONDS = 100L
        const val SLOW_WALK_SECONDS = 15L

        /** Past any configured planning deadline. */
        val PAST_THE_DEADLINE: Duration = Duration.ofHours(1)
    }
}
