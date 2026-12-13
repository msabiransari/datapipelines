package co.datapipelines.web.config

import co.datapipelines.lake.append.AppendScratchPort
import co.datapipelines.lake.append.AppendScratchSession
import co.datapipelines.lake.delivery.LakeStagingStorage
import co.datapipelines.persistence.FailureShape
import co.datapipelines.pipeline.LakeStatementExecution
import co.datapipelines.pipeline.PipelineErrorCodes.Lake
import co.datapipelines.staging.StagingEngineMemoryLimitException
import co.datapipelines.staging.StagingErrorCodes
import co.datapipelines.staging.StagingPreparation
import co.datapipelines.staging.TrustedScratchAppender
import co.datapipelines.staging.TrustedScratchDatabase
import co.datapipelines.staging.TrustedStagingInitializer
import co.datapipelines.typesystem.DatapipelinesException
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.SQLTimeoutException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CancellationException
import java.util.concurrent.locks.ReentrantLock

/** R6: the most native memory one append writer database may use, whatever the staging limit (2 × this at defaults). */
const val APPEND_WRITER_MEMORY_CAP_BYTES = 536_870_912L

/**
 * R6: an append writer database's `memory_limit` — the lesser of the staging memory limit and
 * [APPEND_WRITER_MEMORY_CAP_BYTES]. The one helper both the opener ([TrustedAppendScratch]) and the process memory
 * admission (`ProcessMemoryAdmission`'s `writer` term) call, so what is charged is what is set.
 */
fun appendWriterMemoryBytes(stagingBytes: Long): Long = minOf(stagingBytes, APPEND_WRITER_MEMORY_CAP_BYTES)

/**
 * #1265 (design record 2026-12-11 R5, R6, §6): the append writer's scratch port over a sub-scratch database of the
 * delivery's author staging database ([StagingPreparation.openTrustedSubScratch], staging.md §8.5). The delivery's
 * reservation must be the staging factory's [StagingPreparation]; anything else is a wiring defect.
 *
 * The database is created at the first [AppendScratchSession.stage] (after the writer's Scan 1, inside the publishing
 * claim), named [WRITER_NAME], with [appendWriterMemoryBytes] of memory and ONE thread, and reused by every target of
 * the delivery in turn. Its trusted initializer, before the factory locks the configuration:
 *  1. configures the lake's object store through [LakeStagingStorage] — extensions and the ONE secret `dp_lake`;
 *  2. sets `preserve_insertion_order = true` (D3) and `TimeZone = 'UTC'` (R3);
 *  3. reads back: insertion order kept, UTC, `s3_url_compatibility_mode` = `false`, and the secrets the setup created
 *     are exactly `dp_lake` (the `aws` extension's two built-in lazy defaults left out).
 *     TEMPORARY (duckdb/duckdb-httpfs#560, #1271): on the pinned driver a `COPY` into a new S3 folder
 *     fails as "not empty" whenever literal-name mode is on, and this database reads nothing from the object store, so
 *     it never sets the mode and refuses to open with it on. Each mismatch refuses the open on its own message.
 *
 * Failures of [AppendScratchSession.stage] and [AppendScratchSession.copy], in this order:
 *  1. cancellation, an interrupt and a JVM error pass unchanged;
 *  2. **the clock first**: past the delivery's deadline any failure is `lake.append.authority_lost`, the original
 *     logged by class and SQL state only;
 *  3. staging's scratch-limit exception (combined parent + writer disk, or the spill limit) passes as it is, ahead of
 *     memory;
 *  4. an allocation failure — staging classifies the engine's and the appender's own; this adapter adds the appender's
 *     automatic-checkpoint wrapper when its reason is a block allocation failure ([checkpointAllocation]) — is
 *     `StagingEngineMemoryLimitException` with the writer's effective limit;
 *  5. anything else passes as it is.
 * After any failure the database is discarded (closed, its files removed) and the session refuses further work; a
 * later [AppendScratchSession.clear] finds nothing to drop. Every `COPY` carries a `queryTimeout` of the time left,
 * rounded up to whole seconds; the driver may finish later, and the writer checks authority after it.
 */
