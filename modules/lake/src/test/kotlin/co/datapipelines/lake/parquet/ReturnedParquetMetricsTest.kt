package co.datapipelines.lake.parquet

import co.datapipelines.lake.parquet.ReturnedParquetHarness.Companion.PROFILE
import co.datapipelines.lake.parquet.ReturnedParquetHarness.Companion.comparable
import co.datapipelines.lake.parquet.ReturnedParquetHarness.Companion.metrics
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.maps.shouldNotContainKey
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.apache.iceberg.DataFile
import org.apache.iceberg.MetricsConfig
import org.apache.iceberg.Schema
import org.apache.iceberg.Table
import org.apache.iceberg.TableProperties
import org.apache.iceberg.expressions.Expressions
import org.apache.iceberg.expressions.InclusiveMetricsEvaluator
import org.apache.iceberg.types.Conversions
import org.apache.iceberg.types.Types
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.sql.ResultSet
import java.sql.SQLException
import java.util.UUID

/**
 * #1264 A.3 (design record 2026-12-11 R2, R3, A3; §0.3 findings 3, 5, 6): the shared `COPY` text, the returned-row
 * decoding and the `RETURN_STATS` → Iceberg metrics conversion, first as pure functions (every refusal before JDBC or
 * publication), then on DuckDB 2.0.1.0 writing to MinIO with Iceberg's Java writer as the oracle of every compared
 * metric. Each raw `RETURN_STATS` statistic a case relies on is printed beside the Iceberg result it became.
 */
class ReturnedParquetMetricsTest {
    @Test
    fun `R2 - the COPY text, one fresh directory per stem, field ids by applied name, never OVERWRITE`() {
        val schema =
            Schema(Types.NestedField.optional(1, "k", Types.LongType.get()), Types.NestedField.required(7, "s", Types.StringType.get()))
        val op = UUID.fromString("00000000-0000-0000-0000-00000000abcd")
        val copy = DuckDbParquetCopy.of("SELECT 1 AS k, 'x' AS s", schema, "s3://b/ns/t/", PROFILE, op, 3L)

        copy.sql shouldBe
            "COPY (SELECT 1 AS k, 'x' AS s) TO 's3://b/ns/t/data/$op-3' (FORMAT parquet, COMPRESSION zstd, COMPRESSION_LEVEL 3, " +
            "ROW_GROUP_SIZE_BYTES '1048576B', FILE_SIZE_BYTES '67108864B', FILENAME_PATTERN '$op-3-{i}', " +
            "FIELD_IDS {'k': 1, 's': 7}, RETURN_STATS true)"
        copy.directory shouldBe "s3://b/ns/t/data/$op-3"
        copy.stem shouldBe "$op-3"
        copy.sql shouldNotContain "OVERWRITE"
        shouldThrow<IllegalArgumentException> { DuckDbParquetCopy.of("SELECT 1 AS k", schema, "s3://b/t", PROFILE, op, -1L) }
    }

    @Test
    fun `T1 - the output scope matches the write directory and refuses ambiguous S3 paths without echoing them`() {
        val location = "s3://bucket.name/a-z/A_1=x/t"
        val expected = "$location/data/$OP-"
        for (input in listOf(location, "$location/")) {
            DuckDbParquetCopy.outputScope(input, OP) shouldBe expected
            DuckDbParquetCopy.of("SELECT 1 AS k", LONG_K, input, PROFILE, OP, 0L).directory shouldBe "${expected}0"
        }
        for (character in listOf('*', '?', '[', '{', '\'', '%', ' ', '\\')) {
            val invalid = "s3://bucket/a${character}b/t"
            val failure = shouldThrow<IllegalArgumentException> { DuckDbParquetCopy.outputScope(invalid, OP) }
            failure.message.orEmpty() shouldNotContain invalid
        }
    }

