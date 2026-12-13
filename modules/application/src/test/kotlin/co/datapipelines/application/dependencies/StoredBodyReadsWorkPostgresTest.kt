package co.datapipelines.application.dependencies

import co.datapipelines.application.SharedPostgres
import co.datapipelines.application.dependencies.ReleasePlanningSnapshotWorkTest.MutableClock
import co.datapipelines.dependencies.Deadline
import co.datapipelines.dependencies.DeadlineExceeded
import co.datapipelines.dependencies.GraphSnapshot
import co.datapipelines.parameters.ParameterSetRepository
import co.datapipelines.pipeline.PipelineDeserializer
import co.datapipelines.pipeline.release.ReleaseFamily
import co.datapipelines.pipeline.release.ReleaseNodeIdentity
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.ints.shouldBeGreaterThan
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
 * #523 r14 (r12 §D bullets 2 and 3, D60) — each remaining stored-body read is a D50.2 unit operation with a clock read
 * immediately before and immediately after it, over PostgreSQL with the production providers inside the production
 * snapshot walk. `ArtifactRepository.versionOf` has r13's control (`StoredBodyDecodeWorkPostgresTest`).
 *
 * The clock moves past both deadlines WHILE the [Read]'s body is read — before the instrumented column read or decode is
 * delegated, so inside the bracket — at the [Read.moveAt]-th such read of the walk. Each mapper also reads the clock
 * before the next row's body, so "row k+1 is not decoded" holds whether or not the after-read is there. What only the
 * after-read owns (D60) is observed instead, independently of the meter:
 *
 * - a repository's row bracket ([Read.PARAMETER_SET_ROW], [Read.TEMPLATE_ROW], [Read.PIPELINE_ROW]): the statement's result
 *   set never advances past row k — the provider never takes a further row — and, for the parameter set, whose walk reads
 *   one row, no parameter of the decoded body is ever taken by the provider;
 * - the pipeline decode ([Read.PIPELINE_DECODE], `PipelineReleaseFamily.kt:160–161`): no node of body k is taken by the
 *   extraction that follows the decode.
 *
 * RED (D60): the bracket's after-read alone removed — the per-row property belongs to the bracket.
 */
class StoredBodyReadsWorkPostgresTest {
    private val jdbc = NamedParameterJdbcTemplate(SharedPostgres.dataSource())
    private val seed = ReleaseArtifactSeed(jdbc, SharedPostgres.ownerJdbc)

    /** The read under control: the statement it marks, the column read inside its bracket, and the read the clock moves at. */
    enum class Read(
        val marker: String,
        val column: String,
        val moveAt: Int,
    ) {
        /** `ParameterSetRepository.versionOf` (`:1332–1334`): a set of [PARAMETERS] parameters, the walk's one set row. */
        PARAMETER_SET_ROW("parameter_set_versions", "body_json", moveAt = 1),

        /** `TemplateRepository.findReleaseVersions` (`:226–228`): a pipeline pinning [ROWS] templates, one batch. */
        TEMPLATE_ROW("live_current_version", "body", moveAt = MOVE_AT),

        /** `PipelineRepository.findVersionNodesByName` (`:526–528`): a pipeline of [ROWS] children; read 1 is the root's. */
        PIPELINE_ROW("ELSE v.body_json::TEXT END AS body_json", "body_json", moveAt = 1 + MOVE_AT),

        /** `PipelineReleaseFamily.node`'s decode: the same children; decode 1 is the root's. */
        PIPELINE_DECODE("ELSE v.body_json::TEXT END AS body_json", "body_json", moveAt = 1 + MOVE_AT),
    }

    @BeforeEach
    fun reset() {
        seed.reset()
    }

    @ParameterizedTest
    @EnumSource(Read::class)
    fun `the held clock - every row read and every body decoded, and the metered snapshot is the unmetered walk's`(read: Read) {
        val root = store(read)
        val held = Observed(read, moveAt = null)

        val metered = held.walk().snapshot(root, seed.userId, Deadline.after(CALLER, held.clock))
        val rows = held.reads.statements.map { it.rows }
        val decodes = held.decodes
        val taken = held.taken.visited
        val unmetered: GraphSnapshot = held.unmetered(root)

        println("event=promotion.r14.body.control read=$read rows=$rows decodes=$decodes taken=$taken")
        withClue("every row of the marked statements read") { rows shouldBe expectedRows(read) }
        ProductionPlanning.requireSame(metered, unmetered)
    }

    @ParameterizedTest
    @EnumSource(Read::class)
    fun `expiry inside the read of body k - the after-read stops the walk before anything takes row k+1 or body k`(read: Read) {
        val root = store(read)
        val witness = Observed(read, moveAt = read.moveAt)

        shouldThrow<DeadlineExceeded> { witness.walk().snapshot(root, seed.userId, Deadline.after(CALLER, witness.clock)) }

        val statement = witness.reads.statements.last()
        println(
            "event=promotion.r14.body.witness read=$read move_at=${read.moveAt} rows_fetched=${statement.rows} " +
                "column_reads=${statement.reads} decodes=${witness.decodes} taken_after=${witness.taken.visited}",
        )
        withClue("the clock moved inside the read") { witness.moved shouldBe true }
        when (read) {
            Read.PARAMETER_SET_ROW -> {
                withClue("the decoded set's after-read stopped the walk: no parameter of it was taken by the provider") {
                    witness.taken.visited shouldBe 0
                }
            }

            Read.TEMPLATE_ROW -> {
                withClue("row $MOVE_AT's after-read stopped the read: the result set never advanced to row ${MOVE_AT + 1}") {
                    statement.rows shouldBe MOVE_AT
                    ROWS shouldBeGreaterThan MOVE_AT + 1
                }
            }

            Read.PIPELINE_ROW -> {
                withClue("child row $MOVE_AT's after-read stopped the read: the result set never advanced to row ${MOVE_AT + 1}") {
                    statement.rows shouldBe MOVE_AT
                    ROWS shouldBeGreaterThan MOVE_AT + 1
                }
            }

            Read.PIPELINE_DECODE -> {
                withClue("body ${read.moveAt}'s after-read stopped the walk: no node of it was taken, no later body decoded") {
                    witness.taken.visited shouldBe 0
                    witness.decodes shouldBe read.moveAt
                }
            }
        }
    }

