package co.datapipelines.web.pipelines

import co.datapipelines.application.dependencies.ReleasePlanningWalk
import co.datapipelines.application.dependencies.StatementCeiling
import co.datapipelines.auth.PromotionProperties
import co.datapipelines.dependencies.Capabilities
import co.datapipelines.dependencies.Diagnostic
import co.datapipelines.dependencies.DiagnosticKind
import co.datapipelines.dependencies.Edge
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.GraphSnapshot
import co.datapipelines.dependencies.Lifecycle
import co.datapipelines.dependencies.LimitKind
import co.datapipelines.dependencies.LookupScope
import co.datapipelines.dependencies.Node
import co.datapipelines.dependencies.ObjectAddress
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.Relationship
import co.datapipelines.dependencies.Resolution
import co.datapipelines.dependencies.ResolvedIdentity
import co.datapipelines.dependencies.Selector
import co.datapipelines.dependencies.VersionInfo
import co.datapipelines.logcapture.capturingLogEvents
import co.datapipelines.parameters.ParameterSetRepository
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.release.ReleaseFamily
import co.datapipelines.pipeline.release.ReleaseNodeIdentity
import co.datapipelines.pipeline.release.ReleaseRefusal
import co.datapipelines.pipeline.release.StoredReleaseRow
import co.datapipelines.pipeline.release.StoredReleaseVersion
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.visualization.DashboardRepository
import co.datapipelines.visualization.VisualizationRepository
import co.datapipelines.web.api.ApiException
import co.datapipelines.web.pipelines.PromotionPlanDeadline.Phase
import io.kotest.assertions.withClue
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.longs.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.EnumMap
import java.util.UUID

/**
 * #523 r10 (R11, R3, R4.3) — the press's planning deadline ends CPU work IN PROGRESS, through [PromotionService.promote].
 *
 * Every case presses the same workspace of [COUNT] independent released pipelines twice. The CONTROL holds the injected
 * clock still: planning completes and gives its answer (the plan, or the completed refusal), and the work each planning
 * phase counted is recorded. The WITNESS moves the clock past the deadline from inside ONE named phase, at its
 * [EXPIRE_AT]-th unit of work — so the deadline passes after that phase's work has started, never at its entry. The
 * press must answer ONLY `plan_limit_exceeded` (`limit=plan_deadline_seconds`, `maximum` = the configured seconds) with
 * no run id, no plan-ready event and no push, the inventory cache cleared; and the phase must stop within one clock-read
 * interval of the move, its remaining work left unvisited. The final check after a phase would also refuse, so the
 * refusal alone proves nothing: the unvisited work is the assertion an in-loop check is needed for (the r10 plants
 * bypass the in-loop reads of one operation and go red exactly there).
 */
class PromotionPressDeadlineTest {
    private val workspace = UUID.fromString("00000000-0000-4000-8000-0000000005a3")
    private val actor = UUID.fromString("00000000-0000-4000-8000-0000000005a4")
    private val pipelines = mockk<PipelineRepository>()
    private val templates = mockk<TemplateRepository>()
    private val sets = mockk<ParameterSetRepository>()
    private val visualizations = mockk<VisualizationRepository>()
    private val dashboards = mockk<DashboardRepository>()
    private val walk = mockk<ReleasePlanningWalk>()
    private val client = mockk<PromotionTargetClient>()
    private val payloads = mockk<PromotionStepPayloads>()
    private val views = mockk<PromotableViews>()
    private val stored = PromotionStoredReleases(pipelines, templates, sets, visualizations, dashboards)
    private var releaseReads = 0
    private var pushes = 0

    /**
     * MockK keeps every mock's stubs and recorded calls in a JVM-wide registry, and each case here stubs answers over
     * [COUNT] snapshots and records thousands of calls. Released after each case: kept, they held about 110 MB live in
     * the web module's ONE test JVM (measured post-GC around this class), enough to push a later class's heap-measured
     * staging budget (`SubPipelineExecutionRunnerTest`) over its limit.
     */
    @AfterEach
    fun releaseMocks() {
        clearMocks(pipelines, templates, sets, visualizations, dashboards, walk, client, payloads, views)
    }

    // ---- the two graph operations of R3 ---------------------------------------------------------------------

