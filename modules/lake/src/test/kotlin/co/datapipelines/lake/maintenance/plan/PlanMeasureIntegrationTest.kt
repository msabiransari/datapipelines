package co.datapipelines.lake.maintenance.plan

import co.datapipelines.lake.LakeTestDb
import co.datapipelines.lake.maintenance.MaintenanceTable
import co.datapipelines.lake.maintenance.compaction.CompactionCandidateRule
import co.datapipelines.lake.maintenance.compaction.CompactionTables
import co.datapipelines.lake.maintenance.plan.MaintenancePartNames.COMPACTION
import co.datapipelines.lake.maintenance.plan.PlanHarness.FileSpec
import co.datapipelines.lake.profiles.LakeProfile
import co.datapipelines.lake.profiles.LakeProfileDocument
import co.datapipelines.lake.profiles.LakeProfileFixtures
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.apache.iceberg.DataFile
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * #959 A, measuring over Postgres and MinIO: N1 (every stored figure), N2 (pages, M4), N2a (a failing table does not
 * hold the front), and the reader's FileIO refusing deletes (Security).
 *
 * #1016: when a sorted table built from large ordered appends is a compaction candidate under the one rule the
 * measurement and the part share (brief 969 D2), and when it is not: in order and too few small files in every
 * partition is never a candidate; enough of them in ONE partition of one spec is; a file not stamped with the table's
 * sort order is, whatever its size. Overlapping sort ranges across deliveries are not a reason.
 */
class PlanMeasureIntegrationTest {
    private val h = PlanHarness()

    @BeforeEach
    fun clean() = h.reset()

    @AfterEach
    fun close() = h.close()

    /** target 16 MiB, ratio 0.75 (small < 12 MiB), at least 3 small files, cap 32 MiB. */
    private val n1Profile =
        LakeProfileFixtures.document(
            "maintenance.target_file_bytes" to "${16 * MIB}",
            "maintenance.max_bytes_rewritten_per_run" to "${32 * MIB}",
            "maintenance.compact_min_small_files" to "3",
        )

    /** #1016: the seeded `production` thresholds with a window open all day, so that nothing is held back. */
    private val seededAllDay = LakeProfileFixtures.document("maintenance.window" to "\"$WHOLE_DAY\"")

    /**
     * #1016: the profile #997's read harness made its tables due with, as a whole document: the largest target the
     * product admits (512 MiB), a minimum of two small files, the seeded ratio and the smallest cap the save rule
     * admits for that target (twice it). A file is small below 384 MiB under it.
     */
    private val exampleChanges =
        arrayOf(
            "maintenance.window" to "\"$WHOLE_DAY\"",
            "maintenance.target_file_bytes" to "$EXAMPLE_TARGET_BYTES",
            "maintenance.compact_min_small_files" to "$MIN_SMALL_FILES",
            "maintenance.compact_small_file_ratio" to "$SEEDED_RATIO",
            CAP to "$EXAMPLE_CAP_BYTES",
        )

    private val exampleProfile = LakeProfileFixtures.document(*exampleChanges)

    /** #1016: [exampleProfile] with only its cap lowered by one byte: below twice the target, so refused at save. */
    private val capOneByteLower = LakeProfileFixtures.document(*exampleChanges, CAP to "${EXAMPLE_CAP_BYTES - 1}")

    @Test
    fun `N1 - every stored figure equals the expected value, candidate bytes count each candidate once`() {
        h.editProfile("production", n1Profile)
        val table = h.table("figures")
        h.append(
            table,
            // day 1: three small sorted files, one small UNSORTED file, one full-size sorted file → a candidate partition
            FileSpec(DAY_1, 1 * MIB),
            FileSpec(DAY_1, 2 * MIB),
            FileSpec(DAY_1, 3 * MIB),
            FileSpec(DAY_1, 4 * MIB, sorted = false),
            FileSpec(DAY_1, 16 * MIB),
            // day 2: one small sorted file (not a candidate partition), an unsorted file within the cap, one over it
            FileSpec(DAY_2, 1 * MIB),
            FileSpec(DAY_2, 20 * MIB, sorted = false),
            FileSpec(DAY_2, 40 * MIB, sorted = false),
        )
        h.delete(table, DAY_1, DELETE_BYTES)

        h.pass(h.planner())

        val row = h.measurement(table).shouldNotBeNull()
        row.errorCode.shouldBeNull()
        val figures = row.figures.shouldNotBeNull()
        figures.snapshotId shouldNotBe null
        figures.dataFiles shouldBe 8
        figures.deleteFileCount shouldBe 1
        figures.currentBytes shouldBe 87 * MIB + DELETE_BYTES
        figures.currentRows shouldBe 8 * PlanHarness.RECORDS
        figures.manifests shouldBe 2
        figures.unsortedFiles shouldBe 3
        figures.smallFiles shouldBe 4
        figures.unsortedOverCap shouldBe 1
        // 1 + 2 + 3 + 4 (small, in the candidate partition; the 4 MiB one is also unsorted: once) + 20 (unsorted, fits)
        figures.candidateBytes shouldBe 30 * MIB
        row.figuresProfileId shouldBe h.profileId("production")
        row.figuresProfileUpdatedAt shouldBe h.profileUpdatedAt("production")
        row.attemptProfileId shouldBe h.profileId("production")
    }

