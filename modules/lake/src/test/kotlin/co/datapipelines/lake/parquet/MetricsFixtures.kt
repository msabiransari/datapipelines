package co.datapipelines.lake.parquet

import org.apache.iceberg.Metrics
import org.apache.iceberg.Schema
import org.apache.iceberg.types.Type
import org.apache.iceberg.types.Types
import java.nio.ByteBuffer
import java.util.HexFormat

/**
 * `ReturnedParquetMetricsTest`'s inputs: the spike's 22-column adversarial fixture (#1226 Q1, all 11 managed types,
 * required and optional), a 150-column schema, NaN splits, signed zeros, wide values and 256-byte boundaries. Every
 * fixture is SQL so DuckDB and Iceberg's writer receive the same rows.
 *
 * Named without the `Test` suffix so `verifyTestsExecuted` counts only real test classes.
 */
internal object MetricsFixtures {
    /** One managed type: its Iceberg type, DuckDB type and adversarial literals (the spike's `SpikeFixtures.kinds`). */
    data class Kind(
        val name: String,
        val type: Type.PrimitiveType,
        val sqlType: String,
        val values: List<String>,
    )

    val KINDS =
        listOf(
            Kind("bool", Types.BooleanType.get(), "BOOLEAN", listOf("false", "true", "false")),
            Kind("int", Types.IntegerType.get(), "INTEGER", listOf("-2147483648", "2147483647", "-1", "0", "1")),
            Kind("long", Types.LongType.get(), "BIGINT", listOf("-9223372036854775808", "9223372036854775807", "-1", "0", "1")),
            Kind(
                "approx",
                Types.DoubleType.get(),
                "DOUBLE",
                listOf(
                    "'-Infinity'",
                    "'Infinity'",
                    "'NaN'",
                    "'-0.0'",
                    "'0.0'",
                    "-1.5",
                    "1.7976931348623157e308",
                    "-1.7976931348623157e308",
                ),
            ),
            Kind(
                "decimal",
                Types.DecimalType.of(15, 3),
                "DECIMAL(15,3)",
                listOf("-999999999999.999", "999999999999.999", "-10.001", "-0.001", "0", "1.001"),
            ),
            Kind(
                "bigdecimal",
                Types.DecimalType.of(38, 6),
                "DECIMAL(38,6)",
                listOf(
                    "'-99999999999999999999999999999999.999999'",
                    "'99999999999999999999999999999999.999999'",
                    "-10.000001",
                    "-0.000001",
                    "0",
                    "1.000001",
                ),
            ),
            Kind(
                "text",
                Types.StringType.get(),
                "VARCHAR",
                listOf("''", "'a'", "'aa'", "'abcdefghijklmnopZZZZ'", "'abcdefghijklmnop😀尾'", "'é'", "'中'", "''", "'𐀀'"),
            ),
            Kind(
                "binary",
                Types.BinaryType.get(),
                "BLOB",
                listOf("from_hex('')", "from_hex('00')", "from_hex('ff00')", "from_hex('010203')"),
            ),
            Kind(
                "date",
                Types.DateType.get(),
                "DATE",
                listOf("'0001-01-01'", "'9999-12-31'", "'1969-12-31'", "'1970-01-01'", "'2000-02-29'"),
            ),
            Kind("time", Types.TimeType.get(), "TIME", listOf("'00:00:00'", "'23:59:59.999999'", "'12:30:00.000001'", "'12:30:00.000002'")),
            Kind(
                "at",
                Types.TimestampType.withZone(),
                "TIMESTAMPTZ",
                listOf(
                    "'0001-01-01 00:00:00+00'",
                    "'9999-12-31 23:59:59.999999+00'",
                    "'1969-12-31 23:59:59.999999+00'",
                    "'1970-01-01 00:00:00+00'",
                    "'2000-02-29 12:00:00.000001+00'",
                    "'2000-02-29 12:00:00.000002+00'",
                ),
            ),
        )

    private fun expression(
        kind: Kind,
        nullable: Boolean,
    ): String {
        val branches = kind.values.mapIndexed { n, value -> "WHEN $n THEN CAST($value AS ${kind.sqlType})" }.joinToString(" ")
        val value = "CASE (i % ${kind.values.size}) $branches END"
        return if (nullable) "CASE WHEN i % 11 = 0 THEN NULL ELSE $value END" else value
    }

    const val ALL_ROWS = 99L

