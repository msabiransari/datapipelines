package co.datapipelines.application.dependencies

import co.datapipelines.application.SharedPostgres
import co.datapipelines.application.dependencies.ReleasePlanningSnapshotWorkTest.MutableClock
import co.datapipelines.dependencies.Deadline
import co.datapipelines.dependencies.DeadlineExceeded
import co.datapipelines.dependencies.WorkMeter
import co.datapipelines.pipeline.release.ReleaseFamily
import co.datapipelines.pipeline.release.ReleaseNodeIdentity
import co.datapipelines.templates.TemplateRepository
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
 * #523 r14 (r12 §D bullet 2, D60) — the PRODUCTION `TemplateReleaseProvider` over a template stored in PostgreSQL, read
 * through the real `TemplateRepository`, inside the production snapshot walk with every reachable family's provider: its
 * two extraction passes over a stored template's `imports` stop in progress at the planning deadline.
 *
 * The fixture is one template importing one library [IMPORTS] times under distinct aliases. The save path admits it: no
 * validator caps how many imports a template declares (`LibraryResolver` caps the closure's DEPTH at 10, the aliases are
 * distinct and match `IMPORT_ALIAS`, and the body is far below `max-request-bytes`), so each pass holds more than one
 * meter interval.
 *
 * The test counts each pass's elements itself: a spy on the real repository hands the provider each row it read with the
 * template's `imports` wrapped ([CountingList]); `importsOf` takes them first, the zip second.
 *
 * - Held clock: every import visited by both passes, and the metered snapshot equals the unmetered walk's.
 * - Expiry: the clock moves past both deadlines [MOVE_AT] elements into the pass; at most [WorkMeter.INTERVAL] further
 *   elements of that pass are visited, and elements are left unvisited.
 *
 * RED (D60): the pass's own `work.unit()` removed. No other clock read falls inside either pass, so the pass then runs to
 * its end and the "left unvisited" assertion is the one that fails.
 */
class TemplateProviderWorkPostgresTest {
    private val dataSource = SharedPostgres.dataSource()
    private val seed = ReleaseArtifactSeed(NamedParameterJdbcTemplate(dataSource), SharedPostgres.ownerJdbc)
    private val manager = DataSourceTransactionManager(dataSource)
    private val ceiling = PostgresStatementCeiling(dataSource)

    /** The two passes over one template's imports, in the order the provider runs them. */
    enum class Pass(
        val before: Int,
    ) {
        /** `TemplateReleaseProvider.importsOf`: each import's exact library version and field path. */
        IMPORTS_OF(before = 0),

        /** `references`' zip of those pairs with the imports: each import's reference and alias. */
        ZIP(before = IMPORTS),
    }

    @BeforeEach
    fun reset() {
        seed.reset()
    }

    @ParameterizedTest
    @EnumSource(Pass::class)
    fun `the held clock - every import visited by the pass, and the metered snapshot is the unmetered walk's`(pass: Pass) {
        val root = store()
        val held = Run(moveAt = null)

        val metered = held.walk().snapshot(root, seed.userId, Deadline.after(CALLER, held.clock))
        val visited = held.tally.visited
        val unmetered = held.unmetered(root)

        println("event=promotion.r14.template.control pass=$pass visited=$visited total=$IMPORTS edges=${metered.edges.size}")
        withClue("both passes visited every import under the held clock") { visited shouldBe 2 * IMPORTS }
        ProductionPlanning.requireSame(metered, unmetered)
    }

    @ParameterizedTest
    @EnumSource(Pass::class)
    fun `expiry inside the pass - the caller's DeadlineExceeded within one interval, imports left unvisited`(pass: Pass) {
        val root = store()
        val witness = Run(moveAt = pass.before + MOVE_AT)

        shouldThrow<DeadlineExceeded> { witness.walk().snapshot(root, seed.userId, Deadline.after(CALLER, witness.clock)) }

        val inPass = witness.tally.visited - pass.before
        println(
            "event=promotion.r14.template.witness pass=$pass move_at=$MOVE_AT visited=$inPass total=$IMPORTS " +
                "unvisited=${IMPORTS - inPass} after_move=${inPass - MOVE_AT}",
        )
        withClue("the clock moved inside the pass") { witness.tally.moved shouldBe true }
        withClue("the pass left imports unvisited: $inPass of $IMPORTS, the move at $MOVE_AT") { inPass shouldBeLessThan IMPORTS }
        withClue("it stopped within one interval of the move") {
            inPass - MOVE_AT shouldBeLessThanOrEqual WorkMeter.INTERVAL
            IMPORTS shouldBeGreaterThan MOVE_AT + WorkMeter.INTERVAL
        }
    }

    /** The library, and the template importing it [IMPORTS] times; answers the template's identity. */
    private fun store(): ReleaseNodeIdentity {
        seed.template(LIBRARY, 1, library = true)
        seed.template(TEMPLATE, 1, imports = List(IMPORTS) { LIBRARY to 1 })
        return seed.identity(ReleaseFamily.TEMPLATE, TEMPLATE, 1)
    }

    /** One run's instruments: the real template repository, spied so that each row's imports count each element taken. */
    private inner class Run(
        moveAt: Int?,
    ) {
        val clock = MutableClock(START)
        val tally = Tally(clock, moveAt, PAST_BOTH)

        private val templates =
            spyk(TemplateRepository(ceiling.jdbc)).also { spy ->
                every { spy.findReleaseVersions(any(), any(), any()) } answers {
                    callOriginal().map { row ->
                        tally.armed = false
                        row.copy(template = row.template.copy(imports = CountingList(row.template.imports, tally::take))).also {
                            tally.armed = true
                        }
                    }
                }
            }

        private val registry = ProductionPlanning.registry(ceiling, templates = templates)

        fun walk(): ReleasePlanningWalk = ProductionPlanning.walk(registry, manager, clock, OWN)

        fun unmetered(root: ReleaseNodeIdentity) = ProductionPlanning.unmetered(registry, manager, clock, root, seed.userId)
    }

    private companion object {
        const val IMPORTS = 1000
        const val MOVE_AT = 500
        const val LIBRARY = "acme/lib/shared"
        const val TEMPLATE = "acme/sql/main"
        val START: Instant = Instant.parse("2026-12-03T00:00:00Z")
        val OWN: Duration = Duration.ofSeconds(30)
        val CALLER: Duration = Duration.ofSeconds(20)
        val PAST_BOTH: Duration = Duration.ofHours(1)
    }
}