    @Test
    fun `N1 - a table with no snapshot is measured with every figure NULL, never zero`() {
        val table = h.table("empty")

        h.pass(h.planner())

        val row = h.measurement(table).shouldNotBeNull()
        row.measuredAt.shouldNotBeNull()
        row.figures shouldBe TableFigures.NO_SNAPSHOT
        val read = h.figures.figures(table.id).shouldNotBeNull()
        read.currentBytes.shouldBeNull()
        read.smallFiles.shouldBeNull()
        read.candidateBytes.shouldBeNull()
        read.growthPerWeek.shouldBeNull()
    }

    @Test
    fun `the reader's FileIO refuses deletes - the planner can delete nothing`() {
        val table = h.table("nodelete")
        val location =
            LakeTestDb.jdbc.queryForObject(
                "SELECT metadata_location FROM iceberg_tables WHERE table_namespace = ? AND table_name = ?",
                String::class.java,
                table.namespace,
                table.name,
            )
        val io =
            h.m.defs.catalogs
                .metadataFileIo()

        shouldThrowAny { io.deleteFile(location) }

        io.newInputFile(location).exists() shouldBe true
    }

    @Test
    fun `N2 - every table is attempted within the ceiling of tables over page passes, oldest attempt first`() {
        val tables = (1..5).map { h.table("t$it") }
        // Postgres orders a uuid by its bytes: the hex text's order, not java.util.UUID's signed compareTo
        val ids = tables.map { it.id }.sortedBy { it.toString() }
        val planner = h.planner(pageSize = 2)

        repeat(3) { h.pass(planner) }

        // ⌈5 ÷ 2⌉ = 3 passes attempt every table: never attempted first (by id), then the oldest attempt
        h.control.metadataReads shouldContainExactly listOf(ids[0], ids[1], ids[2], ids[3], ids[4], ids[0])
        tables.forEach { h.measurement(it).shouldNotBeNull() }

        h.pass(planner)
        h.control.metadataReads.drop(6) shouldContainExactly listOf(ids[1], ids[2])

        // a reassignment moves the table to the front ONCE
        val moved = tables.single { it.id == ids[4] }
        h.assign(moved, "development")
        h.pass(planner)
        h.control.metadataReads.drop(8) shouldContainExactly listOf(ids[4], ids[3])
        h.pass(planner)
        h.control.metadataReads.drop(10) shouldContainExactly listOf(ids[0], ids[1])
    }

    @Test
    fun `N2a - a failing table is attempted once under its new profile, then only in its ordinary turn`() {
        val a = h.table("a")
        val b = h.table("b")
        val c = h.table("c")
        // A on its own profile (development), five small files in one partition: compaction work under it
        h.assign(a, "development")
        h.append(a, *Array(5) { FileSpec(DAY_1, 1 * MIB) })
        val planner = h.planner(pageSize = 1)
        repeat(3) { h.pass(planner) }
        val seeded = h.control.metadataReads.toList()
        seeded.toSet() shouldBe setOf(a.id, b.id, c.id)
        h
            .decide()
            .getValue(a.id)
            .let { COMPACTION in it.due || COMPACTION in it.held } shouldBe true
        val oldestFirst = seeded // the ordinary order from here: the oldest attempt first

        h.editProfile(
            "development",
            LakeProfileFixtures.document(
                "maintenance.window" to "\"00:00-00:00\"",
                "maintenance.cleanup_interval_hours" to "48",
            ),
        )
        h.control.fail(a.id)
        val sequence = mutableListOf<UUID>()
        repeat(4) {
            val before = h.control.metadataReads.size
            h.pass(planner)
            sequence += h.control.metadataReads.drop(before)
            val answer = h.decide().getValue(a.id)
            (COMPACTION in answer.due || COMPACTION in answer.held) shouldBe false
        }

        // A once (under the new profile), then the other two in their turn, and A again only in its ordinary turn
        val others = oldestFirst.filter { it != a.id }
        sequence shouldContainExactly listOf(a.id) + others + listOf(a.id)
        val row = h.measurement(a).shouldNotBeNull()
        row.errorCode shouldBe "unclassified" // the scripted IllegalStateException is not a catalogued failure
        row.attemptProfileUpdatedAt shouldBe h.profileUpdatedAt("development")
        row.figuresProfileUpdatedAt shouldNotBe h.profileUpdatedAt("development")
    }