    /**
     * The offender graph check (`PromotionOrder.unorderable`) with an offender already found by the walk (one pipeline's
     * tree stops at a builder LIMIT, rank 4): the control refuses with that offender; the witness's clock passes the
     * deadline inside the check's component traversal, and the press answers the standalone refusal instead — the
     * pending offender is never given back.
     */
    @Test
    fun `r10 A - expiry inside the offender graph check's traversal, with an offender pending, is the standalone refusal`() {
        val names = world(limitOnFirst = true)

        val control = press(names, expireAt = null)
        withClue("the control completes the check and answers the pending offender") {
            control.refused?.code shouldBe ReleaseFamily.PIPELINE.code(ReleaseRefusal.DEPENDENCY_LIMIT)
            offenders(control.refused).map { it["category"] } shouldBe listOf("incomplete")
            control.planReady shouldBe emptyList()
        }
        val witness = press(names, expireAt = Phase.CHECK_TRAVERSAL to EXPIRE_AT)

        witness.assertStandaloneRefusal()
        witness.assertStoppedInside(Phase.CHECK_TRAVERSAL, control)
        withClue("the check's graphs were built in time; nothing after the check ran") {
            witness.progress.at(Phase.CHECK_GRAPH) shouldBe control.progress.at(Phase.CHECK_GRAPH)
            listOf(Phase.OFFENDERS, Phase.STEPS_GRAPH, Phase.STEPS_ORDER).map(witness.progress::at) shouldBe listOf(0L, 0L, 0L)
        }
        verify(exactly = 2) { client.invalidate("acme") }
    }

    /**
     * The step ordering (`PromotionOrder.steps`) of a plan that stands: the control plans all [COUNT] steps and logs
     * the plan-ready event; the witness's clock passes the deadline inside the ordering loop after the graphs, the
     * offender check and the offenders all completed in time, and the press answers the standalone refusal.
     */
    @Test
    fun `r10 A - expiry inside the step ordering loop, after the check and the offenders completed, is the standalone refusal`() {
        val names = world()

        val control = press(names, expireAt = null)
        withClue("the control completes the order: every step planned, the run minted") {
            control.refused shouldBe null
            control.planReady.single() shouldBe
                "event=pipeline.promotion.plan_ready run_id=run-1 target=https://uat.example workspace=acme steps=$COUNT releases=$COUNT"
            val planned = checkNotNull(control.run).plan.steps
            planned.map { it.objects.single().name } shouldBe names
            control.run.state shouldBe PromotionRun.STATE_STOPPED
        }
        val witness = press(names, expireAt = Phase.STEPS_ORDER to EXPIRE_AT)

        witness.assertStandaloneRefusal()
        witness.assertStoppedInside(Phase.STEPS_ORDER, control)
        withClue("the graphs, the offender check and the offenders completed in time") {
            listOf(Phase.CHECK_GRAPH, Phase.CHECK_TRAVERSAL, Phase.OFFENDERS, Phase.STEPS_GRAPH).forEach { phase ->
                withClue(phase) { witness.progress.at(phase) shouldBe control.progress.at(phase) }
            }
        }
        verify(exactly = 2) { client.invalidate("acme") }
    }

    // ---- two passes outside the graphs ---------------------------------------------------------------------

    /** Row derivation (R2a over the projection): expiry inside it ends it; no release of any object is read. */
    @Test
    fun `r10 A - expiry inside the row derivation is the standalone refusal, and no release is read`() {
        val names = world()
        val control = press(names, expireAt = null)
        control.refused shouldBe null
        releaseReads shouldBe COUNT
        releaseReads = 0

        val witness = press(names, expireAt = Phase.ROWS to EXPIRE_AT)

        witness.assertStandaloneRefusal()
        witness.assertStoppedInside(Phase.ROWS, control)
        withClue("no selection, no walk, no release read") {
            listOf(Phase.SELECTION, Phase.WALK).map(witness.progress::at) shouldBe listOf(0L, 0L)
            releaseReads shouldBe 0
        }
    }

    /**
     * The offenders after the graph check — every planned release uses a datasource the target does not report (rank 7):
     * the control refuses with all [COUNT] of them; expiry inside the offender passes is the standalone refusal, with no
     * datasource offender given back.
     */
    @Test
    fun `r10 A - expiry inside the offender passes after the graph check is the standalone refusal`() {
        val names = world(missingDatasources = true)
        val control = press(names, expireAt = null)
        withClue("the control answers every missing datasource") {
            control.refused?.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_MISSING_DATASOURCES
            control.refused?.details?.get("total") shouldBe COUNT
        }

        val witness = press(names, expireAt = Phase.OFFENDERS to EXPIRE_AT)

        witness.assertStandaloneRefusal()
        witness.assertStoppedInside(Phase.OFFENDERS, control)
        withClue("the graph check completed in time") {
            witness.progress.at(Phase.CHECK_TRAVERSAL) shouldBe control.progress.at(Phase.CHECK_TRAVERSAL)
        }
    }

    // ---- harness ----------------------------------------------------------------------------------------