    @Test
    fun `D7 - the emitted row-group target below, at and above 8 MiB and under a smaller file target, the file target unchanged`() {
        val schema = Schema(Types.NestedField.optional(1, "k", Types.LongType.get()))
        val cases =
            listOf(
                Triple(MIB, 64 * MIB, MIB),
                Triple(8 * MIB, 64 * MIB, 8 * MIB),
                Triple(8 * MIB + 1, 64 * MIB, 8 * MIB),
                Triple(512 * MIB, 512 * MIB, 8 * MIB),
                Triple(4 * MIB, 2 * MIB, 2 * MIB),
                Triple(64 * KIB, 64 * KIB, 64 * KIB),
            )
        cases.forEach { (group, file, expected) ->
            val profile = PROFILE.copy(rowGroupBytes = group, targetFileBytes = file)
            val copy = DuckDbParquetCopy.of("SELECT 1 AS k", schema, "s3://b/t", profile, UUID.randomUUID(), 0L)
            withClue("group=$group file=$file") {
                copy.effectiveRowGroupBytes shouldBe expected
                copy.sql shouldContain "ROW_GROUP_SIZE_BYTES '${expected}B', FILE_SIZE_BYTES '${file}B'"
            }
        }
        DuckDbParquetCopy.ROW_GROUP_CAP_BYTES shouldBe 8 * MIB
        shouldThrow<IllegalArgumentException> { DuckDbParquetCopy.effectiveRowGroupBytes(PROFILE.copy(rowGroupBytes = 0)) }
        shouldThrow<IllegalArgumentException> { DuckDbParquetCopy.effectiveRowGroupBytes(PROFILE.copy(targetFileBytes = -1)) }
    }

    @Test
    fun `G9 - an invalid column name is refused before any text or JDBC exists, and the refusal never repeats it`() {
        val hostile = "k'); DROP TABLE x; --"
        for (name in listOf(hostile, "K", "a-b", "", "x".repeat(64), "é")) {
            val schema = Schema(Types.NestedField.optional(1, name, Types.LongType.get()))
            val refused =
                shouldThrow<IllegalArgumentException> {
                    DuckDbParquetCopy.of("SELECT 1", schema, "s3://b/t", PROFILE, UUID.randomUUID(), 0L)
                }
            withClue(name) {
                refused.message.orEmpty() shouldContain "not a valid managed column name"
                if (name.isNotEmpty()) refused.message.orEmpty() shouldNotContain name
            }
        }
        DuckDbParquetCopy.requireColumnName("a_1") shouldBe "a_1"
        DuckDbParquetCopy.requireColumnName("x".repeat(63)) shouldBe "x".repeat(63)
    }

    @Test
    fun `R2 - returned rows outside the directory or stem, duplicated, with malformed counts or unexpected columns are refused`() {
        val copy = DuckDbParquetCopy.of("SELECT 1 AS k", LONG_K, "s3://b/t", PROFILE, OP, 2L)
        val good = row("${copy.directory}/$OP-2-0.parquet")
        copy.returnedFiles(rows(good, row("${copy.directory}/$OP-2-11.parquet"))).map { it.recordCount } shouldBe listOf(5L, 5L)
        copy
            .returnedFiles(rows(good))
            .single()
            .columnStatistics.keys shouldBe setOf("k")

        val refused =
            mapOf(
                "other directory" to row("s3://b/t/data/$OP-1/$OP-2-0.parquet"),
                "other stem" to row("${copy.directory}/$OP-1-0.parquet"),
                "leading zero index" to row("${copy.directory}/$OP-2-01.parquet"),
                "nested" to row("${copy.directory}/x/$OP-2-0.parquet"),
                "no path" to row(null),
                "missing count" to row("${copy.directory}/$OP-2-0.parquet", count = null),
                "negative count" to row("${copy.directory}/$OP-2-0.parquet", count = (-1L).toBigInteger()),
                "text count" to row("${copy.directory}/$OP-2-0.parquet", count = "5"),
                "unexpected column" to row("${copy.directory}/$OP-2-0.parquet", stats = mapOf("\"k\"" to STATS, "\"z\"" to STATS)),
                "missing column" to row("${copy.directory}/$OP-2-0.parquet", stats = emptyMap<String, Any>()),
                "invalid name" to row("${copy.directory}/$OP-2-0.parquet", stats = mapOf("\"K\"" to STATS)),
                "no statistics map" to row("${copy.directory}/$OP-2-0.parquet", stats = null),
            )
        refused.forEach { (case, bad) -> withClue(case) { shouldThrow<IllegalStateException> { copy.returnedFiles(rows(bad)) } } }
        withClue("duplicate path") { shouldThrow<IllegalStateException> { copy.returnedFiles(rows(good, good)) } }
    }

