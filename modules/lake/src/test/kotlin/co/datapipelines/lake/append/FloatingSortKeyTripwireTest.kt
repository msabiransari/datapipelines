package co.datapipelines.lake.append

import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.sql.DriverManager
import java.sql.Statement

/**
 * #968 O12, the tripwire for #971, turned round by #1229: plain DuckDB on the pinned driver, no catalog, no store.
 * Through 1.5.6 an `ORDER BY` on a `DOUBLE` key returned every `-0.0` as `0.0` (duckdb/duckdb#25417), so a floating
 * column is never a sort column (owner ruling 2026-11-13T18:23:58Z; brief 935's definition rule, [AppendOrder.keys]).
 * 2.0.1.0 keeps the sign (measured 2026-12-09) and this is now the regression test that it stays kept: #971 may lift
 * the refusal while this is green. Never delete or loosen it to make a bump green.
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
            "the pinned DuckDB drops the sign of zero in a floating sort key (duckdb/duckdb#25417): " +
                "a floating column must not be a sort column (#971)"
    }
}
