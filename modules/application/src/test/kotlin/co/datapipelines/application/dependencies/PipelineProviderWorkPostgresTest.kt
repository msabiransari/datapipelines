package co.datapipelines.application.dependencies

import co.datapipelines.application.SharedPostgres
import co.datapipelines.application.dependencies.ReleasePlanningSnapshotWorkTest.MutableClock
import co.datapipelines.dependencies.Deadline
import co.datapipelines.dependencies.DeadlineExceeded
import co.datapipelines.dependencies.DependencyProvider
import co.datapipelines.dependencies.ObjectRequest
import co.datapipelines.dependencies.Outcome
import co.datapipelines.dependencies.Reference
import co.datapipelines.dependencies.ResolveContext
import co.datapipelines.dependencies.WorkMeter
import co.datapipelines.pipeline.PipelineDeserializer
import co.datapipelines.pipeline.release.ReleaseFamily
import co.datapipelines.pipeline.release.ReleaseNodeIdentity
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.spyk
import io.mockk.unmockkObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import java.time.Duration
import java.time.Instant

/**
 * #523 r14 (r12 §D bullet 2, D60) — the PRODUCTION pipeline provider over a pipeline stored in PostgreSQL, read through
 * the real `PipelineRepository` and decoded by the real `PipelineDeserializer`, inside the production snapshot walk with
 * every reachable family's provider: each of its four passes over one stored body stops in progress at the deadline.
 *
 * The fixture is one pipeline of [NODES] DQL nodes, each pinning one template and reading one datasource — the save
 * path's own cap is `DagRules.MAX_NODES` (1000), so this is an admitted body at that cap, and each pass holds more than
 * one meter interval: [NODES] nodes, pins and datasource references.
 *
 * The test counts each pass's elements itself, independently of the meter, by wrapping the collection the pass iterates
 * ([CountingList]): the decoded body's `nodes` through a spy on the real deserializer (`pinsOf` takes them first,
 * `DatasourceEdges.ofPipeline` second); the resolved node's `pins` and `datasources` through [Observing], a provider that
 * hands every call to the production one and only wraps those two lists of what it answered; and the list
 * `pinReferences` returns, through a spy on `ReleaseDependencyFamilies` (the concatenation's first loop).
 *
 * RED (D60): the pass's own `unit()` removed. No other clock read falls inside any of the four passes, so the pass then
 * runs to its end and the "left unvisited" assertion is the one that fails.
 */
class PipelineProviderWorkPostgresTest {
    private val dataSource = SharedPostgres.dataSource()
    private val jdbc = NamedParameterJdbcTemplate(dataSource)
    private val seed = ReleaseArtifactSeed(jdbc, SharedPostgres.ownerJdbc)
    private val manager = DataSourceTransactionManager(dataSource)
    private val ceiling = PostgresStatementCeiling(dataSource)

    /**
     * The passes over one stored pipeline, with the elements the [Tally] counts before each starts ([before]) and in a
     * whole walk ([held]: both passes over `nodes` take the same wrapped list).
     */
    enum class Pass(
        val before: Int,
        val held: Int = NODES,
    ) {
        /** `PipelineDependencySource.pinsOf`: each node's pin. */
        PINS_OF(before = 0, held = 2 * NODES),

        /** `DatasourceEdges.ofPipeline`: each node's datasource references (the second pass over `nodes`). */
        DATASOURCE_EDGES(before = NODES, held = 2 * NODES),

        /** `ReleaseDependencyFamilies.pinReferences`: each pin's reference. */
        PIN_REFERENCES(before = 0),

        /** `outgoing`'s concatenation, its first loop: each pin reference collected. */
        CONCATENATION_PINS(before = 0),

        /** `outgoing`'s concatenation, its second loop: each datasource reference collected. */
        CONCATENATION_DATASOURCES(before = 0),
    }

    @BeforeEach
    fun reset() {
        seed.reset()
    }

    @AfterEach
    fun release() {
        unmockkObject(ReleaseDependencyFamilies)
    }

    @ParameterizedTest
    @EnumSource(Pass::class)
    fun `the held clock - every element visited by the pass, and the metered snapshot is the unmetered walk's`(pass: Pass) {
        val root = store()
        val held = Run(pass, moveAt = null)

        val metered = held.walk().snapshot(root, seed.userId, Deadline.after(CALLER, held.clock))
        val visited = held.tally.visited
        val unmetered = held.unmetered(root)

        println("event=promotion.r14.pipeline.control pass=$pass visited=$visited total=$NODES edges=${metered.edges.size}")
        withClue("every element of the pass visited under the held clock") { visited shouldBe pass.held }
        ProductionPlanning.requireSame(metered, unmetered)
    }

