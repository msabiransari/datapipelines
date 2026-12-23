package co.datapipelines.lake.maintenance.compaction

import co.datapipelines.lake.LakeMinio
import co.datapipelines.lake.definitions.LakeDefinitionFixtures.body
import co.datapipelines.lake.definitions.LakeDefinitionFixtures.field
import co.datapipelines.lake.definitions.LakeDefinitionsHarness
import co.datapipelines.lake.maintenance.MaintenanceErrors
import co.datapipelines.lake.maintenance.MaintenanceOutcome
import co.datapipelines.lake.maintenance.MaintenanceRunState
import co.datapipelines.lake.maintenance.MaintenanceTable
import co.datapipelines.lake.maintenance.compaction.CompactionHarness.Companion.MIB
import co.datapipelines.lake.maintenance.compaction.CompactionHarness.Companion.multiset
import co.datapipelines.lake.maintenance.compaction.CompactionHarness.Companion.record
import co.datapipelines.lake.maintenance.compaction.CompactionHarness.Fixture
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotContainAnyOf
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.apache.iceberg.DataOperations
import org.apache.iceberg.Schema
import org.apache.iceberg.data.Record
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.sql.ResultSet
import java.sql.SQLException
import java.time.Instant
import java.util.Random

/**
 * #1272 A.6, the bounded regression of the wide sorted rewrite: rows of a key and a text of about 1,950 characters, in
 * three unsorted files, under a profile that asks for 512 MiB files and row groups. The first test pins what a completed
 * rewrite publishes. The second is an INJECTED control: the real `COPY` writes its objects and the statement then fails,
 * so it shows that written objects alone publish nothing.
 *
 * It bounds behavior, not capacity: the row count is far below the sizes at which a 1 GiB engine spills or stops, which
 * the measured trials of #1272 cover. The oracle is the generator below and Iceberg's reader, never DuckDB's writer.
 */
class CompactionWideRewriteIntegrationTest {
    private val h = CompactionHarness()

    @BeforeEach
    fun clean() {
        h.reset()
        h.profile(
            "maintenance.target_file_bytes" to "${512 * MIB}",
            "write.row_group_bytes" to "${512 * MIB}",
            "maintenance.max_bytes_rewritten_per_run" to "${1024 * MIB}",
            "maintenance.window" to "\"00:00-00:00\"",
        )
    }

    @AfterEach
    fun close() = h.close()

    @Test
    fun `wide rows in three unsorted files - one REPLACE holds every row once, in table order, at the 8 MiB group ceiling`() {
        val table = wideTable("wide_done")
        val expected = wideRows(h.load(table).schema())
        val before = appended(table, expected)
        val port = DuckDbTestScratch(LakeDefinitionsHarness.BUCKET)

        val part = h.run(table, listOf(h.part(port))).getValue(COMPACTION)

        withClue("the part's failures: ${h.failures}") { part["outcome"].asText() shouldBe MaintenanceOutcome.DONE.wire }
        h.lastRun(table).state shouldBe MaintenanceRunState.FINISHED.wire
        port.statements.single() shouldContain "ROW_GROUP_SIZE_BYTES '8388608B', FILE_SIZE_BYTES '${512 * MIB}B'"
        val t = h.load(table)
        t.snapshots().count() shouldBe before.snapshots + 1
        t.currentSnapshot().operation() shouldBe DataOperations.REPLACE
        t.currentSnapshot().parentId() shouldBe before.snapshotId
        val outputs = h.files(table)
        outputs.size shouldBeGreaterThan 0
        outputs.map { it.location() } shouldNotContainAnyOf before.files

        outputs.forEach { file ->
            file.sortOrderId() shouldBe t.sortOrder().orderId()
            val chunks = h.chunks(t, file)
            chunks.map { it.column to it.fieldId }.toSet() shouldBe setOf("k" to 1, "s" to 2)
            chunks.map { it.codec }.toSet() shouldBe setOf("ZSTD")
        }
        val read = outputs.map { h.fileRows(t, it) }
        read.forEach { h.outOfOrder(t, it) shouldBe 0 }
        SortOrderFirstColumn(t).overlapsInside(read) shouldBe 0
        withClue("the rows read back with Iceberg are the generator's, each as often as it was written") {
            multiset(h.rows(table)) shouldBe multiset(expected)
        }
        h.icebergScan(table, AGGREGATE) shouldBe aggregate(expected)
    }

