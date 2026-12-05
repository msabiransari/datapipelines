package co.datapipelines.web.pipelines

import co.datapipelines.application.lake.LakeReferenceIndexRepository
import co.datapipelines.application.lake.LakeReferenceScan
import co.datapipelines.application.lake.LakeScanStatus
import co.datapipelines.application.lake.LakeTableIdentity
import co.datapipelines.application.lake.LakeTableReference
import co.datapipelines.application.lake.ScannedVersion
import co.datapipelines.auth.PromotionProperties
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.pipeline.release.ReleaseFamily
import co.datapipelines.web.SharedPostgres
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DelegatingDataSource
import java.lang.reflect.Proxy
import java.util.UUID
import javax.sql.DataSource

/**
 * #792 measurement B4 (record R11, "What that sum does not hold") — the time of the sender's GATHER at the plan limit, and
 * of the gather ALONE, over this module's shared Postgres with the shipped migrations. No time is asserted and no number
 * is a gate: the class asserts the COUNTS and prints the two intervals.
 *
 * - The data source is a POOLED one on the shared container (`PersistenceBatchingIntegrationTest`'s Hikari over it),
 *   built and closed here — [SharedPostgres.dataSource] opens a connection per statement, and a figure through it would
 *   be the time of connecting. Around the pool, the house statement counter ([CountingDataSource], a private copy as
 *   `PromotableViewsStatementCountTest` keeps its own).
 * - The index is the REAL [LakeReferenceIndexRepository] over the counting source, not wrapped: a read is ONE executed
 *   statement at the JDBC boundary.
 * - The client is `PromotionLakeTablesQuestionTest`'s kind of fake, answering every asked row `available`; at the entry
 *   of its FIRST call it records `System.nanoTime()` and the counter.
 * - The question is the real [PromotionLakeTablesQuestion] over that index and that client; the plan and the inventory
 *   are built by hand with #523's types.
 *
 * The load: `N` = the default `max-plan-versions` ([PromotionProperties.DEFAULT_MAX_PLAN_VERSIONS]); a plan of `N`
 * planned releases of pipelines, each its own object and its own one-object step at version 1; an inventory whose
 * `lakeTableStates` is `true`; one workspace row, deleted at the end (the index rows go with it, `ON DELETE CASCADE`).
 * The counter is set to zero after the setup, before the clock starts.
 */
class PromotionLakeGatherMeasurementTest {
    private val workspace = UUID.randomUUID()
    private val pool =
        HikariDataSource(
            HikariConfig().apply {
                dataSource = SharedPostgres.dataSource()
                maximumPoolSize = POOL_SIZE
            },
        )
    private val counting = CountingDataSource(pool)
    private val index = LakeReferenceIndexRepository(NamedParameterJdbcTemplate(counting))
    private val plain = NamedParameterJdbcTemplate(pool)
    private val calls = mutableListOf<List<PromotionWire.LakeTableStatesRow>>()
    private var firstCallAt = 0L
    private var statementsAtFirstCall = -1

    private val question =
        PromotionLakeTablesQuestion(
            { version -> index.references(version) },
            { _, rows ->
                if (calls.isEmpty()) {
                    firstCallAt = System.nanoTime()
                    statementsAtFirstCall = counting.statements
                }
                calls += rows
                PromotionWire.LakeTableStatesAnswer(
                    rows.map {
                        val identity = PromotionWire.LakeIdentity(listOf("north"), it.written.table)
                        PromotionWire.LakeTableStatesAnswerRow(it.datasource, it.written, "available", identity)
                    },
                )
            },
        )

    @BeforeEach
    fun workspaceRow() {
        plain.update(
            "INSERT INTO workspaces (id, name, display_name) VALUES (:id, :name, 'B4')",
            mapOf("id" to workspace, "name" to "b4-$workspace"),
        )
    }

    @AfterEach
    fun cleanUp() {
        plain.update("DELETE FROM workspaces WHERE id = :id", mapOf("id" to workspace))
        pool.close()
    }

    @Test
    fun `B4 EMPTY - N planned releases with no index row - N reads, no request`() {
        val plan = plan()
        counting.statements = 0

        val start = System.nanoTime()
        question.refuseUnavailable(workspace, WORKSPACE_NAME, INVENTORY, plan)
        val elapsed = System.nanoTime() - start

        counting.statements shouldBe N
        calls.shouldBeEmpty()
        println(
            "event=792.b4 run=empty n=$N statements=${counting.statements} rows_per_read=0 client_calls=0 nanos=$elapsed " +
                "database=${database()}",
        )
    }

