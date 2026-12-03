package co.datapipelines.application.dependencies

import co.datapipelines.application.SharedPostgres
import co.datapipelines.application.dependencies.ReleasePlanningSnapshotWorkTest.MutableClock
import co.datapipelines.application.dependencies.dashboard.DashboardReleaseProvider
import co.datapipelines.application.dependencies.datasource.DatasourceDependencyFamily
import co.datapipelines.application.dependencies.parameterset.ParameterSetReleaseProvider
import co.datapipelines.application.dependencies.template.TemplateReleaseProvider
import co.datapipelines.application.dependencies.visualization.VisualizationReleaseProvider
import co.datapipelines.datasources.DatasourceRepository
import co.datapipelines.dependencies.Authority
import co.datapipelines.dependencies.CycleHandling
import co.datapipelines.dependencies.Deadline
import co.datapipelines.dependencies.DeadlineExceeded
import co.datapipelines.dependencies.DependencyWalker
import co.datapipelines.dependencies.FamilyRegistry
import co.datapipelines.dependencies.GraphSnapshot
import co.datapipelines.dependencies.MetadataSnapshot
import co.datapipelines.dependencies.Purpose
import co.datapipelines.dependencies.ResolveContext
import co.datapipelines.dependencies.WorkMeter
import co.datapipelines.parameters.ParameterSetRepository
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.release.ReleaseBounds
import co.datapipelines.pipeline.release.ReleaseFamily
import co.datapipelines.pipeline.release.ReleaseNodeIdentity
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.visualization.DashboardBody
import co.datapipelines.visualization.DashboardRepository
import co.datapipelines.visualization.ParameterBinding
import co.datapipelines.visualization.VisualizationRepository
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.spyk
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import java.time.Duration
import java.time.Instant

/**
 * #523 r12 §D / r13 — the PRODUCTION [DashboardReleaseProvider] over a dashboard stored in PostgreSQL and read through
 * the real [DashboardRepository], inside the production `ReleasePlanningWalk.snapshot`, with every other family's
 * production provider registered: each of the provider's extraction loops whose length the stored body decides stops in
 * progress at the planning deadline.
 *
 * The test counts each loop's work ITSELF, independently of the walk's meter: a spy on the real repository returns the
 * rows it read with the decoded body's collections wrapped ([Counted]), so every element the provider's loop takes is
 * counted where it is taken — a binding of a source's `parameters`, a source of `sources`, an occurrence of
 * `visualizations`. The clock moves past both deadlines when that count reaches [MOVE_AT].
 *
 * - Held clock: the metered snapshot completes, every element visited, and it equals the unmetered walker's snapshot —
 *   roots, nodes, edges, diagnostics, the three flags and the fingerprint.
 * - Expiry: the snapshot ends with the caller's [DeadlineExceeded], elements of that loop left unvisited, at most one
 *   meter interval ([WorkMeter.INTERVAL]) of them after the move.
 *
 * Each [Loop]'s fixture is shaped so that ONLY that loop's own `work.unit()` can reach the next clock read in time: with it
 * bypassed, the loop runs to its end and the witness's "elements left unvisited" assertion is the one that fails.
 */
class DashboardProviderWorkPostgresTest {
    private val dataSource = SharedPostgres.dataSource()
    private val seed = ReleaseArtifactSeed(NamedParameterJdbcTemplate(dataSource))
    private val manager = DataSourceTransactionManager(dataSource)
    private val ceiling = PostgresStatementCeiling(dataSource)

    /** The stored dashboard each loop is measured on: [sources] sources of [bindings] literal bindings, [occurrences] charts. */
    enum class Loop(
        val sources: Int,
        val bindings: Int,
        val occurrences: Int,
    ) {
        /** `parameterNames`: each binding of each source. Few sources, so their own units cannot reach a read in time. */
        BINDINGS(sources = 10, bindings = 300, occurrences = 1),

        /** `pinsOf`: each source pipeline (the second pass over `sources`; the first is `parameterNames`'). */
        SOURCES(sources = 2000, bindings = 0, occurrences = 1),

        /** `pinsOf`: each visualization occurrence. */
        OCCURRENCES(sources = 1, bindings = 0, occurrences = 2000),
        ;

        /** The elements [Counted] counts before this loop starts: `parameterNames`' own pass over `sources`. */
        val before: Int get() = if (this == SOURCES) sources else 0

        /** How many elements this loop visits in one complete extraction. */
        val total: Int
            get() =
                when (this) {
                    BINDINGS -> sources * bindings
                    SOURCES -> sources
                    OCCURRENCES -> occurrences
                }

        /** The count of [Counted] at which the clock moves: inside this loop, [MOVE_AT] elements in. */
        val moveAt: Int get() = before + MOVE_AT
    }