    /** The statements' row counts under the held clock. */
    private fun expectedRows(read: Read): List<Int> =
        when (read) {
            Read.PARAMETER_SET_ROW -> listOf(1)
            Read.TEMPLATE_ROW -> listOf(ROWS)
            Read.PIPELINE_ROW, Read.PIPELINE_DECODE -> listOf(1, ROWS)
        }

    /** Stores [read]'s fixture; answers the root's identity. */
    private fun store(read: Read): ReleaseNodeIdentity =
        when (read) {
            Read.PARAMETER_SET_ROW -> {
                seed.template(SELECTOR, 1)
                seed.parameterSet(SET, 1, selectors = List(PARAMETERS) { SELECTOR to 1 })
                seed.identity(ReleaseFamily.PARAMETER_SET, SET, 1)
            }

            Read.TEMPLATE_ROW -> {
                val templates = List(ROWS) { "acme/sql/t$it" to 1 }
                templates.forEach { (name, version) -> seed.template(name, version) }
                seed.pipeline(ROOT, 1, templates = templates)
                seed.identity(ReleaseFamily.PIPELINE, ROOT, 1)
            }

            Read.PIPELINE_ROW, Read.PIPELINE_DECODE -> {
                seed.template(SELECTOR, 1)
                val children = List(ROWS) { "acme/feeds/c$it" to 1 }
                children.forEach { (name, version) -> seed.pipeline(name, version, templates = List(CHILD_NODES) { SELECTOR to 1 }) }
                seed.pipeline(ROOT, 1, children = children)
                seed.identity(ReleaseFamily.PIPELINE, ROOT, 1)
            }
        }

    /**
     * One run's instruments: the database side observed through [ObservedReads] (the clock moves at the [moveAt]-th
     * instrumented column read, except for the decode, where it moves inside the [moveAt]-th decode); the provider's
     * takes of the decoded set's parameters, or of decoded body [moveAt]'s nodes, counted in [taken].
     */
    private inner class Observed(
        private val read: Read,
        private val moveAt: Int?,
    ) {
        val clock = MutableClock(START)
        val taken = Tally(clock, moveAt = null, by = Duration.ZERO)
        var moved = false
            private set
        var decodes = 0
            private set

        private fun move() {
            moved = true
            clock.advance(PAST_BOTH)
        }

        val reads =
            ObservedReads(SharedPostgres.dataSource(), read.marker, read.column) { index ->
                if (read != Read.PIPELINE_DECODE && index == moveAt) move()
            }

        private val manager = DataSourceTransactionManager(reads.dataSource)
        private val ceiling = PostgresStatementCeiling(reads.dataSource)

        private val sets =
            spyk(ParameterSetRepository(ceiling.jdbc)).also { spy ->
                every { spy.findVersionsByName(any(), any(), any()) } answers {
                    callOriginal().map { version ->
                        taken.armed = false
                        version.copy(body = version.body.copy(parameters = CountingList(version.body.parameters, taken::take))).also {
                            taken.armed = true
                        }
                    }
                }
            }

        private val deserializer =
            spyk(PipelineDeserializer()).also { spy ->
                every { spy.readOrThrow(any()) } answers {
                    val index = ++decodes
                    if (read == Read.PIPELINE_DECODE && index == moveAt) move()
                    val pipeline = callOriginal()
                    if (index != moveAt) {
                        pipeline
                    } else {
                        taken.armed = false
                        pipeline.copy(nodes = CountingList(pipeline.nodes, taken::take)).also { taken.armed = true }
                    }
                }
            }

        private val registry = ProductionPlanning.registry(ceiling, sets = sets, deserializer = deserializer)

        fun walk(): ReleasePlanningWalk = ProductionPlanning.walk(registry, manager, clock, OWN)

        fun unmetered(root: ReleaseNodeIdentity) = ProductionPlanning.unmetered(registry, manager, clock, root, seed.userId)
    }

    private companion object {
        const val ROWS = 60
        const val MOVE_AT = 20
        const val PARAMETERS = 64
        const val CHILD_NODES = 3
        const val SELECTOR = "acme/sql/selector"
        const val SET = "acme/sets/filters"
        const val ROOT = "acme/feeds/root"
        val START: Instant = Instant.parse("2026-12-03T00:00:00Z")
        val OWN: Duration = Duration.ofSeconds(30)
        val CALLER: Duration = Duration.ofSeconds(20)
        val PAST_BOTH: Duration = Duration.ofHours(1)
    }
}
