package co.datapipelines.lake.append

import co.datapipelines.lake.LakeTestDb
import co.datapipelines.lake.profiles.LakeProfileFixtures
import co.datapipelines.pipeline.LakeAppendColumn
import co.datapipelines.pipeline.LakeAppendInput
import co.datapipelines.pipeline.LakeOrderKey
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldNotContain
import org.apache.iceberg.DataFile
import org.apache.iceberg.NullOrder
import org.apache.iceberg.PartitionSpec
import org.apache.iceberg.Schema
import org.apache.iceberg.SortOrder
import org.apache.iceberg.SortOrderComparators
import org.apache.iceberg.Table
import org.apache.iceberg.data.GenericRecord
import org.apache.iceberg.data.InternalRecordWrapper
import org.apache.iceberg.data.Record
import org.apache.iceberg.types.Type
import org.apache.iceberg.types.Types
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.ByteBuffer
import java.util.UUID

/**
 * #968 (dp-lake design record §11a call 37, rows M13's append path and M14): an append to a table with sort columns is
 * written in the table's order and its files are stamped with it. The oracle is Iceberg's own reader
 * ([ParquetWriterHarness.read], `GenericParquetReaders`) and comparator (`SortOrderComparators.forSchema`), never
 * DuckDB. Every input is staged in an order that is NOT the table's (each test asserts that, so it can fail), and the
 * position list the writer passed to the scan is asserted beside the files' order.
 */
class ParquetAppendWriterOrderedIntegrationTest {
    private val h = ParquetWriterHarness()
    private val writer = ParquetAppendWriter()

    @BeforeEach
    fun reset() = LakeTestDb.reset()

    @Test
    fun `O1a - both sort columns supplied - the write scan orders by their staged positions and every file is in order and stamped`() {
        withO1Table { table ->
            // Staged order note, score, id, region: region (field id 3, schema position 2) is staged position 4 and
            // score (field id 4, schema position 3) staged position 2. A field id (3, 4) or a schema position (2, 3)
            // used as the position orders by the wrong columns.
            h.withInput("SELECT note, score, id, region FROM ($O1_ROWS) r") { input ->
                withClue("non-vacuity: the staged arrival order is not the table's") { arrivalSorted(table, input) shouldBe false }
                val written = writer.write(table, input, UUID.randomUUID(), 1, PROFILE) {}
                println("(O1a) orders ${input.orders}; statements ${input.statements}")
                input.orders.takeLast(2) shouldBe listOf(emptyList(), listOf(LakeOrderKey(4, binaryText = true), LakeOrderKey(2)))
                written.rows shouldBe O1_ROW_COUNT
                assertInTableOrder(table, written.files)
                val rows = h.read(table, written.files)
                withClue("nulls first: the first row's region is null") { rows.first().getField("region") shouldBe null }
                withClue("the second key decides inside the first key's ties") {
                    rows
                        .filter { it.getField("region") == "a" }
                        .map { it.getField("score") as Int? }
                        .let { scores -> scores shouldBe scores.sortedWith(nullsFirst()) }
                }
            }
        }
    }

    @Test
    fun `O1b - the optional second sort column left out - ordered by the first, stamped`() {
        withO1Table { table ->
            h.withInput("SELECT note, id, region FROM ($O1_ROWS) r") { input ->
                withClue("non-vacuity") { arrivalSorted(table, input) shouldBe false }
                val written = writer.write(table, input, UUID.randomUUID(), 1, PROFILE) {}
                input.orders.takeLast(2) shouldBe listOf(emptyList(), listOf(LakeOrderKey(3, binaryText = true)))
                assertInTableOrder(table, written.files)
                h.read(table, written.files).all { it.getField("score") == null } shouldBe true
            }
        }
    }

    @Test
    fun `O4 - the optional first sort column left out by the delivery - the append succeeds, ordered by the remaining one, stamped`() {
        withO1Table { table ->
            h.withInput("SELECT score, note, id FROM ($O1_ROWS) r") { input ->
                withClue("non-vacuity") { arrivalSorted(table, input) shouldBe false }
                val written = writer.write(table, input, UUID.randomUUID(), 1, PROFILE) {}
                input.orders.takeLast(2) shouldBe listOf(emptyList(), listOf(LakeOrderKey(1)))
                written.rows shouldBe O1_ROW_COUNT
                assertInTableOrder(table, written.files)
                val rows = h.read(table, written.files)
                rows.all { it.getField("region") == null } shouldBe true
                rows.map { it.getField("score") as Int? }.let { it shouldBe it.sortedWith(nullsFirst()) }
            }
        }
    }