    @BeforeEach
    fun reset() {
        seed.reset()
    }

    @ParameterizedTest
    @EnumSource(Loop::class)
    fun `the held clock - every element visited, and the metered snapshot is the unmetered walk's`(loop: Loop) {
        val root = store(loop)
        val held = Counted(loop, moveAt = null)

        val metered = held.walk().snapshot(root, seed.userId, Deadline.after(CALLER, held.clock))
        val visited = held.visited
        val unmetered = held.unmetered(root)

        println("event=promotion.r13.dashboard.control loop=$loop visited=$visited total=${loop.total} edges=${metered.edges.size}")
        withClue("every element of the loop visited under the held clock") { visited shouldBe loop.before + loop.total }
        metered.roots shouldBe unmetered.roots
        metered.nodes shouldBe unmetered.nodes
        metered.edges shouldBe unmetered.edges
        metered.diagnostics shouldBe unmetered.diagnostics
        listOf(metered.complete, metered.acyclic, metered.dependencyFirst) shouldBe
            listOf(unmetered.complete, unmetered.acyclic, unmetered.dependencyFirst)
        metered.internalFingerprint shouldBe unmetered.internalFingerprint
    }

    @ParameterizedTest
    @EnumSource(Loop::class)
    fun `expiry inside the loop - the caller's DeadlineExceeded within one interval, elements left unvisited`(loop: Loop) {
        val root = store(loop)
        val witness = Counted(loop, moveAt = loop.moveAt)

        shouldThrow<DeadlineExceeded> { witness.walk().snapshot(root, seed.userId, Deadline.after(CALLER, witness.clock)) }

        val inLoop = witness.visited - loop.before
        println(
            "event=promotion.r13.dashboard.witness loop=$loop move_at=$MOVE_AT visited=$inLoop total=${loop.total} " +
                "unvisited=${loop.total - inLoop} after_move=${inLoop - MOVE_AT}",
        )
        withClue("the clock moved inside the loop") { witness.moved shouldBe true }
        withClue("the loop left elements unvisited: $inLoop of ${loop.total}, the move at $MOVE_AT") {
            inLoop shouldBeLessThan loop.total
        }
        withClue("it stopped within one interval of the move") {
            inLoop - MOVE_AT shouldBeLessThanOrEqual WorkMeter.INTERVAL
            loop.total shouldBeGreaterThan MOVE_AT + WorkMeter.INTERVAL
        }
    }

    /** Stores the dashboard [loop] is measured on, its pipeline and its visualization; answers the dashboard's identity. */
    private fun store(loop: Loop): ReleaseNodeIdentity {
        seed.pipeline(PIPELINE, 1)
        seed.visualization(CHART, 1)
        seed.dashboard(
            BOARD,
            1,
            pipelines = List(loop.sources) { PIPELINE to 1 },
            visualizations = List(loop.occurrences) { CHART to 1 },
            literals = List(loop.bindings) { "l$it" },
        )
        return seed.identity(ReleaseFamily.DASHBOARD, BOARD, 1)
    }

