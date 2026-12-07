package co.datapipelines.web.pipelines

import co.datapipelines.application.dependencies.PostgresStatementCeiling
import co.datapipelines.application.dependencies.ReleasePlanningWalk
import co.datapipelines.application.endpoints.PublishedEndpointVersionRepository
import co.datapipelines.dependencies.Deadline
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.parameters.ParameterSetRepository
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.release.ReadProgress
import co.datapipelines.pipeline.release.Utf8Bytes
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.visualization.DashboardRepository
import co.datapipelines.visualization.VisualizationRepository
import co.datapipelines.web.SharedPostgres
import co.datapipelines.web.api.ApiException
import co.datapipelines.web.pipelines.PromotionPlanDeadline.Phase
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DelegatingDataSource
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource

/**
 * #523 r11 §C (R11) — the press's source reads END IN PROGRESS at its deadline inside their JVM work, over the real
 * database: the grouped read's row mapping (`StoredReleaseSql.row`) and id sort (`StoredReleaseSql.rows`), and one
 * object's release list's mapping (`StoredReleaseSql.release`) and conversion to `SourceRelease`.
 *
 * Everything below the press's deadline is the production read: the real repositories over the shared PostgreSQL, the
 * real [PromotionSourceReads] with the real [PostgresStatementCeiling], its planning transaction
 * ([ReleasePlanningWalk.planningTransaction]) and a [STATEMENT_LIMIT_SECONDS] statement limit, inside the planner's own
 * [PromotionPlanner.withinDeadline]. Only the deadline's clock is the test's: held, or moved past the deadline at one
 * counted unit. The test counts each unit the read reports (a row mapped, a comparison, a release converted) ITSELF,
 * before the press's progress sees it, and records the stack at the move and at the refusal: the move falls inside the
 * named operation, and so does the stop.
 *
 * A workspace of its own holds [OBJECTS] released pipelines (one RELEASED version each, written by SQL in two
 * statements); the first also holds RELEASED numbers 2 to [VERSIONS]. The other four families hold nothing there.
 *
 * Every data statement's `statement_timeout` is read on its own connection as it executes (the ceiling's SET LOCAL is
 * still the one in force, `20s`): the SQL bound stays as it was, and the read's before and after checks stay live.
 */
class PromotionSourceMaterializationDeadlineTest {
    private val jdbc = NamedParameterJdbcTemplate(SharedPostgres.dataSource())
    private val observed = TimeoutObservingDataSource(SharedPostgres.dataSource())
    private val manager = DataSourceTransactionManager(observed)
    private val ceiling = PostgresStatementCeiling(observed)
    private val actor = UUID.randomUUID()
    private val workspace = UUID.randomUUID()
    private val salt = "r11-$workspace-"

    @BeforeEach
    fun seed() {
        jdbc.update(
            "INSERT INTO users (id, email, display_name, provider, provider_subject) VALUES (:id, :email, 'R11', 'google', :email)",
            mapOf("id" to actor, "email" to "$actor@r11.test"),
        )
        jdbc.update(
            "INSERT INTO workspaces (id, name, display_name) VALUES (:id, :name, 'R11')",
            mapOf("id" to workspace, "name" to "r11_$workspace"),
        )
        val params = mapOf("ws" to workspace, "actor" to actor, "salt" to salt, "objects" to OBJECTS, "versions" to VERSIONS)
        jdbc.update(
            "INSERT INTO pipelines (id, workspace_id, name, display_name, current_version, owner_id) " +
                "SELECT md5(:salt || g)::uuid, :ws, 'r11/p_' || lpad(g::text, 5, '0'), 'P', NULL, :actor " +
                "FROM generate_series(1, :objects) g",
            params,
        )
        jdbc.update(
            "INSERT INTO pipeline_versions (pipeline_id, version, body_json, status, body_hash, created_by, released_at, released_by) " +
                "SELECT md5(:salt || g)::uuid, 1, jsonb_build_object('name', 'r11/p_' || lpad(g::text, 5, '0')), 'RELEASED', " +
                "lpad(g::text, 64, '0'), :actor, NOW(), :actor FROM generate_series(1, :objects) g",
            params,
        )
        jdbc.update(
            "INSERT INTO pipeline_versions (pipeline_id, version, body_json, status, body_hash, created_by, released_at, released_by) " +
                "SELECT md5(:salt || 1)::uuid, g, jsonb_build_object('name', 'r11/p_00001'), 'RELEASED', " +
                "lpad(g::text, 64, '0'), :actor, NOW(), :actor FROM generate_series(2, :versions) g",
            params,
        )
        jdbc.update("UPDATE pipelines SET current_version = 1 WHERE workspace_id = :ws", params)
    }

