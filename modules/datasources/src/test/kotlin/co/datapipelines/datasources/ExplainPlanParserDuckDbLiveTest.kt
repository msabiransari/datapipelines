package co.datapipelines.datasources

import co.datapipelines.typesystem.Dialect
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestInstance.Lifecycle.PER_CLASS
import org.junit.jupiter.api.assertAll
import java.sql.Connection
import java.sql.DriverManager

/**
 * The DuckDB plan text as the pinned driver prints it — duckdb_jdbc 2.0.1.0, live, not a
 * hand-written copy. [ExplainPlanParserTest] pins the parser over pasted shapes; this class
 * asks the engine itself, so the next driver whose plan layout moves fails HERE in the build
 * instead of silently emptying `sql_probe`'s plan fields at runtime. The connection is one
 * private in-memory engine; the fixture is two tables, the larger one 200,000 rows, so the
 * join and the ungrouped aggregate draw exactly the boxes this parser must read.
 */
@TestInstance(PER_CLASS)
class ExplainPlanParserDuckDbLiveTest {
    private val adapter = DialectAdapters.forDialect(Dialect.DUCKDB)

    private lateinit var connection: Connection

    @BeforeAll
    fun connectAndSeed() {
        connection = DriverManager.getConnection("jdbc:duckdb:")
        connection.createStatement().use {
            it.execute("CREATE TABLE t AS SELECT i, i % 3 AS p FROM range(3000) r(i)")
            it.execute("CREATE TABLE k (id INTEGER PRIMARY KEY, v INTEGER)")
            it.execute("INSERT INTO k SELECT i, i FROM range(200000) r(i)")
        }
    }

    @AfterAll
    fun closeConnection() {
        connection.close()
    }

    /** Explains `sql` through the adapter's wrapper, summarized the way `SqlProbe.readPlan` does. */
    private fun explainOf(sql: String): ExplainPlanSummary =
        connection.prepareStatement(adapter.explainSelectSql(sql)).use { statement ->
            statement.executeQuery().use { rs ->
                val labels = (1..rs.metaData.columnCount).map { rs.metaData.getColumnLabel(it) }
                val rows = ArrayList<List<String?>>()
                while (rs.next() && rows.size < SqlProbe.EXPLAIN_MAX_ROWS) {
                    rows.add((1..labels.size).map { rs.getString(it) })
                }
                ExplainPlanParser.summarize(Dialect.DUCKDB, labels, rows)
            }
        }

    @Test
    fun `a plain scan of t answers SEQ_SCAN and its own 3000-row estimate`() {
        val summary = explainOf("SELECT * FROM t")

        assertAll(
            { summary.scan shouldBe "SEQ_SCAN" },
            { summary.estimatedRows shouldBe "3000" },
            { summary.partitionsScanned shouldBe null },
            { summary.partitionsTotal shouldBe null },
        )
    }

    @Test
    fun `an ungrouped aggregate over t answers SEQ_SCAN and the root's 1-row estimate`() {
        val summary = explainOf("SELECT sum(i) FROM t")

        assertAll(
            { summary.scan shouldBe "SEQ_SCAN" },
            { summary.estimatedRows shouldBe "1" },
            { summary.partitionsScanned shouldBe null },
            { summary.partitionsTotal shouldBe null },
        )
    }

    @Test
    fun `a join answers its first scan node and a non-null estimate`() {
        val summary = explainOf("SELECT * FROM t JOIN k ON t.i = k.id")

        assertAll(
            { summary.scan shouldBe "SEQ_SCAN" },
            { summary.estimatedRows shouldNotBe null },
            { summary.partitionsScanned shouldBe null },
            { summary.partitionsTotal shouldBe null },
        )
    }

    @Test
    fun `a constant select answers no scan and the root's 1-row estimate`() {
        val summary = explainOf("SELECT 1")

        assertAll(
            { summary.scan shouldBe null },
            { summary.estimatedRows shouldBe "1" },
            { summary.partitionsScanned shouldBe null },
            { summary.partitionsTotal shouldBe null },
        )
    }
}
