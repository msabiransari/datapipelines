package co.datapipelines.lake.parquet

import org.apache.iceberg.DataFile
import org.apache.iceberg.DataFiles
import org.apache.iceberg.FileFormat
import org.apache.iceberg.Metrics
import org.apache.iceberg.MetricsConfig
import org.apache.iceberg.MetricsModes
import org.apache.iceberg.PartitionSpec
import org.apache.iceberg.Schema
import org.apache.iceberg.SortOrder
import org.apache.iceberg.StructLike
import org.apache.iceberg.types.Conversions
import org.apache.iceberg.types.Type
import org.apache.iceberg.types.Types
import org.apache.iceberg.util.BinaryUtil
import org.apache.iceberg.util.UnicodeUtil
import java.math.BigDecimal
import java.math.RoundingMode
import java.nio.ByteBuffer
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.HexFormat
import java.util.concurrent.TimeUnit

/** Where returned files belong and how they are described: the inputs of [ReturnedParquetMetrics.dataFile]. */
data class ReturnedFileTarget(
    val schema: Schema,
    val metricsConfig: MetricsConfig,
    val spec: PartitionSpec,
    /** The partition every file of the statement holds; null only for an unpartitioned [spec]. */
    val partition: StructLike?,
    val stamp: SortOrder,
    /** The statement's [DuckDbParquetCopy.directory]: every path must be directly inside it. */
    val directory: String,
)

/**
 * Design record 2026-12-11 R3: one `RETURN_STATS` row to an Iceberg [DataFile], with no S3 read and no SQL. Counts are
 * DuckDB's; bounds are decoded from DuckDB's text (session `TimeZone = 'UTC'`, verified before the writer's lock) and
 * serialized as Iceberg serializes them, under each column's [MetricsModes] mode:
 *
 * - `none`: no counts and no bounds (column sizes are kept in every mode);
 * - `counts`: value, null and (floating) NaN counts;
 * - `truncate(L)`: bounds truncated as Iceberg's writer truncates them; an upper bound that cannot be rounded up is left
 *   out;
 * - `full`: bounds as DuckDB gave them, except a bound DuckDB marks inexact (`min_is_exact`/`max_is_exact = false`,
 *   over 256 bytes), which is left out rather than recorded as exact.
 *
 * Floating bounds follow PARQUET-1222: DuckDB compares `-0.0 == +0.0`, Iceberg orders `-0.0 < +0.0`, so a zero lower
 * bound is recorded `-0.0` and a zero upper bound `+0.0`; a NaN bound is left out (NaN is counted, never a bound).
 * Any malformed or missing mandatory statistic refuses the whole file before publication.
 */
object ReturnedParquetMetrics {
    private const val MIN = "min"
    private const val MAX = "max"
    private const val NAN = "nan"
    private val FLOATING = Regex("^[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?$")
    private val HOUR_OFFSET = Regex("[+-][0-9]{2}$")
    private val OFFSET = Regex("[+-][0-9]{2}:[0-9]{2}$")
    private const val TIMESTAMP_TEXT = "^[0-9]{4}-[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}(?:\\.[0-9]{1,9})?"
    private val LOCAL_TIMESTAMP = Regex("$TIMESTAMP_TEXT$")
    private val ZONED_TIMESTAMP = Regex("$TIMESTAMP_TEXT[+-][0-9]{2}(?::[0-9]{2})?$")
    private val POSITIVE_INFINITY = setOf("inf", "+inf", "infinity", "+infinity")
    private val NEGATIVE_INFINITY = setOf("-inf", "-infinity")

