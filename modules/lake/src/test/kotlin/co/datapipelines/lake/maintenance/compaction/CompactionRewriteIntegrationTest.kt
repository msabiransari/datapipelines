package co.datapipelines.lake.maintenance.compaction

import co.datapipelines.lake.LakeMinio
import co.datapipelines.lake.definitions.LakeDefinitionFixtures.body
import co.datapipelines.lake.definitions.LakeDefinitionFixtures.field
import co.datapipelines.lake.definitions.LakeDefinitionFixtures.partition
import co.datapipelines.lake.definitions.LakeDefinitionsHarness
import co.datapipelines.lake.maintenance.MaintenanceOutcome
import co.datapipelines.lake.maintenance.MaintenanceRunState
import co.datapipelines.lake.maintenance.compaction.CompactionHarness.Companion.MIB
import co.datapipelines.lake.maintenance.compaction.CompactionHarness.Companion.multiset
import co.datapipelines.lake.maintenance.compaction.CompactionHarness.Companion.record
import co.datapipelines.lake.maintenance.compaction.CompactionHarness.Fixture
import co.datapipelines.lake.parquet.DuckDbParquetCopy
import co.datapipelines.lake.parquet.ParquetFooterChunks
import co.datapipelines.lake.parquet.ReturnedParquetHarness.Companion.PROFILE
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.apache.iceberg.DataOperations
import org.apache.iceberg.FileFormat
import org.apache.iceberg.FileMetadata
import org.apache.iceberg.PartitionKey
import org.apache.iceberg.data.InternalRecordWrapper
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.nio.ByteBuffer
import java.sql.SQLException
import java.time.LocalDate
import java.time.LocalTime
import java.time.OffsetDateTime
import java.util.Random
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * #969 B, the rewrite over Postgres and MinIO (C1, C2, C5–C10; #971 C11; #1264 B.3): real managed tables, real Parquet
 * written by Iceberg's writer, a real maintenance run through 957's worker with 959's measurement before it, rewritten
 * by DuckDB `COPY` (four threads, insertion order preserved) with metrics from `RETURN_STATS`. The oracle is Iceberg's
 * reader and `SortOrderComparators`, never the writer; footers are read from the bytes (A.3). C3 and C4 (earlier
 * schemas and specs) are [CompactionEvolutionIntegrationTest].
 */
class CompactionRewriteIntegrationTest {
    private val h = CompactionHarness()

    @BeforeEach
    fun clean() = h.reset()

    @AfterEach
    fun close() = h.close()

    @Test
    fun `C1 - every admitted type, nulls, signed zeros, NaN, UTF-16-disagreeing strings and old timestamps survive bit for bit`() {
        val table = h.table("c1", ALL_TYPES)
        val schema = h.load(table).schema()
        val rows = allTypeRows(schema)
        h.append(table, Fixture(rows.take(4), sorted = false), Fixture(rows.drop(4), sorted = false))
        val before = multiset(h.rows(table))
        h.measure()

        val parts = h.run(table, listOf(h.part()))

        parts.getValue("compaction")["outcome"].asText() shouldBe MaintenanceOutcome.DONE.wire
        multiset(h.rows(table)) shouldBe before
        h.files(table).map { it.sortOrderId() }.toSet() shouldBe setOf(h.load(table).sortOrder().orderId())
        val t = h.load(table)
        h.files(table).forEach { file -> footerFollowsA3(t, file) }
    }

    @Test
    fun `C2 - an unsorted-stamped full-size file is rewritten in order, stamped, and the table converges`() {
        h.profile("maintenance.target_file_bytes" to "${16 * MIB}", "maintenance.max_bytes_rewritten_per_run" to "${64 * MIB}")
        val table = h.table("c2", KEYED)
        h.append(table, Fixture(keyedRows(h.load(table).schema(), Random(2), FULL_FILE_ROWS), sorted = false))
        val before = multiset(h.rows(table))
        h.measure()

        h.run(table, listOf(h.part())).getValue("compaction")["outcome"].asText() shouldBe MaintenanceOutcome.DONE.wire

        val t = h.load(table)
        val files = h.files(table)
        files.forEach { file ->
            file.sortOrderId() shouldBe t.sortOrder().orderId()
            h.outOfOrder(t, h.fileRows(t, file)) shouldBe 0
        }
        multiset(h.rows(table)) shouldBe before
        // Convergence (M12): measured again, nothing is due; a further run commits nothing.
        val snapshot = t.currentSnapshot().snapshotId()
        h.measure()
        h.run(table, listOf(h.part())).getValue("compaction")["outcome"].asText() shouldBe MaintenanceOutcome.NOTHING_TO_DO.wire
        h.load(table).currentSnapshot().snapshotId() shouldBe snapshot
    }

