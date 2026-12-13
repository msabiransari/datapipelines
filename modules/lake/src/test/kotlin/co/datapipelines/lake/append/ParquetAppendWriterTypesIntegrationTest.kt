package co.datapipelines.lake.append

import co.datapipelines.lake.LakeTestDuckDb
import co.datapipelines.lake.definitions.LakeDefinitionFixtures.body
import co.datapipelines.lake.definitions.LakeDefinitionFixtures.field
import co.datapipelines.lake.maintenance.MaintenanceTable
import co.datapipelines.lake.maintenance.compaction.CompactionHarness
import co.datapipelines.lake.maintenance.compaction.CompactionHarness.Companion.multiset
import co.datapipelines.lake.maintenance.compaction.CompactionHarness.Companion.record
import co.datapipelines.lake.maintenance.compaction.CompactionHarness.Fixture
import co.datapipelines.lake.maintenance.compaction.CompactionStatement
import co.datapipelines.lake.maintenance.compaction.CompactionTypeFixtures
import co.datapipelines.lake.parquet.ParquetFooterChunks
import co.datapipelines.lake.profiles.LakeProfileFixtures
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.apache.iceberg.DataFile
import org.apache.iceberg.PartitionKey
import org.apache.iceberg.Table
import org.apache.iceberg.data.InternalRecordWrapper
import org.apache.iceberg.data.Record
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.nio.ByteBuffer
import java.time.LocalDate
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.HexFormat
import java.util.UUID

/**
 * #1265 B.3: every admitted `(type, Iceberg partition function)` pair (33) and an unpartitioned append, written by the
 * DuckDB `COPY` writer into a table that already holds files of Iceberg's own Java writer (the legacy files every
 * existing table has). Both readers see the whole mixed snapshot: Iceberg's Parquet reader (typed multiset, raw bits of
 * signed zeros and NaN) and DuckDB's `iceberg_scan` (counts, sign bits, NaNs); every new file carries the applied
 * field ids, its partition and the table's order.
 */
class ParquetAppendWriterTypesIntegrationTest {
    private val c = CompactionHarness()
    private val writer = ParquetAppendWriter()

    @BeforeEach
    fun clean() = c.reset()

    @AfterEach
    fun close() = c.close()

    @Test
    fun `B3 - all 33 admitted partition pairs append beside Java files and read back by Iceberg and iceberg_scan`() {
        val pairs = CompactionTypeFixtures.partitionPairs()
        pairs.size shouldBe ADMITTED_PAIRS
        val passed =
            pairs.withIndex().count { (n, pair) ->
                c.reset()
                withClue("${pair.first.label} ${pair.second}") { mixedCase("a$n", pair.first.partitionBody(pair.second)) }
                true
            }
        passed shouldBe ADMITTED_PAIRS
    }

    @Test
    fun `B3 - an unpartitioned append of every type beside Java files reads back the same`() {
        CompactionTypeFixtures.TYPES.forEachIndexed { n, case ->
            c.reset()
            val fields = listOf(field(1, "id", "BIGINTEGER", "required" to true), field(2, "v", case.type, *case.attributes.toTypedArray()))
            val unpartitioned = body(fields)
            withClue(case.label) { mixedCase("u$n", unpartitioned) }
        }
    }

    private fun mixedCase(
        name: String,
        definition: String,
    ) {
        val table = c.table(name, definition)
        val t0 = c.load(table)
        val java = rows(t0, 0L)
        java
            .groupBy { path(t0, it) }
            .values
            .forEach { group -> c.append(table, Fixture(group, sorted = false)) }
        val duck = rows(t0, DUCK_IDS)
        var written: List<DataFile> = emptyList()
        c.plan.commit(table) { t ->
            input(t, duck) { native ->
                DuckDbTestAppendScratch().session().use { scratch ->
                    written = writer.write(t, native, UUID.randomUUID(), MAX_PARTITIONS, LakeProfileFixtures.builtIn(), scratch) {}.files
                }
            }
            t.newAppend().apply { written.forEach(::appendFile) }.commit()
        }

        val t = c.load(table)
        written.map { t.spec().partitionToPath(it.partition()) }.toSet() shouldBe duck.map { path(t, it) }.toSet()
        written.forEach { file -> newFileHolds(t, file) }
        withClue("the new files hold exactly the appended rows, raw sign bits and NaNs included") {
            multiset(written.flatMap { c.fileRows(t, it) }) shouldBe multiset(duck)
        }
        multiset(c.rows(table)) shouldBe multiset(java + duck)
        multiset(c.files(table).flatMap { c.fileRows(t, it) }) shouldBe multiset(java + duck)
        icebergScanAgrees(table, java + duck)
    }

