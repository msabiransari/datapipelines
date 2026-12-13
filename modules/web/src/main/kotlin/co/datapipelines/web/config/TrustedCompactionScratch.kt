package co.datapipelines.web.config

import co.datapipelines.lake.delivery.LakeStagingStorage
import co.datapipelines.lake.maintenance.compaction.CompactionDeadlinePassed
import co.datapipelines.lake.maintenance.compaction.CompactionScratchExhausted
import co.datapipelines.lake.maintenance.compaction.CompactionScratchPort
import co.datapipelines.lake.maintenance.compaction.CompactionScratchSession
import co.datapipelines.persistence.FailureShape
import co.datapipelines.pipeline.LakeStatementExecution
import co.datapipelines.staging.StagingPreparation
import co.datapipelines.staging.StagingScratchLimitException
import co.datapipelines.staging.TrustedScratchDatabase
import org.slf4j.LoggerFactory
import java.io.UncheckedIOException
import java.nio.file.NoSuchFileException
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLTimeoutException
import java.sql.Statement
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * #969 D5 step 5: the compaction part's scratch port over a trusted scratch database (staging.md §8.5). The run's
 * reservation must be the staging factory's [StagingPreparation] (the worker's reserve bean, D5 step 1); anything else
 * is a wiring defect and the part fails. The database is opened trusted with an initializer that configures the lake's
 * object store through [LakeStagingStorage] (extensions and the credential, nothing else) and sets
 * `s3_url_compatibility_mode` as `DeliveryMaterializer` does, so a bound key is read literally. Before the factory locks
 * the configuration it also sets `preserve_insertion_order = true` and `TimeZone = 'UTC'` and reads both back: a
 * mismatch fails the open (design record 2026-12-11 D3, R3; nothing is set after the lock). Each group's `COPY` and the
 * reading of its `RETURN_STATS` rows run inside one body, with a `queryTimeout` from the run's deadline, while a
 * sampler measures the database's disk every [SAMPLE_PERIOD] (R4).
 *
 * Failures, in this order:
 * 1. **The deadline is decided by [clock], before anything else, never by a message:** when any failure leaves the open,
 *    the execute or the reading of rows and the run's deadline has passed, the answer is [CompactionDeadlinePassed]; the
 *    original goes to the log as its class and SQL state only (`lake.maintenance.compaction_deadline`).
 * 2. Before the deadline, staging's [StagingScratchLimitException], ONLY that one, becomes [CompactionScratchExhausted]
 *    with the grant and the engine's reading.
 * 3. Everything else passes as it is (an interruption of the worker included: 957 D7's).
 */
class TrustedCompactionScratch(
    private val storage: LakeStagingStorage,
    private val outputs: CompactionOutputsSecret,
    private val clock: Clock,
) : CompactionScratchPort {
    override fun open(
        reservation: AutoCloseable,
        deadline: Instant,
        outputScope: String,
    ): CompactionScratchSession {
        val preparation =
            requireNotNull(reservation as? StagingPreparation) {
                "the maintenance run's reservation is a ${reservation.javaClass.name}, not the staging factory's preparation"
            }
        val database =
            decided(deadline, preparation.reservedBytes) {
                preparation.openTrusted { root -> initialize(root, deadline, outputScope) }
            }
        return Session(database, deadline)
    }

    private fun initialize(
        root: Connection,
        deadline: Instant,
        outputScope: String,
    ) {
        storage.configure(root, deadline, LakeStatementExecution.DIRECT)
        root.createStatement().use { statement ->
            statement.queryTimeout = remainingSeconds(deadline)
            statement.execute(outputs.statement(outputScope))
            // Bound strings still glob by default; this makes every listed key literal (DeliveryMaterializer's setting).
            statement.execute("SET s3_url_compatibility_mode = true")
            statement.execute("SET preserve_insertion_order = true")
            statement.execute("SET TimeZone = 'UTC'")
            statement.executeQuery(SETTINGS_READ_BACK).use { settings ->
                check(settings.next()) { "the scratch database answered no settings" }
                check(settings.getBoolean(1)) { "the scratch database does not preserve insertion order" }
                check(settings.getString(2) == UTC) { "the scratch database's time zone is not UTC" }
            }
            checkSecrets(statement, outputScope)
        }
    }

    /** TEMPORARY (duckdb/duckdb-httpfs#560, #1271). Check which secret DuckDB chose on either side of the scope. */
    private fun checkSecrets(
        statement: Statement,
        scope: String,
    ) {
        check(secretFor(statement, "${scope}0/x.parquet") == "dp_lake_outputs") {
            "the scratch database chose the wrong secret for compaction outputs"
        }
        val dataDirectory = scope.substringBeforeLast('/')
        check(secretFor(statement, "$dataDirectory/x.parquet") == "dp_lake") {
            "the scratch database chose the wrong secret for compaction inputs"
        }
    }

    private fun secretFor(
        statement: Statement,
        path: String,
    ): String? {
        val quoted = path.replace("'", "''")
        return statement.executeQuery("SELECT name FROM which_secret('$quoted', 's3')").use { rows ->
            if (rows.next()) rows.getString(1) else null
        }
    }

    private inner class Session(
        private val database: TrustedScratchDatabase,
        private val deadline: Instant,
    ) : CompactionScratchSession {
        override fun copy(
            sql: String,
            files: List<String>,
            consume: (ResultSet) -> Unit,
        ): Long =
            decided(deadline, database.reservedBytes) {
                database.withRoot { connection ->
                    val sampler = DiskSampler(database::diskBytes, SAMPLE_PERIOD)
                    sampler.during { execute(connection, sql, files, consume) }
                    sampler.peak()
                }
            }

        private fun execute(
            connection: Connection,
            sql: String,
            files: List<String>,
            consume: (ResultSet) -> Unit,
        ) {
            val keys = connection.createArrayOf("VARCHAR", files.toTypedArray())
            try {
                connection.prepareStatement(sql).use { prepared ->
                    prepared.queryTimeout = remainingSeconds(deadline)
                    prepared.setArray(1, keys)
                    prepared.executeQuery().use(consume)
                }
            } finally {
                keys.free()
            }
        }

        override fun diskBytes(): Long = database.diskBytes()

        override fun close() = database.close()
    }

    @Suppress("TooGenericExceptionCaught") // D5 step 5: every failure is judged by the clock first, then passed or converted.
    private fun <T> decided(
        deadline: Instant,
        grantBytes: Long,
        step: () -> T,
    ): T =
        try {
            step()
        } catch (failure: StagingScratchLimitException) {
            throw if (passed(deadline)) deadlinePassed(deadline, failure) else CompactionScratchExhausted(grantBytes, failure.engineReading)
        } catch (failure: Exception) {
            throw if (passed(deadline)) deadlinePassed(deadline, failure) else failure
        }

    private fun passed(deadline: Instant): Boolean = !clock.instant().isBefore(deadline)

    /**
     * The clock said the deadline passed: the original failure is logged by its class and SQL state only, never its text.
     * A [CompactionDeadlinePassed] from the consumer is already the answer and passes as it is.
     */
    private fun deadlinePassed(
        deadline: Instant,
        failure: Exception,
    ): CompactionDeadlinePassed {
        if (failure is CompactionDeadlinePassed) return failure
        LOG.warn(
            "event=lake.maintenance.compaction_deadline deadline={} cause={} sql_state={}",
            deadline,
            FailureShape.cause(failure),
            FailureShape.sqlState(failure),
        )
        return CompactionDeadlinePassed()
    }

    /** The statement's timeout: the time left, rounded up to whole seconds; none left → a failure the clock then judges. */
    private fun remainingSeconds(deadline: Instant): Int {
        val remaining = Duration.between(clock.instant(), deadline)
        if (remaining.isNegative || remaining.isZero) throw SQLTimeoutException("The maintenance run's deadline passed.")
        return (remaining.seconds + if (remaining.nano == 0) 0 else 1).coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
    }

    internal companion object {
        private val LOG = LoggerFactory.getLogger(TrustedCompactionScratch::class.java)

        /** R4: the disk is sampled this often while a `COPY` runs and its rows are read. */
        val SAMPLE_PERIOD: Duration = Duration.ofMillis(50)

        private const val UTC = "UTC"
        private const val SETTINGS_READ_BACK = "SELECT current_setting('preserve_insertion_order'), current_setting('TimeZone')"
    }
}

/**
 * R4's disk sampler: [measure] once when created, then every [period] on its own thread until [peak] or [close], and once
 * more at [peak]; the largest reading wins. A spill file or directory that disappears during a walk
 * ([NoSuchFileException], bare or wrapped) skips that reading; any other failure is kept and thrown by [peak], or added
 * as suppressed to the failure that is already leaving ([close] without [peak]). [close] always stops and joins the
 * thread, so no sampler outlives its statement, on success, failure or timeout.
 */
internal class DiskSampler(
    private val measure: () -> Long,
    period: Duration,
) : AutoCloseable {
    private val largest = AtomicLong(Long.MIN_VALUE)
    private val failure = AtomicReference<Throwable?>()
    private val stop = CountDownLatch(1)
    private val thread: Thread

    init {
        sample()
        thread =
            Thread
                .ofPlatform()
                .daemon()
                .name("compaction-scratch-sampler")
                .start { while (!stop.await(period.toNanos(), TimeUnit.NANOSECONDS)) sample() }
    }

    /** Stops sampling, takes the last reading and answers the largest; a sampling failure is thrown here. */
    fun peak(): Long {
        halt()
        sample()
        failure.get()?.let { throw it }
        check(largest.get() != Long.MIN_VALUE) { "no disk reading succeeded" }
        return largest.get()
    }

    /**
     * Runs [statement]; when it fails, the thread is stopped and joined and a sampling failure rides on the statement's
     * failure as suppressed, which leaves unchanged.
     */
    @Suppress("TooGenericExceptionCaught") // rethrown unchanged after the sampler stops
    fun during(statement: () -> Unit) {
        try {
            statement()
        } catch (primary: Throwable) {
            halt()
            failure.get()?.let(primary::addSuppressed)
            throw primary
        }
    }

    /** Stops and joins the thread; a no-op after [peak]. */
    override fun close() = halt()

    /** Whether the sampling thread still runs (a test's check that none survives). */
    val alive: Boolean get() = thread.isAlive

    private fun halt() {
        stop.countDown()
        thread.join()
    }

    @Suppress("TooGenericExceptionCaught") // R4: a vanished spill entry skips a reading; anything else is kept
    private fun sample() {
        try {
            largest.accumulateAndGet(measure(), ::maxOf)
        } catch (_: NoSuchFileException) {
            return
        } catch (failed: UncheckedIOException) {
            if (failed.cause !is NoSuchFileException) recordFailure(failed)
        } catch (failed: Exception) {
            recordFailure(failed)
        }
    }

    private fun recordFailure(failed: Exception) {
        if (!failure.compareAndSet(null, failed)) failure.get()?.addSuppressed(failed)
    }
}