    @AfterEach
    fun cleanOwnRows() {
        jdbc.update("DELETE FROM pipelines WHERE workspace_id = :ws", mapOf("ws" to workspace))
        jdbc.update("DELETE FROM workspaces WHERE id = :ws", mapOf("ws" to workspace))
        jdbc.update("DELETE FROM users WHERE id = :id", mapOf("id" to actor))
    }

    @Test
    fun `the grouped read - expiry in its row mapping and in its id sort ends it in progress, the held clock reads it all`() {
        val read = { reads: PromotionSourceReads, deadline: Deadline, progress: ReadProgress ->
            reads.projection(workspace, deadline, progress)
        }
        val control = run(null, Phase.SOURCE_ROWS, read)
        val unbounded = stored(NamedParameterJdbcTemplate(SharedPostgres.dataSource())).rowsOf(workspace, FamilyKey.PIPELINE)
        val mapping = run(MOVE_AT, Phase.SOURCE_ROWS, read)
        val sorting = run(OBJECTS + MOVE_AT, Phase.SOURCE_ROWS, read)
        val after = run(null, Phase.SOURCE_ROWS, read)
        mapping.report("grouped_mapping", control)
        sorting.report("grouped_sort", control)

        val projection = control.result as PromotionStoredReleases.Projection
        assertSoftly {
            withClue("the held clock: every row mapped and sorted, the unbounded read's rows exactly, in UTF-8 id order") {
                control.refused.shouldBeNull()
                projection.pipelines shouldBe unbounded
                projection.pipelines.size shouldBe OBJECTS
                projection.pipelines.map { it.id } shouldBe projection.pipelines.map { it.id }.sortedWith(Utf8Bytes)
                listOf(projection.templates, projection.parameterSets, projection.visualizations, projection.dashboards)
                    .forEach { it.shouldBeEmpty() }
                control.units shouldBeGreaterThan OBJECTS + MOVE_AT + PromotionPlanDeadline.INTERVAL
            }
            withClue("the held clock: five data statements, each under the statement limit: ${control.timeouts}") {
                control.timeouts shouldBe List(FAMILIES) { STATEMENT_TIMEOUT }
            }
            mapping.assertStopped("the row mapping", control, MOVE_AT, ::inRowMapping)
            withClue("rows were left unmapped: ${mapping.units} of $OBJECTS") { mapping.units shouldBeLessThan OBJECTS }
            sorting.assertStopped("the id sort", control, OBJECTS + MOVE_AT, ::inIdSort)
            withClue("both stopped in the pipelines read, the third: no family's read after it") {
                mapping.timeouts shouldBe List(PIPELINES_RANK) { STATEMENT_TIMEOUT }
                sorting.timeouts shouldBe List(PIPELINES_RANK) { STATEMENT_TIMEOUT }
            }
            withClue("the read after the two witnesses is the control's (the transaction and the bound were put back)") {
                (after.result as PromotionStoredReleases.Projection).pipelines shouldBe projection.pipelines
            }
        }
    }

    @Test
    fun `one object's release list - expiry in its mapping and in its conversion ends it in progress, the held clock reads it all`() {
        val listed =
            checkNotNull(jdbc.queryForObject("SELECT md5(:salt || 1)::uuid::text", mapOf("salt" to salt), String::class.java)) {
                "the listed pipeline's id"
            }
        val read = { reads: PromotionSourceReads, deadline: Deadline, progress: ReadProgress ->
            reads.forPress(workspace, actor).releases(FamilyKey.PIPELINE, listed, deadline, progress)
        }
        val control = run(null, Phase.SOURCE_RELEASES, read)
        val unbounded =
            stored(NamedParameterJdbcTemplate(SharedPostgres.dataSource()))
                .releases(workspace, FamilyKey.PIPELINE, listed)
                .map { SourceRelease(it.version, it.bodyHash, it.name) }
        val mapping = run(MOVE_AT, Phase.SOURCE_RELEASES, read)
        val converting = run(VERSIONS + MOVE_AT, Phase.SOURCE_RELEASES, read)
        mapping.report("release_mapping", control)
        converting.report("release_conversion", control)

        assertSoftly {
            withClue("the held clock: every release mapped and converted, ascending, the unbounded list exactly") {
                control.refused.shouldBeNull()
                control.result shouldBe unbounded
                unbounded.map { it.version } shouldBe (1..VERSIONS).toList()
                control.units shouldBe 2 * VERSIONS
                control.timeouts shouldBe listOf(STATEMENT_TIMEOUT)
            }
            mapping.assertStopped("the release mapping", control, MOVE_AT, ::inReleaseMapping)
            withClue("releases were left unmapped: ${mapping.units} of $VERSIONS") { mapping.units shouldBeLessThan VERSIONS }
            converting.assertStopped("the conversion", control, VERSIONS + MOVE_AT, ::inConversion)
            withClue("ONE data statement each, under the statement limit") {
                listOf(mapping.timeouts, converting.timeouts) shouldBe List(2) { listOf(STATEMENT_TIMEOUT) }
            }
        }
    }