    private fun newFileHolds(
        t: Table,
        file: DataFile,
    ) {
        val rows = c.fileRows(t, file)
        rows.forEach { row -> path(t, row) shouldBe t.spec().partitionToPath(file.partition()) }
        c.outOfOrder(t, rows) shouldBe 0
        val chunks = c.chunks(t, file)
        chunks.map { it.column to it.fieldId }.toSet() shouldBe
            t
                .schema()
                .columns()
                .map { it.name() to it.fieldId() }
                .toSet()
        chunks.map { it.codec }.toSet() shouldBe setOf("ZSTD")
        ParquetFooterChunks.violations(chunks).shouldBeEmpty()
    }

    /** [ROWS] rows `(first + i, pool value or null)` cycling [t]'s partition column's pool. */
    private fun rows(
        t: Table,
        first: Long,
    ): List<Record> {
        val case = CompactionTypeFixtures.TYPES.single { it.iceberg == t.schema().findField("v").type() }
        return List(ROWS) { i -> record(t.schema(), first + i, case.pool.getOrNull(i % (case.pool.size + 1))) }
    }

    private fun path(
        t: Table,
        row: Record,
    ): String =
        t.spec().partitionToPath(
            PartitionKey(t.spec(), t.schema()).apply { partition(InternalRecordWrapper(t.schema().asStruct()).wrap(row)) },
        )

    /** An append input of [rows] in a DuckDB table typed as the writer's own mapping types [t]'s columns. */
    private fun input(
        t: Table,
        rows: List<Record>,
        block: (ParquetWriterHarness.NativeInput) -> Unit,
    ) {
        val columns = t.schema().columns()
        LakeTestDuckDb.open().use { database ->
            database.connection.createStatement().use { st ->
                st.execute("SET TimeZone = 'UTC'")
                val typed = columns.joinToString { "${it.name()} ${CompactionStatement.duckDbType(it.type())}" }
                st.execute("CREATE TABLE append_input799 ($typed)")
                val values =
                    rows.joinToString { row ->
                        columns.indices.joinToString(prefix = "(", postfix = ")") { i ->
                            "CAST(${literal(row.get(i))} AS ${CompactionStatement.duckDbType(columns[i].type())})"
                        }
                    }
                st.execute("INSERT INTO append_input799 VALUES $values")
            }
            block(ParquetWriterHarness.NativeInput(database.connection))
        }
    }

    /** DuckDB's literal of one fixture value (test-only text; every value is generated here). */
    private fun literal(value: Any?): String =
        when (value) {
            null -> "NULL"
            is Boolean, is Int, is Long -> value.toString()
            is Double -> "'$value'"
            is BigDecimal -> "'${value.toPlainString()}'"
            is String -> "'${value.replace("'", "''")}'"
            is ByteBuffer -> "from_hex('${HexFormat.of().formatHex(ByteArray(value.remaining()).also { value.duplicate().get(it) })}')"
            is LocalDate -> "'$value'"
            is LocalTime -> "'${TIME.format(value)}'"
            is OffsetDateTime -> "'${STAMP.format(value.withOffsetSameInstant(ZoneOffset.UTC))}+00'"
            else -> error("no literal for ${value.javaClass.simpleName}")
        }

    /** DuckDB's `iceberg_scan` sees [rows]' count, non-null count and, for a floating column, its sign bits and NaNs. */
    private fun icebergScanAgrees(
        table: MaintenanceTable,
        rows: List<Record>,
    ) {
        val values = rows.map { it.getField("v") }
        val doubles = values.filterIsInstance<Double>()
        val floating = doubles.isNotEmpty()
        val special = ", count(*) FILTER (WHERE signbit(v)), count(*) FILTER (WHERE isnan(v))"
        val expected =
            listOf(rows.size, values.count { it != null }).map(Int::toString) +
                if (floating) {
                    listOf(doubles.count { java.lang.Double.doubleToRawLongBits(it) < 0 }, doubles.count { it.isNaN() }).map(Int::toString)
                } else {
                    emptyList()
                }
        c.icebergScan(table, "count(*), count(v)" + if (floating) special else "") shouldBe expected
    }

    private companion object {
        const val ADMITTED_PAIRS = 33
        const val ROWS = 40
        const val DUCK_IDS = 1_000L
        const val MAX_PARTITIONS = 64
        val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss.SSSSSS")
        val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSSSSS")
    }
}
