package co.datapipelines.web.config

import ch.qos.logback.classic.Logger
import co.datapipelines.lake.append.AppendScratchSession
import co.datapipelines.lake.delivery.LakeStagingStorage
import co.datapipelines.logcapture.SnapshotListAppender
import co.datapipelines.pipeline.LakeStatementExecution
import co.datapipelines.pipeline.PipelineErrorCodes.Lake
import co.datapipelines.staging.DuckDbStagingFactory
import co.datapipelines.staging.DuckDbStagingProperties
import co.datapipelines.staging.Staging
import co.datapipelines.staging.StagingEngineMemoryLimitException
import co.datapipelines.staging.StagingErrorCodes
import co.datapipelines.staging.StagingPreparation
import co.datapipelines.staging.StagingScratchLimitException
import co.datapipelines.staging.TrustedScratchDatabase
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.HexFormat
import java.util.Random
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * #1265 (design record 2026-12-11 R5, R6, §6, A9; round 2 T1, T2): the append writer's scratch port on REAL staging —
 * a [DuckDbStagingFactory] in a private directory, the delivery's author database opened, the writer opened through
 * [StagingPreparation.openTrustedSubScratch] — writing to a real local HTTPS object store ([HttpsLakeMinio]).
 *
 * The web module does not compile against Iceberg, so the `COPY` statements here are written out in exactly the form
 * `DuckDbParquetCopy.of` emits (FORMAT parquet, zstd level 3, the two byte targets, the file name pattern, FIELD_IDS,
 * RETURN_STATS); the builder's own statements run on this adapter in `ManagedLakeOrderedAppendE2eTest`.
 */
class TrustedAppendScratchTest {
    @TempDir
    lateinit var scratch: Path

    private val opened = mutableListOf<AutoCloseable>()

    @AfterEach
    fun closeAll() = opened.asReversed().forEach { runCatching { it.close() } }

    /**
     * Round 2 section A, the first proof: on a locked writer database opened through `openTrustedSubScratch` with
     * D-R2.1 (literal-name mode never set, read back `false`) and D-R2.2 (one secret), a folder `COPY` writes a new
     * folder over HTTPS; the same statement again is refused as "not empty" and leaves the folder's keys and bytes as
     * they were; the next ordinal writes.
     */
    @Test
    fun `first proof - a locked writer database writes a new folder over HTTPS, refuses it again, writes the next ordinal`() {
        val bucket = bucket()
        val preparation = delivery()
        val port = TrustedAppendScratch(HttpsLakeMinio.storage(bucket), STAGING_MEMORY, Clock.systemUTC())
        val db = track(preparation.openTrustedSubScratch(TrustedAppendScratch.WRITER_NAME, STAGING_MEMORY, 1, port.initializer(deadline())))
        val operation = UUID.randomUUID()
        db.withRoot { c ->
            c.exec("CREATE TABLE staged_append (p INTEGER, c1 BIGINT, c2 VARCHAR)")
            c.exec("INSERT INTO staged_append SELECT (i % 2)::INTEGER, i, 'v' || i FROM range(1000) t(i)")
            c.text("SELECT current_setting('s3_url_compatibility_mode')") shouldBe "false"
            c.text("SELECT string_agg(name, ',' ORDER BY name) FROM duckdb_secrets()") shouldBe "__aws_default,__aws_default_s3,dp_lake"
            c.text("SELECT current_setting('lock_configuration')") shouldBe "true"
            c.copiedRows(copySql(bucket, operation, 0)) shouldBe 500L
        }
        val before = objects(bucket, operation)
        before.keys.shouldHaveSize(1)
        val refused = shouldThrow<SQLException> { db.withRoot { c -> c.copiedRows(copySql(bucket, operation, 0)) } }
        refused.message.orEmpty() shouldContain "is not empty"
        objects(bucket, operation) shouldBe before
        db.withRoot { c -> c.copiedRows(copySql(bucket, operation, 1)) } shouldBe 500L
        objects(bucket, operation).keys.shouldHaveSize(2)
        readBack(bucket, operation, 0) shouldBe (0 until 1000 step 2).map { it.toLong() }
    }

