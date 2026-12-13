package co.datapipelines.staging

import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * C16 (brief 969): the trusted scratch database ([StagingPreparation.openTrusted], staging.md §8.5) on real DuckDB.
 * (a)'s object-store read is `ManagedLakeCompactionE2eTest`'s; here external access is proven by a local Parquet
 * read the author database of the same factory refuses.
 */
class TrustedScratchDatabaseTest {
    @TempDir
    lateinit var scratch: Path

    @TempDir
    lateinit var outside: Path

    @Test
    fun `C16 a opened from a preparation - spill beside the file, the reservation, the memory limit, locked, external access on`() {
        val factory = duckFactory(scratch)
        val parquet = outside.resolve("probe.parquet")
        val id = UUID.randomUUID()
        factory.prepareDelivery(id, RESERVATION).openTrusted(TrustedStagingInitializer.NONE).use { db ->
            db.withRoot { c ->
                // External access on: the engine writes and reads a file outside its scratch directory.
                c.exec("COPY (SELECT 7 AS v) TO '$parquet' (FORMAT parquet)")
                c.text("SELECT v FROM read_parquet('$parquet')") shouldBe "7"
                c.text("SELECT current_setting('temp_directory')") shouldBe DuckDbStagingFiles(scratch, id).tempDir.toString()
                c.text("SELECT current_setting('max_temp_directory_size')") shouldBe "64.0 MiB"
                c.text("SELECT current_setting('memory_limit')") shouldBe "256.0 MiB"
                c.text("SELECT current_setting('lock_configuration')") shouldBe "true"
                c.text("SELECT current_setting('enable_external_access')") shouldBe "true"
                shouldThrow<SQLException> { c.exec("SET threads = 1") }.message shouldContain "locked"
            }
        }
        // The author database of the same factory is unchanged: external access off, read back, the read refused.
        val author = factory.open()
        try {
            author.scalarText("SELECT current_setting('enable_external_access')") shouldBe "false"
            author.scalarText("SELECT current_setting('lock_configuration')") shouldBe "true"
            shouldThrow<SQLException> { author.scalarText("SELECT v FROM read_parquet('$parquet')") }
        } finally {
            author.close()
        }
        factory.budget.reservedBytes shouldBe 0L
    }

    @Test
    fun `C16 b a preparation opens once - open after openTrusted and the reverse are refused`() {
        val factory = duckFactory(scratch)
        val first = factory.prepareDelivery(UUID.randomUUID(), RESERVATION)
        first.openTrusted(TrustedStagingInitializer.NONE).use {
            shouldThrow<IllegalStateException> { first.open() }
            shouldThrow<IllegalStateException> { first.openTrusted(TrustedStagingInitializer.NONE) }
        }
        val second = factory.prepareDelivery(UUID.randomUUID(), RESERVATION)
        second.open().close()
        shouldThrow<IllegalStateException> { second.openTrusted(TrustedStagingInitializer.NONE) }
        val closed = factory.prepareDelivery(UUID.randomUUID(), RESERVATION)
        closed.close()
        shouldThrow<IllegalStateException> { closed.openTrusted(TrustedStagingInitializer.NONE) }
        factory.budget.reservedBytes shouldBe 0L
    }

    @Test
    fun `C16 c an initializer that fails leaves as creation_failed with the files gone and the reservation released`() {
        val factory = duckFactory(scratch)
        val id = UUID.randomUUID()
        val preparation = factory.prepareDelivery(id, RESERVATION)
        val released = AtomicInteger()
        preparation.afterRelease { released.incrementAndGet() }
        val failure =
            shouldThrow<DatapipelinesException> {
                preparation.openTrusted { throw SQLException("TRUSTED_SECRET_SENTINEL_969") }
            }
        failure.code shouldBe StagingErrorCodes.CREATION_FAILED
        failure.message.orEmpty().contains("TRUSTED_SECRET_SENTINEL_969") shouldBe false
        factory.budget.reservedBytes shouldBe 0L
        released.get() shouldBe 1
        pathsOf(scratch, id).shouldBeEmpty()
        Files.exists(DuckDbStagingFiles(scratch, id).marker) shouldBe false
    }

    @Test
    fun `C16 d close after a body that returned - files and marker gone, budget back, release once, second close nothing`() {
        closeCase { db -> db.withRoot { c -> c.exec("CREATE TABLE t AS SELECT range AS v FROM range(1000)") } }
    }