    /** One bounded source read: the units it reported, its answer or its refusal, the stacks at the move and at the stop. */
    private class Run(
        val moveAt: Int?,
        val units: Int,
        val result: Any?,
        val refused: ApiException?,
        val atMove: List<String>,
        val timeouts: List<String>,
    ) {
        val atStop: List<String> = refused?.stackTrace.orEmpty().map { "${it.className}.${it.methodName}" }

        fun report(
            op: String,
            control: Run,
        ) = println(
            "event=promotion.r11.witness op=$op move_at=$moveAt visited=$units total=${control.units} " +
                "unvisited=${control.units - units} code=${refused?.code} statements=${timeouts.size}",
        )

        fun assertStopped(
            operation: String,
            control: Run,
            trigger: Int,
            inOperation: (List<String>) -> Boolean,
        ) {
            withClue("$operation: the ONE standalone refusal, exactly") {
                refused.shouldNotBeNull()
                refused.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_PLAN_LIMIT_EXCEEDED
                refused.details shouldBe mapOf("limit" to PromotionRefusals.LIMIT_DEADLINE, "maximum" to PRESS_SECONDS)
            }
            withClue("$operation: work was left unvisited: $units of ${control.units}") { units shouldBeLessThan control.units }
            withClue("$operation: it stopped within one clock-read interval of the move at $trigger: $units") {
                units - trigger shouldBeLessThanOrEqual PromotionPlanDeadline.INTERVAL
            }
            withClue("$operation: the clock moved inside it: $atMove") { inOperation(atMove) shouldBe true }
            withClue("$operation: and the refusal was thrown inside it: $atStop") { inOperation(atStop) shouldBe true }
        }
    }

    /**
     * One read through the production [PromotionSourceReads] inside [PromotionPlanner.withinDeadline], on a deadline whose
     * clock the test holds; at unit [moveAt] the clock jumps past it. Each unit is counted here, then handed to the press's
     * own progress of [phase].
     */
    private fun run(
        moveAt: Int?,
        phase: Phase,
        read: (PromotionSourceReads, Deadline, ReadProgress) -> Any,
    ): Run {
        val clock = HeldClock()
        val deadline = Deadline.after(Duration.ofSeconds(PRESS_SECONDS.toLong()), clock)
        val planner = PromotionPlanner(MAX_PLAN_VERSIONS, PRESS_SECONDS)
        val planning = planner.deadlineOf(deadline)
        val press = planning.progress(phase)
        var units = 0
        var atMove = emptyList<String>()
        val counted =
            ReadProgress {
                if (++units == moveAt) {
                    atMove = Thread.currentThread().stackTrace.map { "${it.className}.${it.methodName}" }
                    clock.advance(PAST_THE_DEADLINE)
                }
                press.unit()
            }
        observed.timeouts.clear()
        return try {
            val result = planner.withinDeadline(planning) { read(reads(), deadline, counted) }
            Run(moveAt, units, result, refused = null, atMove = atMove, timeouts = observed.timeouts.toList())
        } catch (refused: ApiException) {
            Run(moveAt, units, result = null, refused = refused, atMove = atMove, timeouts = observed.timeouts.toList())
        }
    }

    /** The API family's read, empty: this class measures the five families' materialization. */
    private fun noEndpoints() = mockk<PublishedEndpointVersionRepository> { every { findStoredReleases(any(), any()) } returns emptyList() }

    /** The production source reads over the observed data source: its ceiling, its planning transaction, its statement limit. */
    private fun reads(): PromotionSourceReads {
        val template = NamedParameterJdbcTemplate(observed)
        val pipelines = PipelineRepository(template)
        val templates = TemplateRepository(template)
        val parameterSets = ParameterSetRepository(template)
        val visualizations = VisualizationRepository(template)
        val dashboards = DashboardRepository(template)
        return PromotionSourceReads(
            PromotionStoredReleases(pipelines, templates, parameterSets, visualizations, dashboards, noEndpoints()),
            mockk<ReleasePlanningWalk>(),
            pipelines,
            templates,
            parameterSets,
            visualizations,
            dashboards,
            ceiling = ceiling,
            transactions = ReleasePlanningWalk.planningTransaction(manager),
            statementLimit = Duration.ofSeconds(STATEMENT_LIMIT_SECONDS),
        )
    }