    /** #1226 F2: DuckDB filters 18 of these 22 chunks, never BOOLEAN or the fixed-length `DECIMAL(38,6)`. */
    const val FILTERED_OF_22 = 18
    val UNFILTERED = setOf("bool_r", "bool_o", "bigdecimal_r", "bigdecimal_o")

    val ALL_SCHEMA =
        Schema(
            KINDS.flatMapIndexed { i, kind ->
                listOf(
                    Types.NestedField.required(2 * i + 1, "${kind.name}_r", kind.type),
                    Types.NestedField.optional(2 * i + 2, "${kind.name}_o", kind.type),
                )
            },
        )

    val ALL_SQL =
        "SELECT " +
            KINDS.joinToString(", ") { kind ->
                "${expression(kind, nullable = false)} AS ${kind.name}_r, ${expression(kind, nullable = true)} AS ${kind.name}_o"
            } + " FROM range($ALL_ROWS) t(i)"

    const val WIDE_COLUMNS = 150
    const val INFERRED_COLUMNS = 100
    val WIDE_SCHEMA = Schema((0 until WIDE_COLUMNS).map { Types.NestedField.optional(it + 1, "v$it", Types.LongType.get()) })
    val WIDE_SQL =
        "SELECT " + (0 until WIDE_COLUMNS).joinToString(", ") { "CASE WHEN i % 7 = 0 THEN NULL ELSE i * $it END AS v$it" } +
            " FROM range(50) t(i)"

    const val NAN_ROWS = 11_000L
    const val NAN_TAIL_FROM = 8_192L
    const val TAIL_ID = 3
    val NAN_SCHEMA =
        Schema(
            Types.NestedField.required(1, "k", Types.IntegerType.get()),
            Types.NestedField.optional(2, "d", Types.DoubleType.get()),
            Types.NestedField.optional(TAIL_ID, "d_tail_nan", Types.DoubleType.get()),
        )
    val NAN_SQL =
        "SELECT i::INTEGER AS k, CASE WHEN i % 11 = 0 THEN NULL WHEN i % 7 = 0 THEN 'NaN'::DOUBLE ELSE (i * 0.5)::DOUBLE END AS d, " +
            "CASE WHEN i >= $NAN_TAIL_FROM THEN (CASE WHEN i % 5 = 0 THEN NULL ELSE 'NaN'::DOUBLE END) " +
            "WHEN i % 9 = 0 THEN 'NaN'::DOUBLE ELSE (i * 1.5)::DOUBLE END AS d_tail_nan FROM range($NAN_ROWS) t(i)"

    val ZERO_SCHEMA = Schema(Types.NestedField.optional(1, "v", Types.DoubleType.get()))
    val ZERO_ORDERS =
        listOf(
            "negative-first" to "SELECT v FROM (VALUES (-0.0::DOUBLE), (0.0::DOUBLE)) t(v)",
            "positive-first" to "SELECT v FROM (VALUES (0.0::DOUBLE), (-0.0::DOUBLE)) t(v)",
        )

    /** §0.3 finding 5 as observed on 2.0.1.0: DuckDB keeps the first zero it saw for both bounds. */
    val RAW_ZERO_BOUNDS = mapOf("negative-first" to ("-0.0" to "-0.0"), "positive-first" to ("0.0" to "0.0"))

    val WIDE_VALUE_SCHEMA =
        Schema(
            Types.NestedField.optional(1, "k", Types.LongType.get()),
            Types.NestedField.optional(2, "s", Types.StringType.get()),
            Types.NestedField.optional(3, "b", Types.BinaryType.get()),
        )
    private const val WIDE_TEXT = 100_000
    private const val FF_BYTES = 300
    val WIDE_VALUE_SQL =
        "SELECT i AS k, repeat('x', $WIDE_TEXT) || i::VARCHAR AS s, from_hex(repeat('FF', $FF_BYTES)) AS b FROM range(3) t(i)"
    val WIDE_VALUE_PROBES: List<Pair<String, List<Any>>> =
        listOf(
            "k" to listOf(0L, 1L, 2L),
            "s" to (0..2).map { "x".repeat(WIDE_TEXT) + it },
            "b" to listOf(ByteBuffer.wrap(ByteArray(FF_BYTES) { -1 })),
        )

    enum class Side { LOWER, UPPER }

