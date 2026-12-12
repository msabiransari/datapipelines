package co.datapipelines.lake.maintenance.compaction

import co.datapipelines.lake.LakeMinio
import co.datapipelines.lake.LakeTestDuckDb
import java.sql.Connection
import java.sql.ResultSet
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * The lake tests' [CompactionScratchPort]: a plain in-memory DuckDB (the module's test runtime carries the driver)
 * that reads and writes the module's MinIO through httpfs, set up as the web adapter's initializer does
 * (`LakeStagingStorage`'s secret, `s3_url_compatibility_mode`, UTC, `preserve_insertion_order = true`), with [threads]
 * worker threads (four by default, so every test exercises multi-thread ordering; design record 2026-12-11 D3). It runs
 * the lake's `COPY` and hands the live `RETURN_STATS` cursor to the lake's decoder exactly as the web adapter does. The
 * production adapter over a trusted scratch database is `ManagedLakeCompactionE2eTest`'s. [rows] steers the cursor a
 * test's consumer sees (C9's reader that hides the first file's statistics); [before] runs before every statement (a
 * test's clock step or failure). The peak it answers is [CompactionScratchSession.diskBytes]' stub, zero.
 *
 * Named without the `Test` suffix so `verifyTestsExecuted` counts only real test classes.
 */
internal class DuckDbTestScratch(
    private val bucket: String,
    private val rows: (ResultSet) -> ResultSet = { it },
    private val before: (List<String>) -> Unit = {},
    private val threads: Int = DEFAULT_THREADS,
    /** A DuckDB `memory_limit` (e.g. `'32MB'`) that makes a sort spill; null keeps the engine's default. */
    private val memoryLimit: String? = null,
    /** Samples the engine's spill directory during each `COPY` into [spillPeaks] (D3's proof that a sort spilled). */
    private val sampleSpill: Boolean = false,
) : CompactionScratchPort {
    val opened = AtomicInteger()
    val closed = AtomicInteger()
    val statements = CopyOnWriteArrayList<String>()
    val deadlines = CopyOnWriteArrayList<Instant>()
    val spillPeaks = CopyOnWriteArrayList<Long>()

    override fun open(
        reservation: AutoCloseable,
        deadline: Instant,
    ): CompactionScratchSession {
        opened.incrementAndGet()
        deadlines += deadline
        val database =
            LakeTestDuckDb.open { connection ->
                val storage = LakeMinio.storage(bucket = bucket, create = false)
                connection.createStatement().use { st ->
                    st.execute("SET TimeZone = 'UTC'")
                    st.execute("SET threads = $threads")
                    st.execute("SET preserve_insertion_order = true")
                    memoryLimit?.let { st.execute("SET memory_limit = '$it'") }
                    st.execute("INSTALL httpfs")
                    st.execute("LOAD httpfs")
                    // Test-only credentials of this JVM's MinIO; production binds them through LakeStagingStorage.
                    st.execute(
                        "CREATE SECRET lake (TYPE s3, KEY_ID '${quote(storage.accessKey)}', SECRET '${quote(storage.secretKey)}', " +
                            "REGION '${quote(storage.region)}', ENDPOINT '${quote(storage.endpoint.removePrefix("http://"))}', " +
                            "URL_STYLE 'path', USE_SSL false)",
                    )
                    st.execute("SET s3_url_compatibility_mode = true")
                }
            }
        return Session(database, reservation)
    }

    private inner class Session(
        private val database: LakeTestDuckDb,
        private val reservation: AutoCloseable,
    ) : CompactionScratchSession {
        private val connection: Connection get() = database.connection

        override fun copy(
            sql: String,
            files: List<String>,
            consume: (ResultSet) -> Unit,
        ): Long {
            before(files)
            statements += sql
            val keys = connection.createArrayOf("VARCHAR", files.toTypedArray())
            val sampler = if (sampleSpill) SpillSampler(database.directory) else null
            try {
                connection.prepareStatement(sql).use { ps ->
                    ps.setArray(1, keys)
                    ps.executeQuery().use { consume(rows(it)) }
                }
            } finally {
                keys.free()
                sampler?.let { spillPeaks += it.stop() }
            }
            return diskBytes()
        }

        override fun diskBytes(): Long = 0

        override fun close() {
            closed.incrementAndGet()
            database.close()
            reservation.close()
        }
    }

    private fun quote(text: String?): String = requireNotNull(text).replace("'", "''")

    companion object {
        /** Four workers by default: a sorted `COPY` then exercises D3's multi-thread ordering in every test. */
        const val DEFAULT_THREADS = 4
    }
}

/** Samples the bytes under [directory] on a daemon thread every few milliseconds until [stop]; answers the largest. */
private class SpillSampler(
    private val directory: Path,
) {
    private val largest = AtomicLong()
    private val stopped = CountDownLatch(1)
    private val thread =
        Thread
            .ofPlatform()
            .daemon()
            .name("test-spill-sampler")
            .start { while (!stopped.await(PERIOD_MS, TimeUnit.MILLISECONDS)) largest.accumulateAndGet(bytes(), ::maxOf) }

    fun stop(): Long {
        stopped.countDown()
        thread.join()
        return largest.get()
    }

    private fun bytes(): Long =
        runCatching {
            Files.walk(directory).use { paths ->
                paths.filter(Files::isRegularFile).mapToLong { runCatching { Files.size(it) }.getOrDefault(0L) }.sum()
            }
        }.getOrDefault(0L) // a spill file that vanished mid-walk; the next sample counts again

    private companion object {
        const val PERIOD_MS = 5L
    }
}

/** A reservation stand-in: its bytes and how often it was closed. */
internal class TestReservation(
    val bytes: Long,
) : AutoCloseable {
    val closes = AtomicInteger()

    override fun close() {
        closes.incrementAndGet()
    }
}