    @Test
    fun `an injected failure after the real COPY - its object stays unpublished, the table unchanged, the scratch released`() {
        val table = wideTable("wide_failed")
        val before = appended(table, wideRows(h.load(table).schema()))
        val port = FailsAfterCopy()

        val part = h.run(table, listOf(h.part(port))).getValue(COMPACTION)

        val run = h.lastRun(table)
        val written = objectsUnder("${h.load(table).location()}/data/${run.id}-1/")
        withClue("the real COPY wrote a non-empty object before the injected failure") {
            port.real.statements shouldHaveSize 1
            written.size shouldBeGreaterThan 0
            written.values.forEach { it shouldBeGreaterThan 0L }
        }
        part["outcome"].asText() shouldBe MaintenanceOutcome.FAILED.wire
        part["attempted"].asBoolean() shouldBe true
        run.state shouldBe MaintenanceRunState.FAILED.wire
        run.errorCode shouldBe MaintenanceErrors.UNCLASSIFIED
        run.errorMessage shouldBe "SQLException"

        val after = state(table)
        after.snapshotId shouldBe before.snapshotId
        after.snapshots shouldBe before.snapshots
        after.files shouldContainExactlyInAnyOrder before.files
        after.revisions shouldBe before.revisions
        withClue("the live rows are those of the append") { after.rows shouldBe before.rows }

        port.real.opened.get() shouldBe 1
        port.real.closed.get() shouldBe 1
        withClue("the session's close and the worker's finally both close the run's one reservation") {
            h.reservations
                .single()
                .closes
                .get() shouldBe 2
        }
        h.m.leaseRows() shouldBe 0
    }

    private fun wideTable(name: String): MaintenanceTable =
        h.table(name, body(listOf(field(1, "k", "BIGINTEGER"), field(2, "s", "STRING"))))

    /** Appends [rows] as three unsorted files in one commit, measures the table, and answers its state before the run. */
    private fun appended(
        table: MaintenanceTable,
        rows: List<Record>,
    ): TableState {
        val t = h.load(table)
        val files =
            rows
                .withIndex()
                .groupBy({ it.index % INPUT_FILES }, { it.value })
                .values
                .map { it.shuffled(Random(SEED)) }
        files.forEach { withClue("non-vacuity: the input is out of order") { h.outOfOrder(t, it) shouldBeGreaterThan 0 } }
        h.append(table, *files.map { Fixture(it, sorted = false) }.toTypedArray())
        h.measure()
        return state(table).also { it.files shouldHaveSize INPUT_FILES }
    }

    /** What the catalog publishes for [table] now, read afresh from its current metadata. */
    private fun state(table: MaintenanceTable): TableState {
        val t = h.load(table)
        return TableState(
            snapshotId = t.currentSnapshot().snapshotId(),
            snapshots = t.snapshots().count(),
            files = h.files(table).map { it.location() },
            rows = multiset(h.rows(table)),
            revisions = h.m.revisions(table),
        )
    }

    /** The objects under [folder] (an `s3` URI) by key, with their sizes. */
    private fun objectsUnder(folder: String): Map<String, Long> {
        val prefix = folder.removePrefix("s3://${LakeDefinitionsHarness.BUCKET}/")
        return LakeMinio.client().use { client ->
            client
                .listObjectsV2 { it.bucket(LakeDefinitionsHarness.BUCKET).prefix(prefix) }
                .contents()
                .associate { it.key() to it.size() }
        }
    }

    /**
     * [ROWS] rows with distinct texts: keys three apart (so two of three values are gaps), every fifth row repeating its
     * predecessor's key, and one null key. A pair of equal keys has no defined order of its texts.
     */
    private fun wideRows(schema: Schema): List<Record> {
        val digits = Random(SEED)
        return (0 until ROWS).map { i ->
            val key = if (i % DUPLICATE_EVERY == DUPLICATE_EVERY - 1) i - 1 else i
            val text =
                java.lang.Long
                    .toUnsignedString(digits.nextLong())
                    .repeat(TEXT_REPEATS)
            record(schema, if (i == NULL_ROW) null else (key * KEY_STEP).toLong(), text)
        }
    }

    /** [AGGREGATE] over [rows], computed here from the generator's rows. */
    private fun aggregate(rows: List<Record>): List<String> {
        val keys = rows.mapNotNull { it.getField("k") as Long? }
        val texts = rows.map { it.getField("s") as String }
        return listOf(rows.size, keys.size, keys.toSet().size, keys.min(), keys.max(), texts.sumOf { it.length }, texts.toSet().size)
            .map(Any::toString)
    }

    private class TableState(
        val snapshotId: Long,
        val snapshots: Int,
        val files: List<String>,
        val rows: List<String>,
        val revisions: Int,
    )

    /** The tests' real DuckDB whose `COPY` completes, statistics consumed, and then fails with a synthetic exception. */
    private class FailsAfterCopy(
        val real: DuckDbTestScratch = DuckDbTestScratch(LakeDefinitionsHarness.BUCKET),
    ) : CompactionScratchPort {
        override fun open(
            reservation: AutoCloseable,
            deadline: Instant,
            outputScope: String,
        ): CompactionScratchSession {
            val session = real.open(reservation, deadline, outputScope)
            return object : CompactionScratchSession by session {
                override fun copy(
                    sql: String,
                    files: List<String>,
                    consume: (ResultSet) -> Unit,
                ): Long {
                    session.copy(sql, files, consume)
                    throw SQLException("injected after the copy")
                }
            }
        }
    }

    private companion object {
        const val COMPACTION = "compaction"
        const val ROWS = 900
        const val INPUT_FILES = 3
        const val SEED = 1272L
        const val TEXT_REPEATS = 100
        const val KEY_STEP = 3
        const val DUPLICATE_EVERY = 5
        const val NULL_ROW = 16
        const val AGGREGATE = "count(*), count(k), count(DISTINCT k), min(k), max(k), sum(length(s)), count(DISTINCT s)"
    }
}