    @Test
    fun `R3 - every type's text decodes as Iceberg serializes it - hex both cases, 0 and 1, exact scale, pre-epoch micros, offsets`() {
        val cases =
            listOf(
                Triple(Types.BinaryType.get(), "00FEff", ByteBuffer.wrap(byteArrayOf(0, -2, -1))),
                Triple(Types.BooleanType.get(), "0", false),
                Triple(Types.BooleanType.get(), "1", true),
                Triple(Types.IntegerType.get(), "-2147483648", Int.MIN_VALUE),
                Triple(Types.LongType.get(), "9223372036854775807", Long.MAX_VALUE),
                Triple(Types.DecimalType.of(38, 6), "-10.000001", java.math.BigDecimal("-10.000001")),
                Triple(Types.DecimalType.of(12, 2), "3", java.math.BigDecimal("3.00")),
                Triple(Types.StringType.get(), "a b", "a b"),
                Triple(Types.DateType.get(), "1969-12-31", -1),
                Triple(Types.TimeType.get(), "23:59:59.999999", 86_399_999_999L),
                Triple(Types.TimeType.get(), "01:02:03", 3_723_000_000L),
                Triple(Types.TimestampType.withoutZone(), "1969-12-31 23:59:59.999999", -1L),
                Triple(Types.TimestampType.withZone(), "1969-12-31 23:59:59.999999+00", -1L),
                Triple(Types.TimestampType.withZone(), "1970-01-01 05:30:00+05:30", 0L),
                Triple(Types.TimestampType.withZone(), "0001-01-01 00:00:00+00", -62_135_596_800_000_000L),
                Triple(Types.DoubleType.get(), "-inf", Double.NEGATIVE_INFINITY),
                Triple(Types.DoubleType.get(), "1.7976931348623157e+308", Double.MAX_VALUE),
                Triple(Types.FloatType.get(), "1.5", 1.5f),
            )
        cases.forEach { (type, text, expected) ->
            withClue("$type '$text'") {
                val decoded = single(type, mapOf("min" to text, "max" to text), "full")
                decoded.lowerBounds()[1] shouldBe Conversions.toByteBuffer(type, expected)
                decoded.upperBounds()[1] shouldBe Conversions.toByteBuffer(type, expected)
            }
        }
        single(Types.DoubleType.get(), mapOf("min" to "nan", "max" to "NaN"), "full").lowerBounds().orEmpty() shouldNotContainKey 1
    }

