package co.datapipelines.lake.append

import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.sql.DriverManager
import java.sql.Statement

/**
 * #968 O12, turned round by #1229: plain DuckDB on the pinned driver. Through 1.5.6 an `ORDER BY` on a `DOUBLE` key
 * returned every `-0.0` as `0.0` (duckdb/duckdb#25417). 2.0.1.0 keeps the sign (measured 2026-12-09), and #971 admits
 * floating sort columns on that guarantee: ordered appends ([AppendOrder.keys]) and compaction rewrites order released
 * tables by such a key. Never delete or loosen this to make a driver bump green: a driver that fails it breaks Iceberg's
 * order and values on every released floating-sorted table.
 */
class FloatingSortKeyTripwireTest {
    @Test
    fun `an ORDER BY on a DOUBLE key keeps the sign of zero, as a plain read does`() {
        DriverManager.getConnection("jdbc:duckdb:").use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("CREATE TABLE t AS SELECT * FROM (VALUES ('-0.0'::DOUBLE), ('0.0'::DOUBLE), ('1.0'::DOUBLE)) v(v)")
                withClue("non-vacuity: the stored rows carry one negative zero") { negativeZeros(statement, "SELECT v FROM t") shouldBe 1 }
                withClue(MESSAGE) { negativeZeros(statement, "SELECT v FROM t ORDER BY v ASC NULLS FIRST") shouldBe 1 }
            }
        }
    }

    private fun negativeZeros(
        statement: Statement,
        sql: String,
    ): Int =
        statement.executeQuery(sql).use { rows ->
            generateSequence { if (rows.next()) rows.getDouble(1) else null }
                .count { java.lang.Double.doubleToRawLongBits(it) == NEGATIVE_ZERO_BITS }
        }

    private companion object {
        val NEGATIVE_ZERO_BITS = java.lang.Double.doubleToRawLongBits(-0.0)
        const val MESSAGE =
            "the pinned DuckDB drops the sign of zero in a floating sort key (duckdb/duckdb#25417): do not ship this driver, " +
                "ordered appends and compaction of released floating-sorted tables (#971) would rewrite -0.0 as 0.0"
    }
}