    @Test
    fun `B4 POPULATED - N planned releases with one row each - N reads before the first request, two requests of 500`() {
        val seeding = LakeReferenceIndexRepository(plain)
        (1..N).forEach { n ->
            val table = "t%04d".format(n)
            seeding.replace(
                LakeReferenceScan(
                    ScannedVersion(workspace, ReleaseFamily.PIPELINE, UUID.fromString(id(n)), 1),
                    "b4/pipe_$n",
                    LakeScanStatus.EXACT,
                    emptyList(),
                    SCANNER_VERSION,
                    listOf(reference(table)),
                ),
            )
        }
        val plan = plan()
        counting.statements = 0

        val start = System.nanoTime()
        question.refuseUnavailable(workspace, WORKSPACE_NAME, INVENTORY, plan)

        statementsAtFirstCall shouldBe N
        counting.statements shouldBe N
        calls.map { it.size } shouldBe listOf(BATCH, BATCH)
        println(
            "event=792.b4 run=populated n=$N statements_at_first_call=$statementsAtFirstCall rows_per_read=1 " +
                "client_calls=${calls.size} nanos_to_first_call=${firstCallAt - start} database=${database()}",
        )
    }

    private fun plan(): PromotionPlan =
        PromotionPlan(
            (1..N).map { n ->
                val owned = PlannedObject(id(n), "b4/pipe_$n")
                PlannedStep(FamilyKey.PIPELINE, listOf(owned), listOf(PlannedRelease(owned.id, 1, "h-$n", owned.name, emptyList())))
            },
        )

    private fun reference(table: String) =
        LakeTableReference(
            ordinal = 0,
            nodeId = "read",
            selector = null,
            templateId = "b4/read.sql",
            templateVersion = 1,
            datasourceName = DATASOURCE,
            writtenCatalog = null,
            writtenSchema = "north",
            writtenTable = table,
            resolved = LakeTableIdentity(listOf("north"), table),
            timeTravel = false,
            statementIndex = 0,
        )

    /** The engine and its version, read once on the uncounted pool (the container's image is `SharedPostgres`'s). */
    private fun database(): String =
        plain.jdbcTemplate
            .queryForObject("SELECT version()", String::class.java)
            .orEmpty()
            .substringBefore(" on ")
            .replace(' ', '_')

    /** The statement counter at the JDBC boundary — the house `CountingDataSource` shape, no library. */
    private class CountingDataSource(
        private val target: DataSource,
    ) : DelegatingDataSource(target) {
        var statements = 0

        override fun getConnection(): java.sql.Connection = wrap(target.connection)

        private fun wrap(connection: java.sql.Connection): java.sql.Connection =
            Proxy.newProxyInstance(javaClass.classLoader, arrayOf(java.sql.Connection::class.java)) { _, method, args ->
                val result = method.invoke(connection, *(args ?: emptyArray()))
                if (result is java.sql.PreparedStatement) statement(result) else result
            } as java.sql.Connection

        private fun statement(ps: java.sql.PreparedStatement): java.sql.PreparedStatement =
            Proxy.newProxyInstance(
                javaClass.classLoader,
                arrayOf(java.sql.PreparedStatement::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "execute", "executeQuery", "executeUpdate", "executeLargeUpdate", "executeBatch", "executeLargeBatch" -> statements++
                }
                method.invoke(ps, *(args ?: emptyArray()))
            } as java.sql.PreparedStatement
    }

    private companion object {
        const val N = PromotionProperties.DEFAULT_MAX_PLAN_VERSIONS
        const val BATCH = 500
        const val POOL_SIZE = 2
        const val SCANNER_VERSION = 2
        const val DATASOURCE = "lk_b4"
        const val WORKSPACE_NAME = "b4"
        val INVENTORY =
            PromotionWire.Inventory(deployment = "uat", authoringEnabled = false, workspace = WORKSPACE_NAME, lakeTableStates = true)

        fun id(n: Int) = "7920d000-0000-4000-8000-%012d".format(n)
    }
}