    @Test
    fun `R3 - malformed bounds and missing mandatory counts refuse the file without repeating the text`() {
        val malformed =
            listOf(
                Types.BooleanType.get() to "2",
                Types.BooleanType.get() to "true",
                Types.IntegerType.get() to "2147483648",
                Types.LongType.get() to "1e3",
                Types.DecimalType.of(12, 2) to "1.005",
                Types.BinaryType.get() to "0G",
                Types.BinaryType.get() to "ABC",
                Types.DateType.get() to "1969-13-01",
                Types.TimeType.get() to "25:00:00",
                Types.TimestampType.withZone() to "1970-01-01T00:00:00Z",
                Types.DoubleType.get() to "0x1p3",
                Types.DoubleType.get() to "1.5d",
            )
        malformed.forEach { (type, text) ->
            withClue("$type '$text'") {
                val refused = shouldThrow<IllegalStateException> { single(type, mapOf("min" to text, "max" to text), "full") }
                refused.message.orEmpty() shouldNotContain text
            }
        }
        listOf("num_values", "null_count").forEach { missing ->
            withClue(missing) {
                shouldThrow<IllegalStateException> { single(Types.LongType.get(), mapOf("min" to "1"), "counts", drop = missing) }
            }
        }
        withClue("nan_count of a floating column") {
            shouldThrow<IllegalStateException> { single(Types.DoubleType.get(), emptyMap(), "counts", drop = "nan_count") }
        }
        withClue("a malformed count") {
            shouldThrow<IllegalStateException> { single(Types.LongType.get(), mapOf("num_values" to "-1"), "counts") }
        }
        withClue("a mode of none reads no count") {
            single(Types.LongType.get(), emptyMap(), "none", drop = "num_values").valueCounts().orEmpty().size shouldBe 0
        }
    }

    @Test
    fun `G2 PARQUET-1222 - a zero lower bound is -0_0 and a zero upper bound +0_0 whatever sign DuckDB reported`() {
        for ((min, max) in listOf("-0.0" to "-0.0", "0.0" to "0.0", "-0.0" to "0.0", "0.0" to "-0.0")) {
            withClue("min=$min max=$max") {
                val double = single(Types.DoubleType.get(), mapOf("min" to min, "max" to max), "full")
                bits(double.lowerBounds().getValue(1)) shouldBe (-0.0).toRawBits()
                bits(double.upperBounds().getValue(1)) shouldBe 0.0.toRawBits()
                val float = single(Types.FloatType.get(), mapOf("min" to min, "max" to max), "full")
                littleEndianFloat(float.lowerBounds().getValue(1)).toRawBits() shouldBe (-0.0f).toRawBits()
                littleEndianFloat(float.upperBounds().getValue(1)).toRawBits() shouldBe 0.0f.toRawBits()
            }
        }
    }

    @Test
    fun `G4 - under full an inexact bound is left out, under truncate it is truncated, an overflowing upper bound is left out`() {
        val long = "a".repeat(256)
        val inexact = mapOf("min" to long, "min_is_exact" to "false", "max" to long.dropLast(1) + "b", "max_is_exact" to "false")
        val full = single(Types.StringType.get(), inexact, "full")
        full.lowerBounds().orEmpty() shouldNotContainKey 1
        full.upperBounds().orEmpty() shouldNotContainKey 1
        val exact =
            single(Types.StringType.get(), mapOf("min" to "a", "min_is_exact" to "true", "max" to "b", "max_is_exact" to "true"), "full")
        exact.lowerBounds() shouldContainKey 1
        val truncated = single(Types.StringType.get(), inexact, "truncate(16)")
        truncated.lowerBounds().getValue(1) shouldBe Conversions.toByteBuffer(Types.StringType.get(), "a".repeat(16))
        truncated.upperBounds().getValue(1) shouldBe Conversions.toByteBuffer(Types.StringType.get(), "a".repeat(15) + "b")
        val ff = single(Types.BinaryType.get(), mapOf("min" to "FF".repeat(20), "max" to "FF".repeat(20)), "truncate(16)")
        ff.lowerBounds().getValue(1) shouldBe ByteBuffer.wrap(ByteArray(16) { -1 })
        ff.upperBounds().orEmpty() shouldNotContainKey 1
        val counts = single(Types.StringType.get(), inexact, "counts")
        counts.lowerBounds().orEmpty().size shouldBe 0
        counts.valueCounts().getValue(1) shouldBe 5L
    }