    /** [returned] as an Iceberg data file of [target]: path, size, metrics, partition and sort-order stamp. */
    fun dataFile(
        returned: ReturnedCopyFile,
        target: ReturnedFileTarget,
    ): DataFile {
        check(returned.path.startsWith(target.directory + "/")) { "a returned file is outside its statement's directory" }
        val builder =
            DataFiles
                .builder(target.spec)
                .withPath(returned.path)
                .withFormat(FileFormat.PARQUET)
                .withFileSizeInBytes(returned.fileSizeInBytes)
                .withMetrics(metrics(returned, target.schema, target.metricsConfig))
                .withSortOrder(target.stamp)
        if (target.spec.isPartitioned) builder.withPartition(requireNotNull(target.partition) { "a partitioned file has a partition" })
        return builder.build()
    }

    /** R3's metrics of [returned] over [schema]'s top-level columns under [modes]. */
    fun metrics(
        returned: ReturnedCopyFile,
        schema: Schema,
        modes: MetricsConfig,
    ): Metrics {
        val maps = MetricMaps()
        schema.columns().forEach { field ->
            val stats =
                checkNotNull(returned.columnStatistics[field.name()]) { "RETURN_STATS has no statistics for a projected column" }
            column(field, stats, modes.columnMode(field.fieldId()), maps)
        }
        return Metrics(returned.recordCount, maps.sizes, maps.values, maps.nulls, maps.nans, maps.lower, maps.upper)
    }

    private class MetricMaps {
        val sizes = HashMap<Int, Long>()
        val values = HashMap<Int, Long>()
        val nulls = HashMap<Int, Long>()
        val nans = HashMap<Int, Long>()
        val lower = HashMap<Int, ByteBuffer>()
        val upper = HashMap<Int, ByteBuffer>()
    }

    private fun column(
        field: Types.NestedField,
        stats: Map<String, String?>,
        mode: MetricsModes.MetricsMode,
        maps: MetricMaps,
    ) {
        val id = field.fieldId()
        stats["column_size_bytes"]?.let { maps.sizes[id] = count(it) }
        if (mode == MetricsModes.None.get()) return
        maps.values[id] = count(stats["num_values"])
        maps.nulls[id] = count(stats["null_count"])
        if (floating(field.type())) maps.nans[id] = count(stats["nan_count"])
        if (mode !is MetricsModes.Truncate && mode !is MetricsModes.Full) return
        bound(field.type(), stats, MIN, mode)?.let { maps.lower[id] = it }
        bound(field.type(), stats, MAX, mode)?.let { maps.upper[id] = it }
    }

    /** One bound serialized, or null when absent, NaN, inexact under `full`, or not representable after truncation. */
    private fun bound(
        type: Type,
        stats: Map<String, String?>,
        which: String,
        mode: MetricsModes.MetricsMode,
    ): ByteBuffer? {
        val text = stats[which] ?: return null
        if (mode is MetricsModes.Full && stats["${which}_is_exact"].equals("false", ignoreCase = true)) return null
        val decoded = decode(type, text, lower = which == MIN) ?: return null
        val value = if (mode is MetricsModes.Truncate) truncate(decoded, mode.length(), lower = which == MIN) else decoded
        return value?.let { Conversions.toByteBuffer(type, it) }
    }

    private fun truncate(
        value: Any,
        length: Int,
        lower: Boolean,
    ): Any? =
        when (value) {
            is String -> if (lower) UnicodeUtil.truncateStringMin(value, length) else UnicodeUtil.truncateStringMax(value, length)
            is ByteBuffer -> if (lower) BinaryUtil.truncateBinaryMin(value, length) else BinaryUtil.truncateBinaryMax(value, length)
            else -> value
        }

