package co.datapipelines.web.pipelines

import co.datapipelines.application.dependencies.PostgresStatementCeiling
import co.datapipelines.application.dependencies.ReleasePlanningDeadline
import co.datapipelines.application.dependencies.ReleasePlanningLimits
import co.datapipelines.application.dependencies.ReleasePlanningWalk
import co.datapipelines.application.dependencies.dashboard.DashboardReleaseProvider
import co.datapipelines.auth.PromotionProperties
import co.datapipelines.dependencies.Deadline
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.FamilyRegistry
import co.datapipelines.dependencies.WorkMeter
import co.datapipelines.logcapture.capturingLogEvents
import co.datapipelines.parameters.ParameterSetRepository
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.release.ReleaseBounds
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.visualization.DashboardBody
import co.datapipelines.visualization.DashboardRepository
import co.datapipelines.visualization.ParameterBinding
import co.datapipelines.visualization.VisualizationRepository
import co.datapipelines.web.SharedPostgres
import co.datapipelines.web.api.ApiException
import co.datapipelines.web.config.DependencyGraphNonArtifactConfiguration
import co.datapipelines.web.release.ReleaseArtifactSeed
import co.datapipelines.web.release.ReleaseConfiguration
import io.kotest.assertions.withClue
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.mockk.confirmVerified
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * #523 r12 §D, the press boundary (Cadence's third correction) — a planning deadline that passes INSIDE a provider's
 * loop, on the real press path: [PromotionService.promote] over PostgreSQL with the production providers of every
 * reachable family and the production source reads, the target a mock. The dashboard provider's binding loop is the
 * loop: the real [DashboardRepository] is spied so that the decoded body's bindings count each one taken (independently
 * of the meter), and the clock moves past every deadline at the [MOVE_AT]-th binding.
 *
 * The press answers ONLY `pipeline.promotion.plan_limit_exceeded` with exactly `limit=plan_deadline_seconds` and
 * `maximum` = the configured seconds; the target's inventory cache is invalidated; no run id is minted, no
 * `pipeline.promotion.plan_ready` event is logged, no step payload is built and nothing is pushed. The binding loop
 * stopped in progress, within one meter interval of the move. The held clock is the control: the same press plans.
 *
 * #523 r16 (D67): the same boundary when the clock passes the press deadline as the snapshot opens (its own deadline
 * opened, far longer than the press's): the walk runs under the press's expiry as it was opened, so it ends there.
 */
class PromotionProviderExpiryPressTest {
    private val dataSource = SharedPostgres.dataSource()
    private val seed = ReleaseArtifactSeed(NamedParameterJdbcTemplate(dataSource), SharedPostgres.ownerJdbc)
    private val manager = DataSourceTransactionManager(dataSource)
    private val ceiling = PostgresStatementCeiling(dataSource)

    @BeforeEach
    fun store() {
        seed.reset()
        seed.pipeline(PIPELINE, 1)
        seed.dashboard(BOARD, 1, pipelines = List(SOURCES) { PIPELINE to 1 }, bound = List(BINDINGS) { "p_%03d".format(it) })
    }

    @Test
    fun `the held clock - the same press plans, every binding visited`() {
        val held = press(moveAt = null)

        println("event=promotion.r13.press.control state=${held.run?.state} bindings=${held.visited} minted=${held.minted}")
        withClue("the press planned and minted its run: ${held.refused?.code}") {
            held.refused shouldBe null
            held.minted shouldBe 1
            held.planReady shouldBe 1
        }
        held.visited shouldBe SOURCES * BINDINGS
    }

    @Test
    fun `expiry inside the dashboard provider's binding loop - only plan_limit_exceeded, nothing minted, logged or pushed`() {
        val witness = press(moveAt = MOVE_AT)

        println(
            "event=promotion.r13.press.witness move_at=$MOVE_AT visited=${witness.visited} total=${SOURCES * BINDINGS} " +
                "code=${witness.refused?.code} details=${witness.refused?.details}",
        )
        withClue("the ONE standalone refusal, exactly") {
            witness.refused?.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_PLAN_LIMIT_EXCEEDED
            witness.refused?.code shouldBe "pipeline.promotion.plan_limit_exceeded"
            witness.refused?.details shouldBe mapOf("limit" to "plan_deadline_seconds", "maximum" to DEADLINE_SECONDS)
        }
        withClue("no run id, no plan-ready event, no step payload, no push") {
            listOf(witness.minted, witness.planReady, witness.payloadsBuilt) shouldBe listOf(0, 0, 0)
        }
        withClue("the target was asked for its inventory once and its cache invalidated once, nothing else") {
            verify(exactly = 1) { witness.client.inventory(seed.workspaceName()) }
            verify(exactly = 1) { witness.client.invalidate(seed.workspaceName()) }
            verify(atLeast = 0) { witness.client.targetBaseUrl }
            confirmVerified(witness.client)
        }
        withClue("the binding loop stopped in progress, within one interval of the move") {
            witness.visited shouldBeLessThan SOURCES * BINDINGS
            witness.visited - MOVE_AT shouldBeLessThanOrEqual WorkMeter.INTERVAL
            SOURCES * BINDINGS shouldBeGreaterThan MOVE_AT + WorkMeter.INTERVAL
        }
    }