    /**
     * #971 (design record 2026-12-11 R1, A2), the positional clause against the real `read_parquet` map and projection:
     * schema order `(id, approx)`, sort `(approx, id)`, so the floating key is the statement's column 2 and the
     * tie-breaker's nested `#2` must name it too. Several unsorted input files hold NULL, both infinities, finite values,
     * NaN and zeros alternating `+0.0`, `-0.0` by ascending id; a rewrite that ranks the zeros equal orders them by id
     * and puts a `+0.0` first.
     */
    @Test
    fun `C11 - an approximate DECIMAL sort key - rewritten in Iceberg's order, -0_0 before +0_0, every bit kept, converges`() {
        val table = h.table("c11", FLOATING)
        val schema = h.load(table).schema()
        val rows = floatingRows(schema)
        val shuffled = rows.shuffled(Random(11))
        h.append(table, *shuffled.chunked(FLOATING_ROWS / 3 + 1).map { Fixture(it, sorted = false) }.toTypedArray())
        h.files(table).size shouldBeGreaterThanOrEqual 3
        val before = multiset(h.rows(table))
        h.measure()

        h.run(table, listOf(h.part())).getValue("compaction")["outcome"].asText() shouldBe MaintenanceOutcome.DONE.wire

        val t = h.load(table)
        val outputs = h.files(table).map { file -> file.also { it.sortOrderId() shouldBe t.sortOrder().orderId() } }
        val read = outputs.map { h.fileRows(t, it) }
        println("(C11) ${outputs.size} output files of ${read.map { it.size }} rows")
        read.forEach { h.outOfOrder(t, it) shouldBe 0 }
        SortOrderFirstColumn(t).overlapsInside(read) shouldBe 0
        val fileBits = read.map { file -> file.map { (it.getField("approx") as Double?)?.let(java.lang.Double::doubleToRawLongBits) } }
        withClue("non-vacuity: some output file holds both zeros") {
            fileBits.count { NEGATIVE_ZERO in it && 0L in it } shouldBeGreaterThanOrEqual 1
        }
        fileBits.filter { NEGATIVE_ZERO in it && 0L in it }.forEach { bits ->
            withClue("every -0.0 strictly before every +0.0") { bits.lastIndexOf(NEGATIVE_ZERO) shouldBeLessThan bits.indexOf(0L) }
        }
        multiset(h.rows(table)) shouldBe before
        val all = h.rows(table).map { it.getField("approx") as Double? }
        val bits = all.filterNotNull().map(java.lang.Double::doubleToRawLongBits)
        Triple(bits.count { it == NEGATIVE_ZERO }, bits.count { it == 0L }, all.count { it != null && it.isNaN() }) shouldBe
            Triple(FLOATING_ROWS / 8, FLOATING_ROWS / 8, FLOATING_ROWS / 8)

        val snapshot = t.currentSnapshot().snapshotId()
        h.measure()
        h.run(table, listOf(h.part())).getValue("compaction")["outcome"].asText() shouldBe MaintenanceOutcome.NOTHING_TO_DO.wire
        h.load(table).currentSnapshot().snapshotId() shouldBe snapshot
    }