    /** [text] as the Iceberg value of [type]; null for a NaN floating bound. */
    @Suppress("CyclomaticComplexMethod") // R3's type table: one branch per type the lake admits
    private fun decode(
        type: Type,
        text: String,
        lower: Boolean,
    ): Any? =
        parsed {
            when (type.typeId()) {
                Type.TypeID.BOOLEAN -> boolean(text)
                Type.TypeID.INTEGER -> text.toInt()
                Type.TypeID.LONG -> text.toLong()
                Type.TypeID.FLOAT -> floating(text)?.let { zero(it.toFloat(), lower) }
                Type.TypeID.DOUBLE -> floating(text)?.let { zero(it, lower) }
                Type.TypeID.DECIMAL -> BigDecimal(text).setScale((type as Types.DecimalType).scale(), RoundingMode.UNNECESSARY)
                Type.TypeID.STRING -> text
                Type.TypeID.BINARY -> ByteBuffer.wrap(HexFormat.of().parseHex(text))
                Type.TypeID.DATE -> Math.toIntExact(LocalDate.parse(text).toEpochDay())
                Type.TypeID.TIME -> TimeUnit.NANOSECONDS.toMicros(LocalTime.parse(text).toNanoOfDay())
                Type.TypeID.TIMESTAMP -> timestamp(text, (type as Types.TimestampType).shouldAdjustToUTC())
                else -> error("a managed column of type $type has no returned bound")
            }
        }

    private fun boolean(text: String): Boolean =
        when (text) {
            "0" -> false
            "1" -> true
            else -> throw NumberFormatException("not a boolean bound")
        }

    /** A finite literal, an infinity, or null for NaN; anything else is malformed. */
    private fun floating(text: String): Double? {
        val lowered = text.lowercase()
        return when {
            lowered == NAN -> null
            lowered in POSITIVE_INFINITY -> Double.POSITIVE_INFINITY
            lowered in NEGATIVE_INFINITY -> Double.NEGATIVE_INFINITY
            FLOATING.matches(text) -> text.toDouble()
            else -> throw NumberFormatException("not a floating bound")
        }
    }

    /** PARQUET-1222: a zero lower bound is `-0.0`, a zero upper bound `+0.0`, whatever sign DuckDB reported. */
    private fun zero(
        value: Double,
        lower: Boolean,
    ): Double = if (value == 0.0) (if (lower) -0.0 else 0.0) else value

    private fun zero(
        value: Float,
        lower: Boolean,
    ): Float = if (value.toDouble() == 0.0) zero(0.0, lower).toFloat() else value

    /**
     * DuckDB's `1969-12-31 23:59:59.999999` (local, read in UTC) or `… 23:59:59.999999+00` (with an offset): the date/time
     * separator becomes `T`, an hour-only offset `+HH:00`; microseconds since the epoch, before it included. Any other
     * shape (an ISO `T`, a `Z`, an offset on a local timestamp) is refused.
     */
    private fun timestamp(
        text: String,
        withZone: Boolean,
    ): Long {
        require((if (withZone) ZONED_TIMESTAMP else LOCAL_TIMESTAMP).matches(text)) { "not DuckDB's timestamp text" }
        val iso = text.replaceFirst(' ', 'T').let { if (HOUR_OFFSET.containsMatchIn(it) && !OFFSET.containsMatchIn(it)) "$it:00" else it }
        val instant =
            if (withZone) OffsetDateTime.parse(iso).toInstant() else LocalDateTime.parse(iso).toInstant(ZoneOffset.UTC)
        return ChronoUnit.MICROS.between(Instant.EPOCH, instant)
    }

    private fun floating(type: Type): Boolean = type.typeId() == Type.TypeID.FLOAT || type.typeId() == Type.TypeID.DOUBLE

    /** A mandatory non-negative count, base ten. */
    private fun count(text: String?): Long {
        val value = checkNotNull(text) { "RETURN_STATS is missing a mandatory count" }.toLongOrNull()
        check(value != null && value >= 0) { "RETURN_STATS returned a malformed count" }
        return value
    }

    /** Runs a decoding; a malformed text refuses the file without repeating it. */
    @Suppress("TooGenericExceptionCaught") // only the parse failures below convert; anything else passes unchanged
    private fun <T> parsed(decoding: () -> T): T =
        try {
            decoding()
        } catch (failure: RuntimeException) {
            if (failure !is IllegalArgumentException && failure !is DateTimeException && failure !is ArithmeticException) throw failure
            throw IllegalStateException("RETURN_STATS returned a bound that does not parse as its column's type")
        }
}