    @Test
    fun `the clock passes the press deadline as the snapshot opens - only plan_limit_exceeded, no provider work, nothing pushed`() {
        val witness = press(moveAt = null, passPressAtOpen = true)

        println(
            "event=promotion.r16.press.open code=${witness.refused?.code} details=${witness.refused?.details} bindings=${witness.visited}",
        )
        withClue("the ONE standalone refusal, exactly") {
            witness.refused?.code shouldBe "pipeline.promotion.plan_limit_exceeded"
            witness.refused?.details shouldBe mapOf("limit" to "plan_deadline_seconds", "maximum" to DEADLINE_SECONDS)
        }
        withClue("no run id, no plan-ready event, no step payload, no push, no binding visited") {
            listOf(witness.minted, witness.planReady, witness.payloadsBuilt, witness.visited) shouldBe listOf(0, 0, 0, 0)
        }
        withClue("the target was asked for its inventory once and its cache invalidated once, nothing else") {
            verify(exactly = 1) { witness.client.inventory(seed.workspaceName()) }
            verify(exactly = 1) { witness.client.invalidate(seed.workspaceName()) }
            verify(atLeast = 0) { witness.client.targetBaseUrl }
            confirmVerified(witness.client)
        }
    }

    private class Pressed(
        val client: PromotionTargetClient,
        val payloadsBuilt: Int,
        val refused: ApiException?,
        val run: PromotionRun?,
        val minted: Int,
        val planReady: Int,
        val visited: Int,
    )

    /**
     * One press of the stored dashboard; the clock moves past every deadline at the [moveAt]-th binding taken. With
     * [passPressAtOpen], the snapshot's own deadline is [OWN_AT_OPEN] long and the clock moves past the press deadline
     * (and not past the snapshot's own) right after that deadline opens.
     */
    private fun press(
        moveAt: Int?,
        passPressAtOpen: Boolean = false,
    ): Pressed {
        val clock = MutableClock(START)
        var visited = 0
        val counted: () -> Unit = { if (++visited == moveAt) clock.advance(PAST_EVERY_DEADLINE) }
        val reads = pressReads(clock, counted, passPressAtOpen)
        val workspace = seed.workspaceName()
        val client = target(workspace)
        // A step payload is the first thing after a completed plan: the control's run stops there, the witness never gets here.
        val payloads = mockk<PromotionStepPayloads>()
        var payloadsBuilt = 0
        // A value-class matcher (`any()` for a FamilyKey) cannot be built by mockk: one stub per family.
        FAMILIES.forEach { family ->
            every { payloads.stepEntryOf(seed.workspaceId, family, any(), any()) } answers {
                payloadsBuilt++
                throw PromotionFamilies.notFound(family, "the control stops at its first step")
            }
        }
        FAMILIES.forEach { family -> every { payloads.readDefinition(seed.workspaceId, family, any(), any()) } returns null }
        var minted = 0
        val service =
            PromotionService(
                client = client,
                promotionProperties =
                    PromotionProperties(
                        target = PromotionProperties.Target("https://uat.example", "dpk_x.y"),
                        planDeadlineSeconds = DEADLINE_SECONDS,
                    ),
                deploymentName = "dev",
                views = mockk(),
                sourceReads = reads,
                payloads = payloads,
                clock = clock,
                runIds = { java.util.UUID(0, (++minted).toLong()).toString() },
            )
        val logger = LoggerFactory.getLogger(PromotionService::class.java) as ch.qos.logback.classic.Logger
        var refused: ApiException? = null
        var run: PromotionRun? = null
        val events =
            capturingLogEvents(logger) {
                try {
                    run =
                        service.promote(
                            seed.workspaceId,
                            workspace,
                            seed.userId,
                            false,
                            emptyList(),
                            emptyList(),
                            emptyList(),
                            emptyList(),
                            listOf(BOARD),
                            emptyList(),
                        )
                } catch (e: ApiException) {
                    refused = e
                }
            }
        val planReady = events.count { it.formattedMessage.startsWith("event=pipeline.promotion.plan_ready") }
        return Pressed(client, payloadsBuilt, refused, run, minted, planReady, visited)
    }

    /** The press's source reads: with [passPressAtOpen], the clock passes the press deadline as the snapshot opens. */
    private fun pressReads(
        clock: MutableClock,
        counted: () -> Unit,
        passPressAtOpen: Boolean,
    ): PromotionSourceReads =
        if (passPressAtOpen) {
            sourceReads(clock, counted, OWN_AT_OPEN) { clock.advance(Duration.ofSeconds(DEADLINE_SECONDS.toLong())) }
        } else {
            sourceReads(clock, counted)
        }