    /**
     * Round 2 T1: a stand-in storage that adds a second secret after the lake's is refused at the open, on its own
     * message, before the factory locks the database; the read-back left out only the engine's two lazy defaults. No
     * message, cause or log line carries a secret statement or the store's secret.
     */
    @Test
    fun `T1 - a second secret is refused at the open on its own message and nothing carries a secret statement`() {
        val bucket = bucket()
        val preparation = delivery()
        val extra =
            LakeStagingStorage { connection, deadline, execution ->
                HttpsLakeMinio.storage(bucket).configure(connection, deadline, execution)
                connection.createStatement().use {
                    it.execute("CREATE SECRET dp_extra (TYPE s3, KEY_ID 'k', SECRET '${HttpsLakeMinio.secret}')")
                }
            }
        val failure =
            captured {
                shouldThrow<DatapipelinesException> {
                    TrustedAppendScratch(extra, STAGING_MEMORY, Clock.systemUTC()).open(preparation, deadline()).stageRows(2)
                }
            }
        failure.value.code shouldBe StagingErrorCodes.CREATION_FAILED
        failure.value.message shouldBe
            "Could not open the append writer: the append writer database holds a secret other than the lake's one."
        noSecretIn(failure)
        writerDirectories() shouldBe emptyList()
    }

    /**
     * Round 2 T2 (and G10's target): a stand-in storage that turns literal-name mode on is refused at the open on
     * D-R2.1's message, before the lock, and the child's files are removed; the delivery's author database stays usable.
     */
    @Test
    fun `T2 - literal-name mode set by the storage is refused before the lock and the child's files are removed`() {
        val bucket = bucket()
        val preparation = delivery()
        val literal =
            LakeStagingStorage { connection, deadline, execution ->
                HttpsLakeMinio.storage(bucket).configure(connection, deadline, execution)
                connection.createStatement().use { it.execute("SET s3_url_compatibility_mode = true") }
            }
        val failure =
            captured {
                shouldThrow<DatapipelinesException> {
                    TrustedAppendScratch(literal, STAGING_MEMORY, Clock.systemUTC()).open(preparation, deadline()).stageRows(2)
                }
            }
        failure.value.message shouldBe "Could not open the append writer: the append writer database has literal-name mode on."
        noSecretIn(failure)
        writerDirectories() shouldBe emptyList()
        authorAnswers() shouldBe 1L
    }

    /**
     * R5: one session per delivery, reused by its targets in turn: stage, copy, clear, then again with another staged
     * table, into two folders, on ONE writer database; its settings read back as the open locked them (512 MiB for the
     * shipped 1 GiB staging limit, one thread, insertion order, UTC, external access for the store, the lock).
     */
    @Test
    fun `one writer database serves every target of a delivery in turn, with its locked settings`() {
        val bucket = bucket()
        val session =
            TrustedAppendScratch(HttpsLakeMinio.storage(bucket), SHIPPED_STAGING_MEMORY, Clock.systemUTC()).open(delivery(), deadline())
        session.stageRows(ROWS)
        session.text(SETTINGS) shouldBe "512.0 MiB|1|true|UTC|true|true|false"
        val first = UUID.randomUUID()
        session.copiedRows(copySql(bucket, first, 0)) shouldBe ROWS / 2
        session.clear()
        writerDirectories() shouldHaveSize 1
        session.stageRows(ROWS * 2)
        val second = UUID.randomUUID()
        session.copiedRows(copySql(bucket, second, 1)) shouldBe ROWS
        session.clear()
        writerDirectories() shouldHaveSize 1
        readBack(bucket, first, 0) shouldBe (0 until ROWS.toInt() step 2).map { it.toLong() }
        readBack(bucket, second, 1) shouldBe (1 until ROWS.toInt() * 2 step 2).map { it.toLong() }
        session.close()
        writerDirectories() shouldBe emptyList()
    }

