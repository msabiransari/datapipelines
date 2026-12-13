package co.datapipelines.staging

import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.ReleaseNotifications
import org.slf4j.Logger
import java.sql.Connection
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * DP-owned setup before author SQL is exposed. Do not retain the connection. A domain refusal must
 * already be sanitized; other exception messages and causes are removed by the factory boundary.
 */
fun interface TrustedStagingInitializer {
    fun initialize(connection: Connection)

    companion object {
        val NONE = TrustedStagingInitializer { }
    }
}

/** Scratch admission without opening a database; either opened once or closed without opening. */
interface StagingPreparation :
    AutoCloseable,
    ReleaseNotifications {
    val executionId: UUID
    val reservedBytes: Long

    /** Transfers the reservation to the database after trusted setup and the author configuration lock. */
    fun open(initializer: TrustedStagingInitializer = TrustedStagingInitializer.NONE): Staging

    /**
     * Opens a [TrustedScratchDatabase] instead (#969 D5; staging.md §8.5): the same open sequence and the same claim
     * as [open] — once, the reservation moving to the database — with external access left on. Either entry claims
     * the preparation; the other is then refused.
     */
    fun openTrusted(initializer: TrustedStagingInitializer): TrustedScratchDatabase

    /**
     * #1265 R6 (staging.md §8.5 "The sub-scratch writer database"): a second, trusted, file-backed database inside the
     * reservation of the author database [open] returned — `<scratch dir>/exec_<id>.tmp/<name>/` — bounded by
     * [memoryLimitBytes] and [threads], with `max_temp_directory_size` = the reservation, [initializer] run before its
     * configuration lock. After every successful body the PARENT's file, WAL and whole spill tree (the child included)
     * are measured against the one reservation. The parent's finalizer waits for the child's close.
     *
     * Only a live author database opened from this preparation admits one child, once: before [open], while it opens,
     * after it failed, after [openTrusted], once the author database is closing or released, and for a second or
     * concurrent child the call fails with [IllegalStateException] before any file is touched. [name] outside
     * `^[a-z0-9_-]{1,63}$`, [memoryLimitBytes] below the engine's floor or [threads] below one → [IllegalArgumentException].
     * The default refuses: an implementation without sub-scratch support (H2, a test double).
     */
    fun openTrustedSubScratch(
        name: String,
        memoryLimitBytes: Long,
        threads: Int,
        initializer: TrustedStagingInitializer,
    ): TrustedScratchDatabase = error("This staging preparation cannot open a sub-scratch database.")

    /** Releases unopened admission. An opened database retains its reservation until its own close. */
    override fun close()
}

/** What [StagingPreparation.openTrustedSubScratch] asks for, validated. */
internal data class SubScratchRequest(
    val name: String,
    val memoryLimitBytes: Long,
    val threads: Int,
    val initializer: TrustedStagingInitializer,
) {
    init {
        require(NAME.matches(name)) { "a sub-scratch name is not a valid identifier" }
        require(memoryLimitBytes >= DuckDbStagingProperties.MIN_MEMORY_LIMIT_BYTES) {
            "a sub-scratch memory limit is below the engine's floor"
        }
        require(threads > 0) { "a sub-scratch database runs at least one thread" }
    }

    private companion object {
        val NAME = Regex("^[a-z0-9_-]{1,63}$")
    }
}

internal class ReservedStagingPreparation(
    private val reservation: ScratchReservation,
    private val trustedOpener: (TrustedStagingInitializer) -> TrustedScratchDatabase,
    private val opener: (TrustedStagingInitializer) -> Staging,
    private val subOpener: (Staging, SubScratchRequest) -> TrustedScratchDatabase = { _, _ ->
        throw IllegalStateException("This staging preparation cannot open a sub-scratch database.")
    },
) : StagingPreparation {
    private val claimed = AtomicBoolean(false)

    /** The author database [open] handed out; null before, while it opens, after a failure and for [openTrusted]. */
    private val author = AtomicReference<Staging?>(null)
    override val executionId: UUID get() = reservation.executionId
    override val reservedBytes: Long get() = reservation.bytes

    override fun afterRelease(callback: () -> Unit) = reservation.afterRelease(callback)

    override fun open(initializer: TrustedStagingInitializer): Staging = claimOnce { opener(initializer) }.also { author.set(it) }

    override fun openTrusted(initializer: TrustedStagingInitializer): TrustedScratchDatabase = claimOnce { trustedOpener(initializer) }

    override fun openTrustedSubScratch(
        name: String,
        memoryLimitBytes: Long,
        threads: Int,
        initializer: TrustedStagingInitializer,
    ): TrustedScratchDatabase {
        val request = SubScratchRequest(name, memoryLimitBytes, threads, initializer)
        val parent =
            checkNotNull(author.get()) {
                "Only a live author staging database opened from this preparation admits a sub-scratch database."
            }
        return subOpener(parent, request)
    }

    private fun <T> claimOnce(opening: () -> T): T {
        check(claimed.compareAndSet(false, true)) { "Staging admission was already opened or closed." }
        var handedOut = false
        try {
            return opening().also { handedOut = true }
        } finally {
            if (!handedOut) reservation.release()
        }
    }

    override fun close() {
        if (claimed.compareAndSet(false, true)) reservation.release()
    }
}

@Suppress("TooGenericExceptionCaught", "ThrowsCount") // sanitize initializer errors; preserve cancellation and domain refusals
internal fun TrustedStagingInitializer.initializeSafely(
    root: Connection,
    executionId: UUID,
    log: Logger,
) {
    try {
        initialize(root)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: DatapipelinesException) {
        // A trusted domain refusal is already sanitized by its owning boundary.
        throw failure
    } catch (failure: Exception) {
        // In particular, never log a CREATE SECRET error's message, SQL text or cause chain.
        log.warn(
            "delivery staging initialization failed execution_id={} cause={} sql_state=none",
            executionId,
            failure.javaClass.simpleName,
        )
        throw DatapipelinesException(
            StagingErrorCodes.CREATION_FAILED,
            "Could not initialize delivery staging for execution $executionId.",
            mapOf("execution_id" to executionId.toString()),
        )
    }
}
