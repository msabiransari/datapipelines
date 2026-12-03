package co.datapipelines.application.dependencies

import co.datapipelines.datasources.DatasourceRepository
import co.datapipelines.dependencies.Deadline
import co.datapipelines.dependencies.DeadlineExceeded
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.WorkMeter
import co.datapipelines.parameters.ParameterSetRepository
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.release.ReadProgress
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.visualization.VisualizationRepository
import io.kotest.assertions.withClue
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.core.namedparam.SqlParameterSource
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.jdbc.support.SqlArrayValue
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID

/**
 * #523 r16 (D68) — the preparation of a batch read's keys is counted, and no statement is issued after it on an expired
 * deadline: one control for EACH site, over a JDBC double that records every statement and runs no SQL. The keys are a
 * recording collection that counts each key taken, independently of the meter; the meter is the walk's own
 * ([WorkMeter.reading] over a [Deadline], seen by a repository as [WorkMeter.progress], as the providers pass it).
 *
 * - Held: N keys, N visits, N units, ONE statement, and the same bound keys and answer as [ReadProgress.NONE].
 * - A long pass (N = [LONG], the clock moved at key [MOVE_AT]): keys are left unvisited, the stop is within one meter
 *   interval of the move, and no statement is issued.
 * - A short pass (N = [SHORT] ≤ 256, the clock moved at the first key): no statement is issued — the clock read after the
 *   pass, immediately before the statement, stops it.
 */
class KeyPreparationWorkTest {
    /** The seven sites: D68's five `keys.map` lines (the joined one through `findVersionsWithLatestRun`) and both datasource reads. */
    enum class Site {
        TEMPLATE,
        PARAMETER_SET,
        PIPELINE,
        ARTIFACT,
        ARTIFACT_JOINED,
        DATASOURCE_VISIBLE,
        DATASOURCE_LIVE,
    }

    @ParameterizedTest
    @EnumSource(Site::class)
    fun `held - every key visited once, one unit each, one statement, the same bound keys and answer as unmetered`(site: Site) {
        val held = Run(site, LONG, moveAt = null).also { it.read(metered = true) }
        val plain = Run(site, LONG, moveAt = null).also { it.read(metered = false) }

        println(
            "event=promotion.r16.keys.held site=$site keys=$LONG visits=${held.visits} units=${held.units} " +
                "statements=${held.jdbc.statements}",
        )
        withClue("$site: N visits, N units, one statement") {
            held.failure shouldBe null
            held.visits shouldBe LONG
            held.units shouldBe LONG
            held.jdbc.statements shouldBe 1
        }
        withClue("$site: the same bound keys, in the same order, and the same answer as unmetered") {
            plain.jdbc.statements shouldBe 1
            held.jdbc.bound shouldBe plain.jdbc.bound
            held.jdbc.bound.size shouldBe LONG
            held.answer shouldBe plain.answer
        }
    }

    @ParameterizedTest
    @EnumSource(Site::class)
    fun `expiry in a long pass - keys left unvisited, the stop within one interval of the move, no statement`(site: Site) {
        val run = Run(site, LONG, moveAt = MOVE_AT).also { it.read(metered = true) }

        println(
            "event=promotion.r16.keys.long site=$site keys=$LONG move_at=$MOVE_AT visits=${run.visits} statements=${run.jdbc.statements}",
        )
        withClue("$site: the preparation left keys unvisited: ${run.visits} of $LONG") {
            run.visits shouldBeLessThan LONG
        }
        withClue("$site: it stopped within one interval of the move") {
            run.visits - MOVE_AT shouldBeLessThanOrEqual WorkMeter.INTERVAL
            LONG shouldBeGreaterThan MOVE_AT + WorkMeter.INTERVAL
        }
        withClue("$site: zero statements issued") { run.jdbc.statements shouldBe 0 }
        run.failure.shouldBeInstanceOf<DeadlineExceeded>()
    }

    @ParameterizedTest
    @EnumSource(Site::class)
    fun `expiry in a short pass - the clock read before the statement issues none`(site: Site) {
        val run = Run(site, SHORT, moveAt = 1).also { it.read(metered = true) }

        println("event=promotion.r16.keys.short site=$site keys=$SHORT visits=${run.visits} statements=${run.jdbc.statements}")
        withClue("$site: zero statements issued") { run.jdbc.statements shouldBe 0 }
        withClue("$site: a short pass is visited whole, then stopped") { run.visits shouldBe SHORT }
        run.failure.shouldBeInstanceOf<DeadlineExceeded>()
    }