    @Test
    fun `C5 - nullable duplicate two-column keys, one partition over two groups - every file in order, ranges disjoint inside a group`() {
        h.profile("maintenance.target_file_bytes" to "${16 * MIB}", "maintenance.max_bytes_rewritten_per_run" to "${32 * MIB}")
        val table = h.table("c5", TWO_KEYS)
        val schema = h.load(table).schema()
        val random = Random(5)
        h.append(table, *Array(4) { Fixture(twoKeyRows(schema, random, GROUP_FILE_ROWS), sorted = false) })
        val before = multiset(h.rows(table))

        val groups =
            (1..2).map {
                h.measure()
                h.run(table, listOf(h.part())).getValue("compaction")["outcome"].asText() shouldBe MaintenanceOutcome.DONE.wire
                h.load(table).currentSnapshot()
            }

        val t = h.load(table)
        val first = SortOrderFirstColumn(t)
        groups.forEach { snapshot ->
            snapshot.operation() shouldBe DataOperations.REPLACE
            val earlier = h.files(table, snapshot.parentId()).map { it.location() }.toSet()
            val outputs = h.files(table, snapshot.snapshotId()).filter { it.location() !in earlier }.map { h.fileRows(t, it) }
            outputs.size shouldBeGreaterThanOrEqual 2
            outputs.forEach { h.outOfOrder(t, it) shouldBe 0 }
            first.overlapsInside(outputs) shouldBe 0
        }
        multiset(h.rows(table)) shouldBe before
    }

    @Test
    fun `C6 - a group's outputs are at the target but for at most one, and none of them is a candidate afterwards`() {
        h.profile("maintenance.target_file_bytes" to "${16 * MIB}", "maintenance.max_bytes_rewritten_per_run" to "${64 * MIB}")
        val table = h.table("c6", KEYED)
        val schema = h.load(table).schema()
        val random = Random(6)
        h.append(
            table,
            Fixture(keyedRows(schema, random, BIG_FILE_ROWS), sorted = false),
            Fixture(keyedRows(schema, random, BIG_FILE_ROWS), sorted = false),
        )
        h.measure()

        h.run(table, listOf(h.part())).getValue("compaction")["outcome"].asText() shouldBe MaintenanceOutcome.DONE.wire

        val outputs = h.files(table)
        println("(C6) outputs ${outputs.map { it.fileSizeInBytes() }}")
        outputs.size shouldBeGreaterThanOrEqual 3
        outputs.count { it.fileSizeInBytes() < SMALL_BELOW } shouldBeLessThanOrEqual 1
        val snapshot = h.load(table).currentSnapshot().snapshotId()
        h.measure()
        h.run(table, listOf(h.part())).getValue("compaction")["outcome"].asText() shouldBe MaintenanceOutcome.NOTHING_TO_DO.wire
        h.load(table).currentSnapshot().snapshotId() shouldBe snapshot
    }

    @Test
    fun `C7 - one replace snapshot per group, time travel and tags unchanged, replaced files still readable`() {
        val table = h.table("c7", KEYED)
        val schema = h.load(table).schema()
        val random = Random(7)
        val fileA = h.append(table, Fixture(keyedRows(schema, random, SMALL_ROWS), sorted = false)).single()
        val s1 = h.load(table).currentSnapshot().snapshotId()
        h.change(table) { it.manageSnapshots().createTag("before", s1).commit() }
        val fileB = h.append(table, Fixture(keyedRows(schema, random, SMALL_ROWS), sorted = false)).single()
        val s2 = h.load(table).currentSnapshot().snapshotId()
        val at1 = multiset(h.rows(table, s1))
        val at2 = multiset(h.rows(table, s2))
        val snapshots = h.load(table).snapshots().count()
        h.measure()

        h.run(table, listOf(h.part())).getValue("compaction")["outcome"].asText() shouldBe MaintenanceOutcome.DONE.wire

        val t = h.load(table)
        t.snapshots().count() shouldBe snapshots + 1
        t.currentSnapshot().operation() shouldBe DataOperations.REPLACE
        t.currentSnapshot().parentId() shouldBe s2
        multiset(h.rows(table, s1)) shouldBe at1
        multiset(h.rows(table, s2)) shouldBe at2
        multiset(h.rows(table)) shouldBe at2
        t.refs().getValue("before").snapshotId() shouldBe s1
        listOf(fileA, fileB).forEach { t.io().newInputFile(it.location()).exists() shouldBe true }
    }

    @Test
    fun `C8 - an append committed after the plan and before the commit - the rewrite commits, every row present once`() {
        val table = h.table("c8", KEYED)
        val schema = h.load(table).schema()
        val random = Random(8)
        h.append(
            table,
            Fixture(keyedRows(schema, random, SMALL_ROWS), sorted = false),
            Fixture(keyedRows(schema, random, SMALL_ROWS), sorted = false),
        )
        val between = keyedRows(schema, random, SMALL_ROWS)
        val expected = multiset(h.rows(table) + between)
        h.measure()
        var appended = false
        val port =
            DuckDbTestScratch(LakeDefinitionsHarness.BUCKET, before = {
                if (!appended) {
                    appended = true
                    h.append(table, Fixture(between, sorted = true))
                }
            })

        h.run(table, listOf(h.part(port))).getValue("compaction")["outcome"].asText() shouldBe MaintenanceOutcome.DONE.wire

        appended shouldBe true
        h.load(table).currentSnapshot().operation() shouldBe DataOperations.REPLACE
        multiset(h.rows(table)) shouldBe expected
    }