    @ParameterizedTest
    @EnumSource(Pass::class)
    fun `expiry inside the pass - the caller's DeadlineExceeded within one interval, elements left unvisited`(pass: Pass) {
        val root = store()
        val witness = Run(pass, moveAt = pass.before + MOVE_AT)

        shouldThrow<DeadlineExceeded> { witness.walk().snapshot(root, seed.userId, Deadline.after(CALLER, witness.clock)) }

        val inPass = witness.tally.visited - pass.before
        println(
            "event=promotion.r14.pipeline.witness pass=$pass move_at=$MOVE_AT visited=$inPass total=$NODES " +
                "unvisited=${NODES - inPass} after_move=${inPass - MOVE_AT}",
        )
        withClue("the clock moved inside the pass") { witness.tally.moved shouldBe true }
        withClue("the pass left elements unvisited: $inPass of $NODES, the move at $MOVE_AT") { inPass shouldBeLessThan NODES }
        withClue("it stopped within one interval of the move") {
            inPass - MOVE_AT shouldBeLessThanOrEqual WorkMeter.INTERVAL
            NODES shouldBeGreaterThan MOVE_AT + WorkMeter.INTERVAL
        }
    }

    /** The template, the datasource and the pipeline of [NODES] nodes; answers the pipeline's identity. */
    private fun store(): ReleaseNodeIdentity {
        seed.template(TEMPLATE, 1)
        NonArtifactSeed(jdbc, SharedPostgres.ownerJdbc).apply {
            adopt(seed.userId, seed.workspaceId)
            datasource(DATASOURCE)
        }
        seed.pipeline(PIPELINE, 1, templates = List(NODES) { TEMPLATE to 1 }, source = DATASOURCE)
        return seed.identity(ReleaseFamily.PIPELINE, PIPELINE, 1)
    }

    /** One run's instruments: [pass]'s collection counts each element taken; the clock moves at the [moveAt]-th. */
    private inner class Run(
        private val pass: Pass,
        moveAt: Int?,
    ) {
        val clock = MutableClock(START)
        val tally = Tally(clock, moveAt, PAST_BOTH)

        private val deserializer =
            spyk(PipelineDeserializer()).also { spy ->
                if (pass == Pass.PINS_OF || pass == Pass.DATASOURCE_EDGES) {
                    every { spy.readOrThrow(any()) } answers {
                        val pipeline = callOriginal()
                        tally.armed = false
                        pipeline.copy(nodes = CountingList(pipeline.nodes, tally::take)).also { tally.armed = true }
                    }
                }
            }

        private val registry =
            ProductionPlanning.registry(ceiling, deserializer = deserializer, pipelineProvider = { Observing(it, pass, tally) })

        init {
            if (pass == Pass.CONCATENATION_PINS) {
                mockkObject(ReleaseDependencyFamilies)
                every { ReleaseDependencyFamilies.pinReferences(ReleaseFamily.PIPELINE, any(), any()) } answers {
                    CountingList(callOriginal(), tally::take)
                }
            }
        }

        fun walk(): ReleasePlanningWalk = ProductionPlanning.walk(registry, manager, clock, OWN)

        fun unmetered(root: ReleaseNodeIdentity) = ProductionPlanning.unmetered(registry, manager, clock, root, seed.userId)
    }

    /**
     * The production pipeline provider, observed: every call is handed to [real]; of what its metered `resolveMany`
     * answered, only [pass]'s list of each resolved node — its pins or its datasource references — is wrapped to count.
     */
    private class Observing(
        private val real: DependencyProvider<PipelineReleaseNode>,
        private val pass: Pass,
        private val tally: Tally,
    ) : DependencyProvider<PipelineReleaseNode> by real {
        override fun resolveMany(
            requests: List<ObjectRequest>,
            context: ResolveContext,
            work: WorkMeter,
        ): Map<ObjectRequest, Outcome<PipelineReleaseNode>> =
            real.resolveMany(requests, context, work).mapValues { (_, outcome) ->
                if (outcome is Outcome.Resolved) outcome.copy(body = observed(outcome.body)) else outcome
            }

        override fun outgoing(
            resolved: Outcome.Resolved<PipelineReleaseNode>,
            work: WorkMeter,
        ): List<Reference> = real.outgoing(resolved, work)

        private fun observed(body: PipelineReleaseNode): PipelineReleaseNode =
            when (pass) {
                Pass.PIN_REFERENCES -> body.copy(node = body.node.copy(pins = CountingList(body.node.pins, tally::take)))
                Pass.CONCATENATION_DATASOURCES -> body.copy(datasources = CountingList(body.datasources, tally::take))
                else -> body
            }
    }

    private companion object {
        const val NODES = 1000
        const val MOVE_AT = 500
        const val TEMPLATE = "acme/sql/read"
        const val DATASOURCE = "pg"
        const val PIPELINE = "acme/feeds/wide"
        val START: Instant = Instant.parse("2026-12-03T00:00:00Z")
        val OWN: Duration = Duration.ofSeconds(30)
        val CALLER: Duration = Duration.ofSeconds(20)
        val PAST_BOTH: Duration = Duration.ofHours(1)
    }
}