    @Test
    fun `#1016 - two sorted 64 MiB files in one partition are not due as seeded, and are due under a 512 MiB target`() {
        h.editProfile("production", seededAllDay)
        val table = h.table("ordered")
        h.append(table, FileSpec(DAY_1, FILE_BYTES))
        h.append(table, FileSpec(DAY_1, FILE_BYTES))
        val planner = h.planner(registered = setOf(COMPACTION))

        // Seeded: 64 MiB is not below the 48 MiB cutoff, so the partition holds no small file and no candidate
        val seeded = plan(planner, table)
        assertNothingToCompact(seeded)
        val snapshotId = seeded.figures.snapshotId.shouldNotBeNull()

        // The example is one whole valid document; with one byte less cap the same document is refused, before any save
        val example = LakeProfileDocument.parse(exampleProfile)
        val refused = shouldThrow<DatapipelinesException> { LakeProfileDocument.parse(capOneByteLower) }
        refused.code shouldBe PipelineErrorCodes.Lake.PROFILE_INVALID
        refused.details shouldBe mapOf("path" to CAP, "reason" to "below_twice_target")

        // Measured again under the example, with no new append: both files are small, in one candidate partition
        h.editProfile("production", exampleProfile)
        val measured = plan(planner, table)
        measured.row.errorCode.shouldBeNull()
        measured.row.figuresProfileId shouldBe h.profileId("production")
        measured.row.figuresProfileUpdatedAt shouldBe h.profileUpdatedAt("production")
        measured.figures.snapshotId shouldBe snapshotId
        measured.figures.manifests shouldBe 2
        measured.figures.dataFiles shouldBe 2
        measured.figures.unsortedFiles shouldBe 0
        measured.figures.smallFiles shouldBe MIN_SMALL_FILES
        measured.figures.candidateBytes shouldBe 2 * FILE_BYTES
        measured.due.held shouldBe emptyMap()
        measured.due.due shouldBe setOf(COMPACTION)
        measured.queued shouldBe true

        // The worker's rule over the same two manifest entries selects both; their byte sum is the stored figure
        val selection = workerSelection(table, example)
        selection.snapshotId shouldBe snapshotId
        selection.candidates.map { it.fileSizeInBytes() } shouldContainExactly listOf(FILE_BYTES, FILE_BYTES)
        selection.candidates.sumOf { it.fileSizeInBytes() } shouldBe measured.figures.candidateBytes
    }

    @Test
    fun `#1016 - one sorted 64 MiB file in each of two partitions is not due - the minimum counts one partition`() {
        h.editProfile("production", exampleProfile)
        val table = h.table("per-day")
        h.append(table, FileSpec(DAY_1, FILE_BYTES))
        h.append(table, FileSpec(DAY_2, FILE_BYTES))

        assertNothingToCompact(plan(h.planner(registered = setOf(COMPACTION)), table))
    }

    @Test
    fun `#1016 - a 64 MiB file beside one of exactly the cutoff is not due - a file is small strictly below it`() {
        h.editProfile("production", exampleProfile)
        val table = h.table("at-cutoff")
        h.append(table, FileSpec(DAY_1, FILE_BYTES))
        h.append(table, FileSpec(DAY_1, EXAMPLE_CUTOFF_BYTES))

        assertNothingToCompact(plan(h.planner(registered = setOf(COMPACTION)), table))
    }