    /** B.4: past the delivery's deadline the clock is read first: any failure is authority lost, logged by shape only. */
    @Test
    fun `a COPY past the deadline is authority lost, the writer is discarded and never reused`() {
        val bucket = bucket()
        val clock = MutableClock(Instant.now())
        val deadline = clock.instant().plusSeconds(DEADLINE_SECONDS)
        val session = TrustedAppendScratch(HttpsLakeMinio.storage(bucket), STAGING_MEMORY, clock).open(delivery(), deadline)
        session.stageRows(ROWS)
        clock.now = deadline
        val failure = captured { shouldThrow<DatapipelinesException> { session.copiedRows(copySql(bucket, UUID.randomUUID(), 0)) } }
        failure.value.code shouldBe Lake.APPEND_AUTHORITY_LOST
        failure.value.message shouldBe "The append lease or admitted deadline is no longer valid."
        failure.logs.any { it.contains("event=lake.append.writer_deadline") && it.contains("cause=SQLTimeoutException") } shouldBe true
        noSecretIn(failure)
        writerDirectories() shouldBe emptyList()
        shouldThrow<IllegalStateException> { session.stageRows(1) }.message shouldBe
            "the delivery's append writer failed or closed and is not reused"
        session.clear()
    }

    /** B.4: the combined parent + writer disk over the delivery's reservation is staging's scratch limit, unchanged. */
    @Test
    fun `a stage that takes the delivery past its reservation is the scratch limit and discards the writer`() {
        val writer = TrustedAppendScratch(HttpsLakeMinio.storage(bucket()), STAGING_MEMORY, Clock.systemUTC())
        val session = writer.open(delivery(reservationBytes = SMALL_RESERVATION), deadline())
        val random = Random(WIDE_SEED) // incompressible values: a repeated text compresses below any reservation
        val failure =
            shouldThrow<StagingScratchLimitException> {
                session.stage(WIDE_TABLE) { sink -> repeat(WIDE_ROWS) { sink(0, listOf(it.toLong(), randomHex(random))) } }
            }
        failure.code shouldBe StagingErrorCodes.SCRATCH_LIMIT_EXCEEDED
        writerDirectories() shouldBe emptyList()
    }

    /**
     * B.4: the appender's automatic-checkpoint wrapper is an allocation failure only when its reason is a block
     * allocation failure (G7's target); an engine allocation failure is staging's own; any other reason passes as it is.
     */
    @Test
    fun `allocation failures at stage map to the writer's memory limit - the autocheckpoint wrapper only with a block allocation`() {
        val checkpoint =
            "Failed to append: Transaction COMMIT succeeded and is durable, but the autocheckpoint failed. " +
                "Out of Memory Error: could not allocate block of size 256.0 KiB (31.9 MiB/32.0 MiB used)"
        val mapped = failingStage(SQLException(checkpoint))
        mapped.shouldBeInstanceOf<StagingEngineMemoryLimitException>()
        mapped.memoryLimitBytes shouldBe STAGING_MEMORY
        mapped.engineReading shouldBe "31.9 MiB/32.0 MiB"
        val engine = failingStage(SQLException("Out of Memory Error: could not allocate block of size 256.0 KiB (31.9 MiB/32.0 MiB used)"))
        engine.shouldBeInstanceOf<StagingEngineMemoryLimitException>()
        val other =
            SQLException(
                "Failed to append: Transaction COMMIT succeeded and is durable, but the autocheckpoint failed. IO Error: disk full",
            )
        failingStage(other) shouldBeSameInstanceAs other
        TrustedAppendScratch.checkpointAllocation(SQLException("Appender error, table staged_append message: $checkpoint")) shouldBe true
        TrustedAppendScratch.checkpointAllocation(other) shouldBe false
    }

    /** Security: without the CA the store is refused at the first COPY; nothing is written and the writer is discarded. */
    @Test
    fun `the system trust store alone refuses the store's certificate - no object, writer discarded`() {
        val bucket = bucket()
        val session =
            TrustedAppendScratch(HttpsLakeMinio.plainStorage(bucket), STAGING_MEMORY, Clock.systemUTC()).open(delivery(), deadline())
        session.stageRows(ROWS)
        val operation = UUID.randomUUID()
        val failure = captured { shouldThrow<SQLException> { session.copiedRows(copySql(bucket, operation, 0)) } }
        noSecretIn(failure)
        objects(bucket, operation) shouldBe emptyMap()
        writerDirectories() shouldBe emptyList()
    }

    enum class ActiveCall { STAGE, COPY }