    /**
     * One run's instruments: the real dashboard repository, spied so that the body it decoded comes back with [loop]'s
     * collection counting each element taken; the clock moves past both deadlines when the count reaches [moveAt].
     */
    private inner class Counted(
        private val loop: Loop,
        private val moveAt: Int?,
    ) {
        val clock = MutableClock(START)
        var visited = 0
            private set
        var moved = false
            private set

        private fun take() {
            if (++visited == moveAt) {
                moved = true
                clock.advance(PAST_BOTH)
            }
        }

        private val dashboards =
            spyk(DashboardRepository(ceiling.jdbc)).also { spy ->
                every { spy.findVersionsByName(any(), any(), any()) } answers {
                    callOriginal().map { it.copy(body = counting(it.body)) }
                }
            }

        private fun counting(body: DashboardBody): DashboardBody =
            when (loop) {
                Loop.BINDINGS -> body.copy(sources = body.sources.map { it.copy(parameters = CountingBindings(it.parameters, ::take)) })
                Loop.SOURCES -> body.copy(sources = CountingList(body.sources, ::take))
                Loop.OCCURRENCES -> body.copy(visualizations = CountingList(body.visualizations, ::take))
            }

        /** Every reachable family's production provider, as `ReleaseConfiguration` and the graph configuration build them. */
        private val registry =
            FamilyRegistry.production(
                listOf(
                    PipelineReleaseFamily.descriptor(PipelineRepository(ceiling.jdbc), ceiling),
                    TemplateReleaseProvider(TemplateRepository(ceiling.jdbc), ceiling).descriptor(),
                    ParameterSetReleaseProvider(ParameterSetRepository(ceiling.jdbc), TemplateRepository(ceiling.jdbc), ceiling)
                        .descriptor(),
                    VisualizationReleaseProvider(VisualizationRepository(ceiling.jdbc), ceiling).descriptor(),
                    DashboardReleaseProvider(dashboards, ceiling).descriptor(),
                    DatasourceDependencyFamily.descriptor(DatasourceRepository(ceiling.jdbc), ceiling),
                ),
            )

        /** The production planner's snapshot walk: its own deadline [OWN] after the clock's now. */
        fun walk(): ReleasePlanningWalk =
            ReleasePlanningWalk(
                registry,
                ReleaseBounds(),
                ReleasePlanningWalk.planningTransaction(manager),
                ReleasePlanningWalk.speculativeReads(manager),
                ReleasePlanningDeadline.after(OWN, clock),
                clock,
            )

        /** The same walk with no meter and no deadline, in the same kind of transaction: what the snapshot must equal. */
        fun unmetered(root: ReleaseNodeIdentity): GraphSnapshot =
            checkNotNull(
                ReleasePlanningWalk.planningTransaction(manager).execute {
                    DependencyWalker(
                        registry,
                        ReleaseGraphLimits.of(ReleaseBounds(), ReleasePlanningLimits.DEFAULT),
                        clock,
                        CycleHandling.STOP,
                    ).walk(
                        listOf(ReleaseDependencyFamilies.request(root)),
                        ResolveContext(
                            root.workspaceId,
                            MetadataSnapshot.SINGLE_REPEATABLE_READ,
                            Purpose.RELEASE_PLANNING,
                            Authority.Member(seed.userId),
                            Deadline.none(),
                            ReleasePlanningWalk.speculativeReads(manager),
                        ),
                    )
                },
            )
    }

    /** A source's bindings whose `values` count each binding taken; equal to the plain map they wrap. */
    private class CountingBindings(
        private val inner: Map<String, ParameterBinding>,
        private val taken: () -> Unit,
    ) : Map<String, ParameterBinding> by inner {
        override val values: Collection<ParameterBinding>
            get() = CountingList(inner.values.toList(), taken)

        override fun equals(other: Any?): Boolean = inner == (if (other is CountingBindings) other.inner else other)

        override fun hashCode(): Int = inner.hashCode()

        override fun toString(): String = inner.toString()
    }

    /** A list whose iterator counts each element taken; equal to the plain list it wraps. */
    private class CountingList<T>(
        private val inner: List<T>,
        private val taken: () -> Unit,
    ) : List<T> by inner {
        override fun iterator(): Iterator<T> {
            val each = inner.iterator()
            return object : Iterator<T> {
                override fun hasNext(): Boolean = each.hasNext()

                override fun next(): T {
                    if (!each.hasNext()) throw NoSuchElementException()
                    taken()
                    return each.next()
                }
            }
        }

        override fun equals(other: Any?): Boolean = inner == (if (other is CountingList<*>) other.inner else other)

        override fun hashCode(): Int = inner.hashCode()

        override fun toString(): String = inner.toString()
    }

    private companion object {
        const val MOVE_AT = 500
        const val PIPELINE = "acme/feeds/source"
        const val CHART = "acme/charts/chart"
        const val BOARD = "acme/boards/board"
        val START: Instant = Instant.parse("2026-12-03T00:00:00Z")
        val OWN: Duration = Duration.ofSeconds(30)
        val CALLER: Duration = Duration.ofSeconds(20)
        val PAST_BOTH: Duration = Duration.ofHours(1)
    }
}