    private fun stored(template: NamedParameterJdbcTemplate) =
        PromotionStoredReleases(
            PipelineRepository(template),
            TemplateRepository(template),
            ParameterSetRepository(template),
            VisualizationRepository(template),
            DashboardRepository(template),
            co.datapipelines.application.endpoints
                .PublishedEndpointVersionRepository(template),
        )

    private fun inRowMapping(frames: List<String>): Boolean = frames.any { it == "$STORED_RELEASE_SQL.row" } && frames.none(::isSortFrame)

    private fun inIdSort(frames: List<String>): Boolean =
        frames.any(::isSortFrame) &&
            frames.any { it.startsWith("$STORED_RELEASE_SQL.rows") } &&
            frames.none { it == "$STORED_RELEASE_SQL.row" }

    private fun inReleaseMapping(frames: List<String>): Boolean =
        frames.any { it == "$STORED_RELEASE_SQL.release" } && frames.any { it.startsWith(JDBC_TEMPLATE) }

    /** In the press's conversion: inside the source's `releases`, past the JDBC read and its row mapper. */
    private fun inConversion(frames: List<String>): Boolean =
        frames.any { it.startsWith(FOR_PRESS) } && frames.none { it.startsWith(STORED_RELEASE_SQL) || it.startsWith(JDBC_TEMPLATE) }

    private fun isSortFrame(frame: String): Boolean = frame.startsWith("java.util.TimSort.")

    /**
     * Reads `statement_timeout` on the statement's own connection each time a DATA statement executes (the ceiling's two
     * bookkeeping statements are not data), so a read's SQL bound is observed as the database applies it.
     */
    private class TimeoutObservingDataSource(
        private val target: DataSource,
    ) : DelegatingDataSource(target) {
        val timeouts = ArrayList<String>()

        override fun getConnection(): Connection = wrap(target.connection)

        private fun wrap(connection: Connection): Connection =
            Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Connection::class.java)) { _, method, args ->
                val result = method.invoke(connection, *(args ?: emptyArray()))
                if (result is PreparedStatement && method.name == "prepareStatement") {
                    statement(connection, result, args?.first() as String)
                } else {
                    result
                }
            } as Connection

        private fun statement(
            connection: Connection,
            ps: PreparedStatement,
            sql: String,
        ): PreparedStatement =
            Proxy.newProxyInstance(javaClass.classLoader, arrayOf(PreparedStatement::class.java)) { _, method, args ->
                if (method.name == "executeQuery" && BOOKKEEPING.none { sql.contains(it) }) {
                    connection.createStatement().use { s ->
                        s.executeQuery("SELECT current_setting('statement_timeout')").use { rs ->
                            rs.next()
                            timeouts += rs.getString(1)
                        }
                    }
                }
                method.invoke(ps, *(args ?: emptyArray()))
            } as PreparedStatement
    }

    /** A clock the test holds and moves. */
    private class HeldClock : Clock() {
        private var now: Instant = START

        fun advance(by: Duration) {
            now = now.plus(by)
        }

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): Instant = now
    }

    private companion object {
        const val OBJECTS = 3000
        const val VERSIONS = 3000
        const val MOVE_AT = 1000
        const val PRESS_SECONDS = 30
        const val STATEMENT_LIMIT_SECONDS = 20L
        const val STATEMENT_TIMEOUT = "20s"
        const val FAMILIES = 5
        const val PIPELINES_RANK = 3
        const val MAX_PLAN_VERSIONS = 1000
        const val STORED_RELEASE_SQL = "co.datapipelines.pipeline.release.StoredReleaseSql\$Companion"
        const val JDBC_TEMPLATE = "org.springframework.jdbc.core.JdbcTemplate."
        const val FOR_PRESS = "co.datapipelines.web.pipelines.PromotionSourceReads\$forPress\$"
        val BOOKKEEPING = listOf("current_setting('statement_timeout')", "set_config('statement_timeout'")
        val START: Instant = Instant.parse("2026-12-03T00:00:00Z")
        val PAST_THE_DEADLINE: Duration = Duration.ofHours(1)
    }
}
