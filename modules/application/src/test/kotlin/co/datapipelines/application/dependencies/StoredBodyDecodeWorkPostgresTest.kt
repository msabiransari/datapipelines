package co.datapipelines.application.dependencies

import co.datapipelines.application.SharedPostgres
import co.datapipelines.application.dependencies.ReleasePlanningSnapshotWorkTest.MutableClock
import co.datapipelines.dependencies.Deadline
import co.datapipelines.dependencies.DeadlineExceeded
import co.datapipelines.pipeline.release.ReleaseFamily
import co.datapipelines.pipeline.release.ReleaseNodeIdentity
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.time.Duration
import java.time.Instant
import javax.sql.DataSource

/**
 * #523 r12 §D / r13 — a stored body's decode is a D50.2 unit operation: the clock is read immediately before it starts and
 * immediately after it returns, so an expiry DURING the decode of row k stops the read at row k's after-read — the batch
 * statement's result set never advances to row k+1 — and the walk ends with the caller's [DeadlineExceeded]. It runs
 * the production providers of every reachable family inside the production snapshot walk over PostgreSQL.
 *
 * The test observes the database side itself, through a [DataSource] proxy ([Observed]): per visualization batch
 * statement, the rows its result set advanced to and the `body_json` columns read (the decode's input), and the
 * savepoint depth at each read. The clock moves while row k's `body_json` is read — inside the decode bracket.
 *
 * The visualization batch is a speculative chunk: the walk needs one occurrence and carries the dashboard's other charts
 * on the same provider call, inside the savepoint fence (`Resolutions.fenced`). So this is also the speculation control:
 * an expiry inside a fenced chunk is not forgiven into a partial graph. With the caller's deadline passed it ends as
 * [DeadlineExceeded] (which the press reports as `plan_limit_exceeded`); with only the walk's own, shorter deadline
 * passed, the caller's still live, it ends as the family's `metadata_unavailable`.
 */
class StoredBodyDecodeWorkPostgresTest {
    private val seed = ReleaseArtifactSeed(NamedParameterJdbcTemplate(SharedPostgres.dataSource()), SharedPostgres.ownerJdbc)

    @BeforeEach
    fun reset() {
        seed.reset()
    }

    @Test
    fun `the held clock - every chart row fetched and decoded, and the metered snapshot is the unmetered walk's`() {
        val root = store()
        val held = Observed(moveAtDecode = null, by = PAST_BOTH)

        val metered = held.walk().snapshot(root, seed.userId, Deadline.after(CALLER, held.clock))
        val batches = held.batches.toList()
        val unmetered = held.unmetered(root)

        println("event=promotion.r13.decode.control batches=${batches.map { it.rows to it.decodes }} edges=${metered.edges.size}")
        withClue("one visualization batch statement, every chart row fetched and decoded, inside the savepoint fence") {
            batches shouldHaveSize 1
            batches.single().rows shouldBe CHARTS
            batches.single().decodes shouldBe CHARTS
            batches.single().fencedDecodes shouldBe CHARTS
        }
        ProductionPlanning.requireSame(metered, unmetered)
    }

    @Test
    fun `expiry during the decode of row k - the result set never advances to row k+1, the caller's DeadlineExceeded`() {
        val root = store()
        val witness = Observed(moveAtDecode = MOVE_AT, by = PAST_BOTH)

        shouldThrow<DeadlineExceeded> { witness.walk().snapshot(root, seed.userId, Deadline.after(CALLER, witness.clock)) }

        val batch = witness.batches.single()
        println(
            "event=promotion.r13.decode.witness move_at_decode=$MOVE_AT rows_fetched=${batch.rows} decoded=${batch.decodes} " +
                "total=$CHARTS fenced_at_move=${witness.fencedAtMove}",
        )
        withClue("the clock moved inside the decode of row $MOVE_AT, inside the speculative chunk's savepoint fence") {
            witness.fencedAtMove shouldBe true
            CHARTS shouldBeGreaterThan MOVE_AT + 1
        }
        withClue("row $MOVE_AT's after-read stopped the read: the result set never advanced to row ${MOVE_AT + 1}") {
            batch.rows shouldBe MOVE_AT
        }
        withClue("no row after $MOVE_AT was decoded") { batch.decodes shouldBe MOVE_AT }
    }

    @Test
    fun `the walk's own deadline passing inside the fenced chunk, the caller's not - the family's metadata_unavailable`() {
        val root = store()
        val witness = Observed(moveAtDecode = MOVE_AT, by = PAST_OWN_ONLY)
        val caller = Deadline.after(CALLER_LONG, witness.clock)

        val refused = shouldThrow<DatapipelinesException> { witness.walk().snapshot(root, seed.userId, caller) }

        println("event=promotion.r13.decode.own_only code=${refused.code} caller_expired=${caller.expired()}")
        // The snapshot answers for its ROOT: the dashboard family's code, whichever family's read was in flight.
        refused.code shouldBe "dashboard.release.metadata_unavailable"
        caller.expired() shouldBe false
        witness.fencedAtMove shouldBe true
        witness.batches.single().rows shouldBe MOVE_AT
    }

