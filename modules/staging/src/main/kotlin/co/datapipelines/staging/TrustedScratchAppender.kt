package co.datapipelines.staging

import org.duckdb.DuckDBAppender
import org.duckdb.DuckDBConnection
import java.math.BigDecimal
import java.nio.ByteBuffer
import java.sql.Connection
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime

/**
 * The append writer's row sink (#1265 R5, design record §5): ONE `DuckDBAppender` on a trusted scratch database's
 * connection, fed synchronously, flushed EXPLICITLY and closed before [append] returns. Callers outside this module
 * pass only JDK value types; this is the one place the append writer names a driver type.
 *
 * The explicit flush is load-bearing for the same reason as [DuckDbStagingSql.appendBatch]: on the pinned driver the
 * appender's close flushes inside a catch that discards the failure, so an engine allocation failure at close would
 * lose rows silently. [append] flushes, checks the table's row count grew by exactly the rows fed, and only then
 * closes. The count is read from the table because the driver's `flush()` returns only the rows of the last partial
 * 2,048-row chunk: every full chunk is flushed at its `endRow` (measured on 2.0.1.0: 5,000 rows fed, `flush()` 904).
 *
 * Each value is bound by its Java type, exactly as the driver stores it: `Boolean`, `Int`, `Long`, `Float`, `Double`
 * (signed zeros, infinities and NaN kept bit for bit), `BigDecimal` (at the column's scale; the caller scales it),
 * `String`, `ByteArray` or a `ByteBuffer` (its remaining bytes, the buffer's position untouched), `LocalDate`,
 * `LocalTime`, `LocalDateTime` (a `TIMESTAMP`) and `OffsetDateTime` (a `TIMESTAMPTZ`), and `null`. Any other type is a
 * caller defect ([IllegalArgumentException], naming the type, never the value).
 */
object TrustedScratchAppender {
    private val BARE_NAME = Regex("^[a-z_][a-z0-9_]*$")

    /**
     * Appends every row [feed] hands to its sink into [tableName] (a bare, caller-validated identifier in the default
     * schema), one row per call, values in the table's column order.
     *
     * @return the rows appended, equal to the rows fed (a table that grew by any other count fails with
     *   [IllegalStateException]).
     * @throws java.sql.SQLException from the driver unchanged (an allocation failure included); the caller classifies it.
     */
    fun append(
        connection: Connection,
        tableName: String,
        feed: ((List<Any?>) -> Unit) -> Unit,
    ): Long {
        require(BARE_NAME.matches(tableName)) { "the append writer's staged table name is not a bare identifier" }
        val duck = connection.unwrap(DuckDBConnection::class.java)
        val before = rowCount(connection, tableName)
        var fed = 0L
        duck.createAppender(DuckDBConnection.DEFAULT_SCHEMA, tableName).use { appender ->
            feed { row ->
                appender.beginRow()
                row.forEach { value -> bind(appender, value) }
                appender.endRow()
                fed++
            }
            appender.flush()
            val appended = rowCount(connection, tableName) - before
            check(appended == fed) { "the DuckDB appender stored $appended of $fed rows" }
        }
        return fed
    }

    @Suppress("CyclomaticComplexMethod") // one closed `when`: a branch per JDK type the managed columns carry
    private fun bind(
        appender: DuckDBAppender,
        value: Any?,
    ) {
        when (value) {
            null -> appender.appendNull()
            is Boolean -> appender.append(value)
            is Int -> appender.append(value)
            is Long -> appender.append(value)
            is Float -> appender.append(value)
            is Double -> appender.append(value)
            is BigDecimal -> appender.append(value)
            is String -> appender.append(value)
            is ByteArray -> appender.append(value)
            is ByteBuffer -> appender.append(bytesOf(value))
            is LocalDate -> appender.append(value)
            is LocalTime -> appender.append(value)
            is LocalDateTime -> appender.append(value)
            is OffsetDateTime -> appender.append(value)
            else -> throw IllegalArgumentException("the append writer cannot bind a value of type ${value.javaClass.name}")
        }
    }

    private fun rowCount(
        connection: Connection,
        tableName: String,
    ): Long =
        connection.createStatement().use { st ->
            st.executeQuery("SELECT count(*) FROM \"$tableName\"").use { rows ->
                check(rows.next()) { "count(*) returned no row" }
                rows.getLong(1)
            }
        }

    /** The buffer's remaining bytes (a slice of a larger array included), leaving its position unchanged. */
    private fun bytesOf(buffer: ByteBuffer): ByteArray = ByteArray(buffer.remaining()).also { buffer.duplicate().get(it) }
}