    @Test
    fun `A3 - the 22 columns of all 11 managed types match Iceberg's writer under truncate(16) and full - 18 of 22 chunks filtered`() {
        for (mode in listOf("truncate(16)", "full")) {
            val table = h.table(MetricsFixtures.ALL_SCHEMA, mapOf(TableProperties.DEFAULT_WRITE_METRICS_MODE to mode))
            val written = h.copy(table, MetricsFixtures.ALL_SQL).single()
            val java = h.java(table, h.records(table.schema(), MetricsFixtures.ALL_SQL))
            report("all-$mode", written)
            withClue(mode) {
                comparable(metrics(written.file)) shouldBe comparable(metrics(java))
                written.file.recordCount() shouldBe MetricsFixtures.ALL_ROWS
            }
            val chunks = ParquetFooterChunks.chunks(h.footer(table, written.file.location()))
            println("(A3 all-$mode) chunks: $chunks")
            chunks.size shouldBe MetricsFixtures.ALL_SCHEMA.columns().size
            chunks.map { it.fieldId } shouldBe MetricsFixtures.ALL_SCHEMA.columns().map { it.fieldId() }
            chunks.map { it.codec }.toSet() shouldBe setOf("ZSTD")
            chunks.count { it.bloom } shouldBe MetricsFixtures.FILTERED_OF_22
            chunks.filter { !it.bloom }.map { it.column }.toSet() shouldBe MetricsFixtures.UNFILTERED
            ParquetFooterChunks.violations(chunks).shouldBeEmpty()
        }
    }

    @Test
    fun `A3 - a 150-column table keeps Iceberg's 100-column inference limit - counts and bounds on the first 100 only`() {
        val table = h.table(MetricsFixtures.WIDE_SCHEMA)
        val written = h.copy(table, MetricsFixtures.WIDE_SQL).single()
        val java = h.java(table, h.records(table.schema(), MetricsFixtures.WIDE_SQL))

        comparable(metrics(written.file)) shouldBe comparable(metrics(java))
        written.file.valueCounts().size shouldBe MetricsFixtures.INFERRED_COLUMNS
        written.file.columnSizes().size shouldBe MetricsFixtures.WIDE_COLUMNS
    }

    @Test
    fun `A3 - 11,000 DOUBLE rows with NaN over several files, an all-NaN and NULL tail included - per-file parity with Iceberg`() {
        val table = h.table(MetricsFixtures.NAN_SCHEMA)
        val written = h.copy(table, MetricsFixtures.NAN_SQL, PROFILE.copy(rowGroupBytes = NAN_ROW_GROUP, targetFileBytes = NAN_FILE))
        println("(A3 nan) ${written.size} files of ${written.map { it.file.recordCount() }} rows")
        written.size shouldBeGreaterThanOrEqual 3
        written.size shouldBeLessThan MetricsFixtures.NAN_ROWS.toInt() / 100
        written.sumOf { it.file.recordCount() } shouldBe MetricsFixtures.NAN_ROWS
        val tails = mutableListOf<org.apache.iceberg.DataFile>()
        var mixed = 0
        written.forEach { file ->
            val k = file.returned.columnStatistics.getValue("k")
            val (lo, hi) = requireNotNull(k["min"]).toLong() to requireNotNull(k["max"]).toLong()
            val java = h.java(table, h.records(table.schema(), "SELECT * FROM (${MetricsFixtures.NAN_SQL}) WHERE k BETWEEN $lo AND $hi"))
            report("nan-$lo-$hi", file)
            withClue("[$lo..$hi]") {
                comparable(metrics(file.file)).take(COUNTS) shouldBe comparable(metrics(java)).take(COUNTS)
                // A bound present is Iceberg's bound; DuckDB returns none for a DOUBLE chunk mixing NaN with numbers (the
                // Java writer keeps the numbers' range): a missing bound prunes less, never wrongly (A3).
                val pairs = listOf(file.file.lowerBounds() to java.lowerBounds(), file.file.upperBounds() to java.upperBounds())
                pairs.forEach { (ours, theirs) ->
                    ours.orEmpty().forEach { (id, bound) -> bound shouldBe theirs.getValue(id) }
                    (theirs.keys - ours.orEmpty().keys).forEach { id -> file.file.nanValueCounts().getValue(id) shouldBeGreaterThan 0L }
                }
                if (file.file
                        .lowerBounds()
                        .orEmpty()
                        .keys != java.lowerBounds().keys
                ) {
                    mixed++
                }
            }
            if (lo >= MetricsFixtures.NAN_TAIL_FROM) {
                tails += file.file
                file.file.lowerBounds().orEmpty() shouldNotContainKey MetricsFixtures.TAIL_ID
                file.file.upperBounds().orEmpty() shouldNotContainKey MetricsFixtures.TAIL_ID
            }
        }
        println("(A3 nan) files whose NaN-mixed DOUBLE chunk lost Iceberg's bounds: $mixed")
        withClue("non-vacuity: all-NaN-and-NULL tail files, NaN and NULL both counted") {
            tails.size shouldBeGreaterThanOrEqual 1
            tails.sumOf { it.nanValueCounts().getValue(MetricsFixtures.TAIL_ID) } shouldBeGreaterThan 0L
            tails.sumOf { it.nullValueCounts().getValue(MetricsFixtures.TAIL_ID) } shouldBeGreaterThan 0L
        }
    }