    /** A dashboard whose [CHARTS] occurrences each pin a distinct stored chart: one visualization batch of that many rows. */
    private fun store(): ReleaseNodeIdentity {
        val charts = List(CHARTS) { "acme/charts/c$it" to 1 }
        charts.forEach { (name, version) -> seed.visualization(name, version) }
        seed.dashboard(BOARD, 1, visualizations = charts)
        return seed.identity(ReleaseFamily.DASHBOARD, BOARD, 1)
    }

    /** One visualization batch statement as the database answered it. */
    class Batch {
        var rows = 0
        var decodes = 0
        var fencedDecodes = 0
    }

    /**
     * One run's instruments: a [DataSource] proxy the transaction manager, the ceiling and every repository share (the
     * ceiling's `SET LOCAL` requires the one data source the transaction is bound to), recording each visualization batch
     * statement and the savepoint depth; the clock moves by [by] when the [moveAtDecode]-th chart body is read.
     */
    private inner class Observed(
        private val moveAtDecode: Int?,
        private val by: Duration,
    ) {
        val clock = MutableClock(START)
        val batches = mutableListOf<Batch>()
        var fencedAtMove: Boolean? = null
            private set
        private var savepoints = 0
        private var decodes = 0

        private val target: DataSource = SharedPostgres.dataSource()
        private val dataSource: DataSource =
            proxy(target) { method, args ->
                if (method.name == "getConnection") connection(invoke(target, method, args) as Connection) else null
            }
        private val manager = DataSourceTransactionManager(dataSource)
        private val registry = ProductionPlanning.registry(PostgresStatementCeiling(dataSource))

        fun walk(): ReleasePlanningWalk = ProductionPlanning.walk(registry, manager, clock, OWN)

        fun unmetered(root: ReleaseNodeIdentity) = ProductionPlanning.unmetered(registry, manager, clock, root, seed.userId)

        private fun connection(raw: Connection): Connection =
            proxy(raw) { method, args ->
                when (method.name) {
                    "setSavepoint" -> {
                        invoke(raw, method, args).also { savepoints++ }
                    }

                    "releaseSavepoint" -> {
                        invoke(raw, method, args).let {
                            savepoints--
                            NONE
                        }
                    }

                    "prepareStatement" -> {
                        val sql = checkNotNull(args)[0] as String
                        val statement = invoke(raw, method, args) as PreparedStatement
                        if ("visualization_versions" in sql) statement(statement) else statement
                    }

                    else -> {
                        null
                    }
                }
            }

        private fun statement(raw: PreparedStatement): PreparedStatement =
            proxy(raw) { method, args ->
                if (method.name ==
                    "executeQuery"
                ) {
                    resultSet(invoke(raw, method, args) as ResultSet, Batch().also { batches += it })
                } else {
                    null
                }
            }

        private fun resultSet(
            raw: ResultSet,
            batch: Batch,
        ): ResultSet =
            proxy(raw) { method, args ->
                when {
                    method.name == "next" -> {
                        (invoke(raw, method, args) as Boolean).also { if (it) batch.rows++ }
                    }

                    method.name == "getString" && args?.get(0) == "body_json" -> {
                        batch.decodes++
                        if (savepoints > 0) batch.fencedDecodes++
                        if (++decodes == moveAtDecode) {
                            fencedAtMove = savepoints > 0
                            clock.advance(by)
                        }
                        invoke(raw, method, args)
                    }

                    else -> {
                        null
                    }
                }
            }
    }

    /** A proxy of [target]'s interface that lets [intercept] answer a call (non-null; [NONE] for void) or passes it through. */
    private inline fun <reified T : Any> proxy(
        target: T,
        crossinline intercept: (Method, Array<out Any?>?) -> Any?,
    ): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
            when (val answer = intercept(method, args)) {
                null -> invoke(target, method, args)
                NONE -> null
                else -> answer
            }
        } as T

    private fun invoke(
        target: Any,
        method: Method,
        args: Array<out Any?>?,
    ): Any? =
        try {
            method.invoke(target, *(args ?: emptyArray()))
        } catch (failure: InvocationTargetException) {
            throw failure.targetException
        }

    private companion object {
        const val CHARTS = 60
        const val MOVE_AT = 20
        const val BOARD = "acme/boards/board"

        /** An intercepted call that answered nothing (a void method). */
        val NONE = Any()
        val START: Instant = Instant.parse("2026-12-03T00:00:00Z")
        val OWN: Duration = Duration.ofSeconds(30)
        val CALLER: Duration = Duration.ofSeconds(20)
        val CALLER_LONG: Duration = Duration.ofHours(2)
        val PAST_BOTH: Duration = Duration.ofHours(1)
        val PAST_OWN_ONLY: Duration = Duration.ofSeconds(60)
    }
}