    @Test
    fun `C9 - a reader that loses a non-empty file's statistics - the group is abandoned, nothing committed, the run failed`() {
        val table = h.table("c9", KEYED)
        val schema = h.load(table).schema()
        val random = Random(9)
        h.append(
            table,
            Fixture(keyedRows(schema, random, SMALL_ROWS), sorted = false),
            Fixture(keyedRows(schema, random, SMALL_ROWS), sorted = false),
        )
        val snapshot = h.load(table).currentSnapshot().snapshotId()
        h.measure()

        val hidden = CopyOnWriteArrayList<Long>()
        val port =
            DuckDbTestScratch(LakeDefinitionsHarness.BUCKET, rows = { CompactionHarness.dropFirstRow(it) { count -> hidden += count } })

        val parts = h.run(table, listOf(h.part(port)))

        withClue("the hidden file statistics were a non-empty file's") { hidden.single() shouldBeGreaterThan 0L }
        parts.getValue("compaction")["outcome"].asText() shouldBe MaintenanceOutcome.FAILED.wire
        h.lastRun(table).state shouldBe MaintenanceRunState.FAILED.wire
        h.failures
            .single()
            .message
            .orEmpty() shouldContain "rows where its inputs hold"
        h.load(table).currentSnapshot().snapshotId() shouldBe snapshot
    }

    @Test
    fun `C10 - a table with a delete file - the part fails naming the table, nothing rewritten`() {
        val table = h.table("c10", KEYED)
        h.append(table, Fixture(keyedRows(h.load(table).schema(), Random(10), SMALL_ROWS), sorted = false))
        h.change(table) { t ->
            val deletes =
                FileMetadata
                    .deleteFileBuilder(t.spec())
                    .ofPositionDeletes()
                    .withPath("${t.location()}/data/c10-test-deletes.parquet")
                    .withFormat(FileFormat.PARQUET)
                    .withFileSizeInBytes(DELETE_BYTES)
                    .withRecordCount(1)
                    .build()
            t.newRowDelta().addDeletes(deletes).commit()
        }
        val snapshot = h.load(table).currentSnapshot().snapshotId()
        h.measure()

        val parts = h.run(table, listOf(h.part()))

        parts.getValue("compaction")["outcome"].asText() shouldBe MaintenanceOutcome.FAILED.wire
        h.lastRun(table).state shouldBe MaintenanceRunState.FAILED.wire
        h.failures
            .single()
            .message
            .orEmpty() shouldContain table.id.toString()
        h.load(table).currentSnapshot().snapshotId() shouldBe snapshot
        h.files(table) shouldHaveSize 1
    }

    /**
     * #1264 B.3 (a), design record 2026-12-11 A4: every admitted (type, Iceberg partition function) pair (33) through a real run.
     * Each partition's rows sit in two unsorted files; every output keeps its inputs' partition, every row read back by
     * Iceberg's Parquet reader belongs to that partition (Iceberg's `PartitionKey`), the table's multiset is unchanged,
     * and DuckDB's `iceberg_scan` (signed zeros and NaN counted for the approximate type) agrees.
     */
    @Test
    fun `B3a - all 33 admitted partition functions rewrite inside their partition, read back by Iceberg and iceberg_scan`() {
        val pairs = CompactionTypeFixtures.partitionPairs()
        pairs.size shouldBe ADMITTED_PAIRS
        val passed =
            pairs.withIndex().count { (n, pair) ->
                h.reset()
                withClue("${pair.first.label} ${pair.second}") { partitionCase(n, pair.first, pair.second) }
                true
            }
        passed shouldBe ADMITTED_PAIRS
    }