class TrustedAppendScratch(
    private val storage: LakeStagingStorage,
    private val stagingMemoryLimitBytes: Long,
    private val clock: Clock,
) : AppendScratchPort {
    override fun open(
        reservation: AutoCloseable,
        deadline: Instant,
    ): AppendScratchSession {
        val preparation =
            requireNotNull(reservation as? StagingPreparation) {
                "the delivery's reservation is a ${reservation.javaClass.name}, not the staging factory's preparation"
            }
        return Session(preparation, deadline)
    }

    /** The writer database's trusted initializer for a delivery whose deadline is [deadline] (class KDoc, 1–3). */
    internal fun initializer(deadline: Instant): TrustedStagingInitializer =
        TrustedStagingInitializer { root -> initialize(root, deadline) }

    private fun initialize(
        root: Connection,
        deadline: Instant,
    ) {
        storage.configure(root, deadline, LakeStatementExecution.DIRECT)
        root.createStatement().use { statement ->
            statement.execute("SET preserve_insertion_order = true")
            statement.execute("SET TimeZone = 'UTC'")
            statement.executeQuery(SETTINGS_READ_BACK).use { settings ->
                refuseUnless(settings.next(), "the append writer database answered no settings")
                refuseUnless(settings.getBoolean(1), "the append writer database does not preserve insertion order")
                refuseUnless(settings.getString(2) == UTC, "the append writer database's time zone is not UTC")
                // TEMPORARY (duckdb/duckdb-httpfs#560, #1271): literal-name mode makes every folder COPY fail.
                refuseUnless(!settings.getBoolean(LITERAL_MODE_COLUMN), "the append writer database has literal-name mode on")
            }
            val secrets =
                statement.executeQuery(SECRETS_READ_BACK).use { rows ->
                    generateSequence { if (rows.next()) rows.getString(1) else null }.toList()
                }
            refuseUnless(secrets == listOf(LAKE_SECRET), "the append writer database holds a secret other than the lake's one")
        }
    }

    /** A domain refusal passes the staging factory's sanitizing boundary with its own message (no SQL, no secret). */
    private fun refuseUnless(
        holds: Boolean,
        message: String,
    ) {
        if (!holds) throw DatapipelinesException(StagingErrorCodes.CREATION_FAILED, "Could not open the append writer: $message.")
    }

    private inner class Session(
        private val preparation: StagingPreparation,
        private val deadline: Instant,
    ) : AppendScratchSession {
        private val memoryLimitBytes = appendWriterMemoryBytes(stagingMemoryLimitBytes)
        private val stateLock = Any()
        private val operationLock = ReentrantLock()
        private var database: TrustedScratchDatabase? = null
        private var failed = false
        private var closed = false

        override fun stage(
            createSql: String,
            feed: ((Int, List<Any?>) -> Unit) -> Unit,
        ) = operating {
            val db = databaseForStage()
            guarded {
                db.withRoot { connection ->
                    connection.createStatement().use { it.execute(createSql) }
                    TrustedScratchAppender.append(connection, STAGED_TABLE) { sink ->
                        feed { ordinal, values -> sink(listOf(ordinal) + values) }
                    }
                }
            }
        }

        override fun copy(
            sql: String,
            consume: (ResultSet) -> Unit,
        ) = operating {
            guarded {
                val db = checkNotNull(usableDatabase()) { "the append writer copies only what it staged" }
                db.withRoot { connection ->
                    connection.createStatement().use { statement ->
                        statement.queryTimeout = remainingSeconds(deadline)
                        statement.executeQuery(sql).use(consume)
                    }
                }
            }
        }

        @Suppress("TooGenericExceptionCaught") // Preserve the drop failure if discarding also fails.
        override fun clear() {
            if (databaseToClear() == null) return
            try {
                operationLock.lockInterruptibly()
            } catch (interrupted: InterruptedException) {
                discardAfter(interrupted)
                throw interrupted
            }
            try {
                val db = databaseToClear() ?: return
                db.withRoot { connection -> connection.createStatement().use { it.execute("DROP TABLE IF EXISTS $STAGED_TABLE") } }
            } catch (primary: Throwable) {
                discardAfter(primary)
                throw primary
            } finally {
                operationLock.unlock()
            }
        }

        override fun close() {
            val db =
                synchronized(stateLock) {
                    closed = true
                    detachDatabase()
                }
            db?.close()
        }

        private fun operating(step: () -> Unit) {
            usableDatabase() // Refuse work after close even when a previous operation is still holding the lock.
            withOperationLock {
                usableDatabase()
                step()
                usableDatabase()
            }
        }

        private inline fun withOperationLock(step: () -> Unit) {
            operationLock.lockInterruptibly()
            try {
                step()
            } finally {
                operationLock.unlock()
            }
        }

        private fun usableDatabase(): TrustedScratchDatabase? =
            synchronized(stateLock) {
                check(!closed && !failed) { WRITER_UNAVAILABLE }
                database
            }

        private fun databaseToClear(): TrustedScratchDatabase? =
            synchronized(stateLock) {
                if (closed || failed) null else database
            }

        private fun databaseForStage(): TrustedScratchDatabase {
            usableDatabase()?.let { return it }
            val opened = guarded(::openDatabase)
            synchronized(stateLock) {
                if (!closed && !failed) {
                    database = opened
                    return opened
                }
            }
            val refusal = IllegalStateException(WRITER_UNAVAILABLE)
            closeAfter(opened, refusal)
            throw refusal
        }

        private fun openDatabase(): TrustedScratchDatabase =
            preparation.openTrustedSubScratch(WRITER_NAME, memoryLimitBytes, WRITER_THREADS, initializer(deadline))

        @Suppress("TooGenericExceptionCaught") // every failure discards the writer, then is judged (class KDoc)
        private inline fun <T> guarded(step: () -> T): T =
            try {
                step()
            } catch (failure: Throwable) {
                val reported = judged(failure)
                discardAfter(reported)
                throw reported
            }

        private fun discardAfter(primary: Throwable) {
            val db =
                synchronized(stateLock) {
                    failed = true
                    detachDatabase()
                }
            closeAfter(db, primary)
        }

        /** Under [stateLock]. The caller closes outside the lock. */
        private fun detachDatabase(): TrustedScratchDatabase? {
            val db = database
            database = null
            return db
        }

        @Suppress("TooGenericExceptionCaught") // A teardown failure is secondary to the failure that triggered it.
        private fun closeAfter(
            db: TrustedScratchDatabase?,
            primary: Throwable,
        ) {
            try {
                db?.close()
            } catch (teardown: Throwable) {
                if (teardown !== primary) primary.addSuppressed(teardown)
            }
        }

        private fun judged(failure: Throwable): Throwable =
            when {
                failure is CancellationException || failure is InterruptedException || failure is Error -> {
                    failure
                }

                passed(deadline) -> {
                    authorityLost(deadline, failure)
                }

                failure is SQLException && checkpointAllocation(failure) -> {
                    StagingEngineMemoryLimitException(preparation.executionId, memoryLimitBytes, reading(failure), failure)
                }

                else -> {
                    failure
                }
            }
    }

    private fun passed(deadline: Instant): Boolean = !clock.instant().isBefore(deadline)

    private fun authorityLost(
        deadline: Instant,
        failure: Throwable,
    ): DatapipelinesException {
        LOG.warn(
            "event=lake.append.writer_deadline deadline={} cause={} sql_state={}",
            deadline,
            FailureShape.cause(failure),
            FailureShape.sqlState(failure),
        )
        return DatapipelinesException(Lake.APPEND_AUTHORITY_LOST, "The append lease or admitted deadline is no longer valid.")
    }

    /** The statement's timeout: the time left, rounded up to whole seconds; none left → a failure the clock then judges. */
    private fun remainingSeconds(deadline: Instant): Int {
        val remaining = Duration.between(clock.instant(), deadline)
        if (remaining.isNegative || remaining.isZero) throw SQLTimeoutException("The delivery's deadline passed.")
        return (remaining.seconds + if (remaining.nano == 0) 0 else 1).coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
    }

    internal companion object {
        private val LOG = LoggerFactory.getLogger(TrustedAppendScratch::class.java)

        /** The sub-scratch directory under `exec_<id>.tmp/` (staging.md §8.5). */
        const val WRITER_NAME = "append_writer"

        /** D3: rows leave in the order they were staged. */
        const val WRITER_THREADS = 1
        const val STAGED_TABLE = "staged_append"
        const val LAKE_SECRET = "dp_lake"
        private const val WRITER_UNAVAILABLE = "the delivery's append writer failed or closed and is not reused"
        private const val UTC = "UTC"
        private const val LITERAL_MODE_COLUMN = 3
        private const val SETTINGS_READ_BACK =
            "SELECT current_setting('preserve_insertion_order'), current_setting('TimeZone'), " +
                "current_setting('s3_url_compatibility_mode')"

        /**
         * The secrets the setup created. The `aws` extension registers two lazy built-in defaults (`__aws_default`,
         * `__aws_default_s3`, storage `aws_default`) on every load, measured on 2.0.1.0; they are the engine's, not a
         * second lake secret, and are left out.
         */
        private const val SECRETS_READ_BACK = "SELECT name FROM duckdb_secrets() WHERE storage <> 'aws_default' ORDER BY name"

        /**
         * The appender's automatic-checkpoint wrapper (design record §6), bare or behind the driver's appender prefix,
         * whose reason is a block allocation failure. Another checkpoint reason is not an allocation failure.
         */
        private val CHECKPOINT_ALLOCATION =
            Regex(
                """^(?:Appender error, [^\n]*message: )?Failed to append: Transaction COMMIT succeeded and is durable, but the """ +
                    """autocheckpoint failed\.[\s\S]*(?:could not allocate block|failed to pin block|failed to allocate data)""",
            )
        private val USED_READING = Regex("""\(([0-9.]+ [KMGTP]?i?B/[0-9.]+ [KMGTP]?i?B) used\)""")

        fun checkpointAllocation(failure: SQLException): Boolean = CHECKPOINT_ALLOCATION.containsMatchIn(failure.message.orEmpty())

        private fun reading(failure: SQLException): String =
            USED_READING.find(failure.message.orEmpty())?.groupValues?.get(1) ?: "automatic checkpoint could not allocate a block"
    }
}