    @Test
    fun `C16 d close after a body that threw`() {
        closeCase { db -> shouldThrow<IllegalStateException> { db.withRoot<Unit> { error("the body failed") } } }
    }

    @Test
    fun `C16 d close with a cursor still open`() {
        closeCase { db ->
            val open = db.withRoot { c -> c.createStatement().executeQuery("SELECT range FROM range(100000)").also { it.next() } }
            open.isClosed shouldBe false
        }
    }

    @Test
    fun `C16 d a closed database runs no body`() {
        val db = duckFactory(scratch).prepareDelivery(UUID.randomUUID(), RESERVATION).openTrusted(TrustedStagingInitializer.NONE)
        db.close()
        shouldThrow<IllegalStateException> { db.withRoot { } }
    }

    @Test
    fun `C16 e a real spill past the reservation inside a body leaves as the scratch-limit exception`() {
        val factory = duckFactory(scratch, memoryLimitBytes = SPILL_MEMORY)
        factory.prepareDelivery(UUID.randomUUID(), SPILL_RESERVATION).openTrusted(TrustedStagingInitializer.NONE).use { db ->
            val e = shouldThrow<StagingScratchLimitException> { db.withRoot { c -> c.exec("CREATE TABLE s AS $SPILLING_SORT") } }
            e.reservationBytes shouldBe SPILL_RESERVATION
            e.engineReading.shouldNotBeNull()
        }
        factory.budget.reservedBytes shouldBe 0L
    }

    /**
     * The read-time case: the body reads a streamed sort's rows itself and lets the driver's error leave, so the
     * classification is where the body leaves, not around one execute. A sort is blocking, so the engine raises the
     * spill while it looks for the first row; an error after rows were read is `StreamedResultTripwireTest`'s.
     */
    @Test
    fun `C16 e a spill raised while rows are read leaves as the scratch-limit exception`() {
        val factory = duckFactory(scratch, memoryLimitBytes = SPILL_MEMORY)
        factory.prepareDelivery(UUID.randomUUID(), SPILL_RESERVATION).openTrusted(TrustedStagingInitializer.NONE).use { db ->
            val e =
                shouldThrow<StagingScratchLimitException> {
                    db.withRoot { c ->
                        c.createStatement().use { cursor ->
                            cursor.executeQuery(SPILLING_SORT).use { rs -> while (rs.next()) rs.getLong(1) }
                        }
                    }
                }
            e.engineReading.shouldNotBeNull()
        }
        factory.budget.reservedBytes shouldBe 0L
    }

    /** The 2.0 engine's rule (#1229): one open streamed result per connection, and its refusal leaves a body unchanged. */
    @Test
    fun `C16 e a second statement while a streamed cursor is open is refused and leaves unchanged`() {
        duckFactory(scratch).prepareDelivery(UUID.randomUUID(), RESERVATION).openTrusted(TrustedStagingInitializer.NONE).use { db ->
            val refused =
                shouldThrow<SQLException> {
                    db.withRoot { c ->
                        c.createStatement().use { cursor ->
                            cursor.executeQuery("SELECT range AS v FROM range(1000000)").use { rs ->
                                rs.next() shouldBe true
                                c.exec("CREATE TABLE s AS SELECT 1 AS v")
                            }
                        }
                    }
                }
            refused.message.orEmpty() shouldContain "connection has an open result"
            // Closing the cursor frees the connection: the next body's statement runs.
            db.withRoot { c -> c.text("SELECT 7") } shouldBe "7"
        }
    }

    @Test
    fun `C16 e a SQLException that is not an engine limit leaves unchanged`() {
        duckFactory(scratch).prepareDelivery(UUID.randomUUID(), RESERVATION).openTrusted(TrustedStagingInitializer.NONE).use { db ->
            val thrown = SQLException("plain")
            shouldThrow<SQLException> { db.withRoot<Unit> { throw thrown } } shouldBeSameInstanceAs thrown
            val engine = shouldThrow<SQLException> { db.withRoot { c -> c.exec("SELECT * FROM no_such_table") } }
            engine.message.orEmpty() shouldContain "no_such_table"
        }
    }