    private fun partitionCase(
        n: Int,
        case: CompactionTypeFixtures.TypeCase,
        partitioning: String,
    ) {
        val table = h.table("p$n", case.partitionBody(partitioning))
        val t0 = h.load(table)
        val rows = List(PARTITION_ROWS) { i -> record(t0.schema(), i.toLong(), case.pool.getOrNull(i % (case.pool.size + 1))) }
        val byPartition = rows.groupBy { t0.spec().partitionToPath(partitionKey(t0, it)) }
        val fixtures = byPartition.values.flatMap { group -> group.chunked((group.size + 1) / 2).map { Fixture(it, sorted = false) } }
        h.append(table, *fixtures.toTypedArray())
        val before = multiset(h.rows(table))
        h.measure()

        runDone(table, DuckDbTestScratch(LakeDefinitionsHarness.BUCKET))

        val t = h.load(table)
        val outputs = h.files(table)
        outputs.map { t.spec().partitionToPath(it.partition()) }.toSet() shouldBe byPartition.keys
        outputs.forEach { file ->
            val path = t.specs().getValue(file.specId()).partitionToPath(file.partition())
            h.fileRows(t, file).forEach { row -> t.spec().partitionToPath(partitionKey(t, row)) shouldBe path }
            footerFollowsA3(t, file)
        }
        multiset(h.rows(table)) shouldBe before
        icebergScanAgrees(table, rows)
    }

    /**
     * #1264 B.3 (b): the ten sort types (#971's approximate DECIMAL included) under four threads with insertion order
     * preserved (the test scratch's default), 64 KiB row groups and a 16 MiB target: several row groups per file, two
     * or more files, every file in Iceberg's order and the files' first-column ranges disjoint.
     */
    @Test
    fun `B3b - each of the 10 sort types at four threads - ordered inside and across files, footers per A3`() {
        CompactionTypeFixtures.SORT_TYPES.size shouldBe SORT_TYPE_COUNT
        CompactionTypeFixtures.SORT_TYPES.forEachIndexed { n, case ->
            h.reset()
            withClue(case.label) { sortCase(n, case) }
        }
    }

    private fun sortCase(
        n: Int,
        case: CompactionTypeFixtures.TypeCase,
    ) {
        h.profile(
            "maintenance.target_file_bytes" to "${16 * MIB}",
            "maintenance.max_bytes_rewritten_per_run" to "${64 * MIB}",
            "write.row_group_bytes" to "${64 * KIB}",
        )
        val table = h.table("s$n", case.sortBody())
        val schema = h.load(table).schema()
        val random = Random((SORT_SEED + n).toLong())
        val rows =
            List(SORT_ROWS) {
                record(schema, CompactionTypeFixtures.valueOrNull(case, random), CompactionHarness.noise(random, PAD_BYTES))
            }
        h.append(table, *rows.chunked(SORT_ROWS / SORT_INPUTS + 1).map { Fixture(it, sorted = false) }.toTypedArray())
        val before = multiset(h.rows(table))
        h.measure()
        val port = DuckDbTestScratch(LakeDefinitionsHarness.BUCKET)

        runDone(table, port)

        port.statements.single() shouldContain "ROW_GROUP_SIZE_BYTES '${64 * KIB}B', FILE_SIZE_BYTES '${16 * MIB}B'"
        val t = h.load(table)
        val outputs = h.files(table)
        val read = outputs.map { h.fileRows(t, it) }
        println("(B3b ${case.label}) ${outputs.size} files of ${read.map { it.size }} rows")
        outputs.size shouldBeGreaterThanOrEqual 2
        read.forEach { h.outOfOrder(t, it) shouldBe 0 }
        SortOrderFirstColumn(t).overlapsInside(read) shouldBe 0
        outputs.forEach { file ->
            withClue("several row groups per file") { h.footer(t, file).row_groups.size shouldBeGreaterThanOrEqual 2 }
            footerFollowsA3(t, file)
        }
        multiset(h.rows(table)) shouldBe before
    }