    @Test
    fun `finding 5 - both zero arrival orders - raw DuckDB bounds compare zeros equal, the Iceberg bounds never prune either zero`() {
        val table = h.table(MetricsFixtures.ZERO_SCHEMA)
        for ((label, sql) in MetricsFixtures.ZERO_ORDERS) {
            val written = h.copy(table, sql).single()
            val raw = written.returned.columnStatistics.getValue("v")
            report("zero-$label", written)
            val java = h.java(table, h.records(table.schema(), sql))
            withClue(label) {
                (raw["min"] to raw["max"]) shouldBe MetricsFixtures.RAW_ZERO_BOUNDS.getValue(label)
                bits(written.file.lowerBounds().getValue(1)) shouldBe (-0.0).toRawBits()
                bits(written.file.upperBounds().getValue(1)) shouldBe 0.0.toRawBits()
                comparable(metrics(written.file)) shouldBe comparable(metrics(java))
                notPruned(table, written.file, "v", listOf(-0.0, 0.0))
            }
        }
    }

    @Test
    fun `G4 and finding 6 - none, counts, truncate(16), full over 100,000-byte text and 0xFF blobs - parity or a stated omission`() {
        for (mode in listOf("none", "counts", "truncate(16)", "full")) {
            val table = h.table(MetricsFixtures.WIDE_VALUE_SCHEMA, mapOf(TableProperties.DEFAULT_WRITE_METRICS_MODE to mode))
            val written = h.copy(table, MetricsFixtures.WIDE_VALUE_SQL).single()
            val java = metrics(h.java(table, h.records(table.schema(), MetricsFixtures.WIDE_VALUE_SQL)))
            val duck = metrics(written.file)
            report("wide-values-$mode", written)
            withClue(mode) {
                listOf(duck.recordCount(), duck.valueCounts().orEmpty(), duck.nullValueCounts().orEmpty()) shouldBe
                    listOf(java.recordCount(), java.valueCounts().orEmpty(), java.nullValueCounts().orEmpty())
                MetricsFixtures.expectedOmissions(mode).forEach { (id, side) -> MetricsFixtures.bounds(duck, side) shouldNotContainKey id }
                MetricsFixtures.equalBounds(mode).forEach { (id, side) ->
                    MetricsFixtures.bounds(duck, side)[id] shouldBe MetricsFixtures.bounds(java, side)[id]
                }
                MetricsFixtures.WIDE_VALUE_PROBES.forEach { (name, values) -> notPruned(table, written.file, name, values) }
            }
        }
    }