    /** One read of [site] over [count] synthetic keys; the clock moves past the deadline at key [moveAt]. */
    private class Run(
        private val site: Site,
        count: Int,
        private val moveAt: Int?,
    ) {
        val jdbc = RecordingJdbc()
        private val clock = MutableClock(START)
        private val meter = CountingMeter(WorkMeter.reading(Deadline.after(Duration.ofHours(1), clock), FamilyKey.TEMPLATE))
        var visits = 0
        var answer: Any? = null
        var failure: Throwable? = null
        val units: Int get() = meter.units

        private val keys: Collection<Pair<String, Int>> =
            Recording(List(count) { "test/keys/k_%04d".format(it) to it % 7 + 1 }) { visited() }
        private val names: Collection<String> = Recording(List(count) { "ds_%04d".format(it) }) { visited() }

        private fun visited() {
            if (++visits == moveAt) clock.advance(Duration.ofHours(2))
        }

        fun read(metered: Boolean) {
            val progress = if (metered) meter.progress() else ReadProgress.NONE
            val name: (() -> Unit)? = if (metered) meter::unit else null
            val check: (() -> Unit)? = if (metered) meter::check else null
            answer =
                runCatching {
                    when (site) {
                        Site.TEMPLATE -> {
                            TemplateRepository(jdbc).findReleaseVersions(WORKSPACE, keys, progress)
                        }

                        Site.PARAMETER_SET -> {
                            ParameterSetRepository(jdbc).findVersionsByName(WORKSPACE, keys, progress)
                        }

                        Site.PIPELINE -> {
                            PipelineRepository(jdbc).findVersionNodesByName(WORKSPACE, keys, progress)
                        }

                        Site.ARTIFACT -> {
                            VisualizationRepository(jdbc).findVersionsByName(WORKSPACE, keys, progress)
                        }

                        Site.ARTIFACT_JOINED -> {
                            VisualizationRepository(jdbc).findVersionsWithLatestRun(WORKSPACE, keys, progress)
                        }

                        Site.DATASOURCE_VISIBLE -> {
                            DatasourceRepository(jdbc).findVisibleGraphFacts(names, WORKSPACE, name = name, check = check)
                        }

                        Site.DATASOURCE_LIVE -> {
                            DatasourceRepository(jdbc).findLiveGraphFacts(names, name = name, check = check)
                        }
                    }
                }.onFailure { failure = it }.getOrNull()
        }
    }

    /** A collection whose iterator tells [visited] each element taken: the visit count, independent of any meter. */
    class Recording<T>(
        private val inner: List<T>,
        private val visited: () -> Unit,
    ) : AbstractCollection<T>() {
        override val size: Int get() = inner.size

        override fun iterator(): Iterator<T> {
            val each = inner.iterator()
            return object : Iterator<T> {
                override fun hasNext(): Boolean = each.hasNext()

                override fun next(): T {
                    if (!each.hasNext()) throw NoSuchElementException()
                    visited()
                    return each.next()
                }
            }
        }
    }

    /** [inner] with every unit counted: the units the read reported, not the meter's decisions. */
    class CountingMeter(
        private val inner: WorkMeter,
    ) : WorkMeter {
        var units = 0

        override fun unit() {
            units++
            inner.unit()
        }

        override fun check() = inner.check()
    }

    /**
     * The JDBC double: each statement counted, its bound keys (a `(key, version)` list's arrays, or a `text[]`'s elements)
     * recorded as plain lists, and no row returned. It opens no connection.
     */
    class RecordingJdbc : NamedParameterJdbcTemplate(DriverManagerDataSource()) {
        var statements = 0
        var bound: List<List<Any?>> = emptyList()

        override fun <T : Any?> query(
            sql: String,
            paramMap: MutableMap<String, *>,
            rowMapper: RowMapper<T>,
        ): MutableList<T> {
            statements++
            bound = (paramMap["keys"] as List<*>).map { (it as Array<*>).toList() }
            return mutableListOf()
        }

        override fun <T : Any?> query(
            sql: String,
            paramSource: SqlParameterSource,
            rowMapper: RowMapper<T>,
        ): MutableList<T> {
            statements++
            bound = elementsOf(paramSource.getValue("names") as SqlArrayValue).map { listOf(it) }
            return mutableListOf()
        }
    }

    class MutableClock(
        private var now: Instant,
    ) : Clock() {
        fun advance(by: Duration) {
            now = now.plus(by)
        }

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): Instant = now
    }

    companion object {
        const val LONG = 1000
        const val SHORT = 200
        const val MOVE_AT = 300
        val START: Instant = Instant.parse("2026-12-03T00:00:00Z")
        val WORKSPACE: UUID = UUID.fromString("00000000-0000-4000-8000-0000000016b1")

        /** The elements a [SqlArrayValue] binds (its own field; Spring exposes no getter). */
        fun elementsOf(array: SqlArrayValue): List<Any?> =
            (
                SqlArrayValue::class.java
                    .getDeclaredField("elements")
                    .apply { isAccessible = true }
                    .get(array) as Array<*>
            ).toList()
    }
}
