package co.datapipelines.staging

import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.StagingEngine
import org.duckdb.DuckDBConnection
import org.duckdb.DuckDBDriver
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.sql.SQLException
import java.util.Properties
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * The DuckDB staging factory (staging.md §8.5): one file-backed database per execution, bounded,
 * scratch-reserved and locked before any author SQL can reach it.
 *
 * ## Open sequence
 *
 * 0. **Sweep, once per factory, before its first admission** (the first [create] or
 *    [prepareDelivery]; #803): remove what crashed processes left in the scratch directory when
 *    their owner is provably dead, and debit from [budget] the bytes of what nobody can vouch for
 *    ([DuckDbScratchHousekeeper]). Concurrent first calls run one sweep and all wait for it.
 * 1. **Reserve** the scratch bytes from [budget] — `scratch_blocked` or `scratch_exhausted` before
 *    any file exists.
 * 2. Create the scratch directory owner-only, or check that a pre-existing one belongs to the
 *    process user and grants nothing to group or other (POSIX, [DuckDbStagingFiles.prepareScratchDir]);
 *    hold this factory's owner lock; write the database's ownership marker, after removing a
 *    leftover of this execution id only when its owner is provably dead or is this factory (an
 *    earlier attempt, no longer open). A same-id leftover that is live or that nobody can vouch for
 *    fails the open, every file left as it was ([DuckDbScratchHousekeeper.claim]).
 * 3. Open DP's own **root** connection on `<scratch dir>/exec_<id>.duckdb` with
 *    `allow_persistent_secrets=false` and streamed results, then apply, in order: `memory_limit`,
 *    `temp_directory` (beside the file), `max_temp_directory_size` = the reservation, `threads`,
 *    `TimeZone = 'UTC'`, extension autoinstall/autoload and community extensions off,
 *    optional DP-owned delivery initialization, `enable_external_access = false`, and last
 *    `lock_configuration = true`.
 * 4. **Read the configuration back** in one SELECT on the locked root — the lock, external access
 *    off, `memory_limit` and `max_temp_directory_size` ([DuckDbConfigurationReadBack]); a database
 *    where any of them did not take is never handed out.
 *
 * **The trusted scratch database** ([StagingPreparation.openTrusted], #969 D5) runs this same
 * sequence with ONE difference: step 3 leaves `enable_external_access` on, and step 4 reads back the
 * other three. It is handed out as a [TrustedScratchDatabase] (DP's root, one body at a time), never
 * as a [Staging]; its close is this factory's finalizer.
 *
 * Any failure after the reservation closes the root, deletes the files THAT attempt created (none
 * when it failed before its marker was written) and releases the reservation (`try`/`finally`).
 * Setup failures surface as `creation_failed`; sanitized trusted initialization refusals retain
 * their domain code. Every lease afterwards is a `duplicate()` of the locked root: it inherits the
 * locked configuration and cannot change it
 * (measured, lane #795 probe 12 — `SET`, `RESET` and `SET lock_configuration = false` are refused).
 *
 * `memory_limit` bounds DuckDB's buffer manager only, not the JVM heap and not every native
 * allocation (dp-lake design §11). Combined JVM/native process-memory admission is separate
 * acceptance work; this factory does not enforce it.
 *
 * @param budget the aggregate every database of this factory reserves from; one per factory.
 * @param beforeSweep runs inside the sweep's critical section, before the sweep reads anything — a
 *   test seam that holds a sweep open; nothing in production.
 * @param connect the JDBC open — `DriverManager` in production. A fault-injection seam for tests.
 *   Kept LAST: callers pass it as a trailing lambda.
 */
class DuckDbStagingFactory internal constructor(
    /** The resolved configuration; readable so wiring is testable. */
    val properties: DuckDbStagingProperties,
    val budget: ScratchBudget,
    private val beforeSweep: () -> Unit = {},
    private val connect: (url: String, props: Properties) -> Connection,
) : StagingFactory {
    constructor(properties: DuckDbStagingProperties) :
        this(properties, ScratchBudget(properties.scratchCapacityBytes), connect = DriverManager::getConnection)

    /** This factory's owner id in the scratch directory; memory only until the first open. */
    private val ownerId = DuckDbScratchOwnership.newOwner()
    private val housekeeper = DuckDbScratchHousekeeper(properties.scratchDir, ownerId, log)
    private val sweepLock = Any()

    @Volatile private var swept = false
    private val ownerLock = Any()

    /** The owner file's channel, open (and locked) for the life of the process once the first open ran. */
    @Volatile private var ownerChannel: FileChannel? = null
    private val openHere: MutableSet<UUID> = ConcurrentHashMap.newKeySet()

    override fun create(
        executionId: UUID,
        engine: StagingEngine,
    ): Staging {
        when (engine) {
            StagingEngine.DUCKDB -> Unit
            StagingEngine.H2 -> throw engineUnavailable(executionId, engine)
        }
        return create(executionId, properties.defaultReservationBytes)
    }

    /**
     * Opens a database reserving [reservationBytes] of scratch instead of the default
     * `memory-limit × expansion-factor` — the caller-supplied reservation a lake delivery passes
     * (delivery bytes × factor, dp-lake P4). [create] with an engine is unchanged (§13.1).
     *
     * @throws StagingScratchExhaustedException the reservation does not fit; no file was created.
     */
    fun create(
        executionId: UUID,
        reservationBytes: Long,
    ): Staging = prepareDelivery(executionId, reservationBytes).open()

    override fun prepareDelivery(
        executionId: UUID,
        reservationBytes: Long,
    ): StagingPreparation {
        sweepOnce(executionId)
        val reservation = budget.reserve(executionId, reservationBytes)
        return ReservedStagingPreparation(
            reservation,
            trustedOpener = { initializer -> openTrusted(executionId, reservation, initializer) },
            opener = { initializer -> open(executionId, reservation, initializer) },
            subOpener = { parent, request -> openSubScratch(parent as DuckDbStaging, request) },
        )
    }

    /**
     * The startup sweep, once: concurrent first callers wait on [sweepLock], so no reservation is
     * granted before the leftover debit. A refused directory is not read, the call fails as
     * `creation_failed`, and the next admission tries again.
     */
    private fun sweepOnce(executionId: UUID) {
        if (swept) return
        synchronized(sweepLock) {
            if (swept) return
            beforeSweep()
            val result =
                try {
                    housekeeper.sweep()
                } catch (e: IOException) {
                    throw creationFailed(executionId, e)
                } catch (e: IllegalArgumentException) {
                    throw creationFailed(executionId, e)
                }
            budget.countLeftovers(result.countedBytes)
            swept = true
        }
    }

    /** Marks [executionId] open in this factory; a second open of the same id is refused. */
    private fun holdId(executionId: UUID) {
        if (!openHere.add(executionId)) throw IOException("execution $executionId is already open in this factory")
    }

    /** Locks this factory's owner file once, after the directory was prepared. */
    private fun holdOwnerFile() {
        if (ownerChannel != null) return
        synchronized(ownerLock) {
            if (ownerChannel == null) ownerChannel = DuckDbScratchOwnership.lockOwnerFile(properties.scratchDir, ownerId)
        }
    }

    private fun open(
        executionId: UUID,
        reservation: ScratchReservation,
        initializer: TrustedStagingInitializer,
    ): DuckDbStaging =
        openDatabase(executionId, reservation, initializer, OpenEntry.AUTHOR) { opened, files ->
            val pool =
                DuckDbLeasePool(executionId, properties.maxConnections, opened::duplicate) {
                    finalize(executionId, opened, files, reservation)
                }
            DuckDbStaging(executionId, pool, properties, files, reservation)
        }

    private fun openTrusted(
        executionId: UUID,
        reservation: ScratchReservation,
        initializer: TrustedStagingInitializer,
    ): TrustedScratchDatabase =
        openDatabase(executionId, reservation, initializer, OpenEntry.TRUSTED_SCRATCH) { opened, files ->
            DuckDbTrustedScratchDatabase(
                executionId,
                opened,
                files,
                reservation.bytes,
                DuckDbEngineFailures(executionId, properties.memoryLimitBytes, reservation.bytes),
            ) { finalize(executionId, opened, files, reservation) }
        }

    /**
     * #1265 R6: a sub-scratch database inside [parent]'s reservation ([StagingPreparation.openTrustedSubScratch]). The
     * child slot and the parent's cleanup hold are taken first ([DuckDbStaging.holdChild]: refused before any file is
     * touched); then the directories, the root, the settings (the request's memory and threads, spill inside the child,
     * `max_temp_directory_size` = the parent's reservation), the trusted initializer, the lock, the read-back and the
     * combined measurement. A failure closes what was opened, removes a verified new child and returns the hold; a parent
     * that started closing meanwhile gets no child ([IllegalStateException]).
     */
    @Suppress("TooGenericExceptionCaught", "ThrowsCount") // every failure discards the child; setup failures are sanitized
    private fun openSubScratch(
        parent: DuckDbStaging,
        request: SubScratchRequest,
    ): TrustedScratchDatabase {
        val release = parent.holdChild()
        val executionId = parent.executionId
        val reservationBytes = parent.reservation.bytes
        val files = DuckDbSubScratchFiles(parent.files.tempDir, request.name)
        var root: DuckDBConnection? = null
        var handedOut = false
        var childCreated = false
        try {
            val failure: Exception =
                try {
                    files.prepare()
                    childCreated = true
                    val opened = connect("$URL_PREFIX${files.database}", openProperties()).unwrap(DuckDBConnection::class.java)
                    root = opened
                    applySubScratchConfiguration(opened, files, request, reservationBytes, executionId)
                    val measured = parent.files.diskBytes()
                    if (measured > reservationBytes) {
                        throw StagingScratchLimitException(executionId, reservationBytes, measured, engineReading = null)
                    }
                    check(!parent.closing) { "staging database for execution $executionId closed while its sub-scratch database opened" }
                    return DuckDbSubScratchDatabase(
                        executionId,
                        opened,
                        reservationBytes,
                        DuckDbEngineFailures(executionId, request.memoryLimitBytes, reservationBytes),
                        measureParent = parent.files::diskBytes,
                        parentClosing = { parent.closing },
                    ) { finalizeSubScratch(executionId, opened, files, release) }.also { handedOut = true }
                } catch (e: SQLException) {
                    e
                } catch (e: IOException) {
                    e
                } catch (e: IllegalArgumentException) {
                    e
                }
            throw creationFailed(executionId, failure)
        } finally {
            if (!handedOut) abandonSubScratch(root, files, executionId, childCreated, release)
        }
    }

    private fun abandonSubScratch(
        root: Connection?,
        files: DuckDbSubScratchFiles,
        executionId: UUID,
        childCreated: Boolean,
        release: () -> Unit,
    ) {
        runCatching { root?.close() }
        try {
            if (childCreated) {
                files.delete().forEach { (path, e) ->
                    log.warn("DuckDB sub-scratch path {} of failed open {} not deleted: {}", path, executionId, e.message)
                }
            }
        } finally {
            release()
        }
    }

    private fun applySubScratchConfiguration(
        root: Connection,
        files: DuckDbSubScratchFiles,
        request: SubScratchRequest,
        reservationBytes: Long,
        executionId: UUID,
    ) {
        val settings =
            listOf(
                "SET memory_limit = '${request.memoryLimitBytes}B'",
                "SET temp_directory = ${literal(files.tempDir.toString())}",
                "SET max_temp_directory_size = '${reservationBytes}B'",
                "SET threads = ${request.threads}",
                "SET TimeZone = 'UTC'",
                "SET autoinstall_known_extensions = false",
                "SET autoload_known_extensions = false",
                "SET allow_community_extensions = false",
            )
        root.createStatement().use { st -> settings.forEach { st.execute(it) } }
        request.initializer.initializeSafely(root, executionId, log)
        root.createStatement().use { st -> st.execute("SET lock_configuration = true") }
        val failed =
            root.createStatement().use { st ->
                val readBack = DuckDbConfigurationReadBack.subScratchSql(request.memoryLimitBytes, reservationBytes, request.threads)
                st.executeQuery(readBack).use {
                    DuckDbConfigurationReadBack.failuresOf(it, DuckDbConfigurationReadBack.SUB_SCRATCH_CHECKS)
                }
            }
        if (failed.isNotEmpty()) {
            throw SQLException("the sub-scratch database's locked configuration did not take: ${failed.joinToString()}")
        }
    }

    /** The child's finalizer, once: root closed, its subtree removed, the parent's cleanup hold returned. Never throws. */
    @Suppress("TooGenericExceptionCaught") // A driver close failure must leave file cleanup and release reachable.
    private fun finalizeSubScratch(
        executionId: UUID,
        root: Connection,
        files: DuckDbSubScratchFiles,
        release: () -> Unit,
    ) {
        try {
            try {
                root.close()
            } catch (e: Exception) {
                log.warn(
                    "{}: DuckDB sub-scratch root close failed for execution {}: {}",
                    StagingErrorCodes.CLEANUP_FAILED,
                    executionId,
                    e.message,
                )
            }
            // What is left is inside the parent's spill directory: the parent's finalizer deletes that tree.
            files.delete().forEach { (path, e) ->
                log.warn(
                    "{}: DuckDB sub-scratch path {} of execution {} not deleted: {}",
                    StagingErrorCodes.CLEANUP_FAILED,
                    path,
                    executionId,
                    e.message,
                )
            }
        } finally {
            release()
        }
    }

    /** Which entry opens: the author database (external access off) or the trusted scratch database (left on). */
    private enum class OpenEntry(
        val externalAccessOff: Boolean,
    ) {
        AUTHOR(externalAccessOff = true),
        TRUSTED_SCRATCH(externalAccessOff = false),
    }

    /** The open sequence (class KDoc), shared by both entries; [handOut] builds what the caller gets. */
    private fun <T> openDatabase(
        executionId: UUID,
        reservation: ScratchReservation,
        initializer: TrustedStagingInitializer,
        entry: OpenEntry,
        handOut: (DuckDBConnection, DuckDbStagingFiles) -> T,
    ): T {
        val files = DuckDbStagingFiles(properties.scratchDir, executionId)
        var root: DuckDBConnection? = null
        var claimedId = false
        var markerWritten = false
        var handedOut = false
        try {
            val failure: Exception =
                try {
                    DuckDbStagingFiles.prepareScratchDir(properties.scratchDir)
                    holdOwnerFile()
                    holdId(executionId)
                    claimedId = true
                    housekeeper.claim(files)
                    markerWritten = true
                    val opened = connect("$URL_PREFIX${files.database}", openProperties()).unwrap(DuckDBConnection::class.java)
                    root = opened
                    applyLockedConfiguration(opened, files, reservation.bytes, initializer, executionId, entry)
                    val bytes = files.diskBytes()
                    if (bytes > reservation.bytes) {
                        throw StagingScratchLimitException(executionId, reservation.bytes, bytes, engineReading = null)
                    }
                    return handOut(opened, files).also { handedOut = true }
                } catch (e: SQLException) {
                    e
                } catch (e: IOException) {
                    e
                } catch (e: IllegalArgumentException) {
                    e
                }
            throw creationFailed(executionId, failure)
        } finally {
            if (!handedOut) {
                if (markerWritten) abandon(executionId, root, files)
                if (claimedId) openHere.remove(executionId)
            }
        }
    }

    private fun openProperties(): Properties =
        Properties().apply {
            setProperty("allow_persistent_secrets", "false")
            // Streamed, not materialized: measured (lane #795 probe 17), a materialized read of a
            // table larger than memory_limit is held outside the buffer manager's reading.
            setProperty(DuckDBDriver.JDBC_STREAM_RESULTS, "true")
        }

    private fun applyLockedConfiguration(
        root: Connection,
        files: DuckDbStagingFiles,
        reservationBytes: Long,
        initializer: TrustedStagingInitializer,
        executionId: UUID,
        entry: OpenEntry,
    ) {
        val settings =
            listOf(
                "SET memory_limit = '${properties.memoryLimitBytes}B'",
                "SET temp_directory = ${literal(files.tempDir.toString())}",
                "SET max_temp_directory_size = '${reservationBytes}B'",
                "SET threads = ${properties.threads}",
                "SET TimeZone = 'UTC'",
                "SET autoinstall_known_extensions = false",
                "SET autoload_known_extensions = false",
                "SET allow_community_extensions = false",
            )
        root.createStatement().use { st -> settings.forEach { st.execute(it) } }
        initializer.initializeSafely(root, executionId, log)
        root.createStatement().use { st ->
            if (entry.externalAccessOff) st.execute("SET enable_external_access = false")
            st.execute("SET lock_configuration = true")
        }
        val (readBack, checks) =
            if (entry.externalAccessOff) {
                DuckDbConfigurationReadBack.sql(properties.memoryLimitBytes, reservationBytes) to DuckDbConfigurationReadBack.CHECKS
            } else {
                DuckDbConfigurationReadBack.trustedSql(properties.memoryLimitBytes, reservationBytes) to
                    DuckDbConfigurationReadBack.TRUSTED_CHECKS
            }
        val failed =
            root.createStatement().use { st ->
                st.executeQuery(readBack).use { DuckDbConfigurationReadBack.failuresOf(it, checks) }
            }
        // Server log only (creationFailed): the caller gets the fixed text.
        if (failed.isNotEmpty()) throw SQLException("the staging database's locked configuration did not take: ${failed.joinToString()}")
    }

    /** The finalizer the last lease out (or `close()`) runs exactly once; never throws an Exception. */
    @Suppress("TooGenericExceptionCaught") // A driver close failure must leave file cleanup and release reachable.
    private fun finalize(
        executionId: UUID,
        root: Connection,
        files: DuckDbStagingFiles,
        reservation: ScratchReservation,
    ) {
        try {
            try {
                root.close()
            } catch (e: Exception) {
                log.warn(
                    "{}: DuckDB staging root close failed for execution {}: {}",
                    StagingErrorCodes.CLEANUP_FAILED,
                    executionId,
                    e.message,
                )
            }
            val failures = files.delete()
            failures.forEach { (path, e) ->
                log.warn(
                    "{}: DuckDB staging path {} of execution {} not deleted: {}",
                    StagingErrorCodes.CLEANUP_FAILED,
                    path,
                    executionId,
                    e.message,
                )
            }
            // The marker outlives a failed delete: what is left stays this owner's, removed by a
            // later same-id open here or by the first sweep after this process ends.
            if (failures.isEmpty()) deleteMarker(files)
        } finally {
            openHere.remove(executionId)
            reservation.release()
        }
    }

    private fun abandon(
        executionId: UUID,
        root: Connection?,
        files: DuckDbStagingFiles,
    ) {
        runCatching { root?.close() }
        // Only what this attempt created: its marker was written exclusively and no database path
        // existed before it (DuckDbScratchHousekeeper.claim), so the three paths are this attempt's.
        val failures = files.delete()
        failures.forEach { (path, e) ->
            log.warn("DuckDB staging path {} of failed open {} not deleted: {}", path, executionId, e.message)
        }
        if (failures.isEmpty()) deleteMarker(files)
    }

    private fun deleteMarker(files: DuckDbStagingFiles) {
        try {
            Files.deleteIfExists(files.marker)
        } catch (e: IOException) {
            log.warn("{}: DuckDB staging marker {} not deleted: {}", StagingErrorCodes.CLEANUP_FAILED, files.marker, e.message)
        }
    }

    /**
     * The catalogued `creation_failed`: a fixed text and the execution id, nothing from the failure.
     * A driver or file-system message names paths under the operator's scratch directory, and the
     * executor transports a setup failure's message AND its cause chain to the caller (057,
     * `error-detail: full`), so [failure] is not attached as the cause. It goes to the server log
     * at WARN instead, whole — the operator's own path, for the operator.
     */
    private fun creationFailed(
        executionId: UUID,
        failure: Exception,
    ): DatapipelinesException {
        log.warn(
            "{}: DuckDB staging database for execution {} could not be created",
            StagingErrorCodes.CREATION_FAILED,
            executionId,
            failure,
        )
        return DatapipelinesException(
            code = StagingErrorCodes.CREATION_FAILED,
            message = "Could not create the DuckDB staging database for execution $executionId; the cause is in the server log.",
            details = mapOf("execution_id" to executionId.toString()),
        )
    }

    private fun engineUnavailable(
        executionId: UUID,
        engine: StagingEngine,
    ): DatapipelinesException =
        DatapipelinesException(
            code = StagingErrorCodes.ENGINE_UNAVAILABLE,
            message = "The DuckDB staging factory cannot open a ${engine.wire} staging database (execution $executionId)",
            details = mapOf("execution_id" to executionId.toString(), "engine" to engine.wire),
        )

    private companion object {
        val log = LoggerFactory.getLogger(DuckDbStagingFactory::class.java)
        const val URL_PREFIX = "jdbc:duckdb:"

        /** A single-quoted SQL literal; the path is operator configuration plus a UUID, quoted anyway. */
        fun literal(value: String): String = "'${value.replace("'", "''")}'"
    }
}

/**
 * The configuration read-back of a new staging database (staging.md §8.5; #795 review F8): one
 * SELECT on the locked root, one column per check, each true when it holds.
 *
 * The engine reports `memory_limit` and `max_temp_directory_size` only as display text (`64.0 MiB`;
 * no byte form is readable), so each is compared, inside the engine, with the engine's own
 * `format_bytes` of the configured bytes. That is equality to display precision — one decimal of
 * the unit — and a skipped or ignored SET leaves the engine default (a share of the host's memory,
 * `90% of available disk space`), which never meets it (measured, lane #795 round two).
 */
internal object DuckDbConfigurationReadBack {
    val CHECKS = listOf("lock_configuration", "enable_external_access off", "memory_limit", "max_temp_directory_size")

    /** The trusted scratch database's checks (#969 D5): [CHECKS] but external access, which it leaves on. */
    val TRUSTED_CHECKS = listOf("lock_configuration", "memory_limit", "max_temp_directory_size")

    fun sql(
        memoryLimitBytes: Long,
        reservationBytes: Long,
    ): String =
        "SELECT current_setting('lock_configuration'), NOT current_setting('enable_external_access'), " +
            "current_setting('memory_limit') = format_bytes($memoryLimitBytes), " +
            "current_setting('max_temp_directory_size') = format_bytes($reservationBytes)"

    /** [sql] without the external-access column, for the trusted scratch database: one column per [TRUSTED_CHECKS]. */
    fun trustedSql(
        memoryLimitBytes: Long,
        reservationBytes: Long,
    ): String =
        "SELECT current_setting('lock_configuration'), " +
            "current_setting('memory_limit') = format_bytes($memoryLimitBytes), " +
            "current_setting('max_temp_directory_size') = format_bytes($reservationBytes)"

    /**
     * The sub-scratch database's checks (#1265 R6, Security): [TRUSTED_CHECKS], external access on, the thread count,
     * UTC, extension autoinstall/autoload and community extensions off, and no persistent secrets.
     */
    val SUB_SCRATCH_CHECKS =
        TRUSTED_CHECKS +
            listOf(
                "enable_external_access on",
                "threads",
                "TimeZone UTC",
                "autoinstall_known_extensions off",
                "autoload_known_extensions off",
                "allow_community_extensions off",
                "allow_persistent_secrets off",
            )

    /** One column per [SUB_SCRATCH_CHECKS]. */
    fun subScratchSql(
        memoryLimitBytes: Long,
        reservationBytes: Long,
        threads: Int,
    ): String =
        trustedSql(memoryLimitBytes, reservationBytes) +
            ", current_setting('enable_external_access'), current_setting('threads') = $threads, " +
            "current_setting('TimeZone') = 'UTC', NOT current_setting('autoinstall_known_extensions'), " +
            "NOT current_setting('autoload_known_extensions'), NOT current_setting('allow_community_extensions'), " +
            "NOT current_setting('allow_persistent_secrets')"

    /** The checks of [sql]'s row that do not hold — a NULL counts as not holding; all of them without a row. */
    fun failures(rs: ResultSet): List<String> = failuresOf(rs, CHECKS)

    /** The [checks] of a read-back row that do not hold, by the same rule as [failures]. */
    fun failuresOf(
        rs: ResultSet,
        checks: List<String>,
    ): List<String> = if (rs.next()) checks.filterIndexed { i, _ -> !rs.getBoolean(i + 1) } else checks
}