    @Test
    fun `the files are measured after a body - past the reservation is the scratch-limit exception`() {
        val factory = duckFactory(scratch)
        factory.prepareDelivery(UUID.randomUUID(), MIB).openTrusted(TrustedStagingInitializer.NONE).use { db ->
            val e =
                shouldThrow<StagingScratchLimitException> {
                    db.withRoot { c ->
                        c.exec("CREATE TABLE big AS SELECT range AS v, md5(range::VARCHAR) AS h FROM range(200000)")
                        c.exec("CHECKPOINT")
                    }
                }
            requireNotNull(e.measuredBytes) shouldBeGreaterThan MIB
        }
    }

    // ------------------------------------------------------------------ #1265 R6: the sub-scratch writer database

    @Test
    fun `A1 a sub-scratch opens inside the parent's spill directory, owner-only, locked and read back`() {
        val factory = duckFactory(scratch)
        val id = UUID.randomUUID()
        val preparation = factory.prepareDelivery(id, RESERVATION)
        val parent = preparation.open()
        val child = preparation.openTrustedSubScratch(WRITER, CHILD_MEMORY, 1, TrustedStagingInitializer.NONE)
        val files = DuckDbSubScratchFiles(DuckDbStagingFiles(scratch, id).tempDir, WRITER)
        Files.exists(files.database) shouldBe true
        Files.getPosixFilePermissions(files.parentDir) shouldBe PosixFilePermissions.fromString("rwx------")
        Files.getPosixFilePermissions(files.dir) shouldBe PosixFilePermissions.fromString("rwx------")
        child.withRoot { c ->
            c.text("SELECT current_setting('memory_limit')") shouldBe "32.0 MiB"
            c.text("SELECT current_setting('max_temp_directory_size')") shouldBe "64.0 MiB"
            c.text("SELECT current_setting('temp_directory')") shouldBe files.tempDir.toString()
            c.text("SELECT current_setting('threads')") shouldBe "1"
            c.text("SELECT current_setting('lock_configuration')") shouldBe "true"
            c.text("SELECT current_setting('enable_external_access')") shouldBe "true"
            c.text("SELECT current_setting('TimeZone')") shouldBe "UTC"
            c.text("SELECT current_setting('autoload_known_extensions')") shouldBe "false"
            c.text("SELECT current_setting('autoinstall_known_extensions')") shouldBe "false"
            c.text("SELECT current_setting('allow_community_extensions')") shouldBe "false"
            c.text("SELECT current_setting('allow_persistent_secrets')") shouldBe "false"
            shouldThrow<SQLException> { c.exec("SET threads = 4") }.message shouldContain "locked"
        }
        child.reservedBytes shouldBe RESERVATION
        child.close()
        Files.exists(files.dir) shouldBe false
        parent.scalarText("SELECT 7") shouldBe "7"
        parent.close()
        factory.budget.reservedBytes shouldBe 0L
    }

    @Test
    fun `A1 illegal opens are refused before any file - unopened, trusted-only, failed, closing, released, second`() {
        val factory = duckFactory(scratch)
        val none = TrustedStagingInitializer.NONE
        val unopened = factory.prepareDelivery(UUID.randomUUID(), RESERVATION)
        shouldThrow<IllegalStateException> { unopened.openTrustedSubScratch(WRITER, CHILD_MEMORY, 1, none) }
        unopened.close()
        shouldThrow<IllegalStateException> { unopened.openTrustedSubScratch(WRITER, CHILD_MEMORY, 1, none) }
        val trusted = factory.prepareDelivery(UUID.randomUUID(), RESERVATION)
        trusted.openTrusted(none).use {
            shouldThrow<IllegalStateException> { trusted.openTrustedSubScratch(WRITER, CHILD_MEMORY, 1, none) }
        }
        val failed = factory.prepareDelivery(UUID.randomUUID(), RESERVATION)
        shouldThrow<DatapipelinesException> { failed.open { throw SQLException("open fails") } }
        shouldThrow<IllegalStateException> { failed.openTrustedSubScratch(WRITER, CHILD_MEMORY, 1, none) }
        // While the parent opens: its own initializer asks for a child.
        val opening = factory.prepareDelivery(UUID.randomUUID(), RESERVATION)
        var refusedWhileOpening = false
        opening
            .open {
                refusedWhileOpening =
                    runCatching { opening.openTrustedSubScratch(WRITER, CHILD_MEMORY, 1, none) }
                        .exceptionOrNull() is IllegalStateException
            }.close()
        refusedWhileOpening shouldBe true
        val id = UUID.randomUUID()
        val twice = factory.prepareDelivery(id, RESERVATION)
        val parent = twice.open()
        twice.openTrustedSubScratch(WRITER, CHILD_MEMORY, 1, none).close()
        shouldThrow<IllegalStateException> { twice.openTrustedSubScratch(WRITER, CHILD_MEMORY, 1, none) }
        shouldThrow<IllegalStateException> { twice.openTrustedSubScratch("other", CHILD_MEMORY, 1, none) }
        parent.close()
        val closing = factory.prepareDelivery(UUID.randomUUID(), RESERVATION)
        closing.open().close()
        shouldThrow<IllegalStateException> { closing.openTrustedSubScratch(WRITER, CHILD_MEMORY, 1, none) }
        factory.budget.reservedBytes shouldBe 0L
        Files.exists(DuckDbStagingFiles(scratch, id).tempDir) shouldBe false
    }