    @Test
    fun `T3 - a literal star in the input key does not include a neighboring object during compaction`() {
        val definition =
            body(
                listOf(field(1, "id", "BIGINTEGER"), field(2, "v", "STRING")),
                partition = listOf(partition(2, "identity")),
                sort = listOf(1),
            )
        val table = h.table("star_key", definition)
        val schema = h.load(table).schema()
        val rows = listOf(record(schema, 3L, "a*"), record(schema, 1L, "a*"), record(schema, 2L, "a*"))
        val inputs = h.append(table, Fixture(rows.take(2), sorted = false), Fixture(rows.drop(2), sorted = false))
        val bucket = LakeDefinitionsHarness.BUCKET
        val source = inputs.first().location().removePrefix("s3://$bucket/")
        source shouldContain "/v=a*/"
        val decoy = source.replace("*", "b")
        LakeMinio.client().use { client ->
            client.copyObject {
                it
                    .sourceBucket(bucket)
                    .sourceKey(source)
                    .destinationBucket(bucket)
                    .destinationKey(decoy)
            }
        }
        val decoyBefore = bytes(decoy)
        val snapshot = h.load(table).currentSnapshot().snapshotId()
        h.measure()

        runDone(table, DuckDbTestScratch(bucket))

        (h.load(table).currentSnapshot().snapshotId() != snapshot) shouldBe true
        multiset(h.rows(table)) shouldBe multiset(rows)
        bytes(decoy) shouldBe decoyBefore
    }

    @Test
    fun `T4 - COPY refuses a used output folder without altering it and writes the next folder`() {
        val managed = h.table("repeat_folder", KEYED)
        val schema = h.load(managed).schema()
        val inputs = h.append(managed, Fixture(keyedRows(schema, Random(43), SMALL_ROWS), sorted = false))
        val table = h.load(managed)
        val pinned = PinnedTable(table, table.currentSnapshot().snapshotId(), inputs, 0)
        val statement = CompactionStatement.of(schema, table.sortOrder())
        val run = UUID.randomUUID()
        val scope = DuckDbParquetCopy.outputScope(table.location(), run)
        val scratch = DuckDbTestScratch(LakeDefinitionsHarness.BUCKET)
        scratch.open(TestReservation(PROFILE.targetFileBytes), h.clock.instant(), scope).use { session ->
            val rewriter = CompactionRewriter {}

            fun rewrite(ordinal: Long) = rewriter.write(pinned, inputs, statement, session, PROFILE, run, ordinal)
            val first = rewrite(0)
            first.rows shouldBe SMALL_ROWS.toLong()
            val prefix = "${scope}0/".removePrefix("s3://${LakeDefinitionsHarness.BUCKET}/")
            val before = folderBytes(prefix)
            before.size shouldBe first.outputs.size

            val refusal = shouldThrow<SQLException> { rewrite(0) }

            refusal.message.orEmpty() shouldContain "is not empty"
            folderBytes(prefix) shouldBe before
            rewrite(1).rows shouldBe first.rows
            folderBytes(prefix) shouldBe before
        }
    }

    private fun bytes(key: String): List<Byte> =
        LakeMinio.client().use { client ->
            client.getObjectAsBytes { it.bucket(LakeDefinitionsHarness.BUCKET).key(key) }.asByteArray().toList()
        }

    private fun folderBytes(prefix: String): Map<String, List<Byte>> =
        LakeMinio.client().use { client ->
            client
                .listObjectsV2 { it.bucket(LakeDefinitionsHarness.BUCKET).prefix(prefix) }
                .contents()
                .associate { it.key() to bytes(it.key()) }
        }

    @Test
    fun `D7 - a stored 16 MiB row group is written at the 8 MiB ceiling, the file target unchanged, and reads back`() {
        h.profile(
            "maintenance.target_file_bytes" to "${16 * MIB}",
            "maintenance.max_bytes_rewritten_per_run" to "${64 * MIB}",
            "write.row_group_bytes" to "${16 * MIB}",
        )
        val table = h.table("d7", KEYED)
        val schema = h.load(table).schema()
        val random = Random(17)
        h.append(
            table,
            Fixture(keyedRows(schema, random, SMALL_ROWS), sorted = false),
            Fixture(keyedRows(schema, random, SMALL_ROWS), sorted = false),
        )
        val before = multiset(h.rows(table))
        h.measure()
        val port = DuckDbTestScratch(LakeDefinitionsHarness.BUCKET)

        runDone(table, port)

        port.statements.single() shouldContain "ROW_GROUP_SIZE_BYTES '8388608B', FILE_SIZE_BYTES '${16 * MIB}B'"
        multiset(h.rows(table)) shouldBe before
        val t = h.load(table)
        h.files(table).forEach { footerFollowsA3(t, it) }
    }

