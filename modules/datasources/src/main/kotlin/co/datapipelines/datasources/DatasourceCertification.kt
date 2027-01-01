package co.datapipelines.datasources

import co.datapipelines.datasources.pooling.ConnectionPool
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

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
 * Bounds blocking pool waits by [deadlineNanos], enforces [admitted] before, during, and after
 * `pool.leaseConnection()`, and assigns exactly one owner via a lock-free [AtomicReference]
 * state machine to close a late connection that arrives after cancellation, admission loss,
 * deadline expiry, or caller interruption (#1352-r2.3).
 */
object CertifiedConnectionAcquisition {
    private const val POLL_SLICE_MS = 10L
    private val threadCounter = AtomicInteger(0)
    private val executor: ExecutorService =
        Executors.newCachedThreadPool { task ->
            Thread(task, "dp-pages-acquire-${threadCounter.incrementAndGet()}").apply { isDaemon = true }
        }

    private sealed interface HandoffState {
        data object Pending : HandoffState

        data class Delivered(
            val connection: Connection,
        ) : HandoffState

        data class Failed(
            val cause: Throwable,
        ) : HandoffState

        data object Claimed : HandoffState

        data object Abandoned : HandoffState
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
        admitted: () -> Boolean = { true },
    ): CertifiedLeaseOutcome {
        terminationOutcome(deadlineNanos, admitted, cancelled, nanoClock)?.let { return it }
        val state = AtomicReference<HandoffState>(HandoffState.Pending)
        val settled = CountDownLatch(1)
        val worker =
            executor.submit {
                runWorker(pool, deadlineNanos, admitted, cancelled, nanoClock, state, settled)
            }
        return awaitLease(
            datasource = datasource,
            pool = pool,
            incarnationId = incarnationId,
            generation = generation,
            deadlineNanos = deadlineNanos,
            admitted = admitted,
            cancelled = cancelled,
            nanoClock = nanoClock,
            state = state,
            settled = settled,
            worker = worker,
        )
    }

    @Suppress("LongParameterList", "TooGenericExceptionCaught", "ReturnCount")
    private fun runWorker(
        pool: ConnectionPool,
        deadlineNanos: Long,
        admitted: () -> Boolean,
        cancelled: () -> Boolean,
        nanoClock: () -> Long,
        state: AtomicReference<HandoffState>,
        settled: CountDownLatch,
    ) {
        try {
            if (state.get() !== HandoffState.Pending || terminationOutcome(deadlineNanos, admitted, cancelled, nanoClock) != null) {
                state.compareAndSet(HandoffState.Pending, HandoffState.Abandoned)
                return
            }
            val conn = pool.leaseConnection()
            if (terminationOutcome(deadlineNanos, admitted, cancelled, nanoClock) != null) {
                state.compareAndSet(HandoffState.Pending, HandoffState.Abandoned)
                runCatching { conn.close() }
                return
            }
            if (!state.compareAndSet(HandoffState.Pending, HandoffState.Delivered(conn))) {
                // Caller already abandoned while leaseConnection() was blocked: worker is sole owner and closes once.
                runCatching { conn.close() }
            }
        } catch (t: Throwable) {
            state.compareAndSet(HandoffState.Pending, HandoffState.Failed(t))
        } finally {
            settled.countDown()
        }
    }

    @Suppress("LongParameterList", "ReturnCount", "CyclomaticComplexMethod")
    private fun awaitLease(
        datasource: Datasource,
        pool: ConnectionPool,
        incarnationId: UUID,
        generation: Long,
        deadlineNanos: Long,
        admitted: () -> Boolean,
        cancelled: () -> Boolean,
        nanoClock: () -> Long,
        state: AtomicReference<HandoffState>,
        settled: CountDownLatch,
        worker: java.util.concurrent.Future<*>,
    ): CertifiedLeaseOutcome {
        while (true) {
            terminationOutcome(deadlineNanos, admitted, cancelled, nanoClock)?.let {
                return abandonAndClose(state, worker, it)
            }
            when (val cur = state.get()) {
                is HandoffState.Delivered -> {
                    terminationOutcome(deadlineNanos, admitted, cancelled, nanoClock)?.let {
                        return abandonAndClose(state, worker, it)
                    }
                    if (state.compareAndSet(cur, HandoffState.Claimed)) {
                        return CertifiedLeaseOutcome.Leased(datasource, pool, cur.connection, incarnationId, generation)
                    }
                }

                is HandoffState.Failed -> {
                    return mapWorkerFailure(cur.cause, deadlineNanos, admitted, cancelled, nanoClock)
                }

                HandoffState.Abandoned -> {
                    return terminationOutcome(deadlineNanos, admitted, cancelled, nanoClock) ?: CertifiedLeaseOutcome.Cancelled
                }

                HandoffState.Claimed -> {
                    return CertifiedLeaseOutcome.Cancelled
                }

                HandoffState.Pending -> {
                    val remainingNanos = deadlineNanos - nanoClock()
                    if (remainingNanos <= 0L) {
                        return abandonAndClose(state, worker, CertifiedLeaseOutcome.DeadlineExpired)
                    }
                    val sliceNanos = minOf(remainingNanos, TimeUnit.MILLISECONDS.toNanos(POLL_SLICE_MS))
                    try {
                        settled.await(sliceNanos, TimeUnit.NANOSECONDS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return abandonAndClose(state, worker, CertifiedLeaseOutcome.Cancelled)
                    }
                }
            }
        }
    }

    private fun abandonAndClose(
        state: AtomicReference<HandoffState>,
        worker: java.util.concurrent.Future<*>,
        outcome: CertifiedLeaseOutcome,
    ): CertifiedLeaseOutcome {
        while (true) {
            when (val cur = state.get()) {
                HandoffState.Pending -> {
                    if (state.compareAndSet(HandoffState.Pending, HandoffState.Abandoned)) {
                        worker.cancel(true)
                        return outcome
                    }
                }

                is HandoffState.Delivered -> {
                    if (state.compareAndSet(cur, HandoffState.Abandoned)) {
                        runCatching { cur.connection.close() }
                        return outcome
                    }
                }

                is HandoffState.Failed, HandoffState.Abandoned, HandoffState.Claimed -> {
                    return outcome
                }
            }
        }
    }

    private fun terminationOutcome(
        deadlineNanos: Long,
        admitted: () -> Boolean,
        cancelled: () -> Boolean,
        nanoClock: () -> Long,
    ): CertifiedLeaseOutcome? =
        when {
            deadlineNanos - nanoClock() <= 0L -> CertifiedLeaseOutcome.DeadlineExpired
            !admitted() -> CertifiedLeaseOutcome.AdmissionLost
            cancelled() -> CertifiedLeaseOutcome.Cancelled
            else -> null
        }

    private fun mapWorkerFailure(
        cause: Throwable?,
        deadlineNanos: Long,
        admitted: () -> Boolean,
        cancelled: () -> Boolean,
        nanoClock: () -> Long,
    ): CertifiedLeaseOutcome {
        terminationOutcome(deadlineNanos, admitted, cancelled, nanoClock)?.let { return it }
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