    @Test
    fun `O2 - one partition, three or more files at a small target - first-column ranges are disjoint but for one shared boundary`() {
        val schema =
            Schema(
                Types.NestedField.required(4, "id", Types.LongType.get()),
                Types.NestedField.optional(9, "k", Types.IntegerType.get()),
            )
        val order =
            SortOrder
                .builderFor(schema)
                .asc("k", NullOrder.NULLS_FIRST)
                .asc("id", NullOrder.NULLS_FIRST)
                .build()
        // #1265 B.3: the calibrated split target (evidence calibration/README.md), never one byte (one object per row).
        val small = PROFILE.copy(targetFileBytes = SPLIT_TARGET, rowGroupBytes = SMALL_ROW_GROUP)
        h.withTable(schema, PartitionSpec.unpartitioned(), order) { table ->
            h.withInput("SELECT i::BIGINT AS id, ((i * 37) % 500)::INTEGER AS k FROM range($O2_ROWS) t(i)") { input ->
                withClue("non-vacuity") { arrivalSorted(table, input) shouldBe false }
                val written = writer.write(table, input, UUID.randomUUID(), 1, small) {}
                splitAsCalibrated(table, written.files)
                assertInTableOrder(table, written.files)
                val ranges =
                    written.files
                        .map { file -> h.read(table, listOf(file)).map { it.getField("k") as Int } }
                        .map { ks -> ks.min() to ks.max() }
                        .sortedWith(compareBy({ it.first }, { it.second }))
                println("(O2) ${written.files.size} files, k ranges $ranges")
                ranges.zipWithNext().forEach { (left, right) ->
                    withClue("$left then $right overlap in more than one boundary value") { (left.second <= right.first) shouldBe true }
                }
            }
        }
    }

