package co.datapipelines.staging

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.math.BigDecimal
import java.nio.ByteBuffer
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneOffset

/**
 * #1265 B.1: [TrustedScratchAppender] on the pinned driver — every managed column type bound by its JDK type and read
 * back exactly (nulls, a binary slice, decimal scale, dates, microsecond time and timestamps, signed zeros, infinities
 * and NaN bit for bit), the explicit flush's count, and its failures.
 */
class TrustedScratchAppenderTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun `B1 every managed type round-trips through one appender, NULLs included`() {
        connect().use { c ->
            c.exec(
                "CREATE TABLE staged_append (p INTEGER, b BOOLEAN, i INTEGER, l BIGINT, f FLOAT, d DOUBLE, m DECIMAL(9,3), " +
                    "s VARCHAR, y BLOB, dt DATE, t TIME, ts TIMESTAMP, tz TIMESTAMPTZ)",
            )
            val backing = byteArrayOf(9, 0, -2, 127, 9)
            val slice = ByteBuffer.wrap(backing, 1, 3).slice()
            val rows = roundTripRows(slice)
            TrustedScratchAppender.append(c, "staged_append") { sink -> rows.forEach(sink) } shouldBe 4L
            slice.position() shouldBe 0 // the caller's buffer is not consumed
            c.createStatement().use { st ->
                st.executeQuery("SELECT * FROM staged_append ORDER BY p").use { rs ->
                    rs.next() shouldBe true
                    rs.getBoolean(2) shouldBe true
                    rs.getInt(3) shouldBe Int.MIN_VALUE
                    rs.getLong(4) shouldBe Long.MAX_VALUE
                    java.lang.Float.floatToRawIntBits(rs.getFloat(5)) shouldBe java.lang.Float.floatToRawIntBits(-0.0f)
                    java.lang.Double.doubleToRawLongBits(rs.getDouble(6)) shouldBe java.lang.Double.doubleToRawLongBits(-0.0)
                    rs.getBigDecimal(7) shouldBe BigDecimal("-123456.789")
                    rs.getString(8) shouldBe "é𝄞x"
                    rs.getBytes(9).toList() shouldBe listOf<Byte>(0, -2, 127)
                    rs.getObject(10, LocalDate::class.java) shouldBe LocalDate.of(1969, 12, 31)
                    rs.getObject(11, LocalTime::class.java) shouldBe LocalTime.of(23, 59, 59, 999_999_000)
                    rs.getObject(12, LocalDateTime::class.java) shouldBe LocalDateTime.of(1969, 12, 31, 23, 59, 59, 999_999_000)
                    rs.getObject(13, OffsetDateTime::class.java).toInstant() shouldBe
                        OffsetDateTime.of(2026, 12, 13, 1, 2, 3, 456_789_000, ZoneOffset.UTC).toInstant()
                    rs.next() shouldBe true
                    rs.getFloat(5).isNaN() shouldBe true
                    rs.getDouble(6) shouldBe Double.POSITIVE_INFINITY
                    rs.getBigDecimal(7) shouldBe BigDecimal("0.000")
                    rs.getString(8) shouldBe ""
                    rs.getBytes(9).size shouldBe 0
                    rs.getObject(10) shouldBe null
                    rs.next() shouldBe true
                    rs.getObject(2) shouldBe null
                    java.lang.Float.floatToRawIntBits(rs.getFloat(5)) shouldBe java.lang.Float.floatToRawIntBits(0.0f)
                    rs.getDouble(6).isNaN() shouldBe true
                    rs.getObject(10, LocalDate::class.java) shouldBe LocalDate.of(9999, 12, 31)
                    rs.next() shouldBe true
                    rs.getFloat(5) shouldBe Float.NEGATIVE_INFINITY
                    java.lang.Double.doubleToRawLongBits(rs.getDouble(6)) shouldBe java.lang.Double.doubleToRawLongBits(0.0)
                    rs.next() shouldBe false
                }
            }
        }
    }

    /**
     * The driver flushes each full 2,048-row chunk at its `endRow`, so `flush()` returns only the last partial chunk
     * (measured on 2.0.1.0: 5,000 fed, 904 returned); the count is the table's growth, never the flush's return.
     */
    @Test
    fun `B1 a feed of several driver chunks returns every row fed and stores every row`() {
        connect().use { c ->
            c.exec("CREATE TABLE staged_append (p INTEGER, v BIGINT)")
            c.exec("INSERT INTO staged_append VALUES (9, -1)")
            val appended =
                TrustedScratchAppender.append(c, "staged_append") { sink -> repeat(CHUNKED_ROWS) { sink(listOf<Any?>(0, it.toLong())) } }
            appended shouldBe CHUNKED_ROWS.toLong()
            c.count("staged_append") shouldBe CHUNKED_ROWS + 1L
        }
    }

    @Test
    fun `B1 a table name that is not a bare identifier is refused before the appender opens`() {
        connect().use { c ->
            shouldThrow<IllegalArgumentException> { TrustedScratchAppender.append(c, "Staged Append") { } }
                .message shouldBe "the append writer's staged table name is not a bare identifier"
        }
    }

    @Test
    fun `B1 an empty feed flushes nothing and leaves the table empty`() {
        connect().use { c ->
            c.exec("CREATE TABLE staged_append (p INTEGER, v BIGINT)")
            TrustedScratchAppender.append(c, "staged_append") { } shouldBe 0L
            c.count("staged_append") shouldBe 0L
        }
    }

    @Test
    fun `B1 a type the managed columns never carry is refused by its class name, never its value`() {
        connect().use { c ->
            c.exec("CREATE TABLE staged_append (p INTEGER, v VARCHAR)")
            val refused =
                shouldThrow<IllegalArgumentException> {
                    TrustedScratchAppender.append(c, "staged_append") { sink -> sink(listOf(0, StringBuilder("VALUE_SENTINEL"))) }
                }
            refused.message.orEmpty() shouldContain "java.lang.StringBuilder"
            refused.message.orEmpty() shouldNotContain "VALUE_SENTINEL"
        }
    }

    @Test
    fun `B1 a feed that fails leaves with its own failure and the appender closed`() {
        connect().use { c ->
            c.exec("CREATE TABLE staged_append (p INTEGER, v BIGINT)")
            val failure = IllegalStateException("scan failed")
            shouldThrow<IllegalStateException> {
                TrustedScratchAppender.append(c, "staged_append") { sink ->
                    sink(listOf<Any?>(0, 1L))
                    throw failure
                }
            } shouldBe failure
            // The connection is free again: the appender was closed, so a drop runs (the session's clear).
            c.exec("DROP TABLE staged_append")
        }
    }

    @Test
    fun `B1 a value the column cannot hold fails from the driver as a SQLException`() {
        connect().use { c ->
            c.exec("CREATE TABLE staged_append (p INTEGER, v INTEGER)")
            shouldThrow<SQLException> { TrustedScratchAppender.append(c, "staged_append") { sink -> sink(listOf(0, "text")) } }
        }
    }

    @Test
    fun `B1 an allocation failure at the explicit flush is the driver's appender error, which staging classifies`() {
        connect(memoryLimit = "2MiB").use { c ->
            c.exec("CREATE TABLE staged_append (p INTEGER, v VARCHAR)")
            val wide = "x".repeat(WIDE_BYTES)
            val failure =
                shouldThrow<SQLException> {
                    TrustedScratchAppender.append(c, "staged_append") { sink -> repeat(WIDE_ROWS) { sink(listOf(0, wide + it)) } }
                }
            val classified = DuckDbEngineFailures(java.util.UUID.randomUUID(), 2 * MIB, 64 * MIB).classify(failure)
            (classified is StagingEngineMemoryLimitException) shouldBe true
        }
    }

    /** One row of every managed type with signed zeros and extremes, then NULLs, NaN and infinities. */
    private fun roundTripRows(slice: ByteBuffer): List<List<Any?>> =
        listOf(
            listOf(
                0,
                true,
                Int.MIN_VALUE,
                Long.MAX_VALUE,
                -0.0f,
                -0.0,
                BigDecimal("-123456.789"),
                "é𝄞x",
                slice,
                LocalDate.of(1969, 12, 31),
                LocalTime.of(23, 59, 59, 999_999_000),
                LocalDateTime.of(1969, 12, 31, 23, 59, 59, 999_999_000),
                OffsetDateTime.of(2026, 12, 13, 1, 2, 3, 456_789_000, ZoneOffset.UTC),
            ),
            listOf(
                1,
                false,
                0,
                0L,
                Float.NaN,
                Double.POSITIVE_INFINITY,
                BigDecimal("0.000"),
                "",
                ByteArray(0),
                null,
                null,
                null,
                null,
            ),
            listOf(2, null, null, null, 0.0f, Double.NaN, null, null, null, LocalDate.of(9999, 12, 31), null, null, null),
            listOf(3, null, null, null, Float.NEGATIVE_INFINITY, 0.0, null, null, null, null, null, null, null),
        )

    private fun connect(memoryLimit: String = "256MiB"): Connection =
        DriverManager.getConnection("jdbc:duckdb:${dir.resolve("appender.duckdb")}").also { c ->
            c.exec("SET memory_limit = '$memoryLimit'")
            c.exec("SET threads = 1")
            c.exec("SET TimeZone = 'UTC'")
            c.exec("SET temp_directory = ''")
        }

    private fun Connection.exec(sql: String) {
        createStatement().use { it.execute(sql) }
    }

    private fun Connection.count(table: String): Long =
        createStatement().use { st -> st.executeQuery("SELECT count(*) FROM $table").use { rs -> rs.next().let { rs.getLong(1) } } }

    private companion object {
        const val WIDE_BYTES = 100_000
        const val WIDE_ROWS = 200
        const val CHUNKED_ROWS = 5_000 // three driver chunks of 2,048 rows and a partial one of 904
    }
}