    @ParameterizedTest
    @EnumSource(ActiveCall::class)
    fun `close returns while the writer is active and teardown waits for the last body`(call: ActiveCall) {
        val delivery = trackedDelivery()
        val session = track(delivery.writer(HttpsLakeMinio.storage(delivery.bucket)))
        if (call == ActiveCall.COPY) session.stageRows(2)
        withBlockedWriter(
            work = { pause ->
                when (call) {
                    ActiveCall.STAGE -> {
                        session.stage(TWO_COLUMNS) { sink ->
                            sink(0, listOf(1L, "one"))
                            pause()
                        }
                    }

                    ActiveCall.COPY -> {
                        session.copy(copySql(bucket = delivery.bucket, operation = UUID.randomUUID(), ordinal = 0)) {
                            it.next() shouldBe true
                            pause()
                        }
                    }
                }
            },
            whileBlocked = {
                assertTimeoutPreemptively(CLOSE_TIMEOUT) {
                    delivery.parent.close()
                    session.close()
                    assertWriterClosed(session)
                }
                delivery.assertRetained()
            },
        ).message shouldBe WRITER_UNAVAILABLE
        delivery.assertReleased()
        session.close()
        delivery.parent.close()
        delivery.assertReleased()
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `close during lazy open discards the late writer without feeding it`(closeParent: Boolean) {
        val delivery = trackedDelivery()
        val fed = AtomicInteger()
        lateinit var session: AppendScratchSession
        val failure =
            withBlockedWriter(
                work = { pause ->
                    val storage = HttpsLakeMinio.storage(delivery.bucket)
                    val blockedStorage =
                        LakeStagingStorage { connection, deadline, statements ->
                            pause()
                            storage.configure(connection, deadline, statements)
                        }
                    session = track(delivery.writer(blockedStorage))
                    session.stage(TWO_COLUMNS) { fed.incrementAndGet() }
                },
                whileBlocked = {
                    assertTimeoutPreemptively(CLOSE_TIMEOUT) {
                        if (closeParent) delivery.parent.close()
                        session.close()
                        assertWriterClosed(session)
                    }
                    delivery.assertRetained()
                },
            )
        fed.get() shouldBe 0
        Files.exists(delivery.child) shouldBe false
        if (!closeParent) {
            failure.message shouldBe WRITER_UNAVAILABLE
            authorAnswers() shouldBe 1L
            delivery.factory.budget.reservedBytes shouldBe RESERVATION
            delivery.released.get() shouldBe 0
            delivery.parent.close()
        }
        delivery.assertReleased()
    }

    enum class FailedCall { STAGE, COPY, CLEAR, LATE_OPEN }

    @Test
    fun `an interrupted clear discards the staged database and refuses reuse`() {
        val delivery = trackedDelivery()
        val session = track(delivery.writer(HttpsLakeMinio.storage(delivery.bucket)))
        session.stageRows(1)
        Thread.currentThread().interrupt()
        try {
            shouldThrow<InterruptedException> { session.clear() }
        } finally {
            Thread.interrupted()
        }
        Files.exists(delivery.child) shouldBe false
        assertWriterClosed(session)
        delivery.factory.budget.reservedBytes shouldBe RESERVATION
        delivery.parent.close()
        delivery.assertReleased()
    }

    @ParameterizedTest
    @EnumSource(FailedCall::class)
    fun `teardown failure is suppressed on the caller's failure`(call: FailedCall) {
        val primary = SQLException("primary failure")
        val teardown = IllegalStateException("teardown boom")
        val preparation = mockk<StagingPreparation>()
        val db = mockk<TrustedScratchDatabase>()
        val session =
            TrustedAppendScratch(LakeStagingStorage { _, _, _ -> }, STAGING_MEMORY, Clock.systemUTC())
                .open(preparation, deadline())
        every { db.close() } throws teardown
        every { preparation.openTrustedSubScratch(any(), any(), any(), any()) } answers {
            if (call == FailedCall.LATE_OPEN) session.close()
            db
        }
        DriverManager.getConnection("jdbc:duckdb:").use { connection ->
            every { db.withRoot<Unit>(any()) } answers { firstArg<(Connection) -> Unit>()(connection) }
            val raised =
                when (call) {
                    FailedCall.STAGE -> {
                        shouldThrow<SQLException> { session.stage(TWO_COLUMNS) { throw primary } }
                    }

                    FailedCall.COPY -> {
                        session.stageRows(1)
                        shouldThrow<SQLException> { session.copy("SELECT 1") { throw primary } }
                    }

                    FailedCall.CLEAR -> {
                        session.stageRows(1)
                        every { db.withRoot<Unit>(any()) } throws primary
                        shouldThrow<SQLException> { session.clear() }
                    }

                    FailedCall.LATE_OPEN -> {
                        shouldThrow<IllegalStateException> { session.stageRows(1) }
                    }
                }
            if (call == FailedCall.LATE_OPEN) {
                raised.message shouldBe WRITER_UNAVAILABLE
                verify(exactly = 0) { db.withRoot<Unit>(any()) }
            } else {
                raised shouldBeSameInstanceAs primary
            }
            raised.suppressed.toList() shouldBe listOf(teardown)
            session.clear()
            session.close()
            verify(exactly = 1) { db.close() }
        }
    }

    // ------------------------------------------------------------------ fixtures

    private fun withBlockedWriter(
        work: (() -> Unit) -> Unit,
        whileBlocked: () -> Unit,
    ): IllegalStateException {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val task =
            FutureTask {
                shouldThrow<IllegalStateException> {
                    work {
                        entered.countDown()
                        check(release.await(WORKER_TIMEOUT, TimeUnit.SECONDS)) { "the test never released the writer" }
                    }
                }
            }
        val worker = thread(isDaemon = true, name = "append-scratch-test") { task.run() }
        try {
            entered.await(WORKER_TIMEOUT, TimeUnit.SECONDS) shouldBe true
            whileBlocked()
        } finally {
            release.countDown()
            worker.join(TimeUnit.SECONDS.toMillis(WORKER_TIMEOUT))
        }
        return task.get(WORKER_TIMEOUT, TimeUnit.SECONDS)
    }

    private fun assertWriterClosed(session: AppendScratchSession) {
        shouldThrow<IllegalStateException> { session.stageRows(1) }.message shouldBe WRITER_UNAVAILABLE
        shouldThrow<IllegalStateException> { session.copy("SELECT 1") { error("closed writer ran COPY") } }.message shouldBe
            WRITER_UNAVAILABLE
        session.clear()
    }

    private fun trackedDelivery(): TrackedDelivery {
        val directory = scratch.resolve("staging")
        val factory = factory(directory, STAGING_MEMORY, RESERVATION)
        val preparation = track(factory.prepareDelivery(UUID.randomUUID(), RESERVATION))
        val released = AtomicInteger()
        preparation.afterRelease { released.incrementAndGet() }
        return TrackedDelivery(directory, factory, preparation, track(preparation.open()), released, bucket())
    }

    private class TrackedDelivery(
        directory: Path,
        val factory: DuckDbStagingFactory,
        private val preparation: StagingPreparation,
        val parent: Staging,
        val released: AtomicInteger,
        val bucket: String,
    ) {
        private val id = preparation.executionId
        private val parentDb = directory.resolve("exec_$id.duckdb")
        private val parentSpill = directory.resolve("exec_$id.tmp")
        private val marker = directory.resolve("dp-marker_$id")
        val child: Path = parentSpill.resolve(TrustedAppendScratch.WRITER_NAME)

        fun writer(storage: LakeStagingStorage): AppendScratchSession =
            TrustedAppendScratch(storage, STAGING_MEMORY, Clock.systemUTC())
                .open(preparation, Instant.now().plusSeconds(DEADLINE_SECONDS))

        fun assertRetained() {
            Files.exists(parentDb) shouldBe true
            Files.exists(marker) shouldBe true
            Files.exists(child.resolve("writer.duckdb")) shouldBe true
            factory.budget.reservedBytes shouldBe RESERVATION
            released.get() shouldBe 0
        }

        fun assertReleased() {
            val paths = listOf(parentDb, parentDb.resolveSibling("${parentDb.fileName}.wal"), parentSpill, marker)
            paths.none { Files.exists(it) } shouldBe true
            factory.budget.reservedBytes shouldBe 0L
            released.get() shouldBe 1
        }
    }

    /** A stage whose feed throws [failure] after one row; the judged failure the session raised. */
    private fun failingStage(failure: SQLException): Throwable {
        val session = TrustedAppendScratch(HttpsLakeMinio.storage(bucket()), STAGING_MEMORY, Clock.systemUTC()).open(delivery(), deadline())
        val raised =
            runCatching {
                session.stage(TWO_COLUMNS) { sink ->
                    sink(0, listOf(1L, "a"))
                    throw failure
                }
            }.exceptionOrNull()
        writerDirectories() shouldBe emptyList()
        return requireNotNull(raised)
    }

    private fun AppendScratchSession.stageRows(rows: Long) =
        stage(TWO_COLUMNS) { sink -> (0 until rows).forEach { sink((it % 2).toInt(), listOf(it, "v$it")) } }

    private fun AppendScratchSession.copiedRows(sql: String): Long {
        var rows = 0L
        copy(sql) { rs -> while (rs.next()) rows += rs.getLong("count") }
        return rows
    }

    private fun AppendScratchSession.text(sql: String): String {
        var text = ""
        copy(sql) { rs -> if (rs.next()) text = rs.getString(1) }
        return text
    }

    /** Every `append_writer` directory under the staging root (the writer's own subtree inside its delivery's). */
    private fun writerDirectories(): List<Path> =
        Files.walk(scratch).use { paths -> paths.filter { it.fileName?.toString() == TrustedAppendScratch.WRITER_NAME }.toList() }

    /** The delivery's author database still answers a query after its writer's open failed. */
    private fun authorAnswers(): Long =
        runBlocking {
            opened.filterIsInstance<Staging>().single().withConnection { c ->
                c.createStatement().use { st -> st.executeQuery("SELECT 1").use { rs -> rs.next().let { rs.getLong(1) } } }
            }
        }

    private class Failure<T : Throwable>(
        val value: T,
        val logs: List<String>,
    )

    /** Runs [block] with every `co.datapipelines` log line captured. */
    private fun <T : Throwable> captured(block: () -> T): Failure<T> {
        val logger = LoggerFactory.getLogger("co.datapipelines") as Logger
        val appender = SnapshotListAppender()
        logger.addAppender(appender)
        try {
            val value = block()
            return Failure(value, appender.events().map { it.formattedMessage + (it.throwableProxy?.message ?: "") })
        } finally {
            logger.detachAppender(appender)
        }
    }

    /** No message in the failure's chain and no captured log line carries a secret statement or the store's secret. */
    private fun noSecretIn(failure: Failure<*>) {
        val texts = generateSequence(failure.value as Throwable?) { it.cause }.mapNotNull { it.message }.toList() + failure.logs
        texts.forEach { text ->
            withClue(text) {
                text shouldNotContain HttpsLakeMinio.secret
                text.uppercase() shouldNotContain "CREATE SECRET"
                text.uppercase() shouldNotContain "CREATE OR REPLACE SECRET"
            }
        }
    }

    /** A clock the test moves. */
    private class MutableClock(
        var now: Instant,
    ) : Clock() {
        override fun instant(): Instant = now

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this
    }

    private fun delivery(
        memoryLimitBytes: Long = STAGING_MEMORY,
        reservationBytes: Long = RESERVATION,
    ): StagingPreparation {
        val preparation = preparation(memoryLimitBytes, reservationBytes)
        track(preparation.open())
        return preparation
    }

    private fun preparation(
        memoryLimitBytes: Long,
        reservationBytes: Long,
    ): StagingPreparation =
        track(factory(scratch.resolve("staging"), memoryLimitBytes, reservationBytes).prepareDelivery(UUID.randomUUID(), reservationBytes))

    private fun factory(
        directory: Path,
        memoryLimitBytes: Long,
        reservationBytes: Long,
    ): DuckDbStagingFactory =
        DuckDbStagingFactory(
            DuckDbStagingProperties(
                scratchDir = directory,
                memoryLimitBytes = memoryLimitBytes,
                expansionFactor = 4,
                scratchCapacityBytes = 8 * reservationBytes,
                threads = 1,
            ),
        )

    private fun <T : AutoCloseable> track(resource: T): T = resource.also { opened += it }

    private fun bucket(): String = "dp1265-${UUID.randomUUID().toString().take(8)}".also(HttpsLakeMinio::createBucket)

    private fun deadline(): Instant = Instant.now().plusSeconds(DEADLINE_SECONDS)

    /** The writer's statement as `DuckDbParquetCopy.of` renders it for a two-column schema (class KDoc). */
    private fun copySql(
        bucket: String,
        operation: UUID,
        ordinal: Int,
    ): String {
        val stem = "$operation-$ordinal"
        return "COPY (SELECT c1 AS \"k\", c2 AS \"s\" FROM staged_append WHERE p = $ordinal) TO 's3://$bucket/lake/ns/t/data/$stem' " +
            "(FORMAT parquet, COMPRESSION zstd, COMPRESSION_LEVEL 3, ROW_GROUP_SIZE_BYTES '1048576B', FILE_SIZE_BYTES '67108864B', " +
            "FILENAME_PATTERN '$stem-{i}', FIELD_IDS {'k': 1, 's': 2}, RETURN_STATS true)"
    }

    /** An independent reader: a plain in-memory DuckDB over the same store, listing keys with their size and hash. */
    private fun objects(
        bucket: String,
        operation: UUID,
    ): Map<String, String> =
        reader(bucket) { c ->
            c.createStatement().use { st ->
                val blobs = "SELECT filename, size, md5(content) FROM read_blob('s3://$bucket/lake/ns/t/data/$operation-*/*')"
                st.executeQuery(blobs).use { rs ->
                    buildMap { while (rs.next()) put(rs.getString(1), "${rs.getLong(2)}:${rs.getString(3)}") }
                }
            }
        }

    private fun readBack(
        bucket: String,
        operation: UUID,
        ordinal: Int,
    ): List<Long> =
        reader(bucket) { c ->
            c.createStatement().use { st ->
                st.executeQuery("SELECT k FROM read_parquet('s3://$bucket/lake/ns/t/data/$operation-$ordinal/*.parquet')").use { rs ->
                    buildList { while (rs.next()) add(rs.getLong(1)) }
                }
            }
        }

    private fun <T> reader(
        bucket: String,
        read: (Connection) -> T,
    ): T =
        DriverManager.getConnection("jdbc:duckdb:").use { c ->
            HttpsLakeMinio.storage(bucket).configure(c, deadline(), LakeStatementExecution.DIRECT)
            read(c)
        }

    private fun Connection.exec(sql: String) {
        createStatement().use { it.execute(sql) }
    }

    private fun randomHex(random: Random): String = HexFormat.of().formatHex(ByteArray(WIDTH / 2).also(random::nextBytes))

    private fun Connection.text(sql: String): String? =
        createStatement().use { st -> st.executeQuery(sql).use { if (it.next()) it.getString(1) else null } }

    private fun Connection.copiedRows(sql: String): Long =
        createStatement().use { st ->
            st.executeQuery(sql).use { rs -> generateSequence { if (rs.next()) rs.getLong("count") else null }.sum() }
        }

    private companion object {
        const val MIB = 1L shl 20
        const val STAGING_MEMORY = 64 * MIB
        const val RESERVATION = 256 * MIB
        const val DEADLINE_SECONDS = 300L
        const val SHIPPED_STAGING_MEMORY = 1024 * MIB
        const val SMALL_RESERVATION = 8 * MIB
        const val ROWS = 1000L
        const val WIDE_ROWS = 400_000
        const val WIDE_SEED = 1265L
        const val WIDTH = 64
        const val WORKER_TIMEOUT = 30L
        const val WRITER_UNAVAILABLE = "the delivery's append writer failed or closed and is not reused"
        val CLOSE_TIMEOUT: Duration = Duration.ofSeconds(5)
        const val TWO_COLUMNS = "CREATE TABLE staged_append (p INTEGER, c1 BIGINT, c2 VARCHAR)"
        const val WIDE_TABLE = TWO_COLUMNS
        const val SETTINGS =
            "SELECT concat_ws('|', current_setting('memory_limit'), current_setting('threads'), " +
                "current_setting('preserve_insertion_order'), current_setting('TimeZone'), current_setting('enable_external_access'), " +
                "current_setting('lock_configuration'), current_setting('s3_url_compatibility_mode'))"
    }
}