    @Test
    fun `finding 6 - 256-byte UTF-8 and binary boundaries - exactness as DuckDB reports it, bounds valid, nothing pruned`() {
        for (mode in listOf("truncate(16)", "full")) {
            val table = h.table(MetricsFixtures.BOUNDARY_SCHEMA, mapOf(TableProperties.DEFAULT_WRITE_METRICS_MODE to mode))
            val written = h.copy(table, MetricsFixtures.BOUNDARY_SQL).single()
            report("boundary-$mode", written)
            withClue(mode) {
                MetricsFixtures.BOUNDARY_EXACTNESS.forEach { (column, exact) ->
                    val raw = written.returned.columnStatistics.getValue(column)
                    (raw["min_is_exact"] to raw["max_is_exact"]) shouldBe exact
                }
                MetricsFixtures.BOUNDARY_PROBES.forEach { (name, values) -> notPruned(table, written.file, name, values) }
            }
        }
    }

    @Test
    fun `A3 - true-only booleans, pre-epoch microseconds and an all-null column match Iceberg's writer`() {
        val table = h.table(MetricsFixtures.EDGE_SCHEMA, mapOf(TableProperties.DEFAULT_WRITE_METRICS_MODE to "full"))
        val written = h.copy(table, MetricsFixtures.EDGE_SQL).single()
        val java = h.java(table, h.records(table.schema(), MetricsFixtures.EDGE_SQL))
        report("edges", written)

        comparable(metrics(written.file)) shouldBe comparable(metrics(java))
        written.file.lowerBounds().getValue(1) shouldBe Conversions.toByteBuffer(Types.BooleanType.get(), true)
        written.file.lowerBounds().getValue(2) shouldBe Conversions.toByteBuffer(Types.TimestampType.withZone(), -1L)
        written.file.lowerBounds().orEmpty() shouldNotContainKey 3
        written.file.nullValueCounts().getValue(3) shouldBe MetricsFixtures.EDGE_ROWS
    }

    @Test
    fun `A3 - 100,000 rows of ten repeated values against 100,000 unique values - dictionary chunks filtered, both encodings seen`() {
        val seen = mutableListOf<ParquetFooterChunks.Chunk>()
        for ((label, sql) in MetricsFixtures.CARDINALITY) {
            val table = h.table(MetricsFixtures.CARDINALITY_SCHEMA)
            val written = h.copy(table, sql)
            val chunks = written.flatMap { ParquetFooterChunks.chunks(h.footer(table, it.file.location())) }
            println("(A3 $label) ${written.size} files, chunks: $chunks")
            withClue(label) { ParquetFooterChunks.violations(chunks).shouldBeEmpty() }
            seen += chunks
        }
        withClue("non-vacuity: dictionary chunks with filters and plain chunks were both written") {
            seen.count { it.dictionary && it.bloom } shouldBeGreaterThanOrEqual MetricsFixtures.CARDINALITY_SCHEMA.columns().size
            seen.count { !it.dictionary } shouldBeGreaterThanOrEqual 1
        }
    }

    @Test
    fun `finding 3 - a retry into the populated directory is refused and leaves every key and byte, a fresh stem succeeds`() {
        val table = h.table(LONG_K)
        val op = UUID.randomUUID()
        val sql = "SELECT i AS k FROM range(1000) t(i)"
        val first = h.copy(table, sql, operationId = op, taskId = 4L)
        val directory =
            first
                .single()
                .file
                .location()
                .substringBeforeLast('/')
        val before = h.objects(directory)
        before.keys.size shouldBe 1

        val refused = shouldThrow<SQLException> { h.copy(table, sql, operationId = op, taskId = 4L) }
        println("(finding 3) retry refused: ${refused.message}")
        refused.message.orEmpty() shouldContain "is not empty"
        val after = h.objects(directory)
        after.keys shouldBe before.keys
        after.forEach { (key, bytes) -> withClue(key) { bytes.contentEquals(before.getValue(key)) shouldBe true } }

        val fresh = h.copy(table, sql, operationId = op, taskId = 5L)
        fresh.sumOf { it.file.recordCount() } shouldBe 1000L
        fresh.single().file.location() shouldContain "/data/$op-5/$op-5-0.parquet"
    }