    @Test
    fun `O3 - a legacy table - no ORDER BY in either scan, stamp 0`() {
        h.withTable(O1_SCHEMA) { table ->
            h.withInput("SELECT note, score, id, region FROM ($O1_ROWS) r") { input ->
                val written = writer.write(table, input, UUID.randomUUID(), 1, PROFILE) {}
                input.orders shouldBe listOf(emptyList(), emptyList())
                input.statements.forEach { it shouldNotContain "ORDER BY" }
                input.statements shouldBe listOf("SELECT * FROM append_input799", "SELECT * FROM append_input799")
                written.files.map { it.sortOrderId() } shouldBe listOf(0)
                written.files.all { h.codecs(table, it) == setOf("ZSTD") } shouldBe true
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["identity", "day"])
    fun `O5 - partitioned - each partition's files are in order and the open-partitions refusal fires at the same count`(function: String) {
        val spec =
            PartitionSpec
                .builderFor(O5_SCHEMA)
                .apply { if (function == "identity") identity("region") else day("at") }
                .build()
        h.withTable(O5_SCHEMA, spec, O5_ORDER) { table ->
            h.withInput(O5_ROWS) { input ->
                withClue("non-vacuity") { arrivalSorted(table, input) shouldBe false }
                val written = writer.write(table, input, UUID.randomUUID(), 16, PROFILE) {}
                written.files
                    .map { it.partition() }
                    .toSet()
                    .size shouldBe 3
                written.files.forEach { assertInTableOrder(table, listOf(it)) }
            }
        }
        LakeTestDb.reset()
        h.withTable(O5_SCHEMA, spec, O5_ORDER) { table ->
            h.withInput(O5_ROWS) { input ->
                val failure = shouldThrow<DatapipelinesException> { writer.write(table, input, UUID.randomUUID(), 2, PROFILE) {} }
                failure.code shouldBe PipelineErrorCodes.Lake.APPEND_TOO_MANY_PARTITIONS
                failure.details["limit"] shouldBe 2
                // #1265: refused while staging, before the first COPY: no object at all.
                h.dataKeys(table) shouldBe emptyList()
                table.currentSnapshot() shouldBe null
            }
        }
    }

    @Test
    fun `O6 - nothing changes on the way - the sorted write's rows equal the arrival-order write's, bit for bit`() {
        val sorted = mutableListOf<List<Any?>>()
        val legacy = mutableListOf<List<Any?>>()
        val byText = SortOrder.builderFor(O6_SCHEMA).asc("text", NullOrder.NULLS_FIRST).build()
        h.withTable(O6_SCHEMA, PartitionSpec.unpartitioned(), byText) { table ->
            h.withInput(O6_ROWS) { input ->
                withClue("non-vacuity") { arrivalSorted(table, input) shouldBe false }
                val written = writer.write(table, input, UUID.randomUUID(), 1, PROFILE) {}
                assertInTableOrder(table, written.files)
                h.read(table, written.files).mapTo(sorted) { bits(it) }
            }
        }
        LakeTestDb.reset()
        h.withTable(O6_SCHEMA) { table ->
            h.withInput(O6_ROWS) { input ->
                h.read(table, writer.write(table, input, UUID.randomUUID(), 1, PROFILE) {}.files).mapTo(legacy) { bits(it) }
            }
        }
        val approx = O6_SCHEMA.columns().indexOfFirst { it.name() == "approx" }
        withClue("the fixture holds 0.0, -0.0, NaN and both infinities in the non-key approx column") {
            sorted.map { it[approx] }.toSet() shouldBe
                setOf(0.0, -0.0, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, null).map { raw(it) }.toSet()
        }
        sorted.size shouldBe O6_ROW_COUNT
        sorted shouldContainExactlyInAnyOrder legacy
        withClue("the sort reordered the rows") { sorted shouldNotBe legacy }
    }

    @ParameterizedTest
    @ValueSource(strings = ["boolean", "int", "long", "decimal", "double", "string", "date", "time", "timestamptz"])
    fun `O7 - every admitted sort type - file order equals the comparator's`(type: String) {
        val (icebergType, values) = O7_TYPES.getValue(type)
        val schema =
            Schema(
                Types.NestedField.required(2, "id", Types.LongType.get()),
                Types.NestedField.optional(5, "v", icebergType),
            )
        val order = SortOrder.builderFor(schema).asc("v", NullOrder.NULLS_FIRST).build()
        val rows = values.mapIndexed { i, v -> "(${i + 1}::BIGINT, $v)" }.joinToString(", ")
        h.withTable(schema, PartitionSpec.unpartitioned(), order) { table ->
            h.withInput("SELECT * FROM (VALUES $rows) t(id, v)") { input ->
                withClue("non-vacuity") { arrivalSorted(table, input) shouldBe false }
                val written = writer.write(table, input, UUID.randomUUID(), 1, PROFILE) {}
                written.rows shouldBe values.size.toLong()
                assertInTableOrder(table, written.files)
                if (type == "string") {
                    val read = h.read(table, written.files).map { it.getField("v") }
                    withClue("code-point (UTF-8) order puts U+FF5E before U+1F600; UTF-16 order would not") {
                        read.indexOf("～") shouldBeLessThan read.indexOf("😀")
                    }
                }
                if (type == "double") {
                    withClue("#971: Iceberg's double order, every value bit for bit (-0.0 before +0.0, NaN last)") {
                        h.read(table, written.files).map { raw(it.getField("v")) } shouldBe O7_DOUBLE_ORDER.map { raw(it) }
                    }
                }
            }
        }
    }

    /**
     * #971 (design record 2026-12-11 R1, A2): one file holds several thousand rows of a floating first key (NULL, both
     * infinities, finite values, both zeros, NaN) and a second key `id`; at a one-byte target the writer rolls at least
     * three files. The zeros alternate `+0.0`, `-0.0` by ascending id, so a scan that ranks the two zeros equal orders
     * them by id and puts a `+0.0` first, which Iceberg's comparator refuses. Every file is in order, the files' first
     * columns overlap in at most one boundary value, and the zero signs and NaNs come back as staged, by raw bits.
     */
    @Test
    fun `F1 - a floating first key over three or more files - Iceberg's order inside and across files, signs and NaNs kept`() {
        val small = PROFILE.copy(targetFileBytes = SPLIT_TARGET, rowGroupBytes = SMALL_ROW_GROUP)
        h.withTable(F1_SCHEMA, PartitionSpec.unpartitioned(), F1_ORDER) { table ->
            h.withInput(F1_ROWS) { input ->
                withClue("non-vacuity: the staged arrival order is not the table's") { arrivalSorted(table, input) shouldBe false }
                val written = writer.write(table, input, UUID.randomUUID(), 1, small) {}
                println("(F1) ${written.files.size} files; statements ${input.statements}")
                input.orders.last() shouldBe listOf(LakeOrderKey(1, signedZeroTieBreak = true), LakeOrderKey(2))
                written.rows shouldBe F1_ROW_COUNT.toLong()
                splitAsCalibrated(table, written.files)
                assertInTableOrder(table, written.files)
                val files = written.files.map { h.read(table, listOf(it)) }
                withClue("the files, by their first rows, read as one stream in the comparator's order") {
                    inversions(table, files.sortedWith { a, b -> compare(table, a.first(), b.first()) }.flatten()) shouldBe 0
                }
                val firsts = files.map { rows -> rows.map { it.getField("approx") as Double? } }
                val ranges = firsts.map { it.first() to it.last() }.sortedWith { a, b -> nullsFirstDouble(a.first, b.first) }
                ranges.zipWithNext().forEach { (left, right) ->
                    withClue("$left then $right overlap in more than one boundary value") {
                        (nullsFirstDouble(left.second, right.first) <= 0) shouldBe true
                    }
                }
                val all = files.flatten().map { it.getField("approx") as Double? }
                withClue("(negative zeros, positive zeros, NaNs) by raw bits") { zerosAndNaNs(all) shouldBe F1_ZEROS_AND_NANS }
                withClue("non-vacuity: every negative zero precedes every positive zero in the stream") {
                    val ordered = files.sortedWith { a, b -> compare(table, a.first(), b.first()) }.flatten()
                    val bits = ordered.map { (it.getField("approx") as Double?)?.let(java.lang.Double::doubleToRawLongBits) }
                    bits.lastIndexOf(NEGATIVE_ZERO_BITS) shouldBeLessThan bits.indexOf(0L)
                }
                withClue("the write scan's text, last: the order assertions above are the ones a missing tie-breaker trips") {
                    input.statements.last() shouldBe
                        "SELECT * FROM append_input799 ORDER BY #1 ASC NULLS FIRST, (#1 = 0.0 AND NOT signbit(#1)) ASC, 2 ASC NULLS FIRST"
                }
            }
        }
    }

    /**
     * #971 brief B.4: a staged `REAL` is promoted to the table's `double` key with both zero signs, and an optional
     * floating key is supplied as a bare `NULL` (the materializer records its original type as SQL NULL). The order and
     * every value survive the read-back.
     */
    @Test
    fun `F2 - a staged REAL promoted to a double key and a bare NULL floating key - order and values kept`() {
        h.withTable(F2_SCHEMA, PartitionSpec.unpartitioned(), F2_ORDER) { table ->
            h.withInput(F2_ROWS) { native ->
                val input =
                    object : LakeAppendInput by native {
                        override val originalColumns =
                            listOf(
                                LakeAppendColumn("id", "BIGINT", 0, 0),
                                LakeAppendColumn("v", "FLOAT", 0, 0),
                                LakeAppendColumn("w", "SQLNULL", 0, 0),
                            )
                    }
                val written = writer.write(table, input, UUID.randomUUID(), 1, PROFILE) {}
                println("(F2) statements ${native.statements}")
                native.orders.last() shouldBe listOf(LakeOrderKey(3, signedZeroTieBreak = true), LakeOrderKey(2, signedZeroTieBreak = true))
                written.rows shouldBe F2_ORDER_READ.size.toLong()
                assertInTableOrder(table, written.files)
                val rows = h.read(table, written.files)
                rows.all { it.getField("w") == null } shouldBe true
                withClue("the REAL values widened to double, in Iceberg's order, bit for bit") {
                    rows.map { raw(it.getField("v")) } shouldBe F2_ORDER_READ.map { raw(it) }
                }
            }
        }
    }

    private fun compare(
        table: Table,
        a: Record,
        b: Record,
    ): Int =
        SortOrderComparators
            .forSchema(table.schema(), table.sortOrder())
            .compare(InternalRecordWrapper(table.schema().asStruct()).wrap(a), InternalRecordWrapper(table.schema().asStruct()).wrap(b))

    /** Iceberg's order of a nullable double sort value: null first, then [Double.compare] (-0.0 before 0.0, NaN last). */
    private fun nullsFirstDouble(
        a: Double?,
        b: Double?,
    ): Int = nullsFirst<Double>(Comparator { x, y -> java.lang.Double.compare(x, y) }).compare(a, b)

    private fun zerosAndNaNs(values: List<Double?>): Triple<Int, Int, Int> {
        val bits = values.filterNotNull().map(java.lang.Double::doubleToRawLongBits)
        return Triple(bits.count { it == NEGATIVE_ZERO_BITS }, bits.count { it == 0L }, values.count { it != null && it.isNaN() })
    }

    /**
     * Round 2 correction C1: an author may attach a collation to a string sort column (`COLLATE NOCASE`; JDBC still
     * reports the admitted `VARCHAR`, so the column check accepts it). The write scan must still produce Iceberg's string
     * order (code points), with every value unchanged, while the files are stamped with the table's order.
     */
    @Test
    fun `C1 - a string sort column the author collated NOCASE is written in Iceberg's string order, mixed case, stamped`() {
        val schema =
            Schema(
                Types.NestedField.required(2, "id", Types.LongType.get()),
                Types.NestedField.optional(5, "k", Types.StringType.get()),
            )
        val order = SortOrder.builderFor(schema).asc("k", NullOrder.NULLS_FIRST).build()
        h.withTable(schema, PartitionSpec.unpartitioned(), order) { table ->
            h.withInput("SELECT id, k COLLATE NOCASE AS k FROM (VALUES $C1_ROWS) t(id, k)") { input ->
                withClue("non-vacuity: the staged column carries NOCASE, so a plain ordinal ORDER BY is not Iceberg's order") {
                    nocaseOrder(input) shouldNotBe C1_ORDER
                }
                withClue("non-vacuity: the staged arrival order is not the table's") { arrivalSorted(table, input) shouldBe false }
                val written = writer.write(table, input, UUID.randomUUID(), 1, PROFILE) {}
                println("(C1) statements ${input.statements}")
                withClue("the write scan's key: k by code points, through the contract's fixed text") {
                    input.orders.last() shouldBe listOf(LakeOrderKey(2, binaryText = true))
                    input.statements.last() shouldBe "SELECT * FROM append_input799 ORDER BY #2 COLLATE \"binary\" ASC NULLS FIRST"
                }
                written.rows shouldBe C1_ORDER.size.toLong()
                assertInTableOrder(table, written.files)
                withClue("Iceberg's string order, every value unchanged") {
                    h.read(table, written.files).map { it.getField("k") } shouldBe C1_ORDER
                }
            }
        }
    }

    /**
     * Round 2 Security: the write scan's statement gains integers and the contract's fixed text only. Field and staged
     * column names written as SQL (a quote, a statement terminator, a positional reference with a collation) never reach
     * it. #1265: such a name is not a managed column name, so the writer refuses it before the write scan, before
     * anything is staged and before any `COPY` text is built (the shared builder's one name check); the only statement
     * that ran is Scan 1's fixed text, and the refusal repeats no name.
     */
    @Test
    fun `C1 - hostile field and column names never reach a statement - refused before the write scan`() {
        val text = "k\"; DROP TABLE append_input799; --"
        val number = "#1 COLLATE \"nocase\""
        val schema =
            Schema(
                Types.NestedField.required(2, number, Types.LongType.get()),
                Types.NestedField.optional(5, text, Types.StringType.get()),
            )
        val order =
            SortOrder
                .builderFor(schema)
                .asc(text, NullOrder.NULLS_FIRST)
                .asc(number, NullOrder.NULLS_FIRST)
                .build()
        h.withTable(schema, PartitionSpec.unpartitioned(), order) { table ->
            val staged = "SELECT id AS ${quoted(number)}, k COLLATE NOCASE AS ${quoted(text)} FROM (VALUES $C1_ROWS) t(id, k)"
            h.withInput(staged) { input ->
                val port = DuckDbTestAppendScratch()
                val failure =
                    shouldThrow<IllegalArgumentException> {
                        port.session().use { writer.write(table, input, UUID.randomUUID(), 1, PROFILE, it) {} }
                    }
                failure.message shouldBe "a column name is not a valid managed column name"
                input.statements shouldBe listOf("SELECT * FROM append_input799")
                port.staged shouldBe emptyList()
                h.dataKeys(table) shouldBe emptyList()
            }
        }
    }

    /**
     * #1265 B.3's split rule at [SPLIT_TARGET]: 3 to 50 files, and several row groups in every full file (all but the
     * smallest, the remainder).
     */
    private fun splitAsCalibrated(
        table: Table,
        files: List<DataFile>,
    ) {
        val groups =
            files.map { file ->
                h
                    .chunks(table, file)
                    .map { it.rowGroup }
                    .distinct()
                    .size
            }
        println("(split) ${files.size} files of ${files.map { it.recordCount() }} rows, $groups row groups")
        withClue("${files.size} files in $SPLIT_FILES") { (files.size in SPLIT_FILES) shouldBe true }
        files
            .zip(groups)
            .sortedByDescending { it.first.recordCount() }
            .dropLast(1)
            .forEach { (file, count) ->
                withClue("row groups of a full file of ${file.recordCount()} rows") { count shouldBeGreaterThanOrEqual 2 }
            }
    }

    private fun quoted(name: String) = "\"" + name.replace("\"", "\"\"") + "\""

    /** The staged `k` (position 2) through a plain ordinal `ORDER BY 2 ASC NULLS FIRST`: the staged column's own collation. */
    private fun nocaseOrder(input: ParquetWriterHarness.NativeInput): List<String?> {
        val values = mutableListOf<String?>()
        input.scan(listOf(LakeOrderKey(2))) { rows -> while (rows.next()) values += rows.getString(2) }
        return values
    }

    /** Every file is stamped with the table's order and its rows, read by Iceberg, are in the comparator's order. */
    private fun assertInTableOrder(
        table: Table,
        files: List<DataFile>,
    ) {
        table.sortOrder().orderId() shouldBeGreaterThan 0
        files.size shouldBeGreaterThan 0
        files.forEach { file ->
            assertSoftly {
                withClue("${file.location()} stamp") { file.sortOrderId() shouldBe table.sortOrder().orderId() }
                val rows = h.read(table, listOf(file))
                withClue("${file.location()} order") { inversions(table, rows) shouldBe 0 }
            }
        }
    }

    /**
     * Whether the staged rows, in arrival order (a plain scan), already are in the table's order. Its two scans are
     * recorded by the input, so the writer's scans are the last two.
     */
    private fun arrivalSorted(
        table: Table,
        input: ParquetWriterHarness.NativeInput,
    ): Boolean {
        val plan = AppendColumnCheck().check(input, table.schema(), table.spec())
        val rows = mutableListOf<Record>()
        input.scan { cursor ->
            while (cursor.next()) {
                val record = GenericRecord.create(table.schema())
                plan.bindings.forEachIndexed { index, binding -> record.set(index, AppendValues.read(cursor, binding)) }
                rows += record
            }
        }
        return inversions(table, rows) == 0
    }

    private fun inversions(
        table: Table,
        rows: List<Record>,
    ): Int {
        val comparator = SortOrderComparators.forSchema(table.schema(), table.sortOrder())
        val left = InternalRecordWrapper(table.schema().asStruct())
        val right = InternalRecordWrapper(table.schema().asStruct())
        return rows.zipWithNext().count { (a, b) -> comparator.compare(left.wrap(a), right.wrap(b)) > 0 }
    }

    private fun bits(record: Record): List<Any?> = (0 until record.size()).map { raw(record.get(it)) }

    /** A comparable form: a double by its raw bits (so -0.0 and NaN payloads count), a buffer by its bytes. */
    private fun raw(value: Any?): Any? =
        when (value) {
            is Double -> "double:" + java.lang.Double.doubleToRawLongBits(value)
            is Float -> "float:" + java.lang.Float.floatToRawIntBits(value)
            is ByteBuffer -> "bytes:" + value.duplicate().let { b -> ByteArray(b.remaining()).also { b.get(it) } }.toList()
            else -> value
        }

    /** O1's table after its schema history: field id, schema position and (in each test) staged position all differ. */
    private fun withO1Table(block: (Table) -> Unit) {
        h.withTable(O1_SCHEMA, PartitionSpec.unpartitioned(), O1_ORDER) { table ->
            table.updateSchema().deleteColumn("retired").commit()
            val schema = table.schema()
            val ids = listOf("region", "score").map { name -> schema.findField(name).fieldId() }
            val positions = listOf("region", "score").map { name -> schema.columns().indexOfFirst { it.name() == name } + 1 }
            withClue("the fixture's field ids differ from their schema positions") {
                (ids to positions) shouldBe
                    (listOf(3, 4) to listOf(2, 3))
            }
            block(table)
        }
    }

    private companion object {
        val PROFILE = LakeProfileFixtures.builtIn()
        const val SMALL_ROW_GROUP = 4096L

        /** #1265 B.3's calibrated split target for O2 and F1 (evidence calibration/README.md): 5 files each, 5–9 groups. */
        const val SPLIT_TARGET = 2048L
        val SPLIT_FILES = 3..50
        const val O2_ROWS = 3500

        /** C1: mixed case and one accented letter, staged in an order that is neither binary nor NOCASE. */
        const val C1_ROWS = "(1, 'b'), (2, 'A'), (3, NULL), (4, 'é'), (5, 'B'), (6, 'a'), (7, 'e'), (8, 'E')"

        /** Iceberg's string order (Unicode code points, as UTF-8 bytes): upper case before lower case, `é` (U+00E9) last. */
        val C1_ORDER = listOf(null, "A", "B", "E", "a", "b", "e", "é")

        /**
         * Created with a leading `retired` column that [withO1Table] then deletes: the catalog assigns fresh ids in
         * schema order, so only schema history makes a field id differ from its position. Afterwards: schema order
         * id, region, score, note with field ids 2, 3, 4, 5.
         */
        val O1_SCHEMA =
            Schema(
                Types.NestedField.optional(1, "retired", Types.StringType.get()),
                Types.NestedField.required(2, "id", Types.LongType.get()),
                Types.NestedField.optional(3, "region", Types.StringType.get()),
                Types.NestedField.optional(4, "score", Types.IntegerType.get()),
                Types.NestedField.optional(5, "note", Types.StringType.get()),
            )
        val O1_ORDER: SortOrder =
            SortOrder
                .builderFor(O1_SCHEMA)
                .asc("region", NullOrder.NULLS_FIRST)
                .asc("score", NullOrder.NULLS_FIRST)
                .build()
        const val O1_ROW_COUNT = 60L

        /** Region repeats (a, b, c, null); score is scrambled inside each region tie and null every fifth row. */
        const val O1_ROWS =
            "SELECT i::BIGINT AS id, " +
                "CASE i % 4 WHEN 0 THEN NULL WHEN 1 THEN 'b' WHEN 2 THEN 'a' ELSE 'c' END AS region, " +
                "CASE WHEN i % 5 = 0 THEN NULL ELSE ((i * 7919) % 13)::INTEGER END AS score, " +
                "'n' || i AS note FROM range(60) t(i)"

        val O5_SCHEMA =
            Schema(
                Types.NestedField.required(1, "id", Types.LongType.get()),
                Types.NestedField.required(2, "region", Types.StringType.get()),
                Types.NestedField.required(3, "at", Types.TimestampType.withZone()),
                Types.NestedField.optional(4, "score", Types.IntegerType.get()),
            )
        val O5_ORDER: SortOrder =
            SortOrder
                .builderFor(O5_SCHEMA)
                .asc("score", NullOrder.NULLS_FIRST)
                .asc("id", NullOrder.NULLS_FIRST)
                .build()

        /** Three regions on three days, one per row in turn; score scrambled with nulls. */
        const val O5_ROWS =
            "SELECT i::BIGINT AS id, ['x', 'y', 'z'][(i % 3) + 1] AS region, " +
                "TIMESTAMP '2026-11-01 06:00:00' + to_days((i % 3)::INTEGER) AS at, " +
                "CASE WHEN i % 7 = 0 THEN NULL ELSE ((i * 31) % 17)::INTEGER END AS score FROM range(90) t(i)"

        val O6_SCHEMA =
            Schema(
                Types.NestedField.required(21, "id", Types.LongType.get()),
                Types.NestedField.optional(22, "large", Types.DecimalType.of(20, 0)),
                Types.NestedField.optional(23, "amount", Types.DecimalType.of(18, 2)),
                Types.NestedField.optional(24, "approx", Types.DoubleType.get()),
                Types.NestedField.optional(25, "text", Types.StringType.get()),
                Types.NestedField.optional(26, "payload", Types.BinaryType.get()),
                Types.NestedField.optional(27, "day", Types.DateType.get()),
                Types.NestedField.optional(28, "clock", Types.TimeType.get()),
                Types.NestedField.optional(29, "at", Types.TimestampType.withZone()),
                Types.NestedField.optional(30, "flag", Types.BooleanType.get()),
                Types.NestedField.optional(31, "small", Types.IntegerType.get()),
            )
        const val O6_ROW_COUNT = 6

        /** The key is `text`; `approx` (not a key) holds 0.0, -0.0, NaN, +inf, -inf and null. */
        val O6_ROWS =
            """
            SELECT * FROM (VALUES
              (1::BIGINT, 18446744073709551615::UBIGINT, 1234.56::DECIMAL(18,2), '0.0'::DOUBLE, 'f', from_hex('01'),
               DATE '1969-12-31', TIME '00:00:01', TIMESTAMP '1969-12-31 23:59:59.999999', true, -1),
              (2::BIGINT, 0::UBIGINT, -0.01::DECIMAL(18,2), '-0.0'::DOUBLE, 'b', from_hex('0203'),
               DATE '2026-11-14', TIME '23:59:59.999999', TIMESTAMP '2026-11-14 01:02:03.000004', false, 2147483647),
              (3::BIGINT, NULL::UBIGINT, NULL::DECIMAL(18,2), 'NaN'::DOUBLE, NULL, NULL,
               NULL::DATE, NULL::TIME, NULL::TIMESTAMP, NULL::BOOLEAN, NULL::INTEGER),
              (4::BIGINT, 7::UBIGINT, 0.00::DECIMAL(18,2), 'Infinity'::DOUBLE, 'e', from_hex(''),
               DATE '1900-01-01', TIME '12:00:00', TIMESTAMP '1900-01-01 00:00:00', true, -2147483648),
              (5::BIGINT, 1::UBIGINT, 99.99::DECIMAL(18,2), '-Infinity'::DOUBLE, 'a', from_hex('ff'),
               DATE '2000-02-29', TIME '06:30:00', TIMESTAMP '2000-02-29 06:30:00', false, 0),
              (6::BIGINT, 2::UBIGINT, -99.99::DECIMAL(18,2), NULL::DOUBLE, 'c', from_hex('00'),
               DATE '1970-01-01', TIME '00:00:00', TIMESTAMP '1970-01-01 00:00:00', NULL::BOOLEAN, 5)
            ) t(id, large, amount, approx, "text", payload, "day", clock, "at", flag, small)
            """.trimIndent()

        val NEGATIVE_ZERO_BITS = java.lang.Double.doubleToRawLongBits(-0.0)

        /** F1: the floating key first, the id second, so the zeros' ties are broken by id. */
        val F1_SCHEMA =
            Schema(
                Types.NestedField.optional(5, "approx", Types.DoubleType.get()),
                Types.NestedField.required(6, "id", Types.LongType.get()),
            )
        val F1_ORDER: SortOrder =
            SortOrder
                .builderFor(F1_SCHEMA)
                .asc("approx", NullOrder.NULLS_FIRST)
                .asc("id", NullOrder.NULLS_FIRST)
                .build()
        const val F1_ROW_COUNT = 4000

        /** One of each eight values in turn by id: `+0.0`, `-0.0`, NULL, `-inf`, `+inf`, NaN, a negative, a positive. */
        const val F1_ROWS =
            "SELECT CASE i % 8 WHEN 0 THEN '0.0'::DOUBLE WHEN 1 THEN '-0.0'::DOUBLE WHEN 2 THEN NULL " +
                "WHEN 3 THEN '-Infinity'::DOUBLE WHEN 4 THEN 'Infinity'::DOUBLE WHEN 5 THEN 'NaN'::DOUBLE " +
                "WHEN 6 THEN -1.5 - (i % 97) ELSE 1.5 + (i % 89) END AS approx, i::BIGINT AS id FROM range($F1_ROW_COUNT) t(i)"
        val F1_ZEROS_AND_NANS = Triple(F1_ROW_COUNT / 8, F1_ROW_COUNT / 8, F1_ROW_COUNT / 8)

        /** F2: `w` (a floating key supplied as a bare NULL) first, then `v` (a staged REAL), then nothing else. */
        val F2_SCHEMA =
            Schema(
                Types.NestedField.required(2, "id", Types.LongType.get()),
                Types.NestedField.optional(5, "v", Types.DoubleType.get()),
                Types.NestedField.optional(7, "w", Types.DoubleType.get()),
            )
        val F2_ORDER: SortOrder =
            SortOrder
                .builderFor(F2_SCHEMA)
                .asc("w", NullOrder.NULLS_FIRST)
                .asc("v", NullOrder.NULLS_FIRST)
                .build()
        const val F2_ROWS =
            "SELECT id, v, NULL AS w FROM (VALUES (1::BIGINT, '0.0'::REAL), (2::BIGINT, (-2.5)::REAL), (3::BIGINT, '-0.0'::REAL), " +
                "(4::BIGINT, NULL::REAL), (5::BIGINT, 'NaN'::REAL), (6::BIGINT, 0.5::REAL), (7::BIGINT, '-Infinity'::REAL)) t(id, v)"
        val F2_ORDER_READ = listOf(null, Double.NEGATIVE_INFINITY, -2.5, -0.0, 0.0, 0.5, Double.NaN)

        /** O7's double values in Iceberg's order (NULL first, -0.0 before 0.0, NaN last). */
        val O7_DOUBLE_ORDER = listOf(null, Double.NEGATIVE_INFINITY, -1.5, -0.0, 0.0, 1.5, Double.POSITIVE_INFINITY, Double.NaN)

        /** One column per admitted sort type (not BINARY): staged values, unsorted, with null. */
        val O7_TYPES: Map<String, Pair<Type.PrimitiveType, List<String>>> =
            mapOf(
                "boolean" to (Types.BooleanType.get() to listOf("true", "false", "NULL::BOOLEAN", "true", "false")),
                "int" to
                    (
                        Types.IntegerType.get() to
                            listOf(
                                "5::INTEGER",
                                "(-3)::INTEGER",
                                "NULL::INTEGER",
                                "2147483647::INTEGER",
                                "(-2147483648)::INTEGER",
                                "0::INTEGER",
                            )
                    ),
                "long" to
                    (
                        Types.LongType.get() to
                            listOf(
                                "9223372036854775807::BIGINT",
                                "(-9223372036854775808)::BIGINT",
                                "NULL::BIGINT",
                                "0::BIGINT",
                                "(-1)::BIGINT",
                            )
                    ),
                "decimal" to
                    (
                        Types.DecimalType.of(12, 3) to
                            listOf(
                                "(-1.500)::DECIMAL(12,3)",
                                "2.250::DECIMAL(12,3)",
                                "(-100.000)::DECIMAL(12,3)",
                                "NULL::DECIMAL(12,3)",
                                "0.000::DECIMAL(12,3)",
                                "(-0.001)::DECIMAL(12,3)",
                            )
                    ),
                "double" to
                    (
                        Types.DoubleType.get() to
                            listOf(
                                "1.5::DOUBLE",
                                "'0.0'::DOUBLE",
                                "'NaN'::DOUBLE",
                                "NULL::DOUBLE",
                                "'-0.0'::DOUBLE",
                                "'Infinity'::DOUBLE",
                                "(-1.5)::DOUBLE",
                                "'-Infinity'::DOUBLE",
                            )
                    ),
                "string" to
                    (
                        Types.StringType.get() to
                            listOf("'😀'", "'a'", "'～'", "NULL::VARCHAR", "'Z'", "''", "'é'", "'a'")
                    ),
                "date" to
                    (
                        Types.DateType.get() to
                            listOf("DATE '2026-11-14'", "DATE '1969-12-31'", "NULL::DATE", "DATE '1900-01-01'", "DATE '1970-01-01'")
                    ),
                "time" to
                    (
                        Types.TimeType.get() to
                            listOf("TIME '23:59:59.999999'", "TIME '00:00:00'", "NULL::TIME", "TIME '12:00:00'", "TIME '00:00:00.000001'")
                    ),
                "timestamptz" to
                    (
                        Types.TimestampType.withZone() to
                            listOf(
                                "TIMESTAMP '2026-11-14 01:02:03'",
                                "TIMESTAMP '1969-12-31 23:59:59.999999'",
                                "NULL::TIMESTAMP",
                                "TIMESTAMP '1950-06-01 00:00:00'",
                                "TIMESTAMP '1970-01-01 00:00:00'",
                            )
                    ),
            )
    }
}