    /** One run of [table]'s compaction through [port] that must end `done`; a failure shows the part's captured throw. */
    private fun runDone(
        table: co.datapipelines.lake.maintenance.MaintenanceTable,
        port: DuckDbTestScratch,
    ) {
        val outcome = h.run(table, listOf(h.part(port))).getValue("compaction")["outcome"].asText()
        withClue("the part's failures: ${h.failures.map { it.toString() }}") { outcome shouldBe MaintenanceOutcome.DONE.wire }
    }

    /** A.3 on a compacted file: the schema's field ids applied, zstd everywhere, filters by the encoding rule. */
    private fun footerFollowsA3(
        t: org.apache.iceberg.Table,
        file: org.apache.iceberg.DataFile,
    ) {
        val chunks = h.chunks(t, file)
        println("(A3) ${file.location().substringAfterLast('/')}: $chunks")
        chunks.map { it.column to it.fieldId }.toSet() shouldBe
            t
                .schema()
                .columns()
                .map { it.name() to it.fieldId() }
                .toSet()
        chunks.map { it.codec }.toSet() shouldBe setOf("ZSTD")
        ParquetFooterChunks.violations(chunks).shouldBeEmpty()
    }

    private fun partitionKey(
        t: org.apache.iceberg.Table,
        row: org.apache.iceberg.data.Record,
    ): PartitionKey = PartitionKey(t.spec(), t.schema()).apply { partition(InternalRecordWrapper(t.schema().asStruct()).wrap(row)) }

    /** DuckDB's `iceberg_scan` sees [rows]' count, non-null count and, for a floating column, its sign bits and NaNs. */
    private fun icebergScanAgrees(
        table: co.datapipelines.lake.maintenance.MaintenanceTable,
        rows: List<org.apache.iceberg.data.Record>,
    ) {
        val values = rows.map { it.getField("v") }
        val floating = values.any { it is Double }
        val special = ", count(*) FILTER (WHERE signbit(v)), count(*) FILTER (WHERE isnan(v))"
        val projection = "count(*), count(v)" + if (floating) special else ""
        val doubles = values.filterIsInstance<Double>()
        val expected =
            listOf(rows.size.toString(), values.count { it != null }.toString()) +
                if (floating) {
                    listOf(doubles.count { java.lang.Double.doubleToRawLongBits(it) < 0 }, doubles.count { it.isNaN() }).map(Int::toString)
                } else {
                    emptyList()
                }
        h.icebergScan(table, projection) shouldBe expected
    }