    @Test
    fun `#1016 - one 64 MiB file not stamped with the table's sort order is due as seeded, whatever its size`() {
        h.editProfile("production", seededAllDay)
        val table = h.table("unstamped")
        h.append(table, FileSpec(DAY_1, FILE_BYTES, sorted = false))

        val planned = plan(h.planner(registered = setOf(COMPACTION)), table)
        planned.row.errorCode.shouldBeNull()
        planned.figures.manifests shouldBe 1
        planned.figures.dataFiles shouldBe 1
        planned.figures.unsortedFiles shouldBe 1
        planned.figures.smallFiles shouldBe 0
        planned.figures.candidateBytes shouldBe FILE_BYTES
        planned.due.held shouldBe emptyMap()
        planned.due.due shouldBe setOf(COMPACTION)
        planned.queued shouldBe true
    }

    /** One pass's outcome for a table: the row it stored, the decision taken from it, and whether a task is queued. */
    private class Planned(
        val row: StoredMeasurement,
        val due: TableDue,
        val queued: Boolean,
    ) {
        val figures: TableFigures get() = requireNotNull(row.figures)
    }

    /** The worker's selection among a table's current manifest entries, and the snapshot it was taken from. */
    private data class Selection(
        val snapshotId: Long,
        val candidates: List<DataFile>,
    )

    /** One pass of [planner] (only compaction registered), then the stored measurement, the decision and the queue. */
    private fun plan(
        planner: MaintenancePlanner,
        table: MaintenanceTable,
    ): Planned {
        h.queue.queued.isEmpty() shouldBe true // an empty queue per case: nothing an earlier case left behind
        h.pass(planner)
        return Planned(
            h.measurement(table).shouldNotBeNull(),
            h.decide(registered = setOf(COMPACTION)).getValue(table.id),
            h.queue.queued.containsKey(table.id.toString()),
        )
    }

    /** A measured table of two in-order files with no compaction candidate: nothing due, nothing held, no task. */
    private fun assertNothingToCompact(planned: Planned) {
        planned.row.errorCode.shouldBeNull()
        planned.figures.snapshotId.shouldNotBeNull()
        planned.figures.manifests shouldBe 2
        planned.figures.dataFiles shouldBe 2
        planned.figures.unsortedFiles shouldBe 0
        planned.figures.smallFiles shouldBe 0
        planned.figures.candidateBytes shouldBe 0
        planned.due.held shouldBe emptyMap()
        planned.due.due shouldBe emptySet()
        planned.queued shouldBe false
    }

    /**
     * What the worker's shared [CompactionCandidateRule] selects among the table's current manifest entries under
     * [profile], read as the compaction part reads them (pinned at the current snapshot, no lease; brief 969 D2).
     */
    private fun workerSelection(
        table: MaintenanceTable,
        profile: LakeProfile,
    ): Selection =
        h.m.defs.catalogs.metadataFileIo().use { io ->
            val pinned = requireNotNull(CompactionTables(h.named, h.m.defs.properties.name).pinned(table, io))
            val specs = pinned.table.specs()

            fun partition(file: DataFile): String =
                CompactionCandidateRule.partitionKey(file.specId(), specs.getValue(file.specId()).partitionToPath(file.partition()))

            val sortOrderId =
                pinned.table
                    .sortOrder()
                    .takeIf { !it.isUnsorted }
                    ?.orderId()
            Selection(
                pinned.snapshotId,
                CompactionCandidateRule(profile, sortOrderId)
                    .candidates(pinned.files, ::partition, DataFile::fileSizeInBytes, DataFile::sortOrderId),
            )
        }

    companion object {
        const val MIB = 1_048_576L
        const val DAY_1 = "2026-11-01"
        const val DAY_2 = "2026-11-02"
        const val DELETE_BYTES = 50L

        /** #1016: a large ordered append's file (64 MiB), the seeded target: not small under the seeded thresholds. */
        const val FILE_BYTES = 64 * MIB
        const val MIN_SMALL_FILES = 2
        const val SEEDED_RATIO = "0.75"

        /** #1016: the example's target (512 MiB), its strict cutoff (three quarters of it) and the least cap it admits. */
        const val EXAMPLE_TARGET_BYTES = 536_870_912L
        const val EXAMPLE_CUTOFF_BYTES = 402_653_184L
        const val EXAMPLE_CAP_BYTES = 1_073_741_824L
        const val WHOLE_DAY = "00:00-00:00"
        private const val CAP = "maintenance.max_bytes_rewritten_per_run"
    }
}