    private fun notPruned(
        table: Table,
        file: DataFile,
        column: String,
        values: List<Any>,
    ) {
        values.forEach { value ->
            withClue("$column = $value is not pruned") {
                InclusiveMetricsEvaluator(table.schema(), Expressions.equal(column, value)).eval(file) shouldBe true
            }
        }
    }

    private fun report(
        label: String,
        written: ReturnedParquetHarness.Written,
    ) {
        println("(A3 $label) raw=${written.returned.columnStatistics}")
        val lower = MetricsFixtures.hex(written.file.lowerBounds())
        println("(A3 $label) iceberg lower=$lower upper=${MetricsFixtures.hex(written.file.upperBounds())}")
    }

    private fun bits(buffer: ByteBuffer): Long = buffer.duplicate().order(java.nio.ByteOrder.LITTLE_ENDIAN).long

    private fun littleEndianFloat(buffer: ByteBuffer): Float = buffer.duplicate().order(java.nio.ByteOrder.LITTLE_ENDIAN).float

    companion object {
        /** Small enough targets that the 11,000 NaN rows land in a handful of files (the bounds per file are the test). */
        const val NAN_ROW_GROUP = 4_096L

        /** The counts of [comparable] (records, values, nulls, NaNs) before its two bound maps. */
        const val COUNTS = 4
        const val NAN_FILE = 16_384L

        private const val MIB = 1024L * 1024L
        private const val KIB = 1024L
        private val OP: UUID = UUID.fromString("00000000-0000-0000-0000-000000000001")
        private val LONG_K = Schema(Types.NestedField.optional(1, "k", Types.LongType.get()))
        private val STATS = mapOf("num_values" to "5", "null_count" to "0", "min" to "1", "max" to "5")

        private val h by lazy { ReturnedParquetHarness() }

        @JvmStatic
        @AfterAll
        fun closeHarness() = h.close()

        /** R3 over one column `v` (id 1) of [type] under [mode]: five values, none null, with [stats] over the defaults. */
        private fun single(
            type: org.apache.iceberg.types.Type,
            stats: Map<String, String>,
            mode: String,
            drop: String? = null,
        ): org.apache.iceberg.Metrics {
            val base = mapOf("num_values" to "5", "null_count" to "0", "nan_count" to "0") + stats
            val returned = ReturnedCopyFile("s3://b/t/data/x/x-0.parquet", 5L, 10L, mapOf("v" to (base - setOfNotNull(drop))))

            // The table-less form of the same properties a table's MetricsConfig.forTable reads (no public replacement).
            @Suppress("DEPRECATION")
            val config = MetricsConfig.fromProperties(mapOf(TableProperties.DEFAULT_WRITE_METRICS_MODE to mode))
            return ReturnedParquetMetrics.metrics(returned, Schema(Types.NestedField.optional(1, "v", type)), config)
        }

        private fun row(
            path: String?,
            count: Any? = 5L.toBigInteger(),
            stats: Map<String, Any>? = mapOf("\"k\"" to STATS),
        ): Map<String, Any?> =
            mapOf("filename" to path, "count" to count, "file_size_bytes" to 100L.toBigInteger(), "column_statistics" to stats)

        /** A `RETURN_STATS` cursor of [rows], read by column name as DuckDB's is. */
        private fun rows(vararg rows: Map<String, Any?>): ResultSet {
            var at = -1
            return Proxy.newProxyInstance(ResultSet::class.java.classLoader, arrayOf(ResultSet::class.java)) { _, method, args ->
                when (method.name) {
                    "next" -> ++at < rows.size
                    "getString" -> rows[at][args[0] as String] as String?
                    "getObject" -> rows[at][args[0] as String]
                    else -> error("unexpected ${method.name}")
                }
            } as ResultSet
        }
    }
}