    @Test
    fun `A1 an invalid name, a memory below the floor or no thread is an IllegalArgumentException`() {
        val factory = duckFactory(scratch)
        val preparation = factory.prepareDelivery(UUID.randomUUID(), RESERVATION)
        preparation.open().use {
            listOf("", "../up", "Upper", "a/b", "x".repeat(64), ".").forEach { bad ->
                shouldThrow<IllegalArgumentException> {
                    preparation.openTrustedSubScratch(bad, CHILD_MEMORY, 1, TrustedStagingInitializer.NONE)
                }
            }
            shouldThrow<IllegalArgumentException> { preparation.openTrustedSubScratch(WRITER, MIB - 1, 1, TrustedStagingInitializer.NONE) }
            shouldThrow<IllegalArgumentException> {
                preparation.openTrustedSubScratch(WRITER, CHILD_MEMORY, 0, TrustedStagingInitializer.NONE)
            }
            // The slot was never taken: a valid open still succeeds.
            preparation.openTrustedSubScratch(WRITER, CHILD_MEMORY, 1, TrustedStagingInitializer.NONE).close()
        }
        factory.budget.reservedBytes shouldBe 0L
    }

    @Test
    fun `A9 a spilled parent closed first keeps the child's files and the reservation until the child closes`() {
        val factory = duckFactory(scratch, memoryLimitBytes = SPILL_MEMORY)
        val id = UUID.randomUUID()
        val preparation = factory.prepareDelivery(id, LARGE_RESERVATION)
        val released = AtomicInteger()
        preparation.afterRelease { released.incrementAndGet() }
        val parent = preparation.open()
        val tempDir = DuckDbStagingFiles(scratch, id).tempDir
        parent.authorExec("CREATE TABLE sorted AS $SPILLING_SORT")
        Files.isDirectory(tempDir) shouldBe true // the parent spilled before the child existed
        val child = preparation.openTrustedSubScratch(WRITER, CHILD_MEMORY, 1, TrustedStagingInitializer.NONE)
        Files.getPosixFilePermissions(tempDir) shouldBe PosixFilePermissions.fromString("rwx------")
        child.withRoot { c -> c.exec("CREATE TABLE staged AS SELECT range AS v FROM range(1000)") }
        val database = DuckDbSubScratchFiles(tempDir, WRITER).database
        parent.close()
        // The parent's finalizer waits for the child: its files, the parent's file and the reservation all survive.
        Files.exists(database) shouldBe true
        Files.exists(DuckDbStagingFiles(scratch, id).database) shouldBe true
        factory.budget.reservedBytes shouldBe LARGE_RESERVATION
        released.get() shouldBe 0
        shouldThrow<IllegalStateException> { child.withRoot { } } // the parent's closing refuses new child work
        child.close()
        pathsOf(scratch, id).shouldBeEmpty()
        Files.exists(DuckDbStagingFiles(scratch, id).marker) shouldBe false
        factory.budget.reservedBytes shouldBe 0L
        released.get() shouldBe 1
        child.close()
        released.get() shouldBe 1
    }