    /** The bounds R3 leaves out on purpose under [mode] (Java's writer records them): column id and side. */
    fun expectedOmissions(mode: String): List<Pair<Int, Side>> =
        when (mode) {
            "truncate(16)" -> listOf(3 to Side.LOWER, 3 to Side.UPPER)
            "full" -> listOf(2 to Side.LOWER, 2 to Side.UPPER, 3 to Side.LOWER, 3 to Side.UPPER)
            else -> emptyList()
        }

    /** The bounds R3 must record exactly as Iceberg's writer does under [mode] (both absent counts as equal). */
    fun equalBounds(mode: String): List<Pair<Int, Side>> {
        val all = (1..3).flatMap { id -> Side.entries.map { id to it } }
        return when (mode) {
            "truncate(16)" -> all - listOf(3 to Side.LOWER)
            "full" -> listOf(1 to Side.LOWER, 1 to Side.UPPER)
            else -> all
        }
    }

    fun bounds(
        metrics: Metrics,
        side: Side,
    ): Map<Int, ByteBuffer> = (if (side == Side.LOWER) metrics.lowerBounds() else metrics.upperBounds()).orEmpty()

    private const val BOUNDARY = 256
    val BOUNDARY_SCHEMA =
        Schema(
            Types.NestedField.optional(1, "s256", Types.StringType.get()),
            Types.NestedField.optional(2, "s257", Types.StringType.get()),
            Types.NestedField.optional(3, "b256", Types.BinaryType.get()),
            Types.NestedField.optional(4, "b257", Types.BinaryType.get()),
        )
    private val S256 = listOf("a".repeat(BOUNDARY), "a".repeat(BOUNDARY - 1) + "b")
    private val S257 = listOf("a".repeat(BOUNDARY - 1) + "é", "a".repeat(BOUNDARY - 1) + "zé")
    val BOUNDARY_SQL =
        "SELECT * FROM (VALUES " +
            (0..1).joinToString(", ") { i ->
                "('${S256[i]}', '${S257[i]}', from_hex(repeat('0${i + 1}', $BOUNDARY)), from_hex(repeat('0${i + 1}', ${BOUNDARY + 1})))"
            } + ") t(s256, s257, b256, b257)"
    val BOUNDARY_EXACTNESS =
        mapOf("s256" to ("true" to "true"), "s257" to ("false" to "false"), "b256" to ("true" to "true"), "b257" to ("false" to "false"))
    val BOUNDARY_PROBES: List<Pair<String, List<Any>>> =
        listOf(
            "s256" to S256,
            "s257" to S257,
            "b256" to (1..2).map { n -> ByteBuffer.wrap(ByteArray(BOUNDARY) { n.toByte() }) },
            "b257" to (1..2).map { n -> ByteBuffer.wrap(ByteArray(BOUNDARY + 1) { n.toByte() }) },
        )

    const val EDGE_ROWS = 4L
    val EDGE_SCHEMA =
        Schema(
            Types.NestedField.optional(1, "flag", Types.BooleanType.get()),
            Types.NestedField.optional(2, "ts", Types.TimestampType.withZone()),
            Types.NestedField.optional(3, "nothing", Types.IntegerType.get()),
        )
    val EDGE_SQL =
        "SELECT true AS flag, CASE WHEN i % 2 = 0 THEN TIMESTAMPTZ '1969-12-31 23:59:59.999999+00' " +
            "ELSE TIMESTAMPTZ '1970-01-01 00:00:00.000001+00' END AS ts, NULL::INTEGER AS nothing FROM range($EDGE_ROWS) t(i)"

    val CARDINALITY_SCHEMA =
        Schema(
            Types.NestedField.optional(1, "k", Types.LongType.get()),
            Types.NestedField.optional(2, "d", Types.DoubleType.get()),
            Types.NestedField.optional(3, "s", Types.StringType.get()),
        )
    val CARDINALITY =
        listOf(
            "ten-repeated" to "SELECT i % 10 AS k, ((i % 10) * 1.5)::DOUBLE AS d, 'value-' || (i % 10) AS s FROM range(100000) t(i)",
            "unique" to "SELECT i AS k, (i * 1.5)::DOUBLE AS d, md5(i::VARCHAR) AS s FROM range(100000) t(i)",
        )

    fun hex(bounds: Map<Int, ByteBuffer>?): Map<Int, String> =
        bounds.orEmpty().mapValues { (_, b) -> HexFormat.of().formatHex(ByteArray(b.remaining()).also { b.duplicate().get(it) }) }
}