    /** The target: its URL, an inventory holding none of the stored releases, and its cache invalidation; nothing else. */
    private fun target(workspace: String): PromotionTargetClient {
        val client = mockk<PromotionTargetClient>()
        every { client.targetBaseUrl } returns "https://uat.example"
        every { client.invalidate(workspace) } returns Unit
        every { client.inventory(workspace) } returns
            PromotionWire.Inventory(
                envelopeVersion = PromotionWire.ENVELOPE_VERSION,
                deployment = "uat",
                authoringEnabled = false,
                workspace = workspace,
                families =
                    linkedMapOf(
                        "template" to PromotionWire.FamilyInventory(),
                        "parameter_set" to PromotionWire.FamilyInventory(),
                        "pipeline" to PromotionWire.FamilyInventory(),
                        "visualization" to PromotionWire.FamilyInventory(),
                        "dashboard" to PromotionWire.FamilyInventory(),
                        "api_endpoint" to PromotionWire.FamilyInventory(),
                    ),
            )
        return client
    }

    /** The production source reads over every reachable family's production provider; the dashboard reader is spied. */
    private fun sourceReads(
        clock: Clock,
        counted: () -> Unit,
        own: Duration? = null,
        opened: () -> Unit = {},
    ): PromotionSourceReads {
        val release = ReleaseConfiguration()
        val dashboards =
            spyk(DashboardRepository(ceiling.jdbc)).also { spy ->
                every { spy.findVersionsByName(any(), any(), any()) } answers {
                    callOriginal().map { it.copy(body = countingBindings(it.body, counted)) }
                }
            }
        val registry =
            FamilyRegistry.production(
                listOf(
                    release.pipelineDependencyFamily(ceiling),
                    release.templateDependencyFamily(ceiling),
                    release.parameterSetDependencyFamily(ceiling),
                    release.visualizationDependencyFamily(ceiling),
                    // ReleaseConfiguration.dashboardDependencyFamily's own construction, over the spied reader.
                    DashboardReleaseProvider(dashboards, TemplateRepository(ceiling.jdbc), ceiling).descriptor(),
                    DependencyGraphNonArtifactConfiguration().datasourceDependencyFamily(ceiling),
                ),
            )
        val limits = ReleasePlanningLimits()
        val walk =
            ReleasePlanningWalk(
                registry,
                ReleaseBounds(),
                ReleasePlanningWalk.planningTransaction(manager),
                ReleasePlanningWalk.speculativeReads(manager),
                ReleasePlanningDeadline { Deadline.after(own ?: limits.metadataTimeout, clock).also { opened() } },
                clock = clock,
                planning = limits,
            )
        val jdbc = ceiling.jdbc
        return PromotionSourceReads(
            PromotionStoredReleases(
                PipelineRepository(jdbc),
                TemplateRepository(jdbc),
                ParameterSetRepository(jdbc),
                VisualizationRepository(jdbc),
                DashboardRepository(jdbc),
                co.datapipelines.application.endpoints
                    .PublishedEndpointVersionRepository(jdbc),
            ),
            walk,
            ceiling,
            transactions = ReleasePlanningWalk.planningTransaction(manager),
            statementLimit = limits.statementTimeout,
        )
    }

    /** [body] with each source's bindings counting each binding taken from their `values`. */
    private fun countingBindings(
        body: DashboardBody,
        counted: () -> Unit,
    ): DashboardBody = body.copy(sources = body.sources.map { it.copy(parameters = CountingBindings(it.parameters, counted)) })

    /** A source's bindings whose `values` iterator counts each binding taken; equal to the plain map it wraps. */
    private class CountingBindings(
        private val inner: Map<String, ParameterBinding>,
        private val taken: () -> Unit,
    ) : Map<String, ParameterBinding> by inner {
        override val values: Collection<ParameterBinding>
            get() =
                object : AbstractCollection<ParameterBinding>() {
                    override val size: Int = inner.size

                    override fun iterator(): Iterator<ParameterBinding> {
                        val each = inner.values.iterator()
                        return object : Iterator<ParameterBinding> {
                            override fun hasNext(): Boolean = each.hasNext()

                            override fun next(): ParameterBinding {
                                if (!each.hasNext()) throw NoSuchElementException()
                                taken()
                                return each.next()
                            }
                        }
                    }
                }

        override fun equals(other: Any?): Boolean = inner == (if (other is CountingBindings) other.inner else other)

        override fun hashCode(): Int = inner.hashCode()

        override fun toString(): String = inner.toString()
    }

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

    private fun ReleaseArtifactSeed.workspaceName(): String = "w_${workspaceId.toString().replace("-", "")}"

    private companion object {
        const val SOURCES = 10
        const val BINDINGS = 300
        const val MOVE_AT = 500
        const val DEADLINE_SECONDS = 120
        val OWN_AT_OPEN: Duration = Duration.ofSeconds(DEADLINE_SECONDS * 10L)
        const val PIPELINE = "acme/feeds/source"
        const val BOARD = "acme/boards/board"
        val FAMILIES =
            listOf(FamilyKey.TEMPLATE, FamilyKey.PARAMETER_SET, FamilyKey.PIPELINE, FamilyKey.VISUALIZATION, FamilyKey.DASHBOARD)
        val START: Instant = Instant.parse("2026-12-03T00:00:00Z")
        val PAST_EVERY_DEADLINE: Duration = Duration.ofHours(1)
    }
}