    @Test
    fun `A9 a child closed first removes only its subtree and leaves the parent's reservation live`() {
        val factory = duckFactory(scratch)
        val id = UUID.randomUUID()
        val preparation = factory.prepareDelivery(id, RESERVATION)
        val released = AtomicInteger()
        preparation.afterRelease { released.incrementAndGet() }
        val parent = preparation.open()
        val child = preparation.openTrustedSubScratch(WRITER, CHILD_MEMORY, 1, TrustedStagingInitializer.NONE)
        child.withRoot { c -> c.exec("CREATE TABLE staged AS SELECT range AS v FROM range(1000)") }
        child.close()
        Files.exists(DuckDbSubScratchFiles(DuckDbStagingFiles(scratch, id).tempDir, WRITER).dir) shouldBe false
        factory.budget.reservedBytes shouldBe RESERVATION
        released.get() shouldBe 0
        parent.authorExec("CREATE TABLE still_open AS SELECT 1 AS v")
        parent.close()
        pathsOf(scratch, id).shouldBeEmpty()
        factory.budget.reservedBytes shouldBe 0L
        released.get() shouldBe 1
    }

    @Test
    fun `A9 a parent closed while the child opens discards the late child and drops its hold`() {
        val factory = duckFactory(scratch)
        val id = UUID.randomUUID()
        val preparation = factory.prepareDelivery(id, RESERVATION)
        val released = AtomicInteger()
        preparation.afterRelease { released.incrementAndGet() }
        val parent = preparation.open()
        shouldThrow<IllegalStateException> {
            preparation.openTrustedSubScratch(WRITER, CHILD_MEMORY, 1) { parent.close() }
        }
        pathsOf(scratch, id).shouldBeEmpty()
        factory.budget.reservedBytes shouldBe 0L
        released.get() shouldBe 1
    }

    @Test
    fun `A9 a child whose initializer fails is creation_failed, sanitized, its files gone, the parent live`() {
        val factory = duckFactory(scratch)
        val id = UUID.randomUUID()
        val preparation = factory.prepareDelivery(id, RESERVATION)
        val released = AtomicInteger()
        preparation.afterRelease { released.incrementAndGet() }
        val parent = preparation.open()
        val failure =
            shouldThrow<DatapipelinesException> {
                preparation.openTrustedSubScratch(WRITER, CHILD_MEMORY, 1) { throw SQLException("SUB_SECRET_SENTINEL_1265") }
            }
        failure.code shouldBe StagingErrorCodes.CREATION_FAILED
        failure.message.orEmpty().contains("SUB_SECRET_SENTINEL_1265") shouldBe false
        Files.exists(DuckDbSubScratchFiles(DuckDbStagingFiles(scratch, id).tempDir, WRITER).dir) shouldBe false
        factory.budget.reservedBytes shouldBe RESERVATION
        parent.scalarText("SELECT 7") shouldBe "7"
        parent.close()
        factory.budget.reservedBytes shouldBe 0L
        released.get() shouldBe 1
    }

    enum class RejectedScratchPath {
        SPILL_LINK,
        CHILD_LINK,
        DANGLING_CHILD_LINK,
        SPILL_FILE,
        CHILD_FILE,
        EXISTING_CHILD,
    }

    @ParameterizedTest
    @EnumSource(RejectedScratchPath::class)
    fun `failed sub-scratch open preserves rejected paths and returns the hold`(kind: RejectedScratchPath) {
        val factory = duckFactory(scratch)
        val preparation = factory.prepareDelivery(UUID.randomUUID(), RESERVATION)
        val released = AtomicInteger()
        preparation.afterRelease { released.incrementAndGet() }
        val files = DuckDbSubScratchFiles(DuckDbStagingFiles(scratch, preparation.executionId).tempDir, WRITER)
        val externalChild = Files.createDirectory(outside.resolve(WRITER))
        val keep = Files.writeString(externalChild.resolve("keep.txt"), "keep")
        val sibling = Files.writeString(outside.resolve("sibling.txt"), "sibling")
        preparation.open().use {
            val checkRejectedEntry = installRejectedPath(kind, files, externalChild)
            shouldThrow<DatapipelinesException> {
                preparation.openTrustedSubScratch(WRITER, CHILD_MEMORY, 1, TrustedStagingInitializer.NONE)
            }.code shouldBe StagingErrorCodes.CREATION_FAILED
            checkRejectedEntry()
            Files.readString(keep) shouldBe "keep"
            Files.readString(sibling) shouldBe "sibling"
            factory.budget.reservedBytes shouldBe RESERVATION
            released.get() shouldBe 0
        }
        Files.readString(keep) shouldBe "keep"
        Files.readString(sibling) shouldBe "sibling"
        factory.budget.reservedBytes shouldBe 0L
        released.get() shouldBe 1
    }

