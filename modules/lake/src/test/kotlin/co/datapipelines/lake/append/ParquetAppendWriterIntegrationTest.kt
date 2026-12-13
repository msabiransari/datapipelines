package co.datapipelines.lake.append

import co.datapipelines.lake.LakeTestDb
import co.datapipelines.lake.parquet.ParquetFooterChunks
import co.datapipelines.lake.profiles.LakeProfileFixtures
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.apache.iceberg.PartitionSpec
import org.apache.iceberg.Schema
import org.apache.iceberg.Table
import org.apache.iceberg.types.Types
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.math.BigDecimal
import java.nio.ByteBuffer
import java.sql.SQLException
import java.time.LocalDate
import java.time.LocalTime
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.CancellationException

/**
 * A4's files are real, readable, uncommitted and never deleted on refusal; #1265: written by the shared DuckDB `COPY`
 * from a staged table, so a refusal before the first `COPY` leaves no object at all.
 */
class ParquetAppendWriterIntegrationTest {
    private val h = ParquetWriterHarness()
    private val writer = ParquetAppendWriter()

    @BeforeEach
    fun reset() = LakeTestDb.reset()

    @Test
    fun `native values bind by name into zstd files without loss or a catalog commit`() {
        h.withTable(VALUE_SCHEMA) { table ->
            h.withInput(VALUE_SQL) { input ->
                val operation = UUID.randomUUID()
                val written = writer.write(table, input, operation, 1, LakeProfileFixtures.builtIn()) {}
                input.scans shouldBe 2
                written.rows shouldBe 1
                written.files.size shouldBe 1
                val file = written.files.single()
                file.recordCount() shouldBe 1
                file.sortOrderId() shouldBe 0
                file.location().startsWith("${table.location()}/data/") shouldBe true
                file.location().contains(operation.toString()) shouldBe true
                h.codecs(table, file) shouldBe setOf("ZSTD")
                table.currentSnapshot() shouldBe null
                val row = h.read(table, written.files).single()
                row.getField("id") shouldBe 4_294_967_295L
                row.getField("large") shouldBe BigDecimal("18446744073709551615")
                row.getField("amount") shouldBe BigDecimal("1234.56")
                row.getField("approx") shouldBe 0.1f.toDouble()
                row.getField("text") shouldBe "preserved"
                row.getField("payload") shouldBe ByteBuffer.wrap(byteArrayOf(1, 2))
                row.getField("day") shouldBe LocalDate.parse("2026-11-05")
                row.getField("clock") shouldBe LocalTime.parse("12:34:56.123456")
                row.getField("at") shouldBe OffsetDateTime.parse("2026-11-05T12:34:56.123456Z")
                row.getField("zoned") shouldBe OffsetDateTime.parse("2026-11-05T09:34:56.123456Z")
                row.getField("missing") shouldBe null
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["identity", "year", "month", "day", "hour", "bucket", "truncate"])
    fun `fanout uses every admitted partition function and writes readable schema ordered rows`(partitionFunction: String) {
        val spec = spec(partitionFunction)
        val sql =
            if (partitionFunction == "bucket") {
                "SELECT i::BIGINT AS id, TIMESTAMP '2026-11-05 00:30:00' AS at, 'abcd'::VARCHAR AS region FROM range(1024) t(i)"
            } else {
                "SELECT * FROM (VALUES (1::BIGINT, TIMESTAMP '2026-11-05 00:30:00', 'abcd'), " +
                    "(2::BIGINT, TIMESTAMP '2026-11-05 00:50:00', 'abef'), " +
                    "(3::BIGINT, TIMESTAMP '2027-01-01 00:30:00', 'cdef')) t(id, \"at\", region)"
            }
        h.withTable(PARTITION_SCHEMA, spec) { table ->
            h.withInput(sql) { input ->
                val written = writer.write(table, input, UUID.randomUUID(), 16, LakeProfileFixtures.builtIn()) {}
                val expectedRows = if (partitionFunction == "bucket") 1024L else 3L
                written.rows shouldBe expectedRows
                written.files.sumOf { it.recordCount() } shouldBe expectedRows
                h.read(table, written.files).size.toLong() shouldBe expectedRows
                written.files.all { it.location().startsWith("${table.location()}/data/") } shouldBe true
                written.files.all { h.codecs(table, it) == setOf("ZSTD") } shouldBe true
                assertPartitions(partitionFunction, written.files.map { it.partition().get(0, Any::class.java) }.toSet())
                table.currentSnapshot() shouldBe null
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["SELECT * FROM (VALUES (1::BIGINT), (NULL::BIGINT)) t(id)", "SELECT 'x'::VARCHAR AS id"])
    fun `a Scan 1 refusal - a required null or a type mismatch - stages nothing and writes no object`(sql: String) {
        val port = DuckDbTestAppendScratch()
        h.withTable(ID_SCHEMA) { table ->
            h.withInput(sql) { input ->
                val failure =
                    shouldThrow<DatapipelinesException> {
                        port.session().use { writer.write(table, input, UUID.randomUUID(), 1, PROFILE, it) {} }
                    }
                failure.code shouldBe
                    if (sql.contains("NULL")) {
                        PipelineErrorCodes.Lake.APPEND_NULL_IN_REQUIRED
                    } else {
                        PipelineErrorCodes.Lake.APPEND_TYPE_MISMATCH
                    }
                input.scans shouldBe 1
                port.staged shouldBe emptyList()
                port.copies shouldBe emptyList()
                h.dataKeys(table) shouldBe emptyList()
                table.currentSnapshot() shouldBe null
            }
        }
    }

    @Test
    fun `O5 - the excess partition is refused during staging, before any COPY, and no object is written`() {
        val spec = PartitionSpec.builderFor(PARTITION_SCHEMA).identity("region").build()
        val port = DuckDbTestAppendScratch()
        h.withTable(PARTITION_SCHEMA, spec) { table ->
            h.withInput("SELECT i::BIGINT AS id, now() AS at, i::VARCHAR AS region FROM range(3) t(i)") { input ->
                val failure =
                    shouldThrow<DatapipelinesException> {
                        port.session().use { writer.write(table, input, UUID.randomUUID(), 2, PROFILE, it) {} }
                    }
                failure.code shouldBe PipelineErrorCodes.Lake.APPEND_TOO_MANY_PARTITIONS
                failure.details shouldBe mapOf("limit" to 2)
                port.staged.size shouldBe 1
                port.copies shouldBe emptyList()
                port.clears.get() shouldBe 1
                h.dataKeys(table) shouldBe emptyList()
                table.currentSnapshot() shouldBe null
            }
        }
    }

    @Test
    fun `caller cancellation during the writing scan stages but writes no object`() {
        val port = DuckDbTestAppendScratch()
        h.withTable(ID_SCHEMA) { table ->
            h.withInput("SELECT i::BIGINT AS id FROM range(3) t(i)") { input ->
                var writes = 0
                shouldThrow<CancellationException> {
                    port.session().use { scratch ->
                        writer.write(table, input, UUID.randomUUID(), 1, LakeProfileFixtures.builtIn(), scratch) {
                            if (input.scans == 2 && ++writes == 2) throw CancellationException("Cancelled by caller.")
                        }
                    }
                }
                port.copies shouldBe emptyList()
                port.clears.get() shouldBe 1
                h.dataKeys(table) shouldBe emptyList()
                table.currentSnapshot() shouldBe null
            }
        }
    }

    @Test
    fun `cancellation after the first partition COPY leaves its one file uncommitted and copies nothing more`() {
        val spec = PartitionSpec.builderFor(PARTITION_SCHEMA).identity("region").build()
        val port = DuckDbTestAppendScratch()
        h.withTable(PARTITION_SCHEMA, spec) { table ->
            h.withInput("SELECT i::BIGINT AS id, now() AS at, i::VARCHAR AS region FROM range(3) t(i)") { input ->
                shouldThrow<CancellationException> {
                    port.session().use { scratch ->
                        writer.write(table, input, UUID.randomUUID(), 16, PROFILE, scratch) {
                            if (port.copies.size == 1) throw CancellationException("Cancelled by caller.")
                        }
                    }
                }
                port.copies.size shouldBe 1
                port.clears.get() shouldBe 1
                h.dataKeys(table).size shouldBe 1
                table.currentSnapshot() shouldBe null
            }
        }
    }

    @Test
    fun `G5 - a partition whose COPY returns fewer rows than were staged is refused by ordinal`() {
        val spec = PartitionSpec.builderFor(PARTITION_SCHEMA).identity("region").build()
        // The stand-in drops ordinal 1's one row after the writer counted it: the permanent negative case of the check.
        val port = DuckDbTestAppendScratch(feedRow = { ordinal, _ -> ordinal.takeIf { it != 1 } })
        h.withTable(PARTITION_SCHEMA, spec) { table ->
            h.withInput("SELECT i::BIGINT AS id, now() AS at, i::VARCHAR AS region FROM range(3) t(i)") { input ->
                val failure =
                    shouldThrow<AppendRowCountMismatch> {
                        port.session().use { writer.write(table, input, UUID.randomUUID(), 16, PROFILE, it) {} }
                    }
                failure.message shouldBe "partition ordinal 1 wrote 0 rows where 1 were staged"
                port.copies.size shouldBe 2
                port.clears.get() shouldBe 1
                table.currentSnapshot() shouldBe null
            }
        }
    }

    /**
     * G5's permanent negative case with the total unchanged: ordinal 1's row is stored under ordinal 2, so ordinal 1
     * returns one row too few and ordinal 2 one too many while the append's total still matches. Only the per-partition
     * check can refuse it; without it the row would be committed in the wrong partition's file.
     */
    @Test
    fun `G5 - opposite count errors in two partitions with an unchanged total are refused at the first partition`() {
        val spec = PartitionSpec.builderFor(PARTITION_SCHEMA).identity("region").build()
        val port = DuckDbTestAppendScratch(feedRow = { ordinal, _ -> if (ordinal == 1) 2 else ordinal })
        h.withTable(PARTITION_SCHEMA, spec) { table ->
            h.withInput("SELECT i::BIGINT AS id, now() AS at, i::VARCHAR AS region FROM range(3) t(i)") { input ->
                val failure =
                    shouldThrow<AppendRowCountMismatch> {
                        port.session().use { writer.write(table, input, UUID.randomUUID(), 16, PROFILE, it) {} }
                    }
                failure.message shouldBe "partition ordinal 1 wrote 0 rows where 1 were staged"
                port.clears.get() shouldBe 1
                table.currentSnapshot() shouldBe null
            }
        }
    }

    @Test
    fun `T3 - a table location outside the plain path is refused before anything is staged and names no location`() {
        val port = DuckDbTestAppendScratch()
        h.withTable(ID_SCHEMA) { real ->
            val spaced = "${real.location()}/odd name"
            val table = locatedAt(real, spaced)
            h.withInput("SELECT i::BIGINT AS id FROM range(3) t(i)") { input ->
                val failure =
                    shouldThrow<IllegalArgumentException> {
                        port.session().use { writer.write(table, input, UUID.randomUUID(), 1, PROFILE, it) {} }
                    }
                failure.message.orEmpty() shouldNotContain "odd name"
                failure.message.orEmpty() shouldNotContain "s3://"
                input.scans shouldBe 1
                port.staged shouldBe emptyList()
                port.copies shouldBe emptyList()
                h.dataKeys(real) shouldBe emptyList()
            }
        }
    }

    @Test
    fun `T4 - a second write with the same operation id into its filled folder is refused, keys and bytes unchanged`() {
        h.withTable(ID_SCHEMA) { table ->
            h.withInput("SELECT i::BIGINT AS id FROM range(3) t(i)") { input ->
                val operation = UUID.randomUUID()
                writer.write(table, input, operation, 1, PROFILE) {}.rows shouldBe 3
                val before = h.objects(table)
                before.size shouldBe 1
                val failure = shouldThrow<SQLException> { writer.write(table, input, operation, 1, PROFILE) {} }
                failure.message.orEmpty() shouldContain "is not empty"
                h.objects(table) shouldBe before
                table.currentSnapshot() shouldBe null
            }
        }
    }

    @Test
    fun `G8 - an applied column name outside the managed pattern is refused before anything is staged`() {
        val schema = Schema(Types.NestedField.required(1, "Odd Name", Types.LongType.get()))
        val port = DuckDbTestAppendScratch()
        h.withTable(schema) { table ->
            h.withInput("SELECT 1::BIGINT AS \"Odd Name\"") { input ->
                val failure =
                    shouldThrow<IllegalArgumentException> {
                        port.session().use { writer.write(table, input, UUID.randomUUID(), 1, PROFILE, it) {} }
                    }
                failure.message shouldBe "a column name is not a valid managed column name"
                port.staged shouldBe emptyList()
                h.dataKeys(table) shouldBe emptyList()
            }
        }
    }

    @Test
    fun `B3 - 5,000 rows cycling six labels - every label chunk is dictionary encoded with a bloom filter`() {
        val schema =
            Schema(
                Types.NestedField.required(1, "id", Types.LongType.get()),
                Types.NestedField.optional(2, "label", Types.StringType.get()),
            )
        val sql =
            "SELECT i::BIGINT AS id, ['alpha', 'Beta', 'gamma', 'DELTA', 'epsilon', 'Zeta'][i % 6 + 1] AS label " +
                "FROM range($LABEL_ROWS) t(i)"
        h.withTable(schema) { table ->
            h.withInput(sql) { input ->
                val written = writer.write(table, input, UUID.randomUUID(), 1, PROFILE) {}
                written.rows shouldBe LABEL_ROWS
                val chunks = written.files.flatMap { h.chunks(table, it) }
                val labels = chunks.filter { it.column == "label" }
                println("(B3 labels) $labels")
                labels.isNotEmpty() shouldBe true
                labels.forEach { chunk ->
                    withClue(chunk) {
                        chunk.dictionary shouldBe true
                        chunk.bloom shouldBe true
                        chunk.fieldId shouldBe 2
                    }
                }
                ParquetFooterChunks.violations(chunks) shouldBe emptyList()
                h
                    .read(table, written.files)
                    .map { it.getField("label") }
                    .toSet()
                    .size shouldBe 6
            }
        }
    }

    @Test
    fun `an empty staged result creates no data file`() {
        h.withTable(ID_SCHEMA) { table ->
            h.withInput("SELECT 1::BIGINT AS id WHERE false") { input ->
                writer.write(table, input, UUID.randomUUID(), 1, LakeProfileFixtures.builtIn()) {} shouldBe WrittenAppend(0, emptyList())
                h.dataKeys(table) shouldBe emptyList()
            }
        }
    }

    /** [real] seen through a handle whose location is [location]: every other call goes to [real]. */
    private fun locatedAt(
        real: Table,
        location: String,
    ): Table =
        Proxy.newProxyInstance(Table::class.java.classLoader, arrayOf(Table::class.java)) { _, method, args ->
            if (method.name == "location" && args.isNullOrEmpty()) {
                location
            } else {
                try {
                    method.invoke(real, *(args ?: emptyArray()))
                } catch (
                    @Suppress("SwallowedException") e: InvocationTargetException, // the table's own throw is its cause
                ) {
                    throw requireNotNull(e.cause)
                }
            }
        } as Table

    private fun spec(partitionFunction: String): PartitionSpec =
        PartitionSpec
            .builderFor(PARTITION_SCHEMA)
            .apply {
                when (partitionFunction) {
                    "identity" -> identity("region")
                    "year" -> year("at")
                    "month" -> month("at")
                    "day" -> day("at")
                    "hour" -> hour("at")
                    "bucket" -> bucket("id", 16)
                    "truncate" -> truncate("region", 2)
                    else -> error("unknown fixture partition function")
                }
            }.build()

    private fun assertPartitions(
        partitionFunction: String,
        actual: Set<Any>,
    ) {
        val first = OffsetDateTime.parse("2026-11-05T00:30:00Z")
        val second = OffsetDateTime.parse("2027-01-01T00:30:00Z")
        when (partitionFunction) {
            "identity" -> {
                actual shouldBe setOf("abcd", "abef", "cdef")
            }

            "truncate" -> {
                actual shouldBe setOf("ab", "cd")
            }

            "year" -> {
                actual shouldBe setOf(56, 57)
            }

            "month" -> {
                actual shouldBe setOf(682, 684)
            }

            "day" -> {
                actual shouldBe setOf(first.toLocalDate().toEpochDay().toInt(), second.toLocalDate().toEpochDay().toInt())
            }

            "hour" -> {
                actual shouldBe
                    setOf((first.toEpochSecond() / SECONDS_PER_HOUR).toInt(), (second.toEpochSecond() / SECONDS_PER_HOUR).toInt())
            }

            "bucket" -> {
                actual shouldBe (0 until 16).toSet()
            }

            else -> {
                error("unknown fixture partition function")
            }
        }
    }

    private companion object {
        /** The built-in production profile (#956): these cases are about values, not sizes. */
        val PROFILE = LakeProfileFixtures.builtIn()

        const val SECONDS_PER_HOUR = 3600L
        const val LABEL_ROWS = 5_000L
        val ID_SCHEMA = Schema(Types.NestedField.required(1, "id", Types.LongType.get()))
        val PARTITION_SCHEMA =
            Schema(
                Types.NestedField.required(1, "id", Types.LongType.get()),
                Types.NestedField.required(2, "at", Types.TimestampType.withZone()),
                Types.NestedField.required(3, "region", Types.StringType.get()),
            )
        val VALUE_SCHEMA =
            Schema(
                Types.NestedField.required(1, "id", Types.LongType.get()),
                Types.NestedField.required(2, "large", Types.DecimalType.of(20, 0)),
                Types.NestedField.optional(3, "amount", Types.DecimalType.of(18, 2)),
                Types.NestedField.optional(4, "approx", Types.DoubleType.get()),
                Types.NestedField.optional(5, "text", Types.StringType.get()),
                Types.NestedField.optional(6, "payload", Types.BinaryType.get()),
                Types.NestedField.optional(7, "day", Types.DateType.get()),
                Types.NestedField.optional(8, "clock", Types.TimeType.get()),
                Types.NestedField.optional(9, "at", Types.TimestampType.withZone()),
                Types.NestedField.optional(10, "zoned", Types.TimestampType.withZone()),
                Types.NestedField.optional(11, "missing", Types.StringType.get()),
            )
        val VALUE_SQL =
            """
            SELECT 'preserved' AS text, 4294967295::UINTEGER AS "ID", 18446744073709551615::UBIGINT AS large,
                   1234.56::DECIMAL(12,2) AS amount, 0.1::FLOAT AS approx, from_hex('0102') AS payload,
                   DATE '2026-11-05' AS day, TIME '12:34:56.123456' AS clock,
                   TIMESTAMP '2026-11-05 12:34:56.123456' AS at,
                   TIMESTAMPTZ '2026-11-05 12:34:56.123456+03:00' AS zoned
            """.trimIndent()
    }
}
