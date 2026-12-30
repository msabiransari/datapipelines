package co.datapipelines.datasources

import co.datapipelines.datasources.pooling.ConnectionPool
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Expected datasource identity `(name, incarnationId)` from an approved Pages grant.
 * [toString] omits [incarnationId] so internal identities never leak into logs or diagnostics.
 */
data class ExpectedDatasourceIncarnation(
    val name: String,
    val incarnationId: UUID,
) {
    override fun toString(): String = "ExpectedDatasourceIncarnation(name=${sanitizeLogicalName(name)})"
}

/** Why a certified source lookup permanently refused authority. */
enum class AuthorityLossReason {
    /** The live workspace-visible datasource row is absent or its incarnation no longer matches. */
    STALE_OR_MISSING_SOURCE,

    /** The live row matches the expected incarnation, but its current generation lacks custodian certification. */
    CERTIFICATION_MISSING,
}

/** Outcome of resolving a certified pool handle for one exact `(incarnation_id, generation)` pair. */
sealed interface CertifiedPoolOutcome {
    class Admitted(
        val datasource: Datasource,
        val pool: ConnectionPool,
        val incarnationId: UUID,
        val generation: Long,
    ) : CertifiedPoolOutcome {
        override fun toString(): String = "CertifiedPoolOutcome.Admitted(name=${sanitizeLogicalName(datasource.name)})"
    }

    data class AuthorityLost(
        val reason: AuthorityLossReason,
    ) : CertifiedPoolOutcome

    data object AuthorityUnavailable : CertifiedPoolOutcome
}

/** Outcome of acquiring a bounded customer connection under a monotonic Pages deadline. */
sealed interface CertifiedLeaseOutcome {
    class Leased(
        val datasource: Datasource,
        val pool: ConnectionPool,
        val connection: Connection,
        val incarnationId: UUID,
        val generation: Long,
    ) : CertifiedLeaseOutcome {
        override fun toString(): String = "CertifiedLeaseOutcome.Leased(name=${sanitizeLogicalName(datasource.name)})"
    }

    data class AuthorityLost(
        val reason: AuthorityLossReason,
    ) : CertifiedLeaseOutcome

    data object AuthorityUnavailable : CertifiedLeaseOutcome

    data object AdmissionLost : CertifiedLeaseOutcome

    data object DeadlineExpired : CertifiedLeaseOutcome

    data object Cancelled : CertifiedLeaseOutcome

    data class BindingLocalTemporary(
        val cause: Exception,
    ) : CertifiedLeaseOutcome
}

/** Per-source outcome for a scoped metadata certification batch (P7 sitemap / P8 status). */
enum class ScopedCertificationStatus {
    CERTIFIED,
    CERTIFICATION_MISSING,
    SOURCE_STALE,
}

/** Batch result for a scoped metadata certification lookup. */
sealed interface ScopedCertificationBatchResult {
    data class Resolved(
        val statuses: Map<ExpectedDatasourceIncarnation, ScopedCertificationStatus>,
    ) : ScopedCertificationBatchResult

    data object RegisterUnavailable : ScopedCertificationBatchResult
}

/**
 * Qualified row returned by the single-statement live + workspace-visible + certification check.
 * [toString] omits internal identity facts and credentials.
 */
class QualifiedDatasourceRow internal constructor(
    val row: DatasourceRow,
    val incarnationId: UUID,
    val generation: Long,
    val certified: Boolean,
) {
    override fun toString(): String = "QualifiedDatasourceRow(name=${sanitizeLogicalName(row.name)}, certified=$certified)"
}

/** Compact row returned by the single-statement batch certification lookup. */
class LiveCertificationRow internal constructor(
    val name: String,
    val incarnationId: UUID,
    val generation: Long,
    val certified: Boolean,
) {
    override fun toString(): String = "LiveCertificationRow(name=${sanitizeLogicalName(name)}, certified=$certified)"
}

/**
 * Per-instance deduplicated structured log state for `datasource.certification_missing` and
 * `datasource.certification_unreadable` (P6 A3, `docs/observability.md` §3.4A).
 *
 * Shared across lease admissions, authorized sitemap selection and authorized site status lookups
 * on the same application instance.
 */