    private fun installRejectedPath(
        kind: RejectedScratchPath,
        files: DuckDbSubScratchFiles,
        externalChild: Path,
    ): () -> Unit =
        when (kind) {
            RejectedScratchPath.SPILL_LINK -> {
                putLink(files.parentDir, outside)
            }

            RejectedScratchPath.SPILL_FILE -> {
                putFile(files.parentDir)
            }

            else -> {
                Files.createDirectory(files.parentDir, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
                when (kind) {
                    RejectedScratchPath.CHILD_LINK -> putLink(files.dir, externalChild)
                    RejectedScratchPath.DANGLING_CHILD_LINK -> putLink(files.dir, outside.resolve("missing"))
                    RejectedScratchPath.CHILD_FILE -> putFile(files.dir)
                    RejectedScratchPath.EXISTING_CHILD -> putFile(Files.createDirectory(files.dir).resolve("keep.txt"))
                    else -> error("expected a rejected child path")
                }
            }
        }

    private fun putLink(
        path: Path,
        target: Path,
    ): () -> Unit {
        Files.createSymbolicLink(path, target)
        return {
            Files.isSymbolicLink(path) shouldBe true
            Files.readSymbolicLink(path) shouldBe target
        }
    }

    private fun putFile(path: Path): () -> Unit {
        Files.writeString(path, "owned by the fixture")
        return { Files.readString(path) shouldBe "owned by the fixture" }
    }

    @Test
    fun `sub-scratch deletion refuses a replaced parent or child directory`() {
        val parentDir = scratch.resolve("spill")
        val files = DuckDbSubScratchFiles(parentDir, WRITER)
        val externalChild = Files.createDirectory(outside.resolve(WRITER))
        val keep = Files.writeString(externalChild.resolve("keep.txt"), "keep")
        files.prepare()
        Files.delete(files.dir)
        val childLink = putLink(files.dir, externalChild)
        files.delete().single().first shouldBe files.dir
        childLink()
        Files.delete(files.dir)
        Files.delete(parentDir)
        val parentLink = putLink(parentDir, outside)
        files.delete().single().first shouldBe files.dir
        parentLink()
        Files.readString(keep) shouldBe "keep"
    }

    @Test
    fun `withRoot preserves the body failure when deferred finalization throws`() {
        val id = UUID.randomUUID()
        val primary = IllegalStateException("body failure")
        val teardown = IllegalStateException("teardown failure")
        val finalized = AtomicInteger()
        val child =
            DuckDbSubScratchDatabase(
                id,
                mockk(),
                RESERVATION,
                DuckDbEngineFailures(id, CHILD_MEMORY, RESERVATION),
                measureParent = { 0L },
                parentClosing = { false },
            ) {
                finalized.incrementAndGet()
                throw teardown
            }
        val caught =
            shouldThrow<IllegalStateException> {
                child.withRoot {
                    child.close()
                    finalized.get() shouldBe 0
                    throw primary
                }
            }
        caught shouldBeSameInstanceAs primary
        caught.suppressed.toList() shouldBe listOf(teardown)
        child.close()
        finalized.get() shouldBe 1
    }

    @Test
    fun `A9 a delayed call - close returns at once, the last call out finalizes, the parent waits for it`() {
        val factory = duckFactory(scratch)
        val id = UUID.randomUUID()
        val preparation = factory.prepareDelivery(id, RESERVATION)
        val released = AtomicInteger()
        preparation.afterRelease { released.incrementAndGet() }
        val parent = preparation.open()
        val child = preparation.openTrustedSubScratch(WRITER, CHILD_MEMORY, 1, TrustedStagingInitializer.NONE)
        val inside = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val call =
            thread {
                child.withRoot { c ->
                    inside.countDown()
                    proceed.await()
                    c.exec("CREATE TABLE late AS SELECT 1 AS v")
                }
            }
        inside.await()
        parent.close()
        child.close()
        val database = DuckDbSubScratchFiles(DuckDbStagingFiles(scratch, id).tempDir, WRITER).database
        Files.exists(database) shouldBe true
        released.get() shouldBe 0
        proceed.countDown()
        call.join()
        pathsOf(scratch, id).shouldBeEmpty()
        factory.budget.reservedBytes shouldBe 0L
        released.get() shouldBe 1
    }

    @Test
    fun `A9 an outstanding author lease and the child both hold the parent's finalizer`() {
        val factory = duckFactory(scratch)
        val id = UUID.randomUUID()
        val preparation = factory.prepareDelivery(id, RESERVATION)
        val released = AtomicInteger()
        preparation.afterRelease { released.incrementAndGet() }
        val parent = preparation.open()
        val child = preparation.openTrustedSubScratch(WRITER, CHILD_MEMORY, 1, TrustedStagingInitializer.NONE)
        val leased = CountDownLatch(1)
        val giveBack = CountDownLatch(1)
        val lease =
            thread {
                runCatching {
                    runBlocking {
                        parent.withConnection {
                            leased.countDown()
                            giveBack.await()
                        }
                    }
                }
            }
        leased.await()
        parent.close()
        child.close()
        factory.budget.reservedBytes shouldBe RESERVATION
        released.get() shouldBe 0
        giveBack.countDown()
        lease.join()
        pathsOf(scratch, id).shouldBeEmpty()
        factory.budget.reservedBytes shouldBe 0L
        released.get() shouldBe 1
    }

    @Test
    fun `A1 parent and child each below the reservation but together past it - the child's body is refused`() {
        val factory = duckFactory(scratch)
        val id = UUID.randomUUID()
        val preparation = factory.prepareDelivery(id, OVERRUN_RESERVATION)
        val parent = preparation.open()
        parent.authorExec("CREATE TABLE p AS SELECT range AS v, md5(range::VARCHAR) AS h FROM range(60000)")
        parent.authorExec("CHECKPOINT")
        val parentFiles = DuckDbStagingFiles(scratch, id)
        val parentOnly = Files.size(parentFiles.database)
        val child = preparation.openTrustedSubScratch(WRITER, CHILD_MEMORY, 1, TrustedStagingInitializer.NONE)
        val childFiles = DuckDbSubScratchFiles(parentFiles.tempDir, WRITER)
        var chunk = 0
        val refused =
            shouldThrow<StagingScratchLimitException> {
                repeat(MAX_CHUNKS) {
                    child.withRoot { c ->
                        c.exec("CREATE TABLE c$chunk AS SELECT range AS v, md5((range + $chunk)::VARCHAR) AS h FROM range(20000)")
                        c.exec("CHECKPOINT")
                    }
                    chunk++
                }
            }
        val childOnly = Files.walk(childFiles.dir).use { s -> s.filter(Files::isRegularFile).mapToLong(Files::size).sum() }
        // Each alone is below the reservation; only their sum is past it.
        parentOnly shouldBeLessThan OVERRUN_RESERVATION
        childOnly shouldBeLessThan OVERRUN_RESERVATION
        requireNotNull(refused.measuredBytes) shouldBeGreaterThan OVERRUN_RESERVATION
        child.close()
        parent.close()
        factory.budget.reservedBytes shouldBe 0L
    }

    private fun closeCase(use: (TrustedScratchDatabase) -> Unit) {
        val factory = duckFactory(scratch)
        val id = UUID.randomUUID()
        val preparation = factory.prepareDelivery(id, RESERVATION)
        val released = AtomicInteger()
        preparation.afterRelease { released.incrementAndGet() }
        val db = preparation.openTrusted(TrustedStagingInitializer.NONE)
        factory.budget.reservedBytes shouldBe RESERVATION
        use(db)
        db.close()
        pathsOf(scratch, id).shouldBeEmpty()
        Files.exists(DuckDbStagingFiles(scratch, id).marker) shouldBe false
        factory.budget.reservedBytes shouldBe 0L
        released.get() shouldBe 1
        db.close()
        preparation.close()
        released.get() shouldBe 1
        factory.budget.reservedBytes shouldBe 0L
    }

    private fun Connection.exec(sql: String) {
        createStatement().use { it.execute(sql) }
    }

    private fun Connection.text(sql: String): String? = createStatement().use { st -> st.executeQuery(sql).use(::first) }

    private fun first(rs: ResultSet): String? = if (rs.next()) rs.getString(1) else null

    private companion object {
        const val RESERVATION = 64 * MIB
        const val SPILL_MEMORY = 64 * MIB
        const val SPILL_RESERVATION = 8 * MIB
        const val SPILLING_SORT = "SELECT range AS v, hash(range) AS k FROM range(10000000) ORDER BY k"
        const val WRITER = "append_writer"
        const val CHILD_MEMORY = 32 * MIB
        const val LARGE_RESERVATION = 1024 * MIB
        const val OVERRUN_RESERVATION = 8 * MIB
        const val MAX_CHUNKS = 40
    }
}
