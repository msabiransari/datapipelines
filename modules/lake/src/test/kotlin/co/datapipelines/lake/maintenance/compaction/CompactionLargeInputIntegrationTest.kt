package co.datapipelines.lake.maintenance.compaction

import co.datapipelines.lake.definitions.LakeDefinitionFixtures.body
import co.datapipelines.lake.definitions.LakeDefinitionFixtures.field
import co.datapipelines.lake.definitions.LakeDefinitionsHarness
import co.datapipelines.lake.maintenance.MaintenanceOutcome
import co.datapipelines.lake.maintenance.MaintenanceTable
import co.datapipelines.lake.maintenance.compaction.CompactionHarness.Companion.MIB
import co.datapipelines.lake.maintenance.compaction.CompactionHarness.Companion.record
import co.datapipelines.lake.maintenance.compaction.CompactionHarness.Fixture
import co.datapipelines.lake.parquet.DuckDbParquetCopy
import io.kotest.assertions.withClue
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.apache.iceberg.DataOperations
import org.apache.iceberg.TableProperties
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.security.MessageDigest
import java.util.Base64
import java.util.HexFormat
import java.util.Random

/** #1273 A.6. Legacy Java-written input can exceed the output row-group setting. */
class CompactionLargeInputIntegrationTest {
    private val h = CompactionHarness()

    @BeforeEach
    fun clean() = h.reset()

    @AfterEach
    fun close() = h.close()

    @Test
    fun `compaction replaces unsorted inputs with above-cap row groups and preserves every ordered row`() {
        h.profile(
            "maintenance.target_file_bytes" to TARGET.toString(),
            "maintenance.max_bytes_rewritten_per_run" to "${64 * MIB}",
            "maintenance.compact_min_small_files" to "2",
            "write.row_group_bytes" to TARGET.toString(),
        )
        val table = h.table("large_input", body(listOf(field(1, "k", "BIGINTEGER"), field(2, "payload"))))
        attachInputs(table)
        val before = h.load(table).currentSnapshot().snapshotId()
        h.measure()
        val port = DuckDbTestScratch(LakeDefinitionsHarness.BUCKET)

        val outcome = h.run(table, listOf(h.part(port))).getValue("compaction")["outcome"].asText()

        withClue("compaction failures: ${h.failures.map { it.javaClass.simpleName }}") {
            outcome shouldBe MaintenanceOutcome.DONE.wire
        }
        port.statements.single() shouldContain "ROW_GROUP_SIZE_BYTES '8388608B', FILE_SIZE_BYTES '${TARGET}B'"
        val replaced = h.load(table).currentSnapshot()
        replaced.parentId() shouldBe before
        replaced.operation() shouldBe DataOperations.REPLACE
        verifyOutput(table)
    }

    private fun attachInputs(table: MaintenanceTable) {
        h.change(table) { iceberg ->
            iceberg
                .updateProperties()
                .set(TableProperties.PARQUET_ROW_GROUP_SIZE_BYTES, TARGET.toString())
                .commit()
        }
        val schema = h.load(table).schema()
        val inputs =
            (0 until FILE_COUNT).map { offset ->
                val keys = (offset.toLong() until TOTAL_ROWS step FILE_COUNT.toLong()).reversed()
                Fixture(keys.map { key -> record(schema, key, payload(key)) }, sorted = false)
            }
        val files = h.append(table, *inputs.toTypedArray())
        val iceberg = h.load(table)
        val groupBytes = files.flatMap { h.footer(iceberg, it).row_groups.map { group -> group.total_byte_size } }
        println("#1273 input uncompressed row-group bytes: $groupBytes")
        withClue("legacy input must contain a row group strictly above the output cap. Footer bytes: $groupBytes") {
            groupBytes.max() shouldBeGreaterThan DuckDbParquetCopy.ROW_GROUP_CAP_BYTES
        }
    }

    private fun verifyOutput(table: MaintenanceTable) {
        val iceberg = h.load(table)
        val files = h.files(table)
        val groupBytes = files.flatMap { h.footer(iceberg, it).row_groups.map { group -> group.total_byte_size } }
        println("#1273 output uncompressed row-group bytes: $groupBytes")
        groupBytes.size shouldBeGreaterThanOrEqual 2
        files.forEach { file ->
            h.chunks(iceberg, file).map { it.column to it.fieldId }.toSet() shouldBe setOf("k" to 1, "payload" to 2)
            h.chunks(iceberg, file).map { it.codec }.toSet() shouldBe setOf("ZSTD")
            file.sortOrderId() shouldBe iceberg.sortOrder().orderId()
        }
        val ordered = files.map { h.fileRows(iceberg, it) }.sortedBy { it.first().getField("k") as Long }.flatten()
        ordered.map { it.getField("k") } shouldBe (0L until TOTAL_ROWS).toList()
        ordered.forEachIndexed { index, row -> row.getField("payload").toString() shouldBe payload(index.toLong()) }
        val sha256 = MessageDigest.getInstance("SHA-256")
        val expected =
            (0L until TOTAL_ROWS).joinToString(",") { key ->
                val digest = HexFormat.of().formatHex(sha256.digest(payload(key).encodeToByteArray()))
                "$key:$digest"
            }
        h.icebergScan(table, "count(*), string_agg(k::VARCHAR || ':' || sha256(payload), ',' ORDER BY k)") shouldBe
            listOf(TOTAL_ROWS.toString(), expected)
    }

    private fun payload(key: Long): String {
        val noise = ByteArray(RAW_PAYLOAD_BYTES).also(Random(key)::nextBytes)
        return Base64.getEncoder().encodeToString(noise)
    }

    private companion object {
        const val TARGET = 16 * MIB
        const val FILE_COUNT = 2
        const val TOTAL_ROWS = 2800L
        const val RAW_PAYLOAD_BYTES = 6144
    }
}