class CertificationEventTracker {
    private val log = LoggerFactory.getLogger(CertificationEventTracker::class.java)
    private val missingByIncarnation = ConcurrentHashMap<UUID, Set<Long>>()
    private val unreadableEmitted = AtomicBoolean(false)

    /** A readable lookup completed without finding a missing or certified pair (e.g. stale identity). */
    fun recordReadable() {
        unreadableEmitted.set(false)
    }

    /** A readable lookup observed `(incarnationId, generation)` certified: rearms missing for that pair and unreadable. */
    fun recordCertified(
        incarnationId: UUID,
        generation: Long,
    ) {
        unreadableEmitted.set(false)
        missingByIncarnation.computeIfPresent(incarnationId) { _, existing ->
            val kept = existing.filter { it > generation }.toSet()
            kept.ifEmpty { null }
        }
    }

    /**
     * A readable lookup observed `(incarnationId, generation)` uncertified: rearms unreadable, discards
     * superseded generations (`< generation`), and emits `event=datasource.certification_missing` once per pair.
     */
    fun recordMissing(
        logicalName: String,
        incarnationId: UUID,
        generation: Long,
    ) {
        unreadableEmitted.set(false)
        var shouldEmit = false
        missingByIncarnation.compute(incarnationId) { _, existing ->
            val retained = existing.orEmpty().filter { it >= generation }.toMutableSet()
            if (retained.add(generation)) {
                shouldEmit = true
            }
            retained
        }
        if (shouldEmit) {
            log.warn(
                "event=datasource.certification_missing datasource={} reason=certification_missing",
                sanitizeLogicalName(logicalName),
            )
        }
    }

    /**
     * A register read failed (absent, denied, or timed out while reading): leaves missing-event state intact
     * and emits `event=datasource.certification_unreadable` once per outage across all pairs.
     */
    fun recordUnreadable(logicalName: String) {
        if (unreadableEmitted.compareAndSet(false, true)) {
            log.warn(
                "event=datasource.certification_unreadable datasource={} reason=register_unreadable",
                sanitizeLogicalName(logicalName),
            )
        }
    }

    /** Count of currently tracked uncertified incarnations (diagnostic/test inspection for superseded cleanup). */
    internal fun trackedMissingGenerations(incarnationId: UUID): Set<Long> = missingByIncarnation[incarnationId].orEmpty()
}

/**
 * Bounded, single-owner connection acquisition from a certified [ConnectionPool].
 *
 * Bounds blocking pool waits by [deadlineNanos] and assigns exactly one owner to close a late
 * connection that arrives after cancellation or deadline expiry.
 */
object CertifiedConnectionAcquisition {
    private const val POLL_SLICE_MS = 25L
    private val threadCounter = AtomicInteger(0)
    private val executor: ExecutorService =
        Executors.newCachedThreadPool { task ->
            Thread(task, "dp-pages-acquire-${threadCounter.incrementAndGet()}").apply { isDaemon = true }
        }

    @Suppress("ReturnCount", "LongParameterList")
    fun acquire(
        datasource: Datasource,
        pool: ConnectionPool,
        incarnationId: UUID,
        generation: Long,
        deadlineNanos: Long,
        cancelled: () -> Boolean,
        nanoClock: () -> Long = System::nanoTime,
    ): CertifiedLeaseOutcome {
        if (cancelled()) return CertifiedLeaseOutcome.Cancelled
        if (deadlineNanos - nanoClock() <= 0L) return CertifiedLeaseOutcome.DeadlineExpired
        val claimed = AtomicBoolean(false)
        val future = CompletableFuture<Connection>()
        val worker =
            executor.submit {
                runWorker(pool, claimed, future)
            }
        return awaitLease(datasource, pool, incarnationId, generation, deadlineNanos, cancelled, nanoClock, claimed, future, worker)
    }