    /** The work each phase counted, by the press's own counts; the clock moves when [expireAt] is reached. */
    private class Progress(
        private val clock: MutableClock,
        private val expireAt: Pair<Phase, Long>?,
    ) : PromotionPlanDeadline.Observer {
        private val units = EnumMap<Phase, Long>(Phase::class.java)

        /** The counts at the moment the clock moved; null when it never did. */
        var moved: Map<Phase, Long>? = null

        override fun visited(
            phase: Phase,
            units: Long,
        ) {
            this.units[phase] = units
            if (moved == null && expireAt == phase to units) {
                clock.advance(PAST_THE_DEADLINE)
                moved = this.units.toMap()
            }
        }

        fun at(phase: Phase): Long = units[phase] ?: 0L
    }

    private class Pressed(
        val refused: ApiException?,
        val run: PromotionRun?,
        val minted: Int,
        val planReady: List<String>,
        val pushes: Int,
        val progress: Progress,
    ) {
        fun assertStandaloneRefusal() {
            withClue("the ONE standalone refusal, exactly") {
                refused?.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_PLAN_LIMIT_EXCEEDED
                refused?.details shouldBe mapOf("limit" to PromotionRefusals.LIMIT_DEADLINE, "maximum" to DEADLINE_SECONDS)
            }
            withClue("no run id, no plan-ready event, no push, no run") {
                listOf(minted, planReady.size, pushes) shouldBe listOf(0, 0, 0)
                run shouldBe null
            }
        }

        /**
         * The phase stopped IN PROGRESS: the clock moved at its [EXPIRE_AT]-th unit, after the work had started, and the
         * phase visited fewer units than the control's complete pass — at most one clock-read interval after the move.
         */
        fun assertStoppedInside(
            phase: Phase,
            control: Pressed,
        ) {
            val total = control.progress.at(phase)
            val visited = progress.at(phase)
            println(
                "event=promotion.r10.witness phase=$phase expire_at=$EXPIRE_AT visited=$visited total=$total " +
                    "unvisited=${total - visited}",
            )
            withClue("the clock moved inside $phase, at its unit $EXPIRE_AT of $total") {
                progress.moved?.get(phase) shouldBe EXPIRE_AT
                total shouldBeGreaterThan EXPIRE_AT + PromotionPlanDeadline.INTERVAL
            }
            withClue("$phase left work unvisited: visited $visited of the control's $total units") {
                visited shouldBeLessThan total
            }
            withClue("$phase stopped within one clock-read interval of the move") {
                visited - EXPIRE_AT shouldBeLessThanOrEqual PromotionPlanDeadline.INTERVAL.toLong()
            }
        }
    }

    private fun press(
        names: List<String>,
        expireAt: Pair<Phase, Long>?,
    ): Pressed {
        val clock = MutableClock(START)
        val progress = Progress(clock, expireAt)
        var minted = 0
        val service =
            PromotionService(
                client = client,
                promotionProperties =
                    PromotionProperties(
                        target = PromotionProperties.Target("https://uat.example", "dpk_x.y"),
                        maxPlanVersions = MAX_VERSIONS,
                        planDeadlineSeconds = DEADLINE_SECONDS,
                    ),
                deploymentName = "dev",
                views = views,
                sourceReads =
                    PromotionSourceReads(stored, walk, pipelines, templates, sets, visualizations, dashboards, StatementCeiling.NONE),
                payloads = payloads,
                clock = clock,
                planningObserver = progress,
                runIds = { "run-${++minted}" },
            )
        pushes = 0
        val logger = LoggerFactory.getLogger(PromotionService::class.java) as ch.qos.logback.classic.Logger
        var refused: ApiException? = null
        var run: PromotionRun? = null
        val events =
            capturingLogEvents(logger) {
                try {
                    run = service.promote(workspace, "acme", actor, false, emptyList(), emptyList(), names, emptyList(), emptyList())
                } catch (e: ApiException) {
                    refused = e
                }
            }
        val planReady = events.map { it.formattedMessage }.filter { it.startsWith("event=pipeline.promotion.plan_ready") }
        return Pressed(refused, run, minted, planReady, pushes, progress)
    }