    private companion object {
        const val ADMITTED_PAIRS = 33
        const val PARTITION_ROWS = 40
        const val SORT_TYPE_COUNT = 10
        const val SORT_ROWS = 18_000
        const val SORT_INPUTS = 3
        const val SORT_SEED = 300
        const val KIB = 1024L
        const val FULL_FILE_ROWS = 13_000
        const val BIG_FILE_ROWS = 20_000
        const val GROUP_FILE_ROWS = 11_000
        const val SMALL_ROWS = 300
        const val PAD_BYTES = 1024
        const val DELETE_BYTES = 100L
        const val BIG_SCALE = 6
        const val KEY_SPACE = 40
        const val NULL_ONE_IN = 20
        val SMALL_BELOW = 12 * MIB

        /** Strings whose UTF-8 (code point) and UTF-16 orders disagree: U+FF61 sorts before U+1F600 by code point only. */
        val DISAGREEING = listOf("｡", "😀", "a", "Z", "é", "")

        /** Every type a definition admits; sorted by the string `k` and the timestamp `ts`. */
        val ALL_TYPES: String =
            body(
                listOf(
                    field(1, "k", "STRING"),
                    field(2, "flag", "BOOLEAN"),
                    field(3, "i", "INTEGER"),
                    field(4, "l", "BIGINTEGER"),
                    field(5, "d", "DECIMAL"),
                    field(6, "n", "DECIMAL", "precision" to 12, "scale" to 2),
                    field(7, "big", "BIGDECIMAL", "precision" to 30, "scale" to 6),
                    field(8, "bin", "BINARY"),
                    field(9, "day", "DATE"),
                    field(10, "at", "TIME"),
                    field(11, "ts", "TIMESTAMP"),
                ),
                sort = listOf(1, 11),
            )

        const val FLOATING_ROWS = 96
        val NEGATIVE_ZERO = java.lang.Double.doubleToRawLongBits(-0.0)

        /** #971: schema order id, approx; sorted by the approximate `DECIMAL` approx, then id. */
        val FLOATING: String =
            body(listOf(field(1, "id", "BIGINTEGER", "required" to true), field(2, "approx", "DECIMAL")), sort = listOf(2, 1))

        /** One of each eight values in turn by id: `+0.0`, `-0.0`, NULL, `-inf`, `+inf`, NaN, a negative, a positive. */
        fun floatingRows(schema: org.apache.iceberg.Schema) =
            List(FLOATING_ROWS) { i ->
                val approx =
                    when (i % 8) {
                        0 -> 0.0
                        1 -> -0.0
                        2 -> null
                        3 -> Double.NEGATIVE_INFINITY
                        4 -> Double.POSITIVE_INFINITY
                        5 -> Double.NaN
                        6 -> -1.5 - i
                        else -> 1.5 + i
                    }
                record(schema, i.toLong(), approx)
            }

        /** A string key and incompressible padding (sizes are the padding's). */
        val KEYED: String = body(listOf(field(1, "k", "STRING"), field(2, "pad", "BINARY")))

        /** Two nullable sort columns with duplicates, one identity partition (one value: one partition). */
        val TWO_KEYS: String =
            body(
                listOf(field(1, "k1", "INTEGER"), field(2, "k2", "STRING"), field(3, "region", "STRING"), field(4, "pad", "BINARY")),
                partition = listOf(mapOf("field_id" to 3, "transform" to "identity")),
                sort = listOf(1, 2),
            )

        fun allTypeRows(schema: org.apache.iceberg.Schema) =
            listOf(
                listOf(DISAGREEING[0], true, Int.MIN_VALUE, Long.MAX_VALUE, -0.0, "-9999999999.99", "-123456789012345678901234.123456"),
                listOf(DISAGREEING[1], false, Int.MAX_VALUE, Long.MIN_VALUE, 0.0, "0.01", "0.000001"),
                listOf(DISAGREEING[2], true, 0, 0L, Double.NaN, "12.30", "999999999999999999999999.999999"),
                listOf(null, null, null, null, null, null, null),
                listOf(DISAGREEING[3], false, -1, 1L, Double.NEGATIVE_INFINITY, "1.00", "-0.000001"),
                listOf(DISAGREEING[4], true, 7, -7L, Double.MIN_VALUE, "-0.01", "1.5"),
                listOf(DISAGREEING[5], true, 1, 2L, 1.5, "3.14", "2.718281"),
            ).mapIndexed { index, v ->
                val nulls = v[0] == null
                record(
                    schema,
                    v[0],
                    v[1],
                    v[2],
                    v[3],
                    v[4],
                    (v[5] as String?)?.let(::BigDecimal),
                    (v[6] as String?)?.let { BigDecimal(it).setScale(BIG_SCALE) },
                    if (nulls) null else ByteBuffer.wrap(byteArrayOf(0, -1, index.toByte(), Byte.MAX_VALUE)),
                    if (nulls) null else LocalDate.of(1969, 12, 31).plusDays(index * 400L - 1200L),
                    if (nulls) null else LocalTime.of(23, 59, 59, 999_999_000).minusSeconds(index * 3_600L),
                    if (nulls) {
                        null
                    } else {
                        OffsetDateTime.parse("1969-12-31T23:59:59.999999Z").plusSeconds(index * 86_400L * 700 - 86_400L * 2000)
                    },
                )
            }

        fun keyedRows(
            schema: org.apache.iceberg.Schema,
            random: Random,
            count: Int,
        ) = List(count) {
            record(schema, DISAGREEING[random.nextInt(DISAGREEING.size)] + random.nextInt(), CompactionHarness.noise(random, PAD_BYTES))
        }

        fun twoKeyRows(
            schema: org.apache.iceberg.Schema,
            random: Random,
            count: Int,
        ) = List(count) {
            record(
                schema,
                if (random.nextInt(NULL_ONE_IN) == 0) null else random.nextInt(KEY_SPACE),
                if (random.nextInt(NULL_ONE_IN) == 0) null else DISAGREEING[random.nextInt(DISAGREEING.size)],
                "eu",
                CompactionHarness.noise(random, PAD_BYTES),
            )
        }
    }
}