    @Suppress("TooGenericExceptionCaught")
    private fun runWorker(
        pool: ConnectionPool,
        claimed: AtomicBoolean,
        future: CompletableFuture<Connection>,
    ) {
        try {
            val conn = pool.leaseConnection()
            if (claimed.compareAndSet(false, true)) {
                future.complete(conn)
            } else {
                // Caller already cancelled or timed out: worker is the sole owner and closes once.
                runCatching { conn.close() }
            }
        } catch (t: Throwable) {
            future.completeExceptionally(t)
        }
    }

    @Suppress("LongParameterList", "ReturnCount", "CyclomaticComplexMethod")
    private fun awaitLease(
        datasource: Datasource,
        pool: ConnectionPool,
        incarnationId: UUID,
        generation: Long,
        deadlineNanos: Long,
        cancelled: () -> Boolean,
        nanoClock: () -> Long,
        claimed: AtomicBoolean,
        future: CompletableFuture<Connection>,
        worker: java.util.concurrent.Future<*>,
    ): CertifiedLeaseOutcome {
        while (true) {
            val remainingNanos = deadlineNanos - nanoClock()
            if (cancelled()) {
                return cancelAndCloseIfWon(claimed, future, worker, CertifiedLeaseOutcome.Cancelled)
            }
            if (remainingNanos <= 0L) {
                return cancelAndCloseIfWon(claimed, future, worker, CertifiedLeaseOutcome.DeadlineExpired)
            }
            val sliceNanos = minOf(remainingNanos, TimeUnit.MILLISECONDS.toNanos(POLL_SLICE_MS))
            try {
                val conn = future.get(sliceNanos, TimeUnit.NANOSECONDS)
                return CertifiedLeaseOutcome.Leased(datasource, pool, conn, incarnationId, generation)
            } catch (_: TimeoutException) {
                continue
            } catch (e: java.util.concurrent.ExecutionException) {
                return mapWorkerFailure(e.cause, deadlineNanos, nanoClock)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return cancelAndCloseIfWon(claimed, future, worker, CertifiedLeaseOutcome.Cancelled)
            }
        }
    }

    private fun cancelAndCloseIfWon(
        claimed: AtomicBoolean,
        future: CompletableFuture<Connection>,
        worker: java.util.concurrent.Future<*>,
        outcome: CertifiedLeaseOutcome,
    ): CertifiedLeaseOutcome {
        if (claimed.compareAndSet(false, true)) {
            worker.cancel(true)
        } else {
            // Worker already claimed and completed (or is completing) the future with a live Connection:
            // caller is the sole owner and closes it exactly once.
            runCatching { future.get(POLL_SLICE_MS, TimeUnit.MILLISECONDS) }.getOrNull()?.let { conn ->
                runCatching { conn.close() }
            }
        }
        return outcome
    }

    private fun mapWorkerFailure(
        cause: Throwable?,
        deadlineNanos: Long,
        nanoClock: () -> Long,
    ): CertifiedLeaseOutcome {
        if (deadlineNanos - nanoClock() <= 0L) return CertifiedLeaseOutcome.DeadlineExpired
        val ex = (cause as? Exception) ?: RuntimeException(cause?.message ?: "Connection acquisition failed", cause)
        return CertifiedLeaseOutcome.BindingLocalTemporary(ex)
    }

    internal fun isClosedPoolError(e: Exception): Boolean {
        val message = generateSequence<Throwable>(e) { it.cause }.mapNotNull { it.message }.joinToString(" ")
        return e is SQLException && message.contains("has been closed", ignoreCase = true)
    }
}

private const val MAX_LOGGED_IDENTIFIER = 128
private val SAFE_IDENTIFIER_PUNCTUATION = setOf('_', '-', '.', '/')

private fun isSafeLogIdentifierChar(ch: Char): Boolean = ch.isLetterOrDigit() || ch in SAFE_IDENTIFIER_PUNCTUATION

/** Bounded, safely encoded logical datasource identifier for structured certification logs (no raw control chars). */
internal fun sanitizeLogicalName(name: String): String {
    val bounded = name.take(MAX_LOGGED_IDENTIFIER)
    val sb = StringBuilder(bounded.length)
    for (ch in bounded) {
        sb.append(if (isSafeLogIdentifierChar(ch)) ch else '_')
    }
    return sb.toString().ifEmpty { "_" }
}