    /**
     * [COUNT] released pipelines at version 1, none on the target, none pinning another; optionally the first one's tree
     * stopped at a builder LIMIT, or each one using its own datasource the target does not report. Building a step's
     * body fails on the source, so a control's run stops at its first step without a push.
     */
    private fun world(
        limitOnFirst: Boolean = false,
        missingDatasources: Boolean = false,
    ): List<String> {
        val names = (0 until COUNT).map { "acme/p_%05d".format(it) }
        val ids = names.associateWith { UUID.nameUUIDFromBytes(it.toByteArray()) }
        val nameOf = ids.entries.associate { (name, id) -> id to name }
        every { client.targetBaseUrl } returns "https://uat.example"
        every { client.invalidate("acme") } returns Unit
        every { client.inventory("acme") } returns
            PromotionWire.Inventory(
                "uat",
                false,
                "acme",
                promotionSteps = 1,
                storedReleases = PromotionWire.StoredReleases(emptyList(), emptyList(), emptyList(), emptyList(), emptyList()),
            )
        every { templates.findStoredReleases(workspace) } returns emptyList()
        every { sets.findStoredReleases(workspace) } returns emptyList()
        every { visualizations.findStoredReleases(workspace) } returns emptyList()
        every { dashboards.findStoredReleases(workspace) } returns emptyList()
        every { pipelines.findStoredReleases(workspace) } returns
            names.map { StoredReleaseRow(ids.getValue(it).toString(), it, it, 1, "h-$it", StoredReleaseRow.POINTER_RELEASE, 1) }
        every { pipelines.findReleasedVersions(workspace, any()) } answers {
            releaseReads++
            val name = nameOf.getValue(secondArg())
            listOf(StoredReleaseVersion(1, "h-$name", name))
        }
        val snapshots =
            names.associateWith { name ->
                snapshotOf(
                    name,
                    ids.getValue(name),
                    limit = limitOnFirst && name == names.first(),
                    datasource = if (missingDatasources) "lake_${name.substringAfter('_')}" else null,
                )
            }
        every { walk.snapshot(any(), actor, any()) } answers { snapshots.getValue(firstArg<ReleaseNodeIdentity>().entityId) }
        every { payloads.entryOf(workspace, FamilyKey.PIPELINE, any()) } throws PromotionFamilies.notFound(FamilyKey.PIPELINE, "gone")
        every { client.push(any()) } answers {
            pushes++
            throw AssertionError("a push was made")
        }
        return names
    }

    private fun snapshotOf(
        name: String,
        id: UUID,
        limit: Boolean,
        datasource: String?,
    ): GraphSnapshot {
        val root = node("n0", FamilyKey.PIPELINE, name, 1, id.toString(), "h-$name", Lifecycle.RELEASED)
        val nodes = arrayListOf(root)
        val edges = ArrayList<Edge>()
        datasource?.let {
            nodes += node("n1", FamilyKey.DATASOURCE, it, null, "ds-$it", null, null)
            edges += edge(root, nodes.last())
        }
        val found = if (limit) listOf(Diagnostic(DiagnosticKind.LIMIT, "n0", null, "limit", LimitKind.entries.first(), 3)) else emptyList()
        val complete = found.isEmpty()
        return GraphSnapshot(
            1,
            listOf("n0"),
            nodes,
            edges,
            found,
            complete,
            if (complete) true else null,
            if (complete) emptyList() else null,
            Instant.EPOCH,
            "x",
        )
    }

    @Suppress("LongParameterList") // a node's seven facts, as PromotionPlannerTest builds them
    private fun node(
        nodeId: String,
        family: FamilyKey,
        name: String,
        version: Int?,
        entity: String,
        hash: String?,
        lifecycle: Lifecycle?,
    ) = Node(
        nodeId = nodeId,
        identity = ResolvedIdentity(family, OwnerScope.Workspace(workspace), entity, version),
        requestedAddress = ObjectAddress(family, LookupScope(workspace), name),
        requestedSelector = version?.let { Selector.ExactVersion(it) } ?: Selector.Entity,
        name = name,
        displayName = name,
        subtype = null,
        versionInfo = version?.let { VersionInfo.Artifact(it) } ?: VersionInfo.Unversioned,
        resolution = Resolution.RESOLVED,
        lifecycle = lifecycle,
        operational = null,
        capabilities = Capabilities.NONE,
        currentVersion = version,
        bodyHash = hash,
        generation = null,
        observations = emptyList(),
    )

    private fun edge(
        from: Node,
        to: Node,
    ) = Edge(
        edgeId = "e-${to.nodeId}",
        fromNodeId = from.nodeId,
        toNodeId = to.nodeId,
        relationship = Relationship.entries.firstOrNull { it.from == from.family && it.to == to.family } ?: Relationship.entries.first(),
        sourcePath = null,
        requestedSelector = to.requestedSelector,
        resolvedVersion = to.versionInfo?.number,
        constraints = emptyList(),
    )

    @Suppress("UNCHECKED_CAST")
    private fun offenders(refusal: ApiException?): List<Map<String, Any?>> = refusal?.details?.get("offenders") as List<Map<String, Any?>>

    private class MutableClock(
        private var now: Instant,
    ) : Clock() {
        fun advance(by: Duration) {
            now = now.plus(by)
        }

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): Instant = now
    }

    private companion object {
        const val COUNT = 2000
        const val MAX_VERSIONS = 5000
        const val DEADLINE_SECONDS = 20
        const val EXPIRE_AT = 1000L
        val START: Instant = Instant.parse("2026-12-03T00:00:00Z")
        val PAST_THE_DEADLINE: Duration = Duration.ofHours(1)
    }
}
