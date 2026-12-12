package co.datapipelines.staging

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import java.sql.DriverManager
import java.sql.SQLException
import java.util.Properties

/**
 * #1229, the regression test that replaced #994's tripwire: plain DuckDB on the pinned driver, streamed results on, no
 * staging code. An engine error raised after the first streamed chunks must THROW from a later `next()`. Every
 * 1.5 driver ended the cursor instead (`next()` answered false), so a failed read passed as a shorter one, and staging
 * carried a guard for it. A red here means a driver that ends a failed read silently: every streamed read in the
 * product, the managed append's scans included, depends on this, so never loosen it to make a bump green.
 *
 * [FAIL_AT] lies far enough past the engine's streaming buffer that the statement executes and rows are read first: at
 * 300,000 rows driver 2.0.1.0 raises the error from `executeQuery`, which would prove nothing about a fetch.
 */
class StreamedResultTripwireTest {
    @Test
    fun `an engine error after rows were streamed throws from a later next`() {
        val props = Properties().apply { setProperty("jdbc_stream_results", "true") }
        DriverManager.getConnection("jdbc:duckdb:", props).use { connection ->
            connection.createStatement().use { statement ->
                // Outside the shouldThrow: an error here is a failed execute, not the failed fetch under test.
                statement.executeQuery(SQL).use { rs ->
                    var rows = 0L
                    val thrown =
                        withClue("the cursor ended without the engine's error") {
                            shouldThrow<SQLException> { while (rs.next()) rows++ }
                        }
                    println("streamed result: the fetch threw after $rows rows")
                    withClue("rows read before the failing fetch") { (rows in 1..FAIL_AT) shouldBe true }
                    thrown.message.orEmpty() shouldContain ENGINE_ERROR
                }
            }
        }
    }

    private companion object {
        const val ROWS = 4_000_000L
        const val FAIL_AT = 3_000_000L
        const val ENGINE_ERROR = "dp1229 mid-stream"
        const val SQL = "SELECT CASE WHEN range < $FAIL_AT THEN range ELSE error('$ENGINE_ERROR') END AS v FROM range($ROWS)"
    }
}
