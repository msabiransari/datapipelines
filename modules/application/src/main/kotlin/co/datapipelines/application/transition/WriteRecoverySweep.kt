package co.datapipelines.application.transition

import co.datapipelines.application.admission.LateCompletionAuditor
import co.datapipelines.application.admission.WriterHoldScope
import co.datapipelines.auth.business.BusinessAssignmentHoldWork
import co.datapipelines.authorization.WriteAdmissionState
import co.datapipelines.authorization.WriterLookupOutcome
import co.datapipelines.authorization.WriterSettlement
import co.datapipelines.authorization.WriterSettlementOutcome
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Instant
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * The bounded recovery worker (#1286 §A.2). One [runOnce] per tick first closes this process's writer registration of
 * every datasource under a restore hold, then:
 *
 * 1. repairs at most [WriteRecoveryLimits.maxRepairs] admitted rows that lack work, within its reserve;
 * 2. claims at most [WriteRecoveryLimits.maxDecisions] due decisions, oldest first, from a rotating keyset of at most
 *    [WriteRecoveryLimits.sourcesPerTick] datasources and [WriteRecoveryLimits.decisionsPerSource] each, under a fresh
 *    lease committed before any writer I/O; runs one decision at a time per source and at most
 *    [WriteRecoveryLimits.concurrency] at once, each attempt within its bound or what the tick has left;
 * 3. finalizes at most [WriteRecoveryLimits.maxCompletions] pending transitions whose decisions are all terminal.
 *
 * Only a matching receipt, a permanent cancellation or a durable settle outcome settles a decision. An absent receipt
 * proves nothing: it is settled only after a verified closure covering the decision or its execution deadline, by
 * competing for the same unique id on the same primary. Offline, locked, read-only, timed-out or unacknowledged writers
 * leave it pending; wrong identity, version or digest quarantines it; it is never resubmitted.
 */
class WriteRecoverySweep internal constructor(
    private val store: WriteRecoveryStore,
    private val settlement: WriterSettlement,
    private val completions: TransitionCompletions?,
    private val holds: WriteRestoreHolds,
    private val lateAuditor: LateCompletionAuditor = LateCompletionAuditor.NOOP,
    val limits: WriteRecoveryLimits = WriteRecoveryLimits(),
    private val clock: Clock = Clock.systemUTC(),
    private val heldCompletions: BusinessHoldCompletions? = null,
    /** Runs first in every tick, inside its budget: a revoked issuer key is denied before ordinary recovery work. */
    private val beforeRecovery: () -> Unit = {},
) : AutoCloseable {
    private val threadIds = AtomicInteger()
    private val pool: ExecutorService =
        Executors.newFixedThreadPool(limits.concurrency) { runnable ->
            Thread(runnable, "dp-write-recovery-${threadIds.incrementAndGet()}").apply { isDaemon = true }
        }

    @Volatile
    private var sourceCursor: String? = null

    @Volatile
    private var repairCursor: AdmissionCursor? = null

    @Volatile
    private var completionCursor: PendingCursor? = null

    @Volatile
    private var preferHeldCompletion: Boolean = false

    /** Runs one tick; never throws for a metadata or writer failure (the next tick retries). */
    fun runOnce(): WriteRecoveryTickReport =
        WriterHoldScope.withWorkerScope(true) {
            val startedNanos = System.nanoTime()
            val tally = Tally()
            val tickEnd = startedNanos + limits.tickBudget.toNanos()
            val reserve = limits.phaseReserve.toNanos()
            guard(tally) { beforeRecovery() }
            guard(tally) { holds.observe() }
            guard(tally) { repair(tally) }
            guard(tally) { dispatch(tally, tickEnd - reserve) }
            guard(tally) { complete(tally, tickEnd) }
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos)
            val report =
                tally.report(
                    elapsedMs = elapsedMs,
                    overrunMs = (elapsedMs - limits.tickBudget.toMillis()).coerceAtLeast(0L),
                    oldestPendingAgeMs = quietly { store.oldestPendingAgeMs() },
                    oldestTransitionAgeMs = completions?.let { c -> quietly { c.oldestPendingAgeMs() } },
                )
            alertIfNeeded(report)
            report
        }

    override fun close() {
        pool.shutdownNow()
    }

    private fun repair(tally: Tally) {
        val page = store.repair(repairCursor, limits.maxRepairs)
        repairCursor = page.next
        tally.repaired.addAndGet(page.enqueued)
    }

    /** Claims, then runs each source's claims in order on the worker threads, stopping when [dispatchEnd] passes. */
    private fun dispatch(
        tally: Tally,
        dispatchEnd: Long,
    ) {
        val sources = rotateSources()
        tally.sources.set(sources.size)
        val claims = claimAll(sources)
        tally.claimed.set(claims.sumOf { it.items.size })
        val futures =
            claims.map { batch ->
                batch to pool.submit { WriterHoldScope.withWorkerScope(true) { runBatch(batch, dispatchEnd, tally) } }
            }
        for ((batch, future) in futures) {
            awaitOrAbandon(batch, future, dispatchEnd, tally)
        }
        claims.forEach { batch -> releaseUnstarted(batch, tally) }
    }

    private fun rotateSources(): List<String> {
        val first = store.dueSourcesAfter(sourceCursor, limits.sourcesPerTick)
        val wrapped =
            if (first.size < limits.sourcesPerTick && sourceCursor != null) {
                store.dueSourcesAfter(null, limits.sourcesPerTick - first.size).filter { it !in first }
            } else {
                emptyList()
            }
        val chosen = first + wrapped
        // The cursor advances past every visited source, failing ones included, and wraps to the start.
        sourceCursor = chosen.lastOrNull()
        return chosen
    }

    private fun claimAll(sources: List<String>): List<SourceBatch> {
        var remaining = limits.maxDecisions
        val batches = mutableListOf<SourceBatch>()
        for (source in sources) {
            if (remaining <= 0) break
            val items = store.claim(source, minOf(limits.decisionsPerSource, remaining), limits.leaseSeconds)
            remaining -= items.size
            if (items.isNotEmpty()) batches += SourceBatch(source, items)
        }
        return batches
    }

    private fun runBatch(
        batch: SourceBatch,
        dispatchEnd: Long,
        tally: Tally,
    ) {
        for (item in batch.items) {
            val remainingNanos = dispatchEnd - System.nanoTime()
            if (remainingNanos <= 0 || Thread.currentThread().isInterrupted) return
            batch.started.incrementAndGet()
            val inFlight = tally.inFlight.incrementAndGet()
            tally.maxConcurrent.accumulateAndGet(inFlight.toLong(), ::maxOf)
            try {
                val bound = minOf(limits.attemptBound.toNanos(), remainingNanos)
                guard(tally) { attempt(item, clock.instant().plusNanos(bound), tally) }
            } finally {
                tally.inFlight.decrementAndGet()
            }
        }
    }

    /** One decision: read metadata, look the receipt up, settle only when allowed, record only proven outcomes. */
    private fun attempt(
        item: ClaimedWork,
        deadline: Instant,
        tally: Tally,
    ) {
        val progress = store.progress(item.decisionId)
        when {
            progress == null -> quarantine(item, tally)
            progress.record.state.isTerminal -> record(item, progress, WriteRecoveryStore.outcomeOf(progress.record), tally)
            else -> recoverFromWriter(item, progress, deadline, tally)
        }
    }

    private fun recoverFromWriter(
        item: ClaimedWork,
        progress: RecoveryProgress,
        deadline: Instant,
        tally: Tally,
    ) {
        val record = progress.record
        tally.writerCalls.incrementAndGet()
        when (val found = settlement.lookup(record.decisionId, record.commandDigest, item.datasourceId, deadline)) {
            is WriterLookupOutcome.Found -> resolve(item, progress, found.outcome, tally)
            is WriterLookupOutcome.Quarantined -> quarantine(item, tally)
            is WriterLookupOutcome.WriterUnavailable -> defer(item, tally)
            WriterLookupOutcome.NotFound -> settleAbsent(item, progress, deadline, tally)
        }
    }

    /** Absence alone proves nothing: settle only after a verified closure or the execution deadline, never under a hold. */
    private fun settleAbsent(
        item: ClaimedWork,
        progress: RecoveryProgress,
        deadline: Instant,
        tally: Tally,
    ) {
        val record = progress.record
        val settleAllowed = progress.anyFenceClosed || !progress.databaseNow.isBefore(record.deadlineAt)
        when {
            holds.isHeld(item.datasourceId) -> {
                defer(item, tally)
            }

            !settleAllowed -> {
                store.deferToDeadline(item)
                tally.deferred.incrementAndGet()
            }

            else -> {
                tally.writerCalls.incrementAndGet()
                resolve(item, progress, settlement.settle(record.decisionId, record.commandDigest, item.datasourceId, deadline), tally)
            }
        }
    }

    private fun resolve(
        item: ClaimedWork,
        progress: RecoveryProgress,
        outcome: WriterSettlementOutcome,
        tally: Tally,
    ) {
        when (outcome) {
            is WriterSettlementOutcome.WriterUnavailable -> defer(item, tally)
            is WriterSettlementOutcome.Quarantined -> quarantine(item, tally)
            else -> record(item, progress, outcome, tally)
        }
    }

    private fun record(
        item: ClaimedWork,
        progress: RecoveryProgress,
        outcome: WriterSettlementOutcome,
        tally: Tally,
    ) {
        when (val applied = store.applyTerminal(item, progress.record.commandDigest, outcome)) {
            is TerminalApply.Settled -> {
                tally.settledAs(applied.state)
                if (applied.state == WriteAdmissionState.COMMITTED && progress.anyFenceClosed) {
                    lateAuditor.recordLateCompletion(item.decisionId, applied.state, disclosureSuppressed = true)
                }
            }

            TerminalApply.AlreadySettled -> {
                tally.alreadySettled.incrementAndGet()
            }

            TerminalApply.LeaseLost -> {
                tally.leaseLost.incrementAndGet()
            }

            is TerminalApply.Conflict -> {
                quarantine(item, tally)
            }
        }
    }

    private fun defer(
        item: ClaimedWork,
        tally: Tally,
    ) {
        if (store.defer(item, limits.backoffSeconds(item.attempts))) tally.deferred.incrementAndGet() else tally.leaseLost.incrementAndGet()
    }

    /** A quarantined decision stays pending at the longest backoff; an operator resolves the identity or digest. */
    private fun quarantine(
        item: ClaimedWork,
        tally: Tally,
    ) {
        store.defer(item, WriteRecoveryLimits.MAX_BACKOFF_SECONDS)
        tally.quarantined.incrementAndGet()
    }

    /** Waits for a source's batch until the dispatch end plus a grace; a batch still running is abandoned as pending. */
    private fun awaitOrAbandon(
        batch: SourceBatch,
        future: Future<*>,
        dispatchEnd: Long,
        tally: Tally,
    ) {
        val waitNanos = (dispatchEnd - System.nanoTime()).coerceAtLeast(0L) + limits.abandonGrace.toNanos()
        try {
            future.get(waitNanos, TimeUnit.NANOSECONDS)
        } catch (_: TimeoutException) {
            future.cancel(true)
            batch.abandoned = true
            tally.abandoned.incrementAndGet()
        } catch (_: java.util.concurrent.ExecutionException) {
            tally.failed.incrementAndGet()
        }
    }

    /** Releases claims never started; an abandoned in-flight claim keeps its lease until it expires (takeover only). */
    private fun releaseUnstarted(
        batch: SourceBatch,
        tally: Tally,
    ) {
        val started = batch.started.get()
        batch.items.drop(started).forEach { item ->
            guard(tally) { if (store.release(item)) tally.released.incrementAndGet() }
        }
    }

    private fun complete(
        tally: Tally,
        tickEnd: Long,
    ) {
        if (System.nanoTime() >= tickEnd) return
        val page = completions?.readyAfter(completionCursor, limits.maxCompletions).orEmpty()
        val ready = page.iterator()
        var heldPage = emptyList<BusinessAssignmentHoldWork>()
        if (System.nanoTime() < tickEnd) guard(tally) { heldPage = heldCompletions?.due(limits.maxCompletions).orEmpty() }
        val held = heldPage.iterator()
        for (attempt in 1..limits.maxCompletions) {
            if (System.nanoTime() >= tickEnd || (!ready.hasNext() && !held.hasNext())) break
            if (held.hasNext() && (preferHeldCompletion || !ready.hasNext())) {
                val candidate = held.next()
                preferHeldCompletion = false
                guard(tally) { heldCompletions?.complete(candidate) }
            } else {
                val cursor = ready.next()
                preferHeldCompletion = true
                completionCursor = cursor
                guard(tally) { tally.completed(checkNotNull(completions).finalize(cursor.transitionId)) }
            }
        }
        if (!ready.hasNext() && page.size < limits.maxCompletions) completionCursor = null
    }

    private fun alertIfNeeded(report: WriteRecoveryTickReport) {
        if (report.overrunMs > limits.overrunAlert.toMillis()) {
            log.warn("event=write.recovery.overrun overrun_ms={} elapsed_ms={}", report.overrunMs, report.elapsedMs)
        }
        val backlog = maxOf(report.oldestPendingAgeMs ?: 0L, report.oldestTransitionAgeMs ?: 0L)
        if (backlog > limits.backlogAlert.toMillis()) {
            log.warn("event=write.recovery.backlog oldest_pending_ms={}", backlog)
        }
    }

    /** A step's failure is counted and ends that step; the tick continues with the next phase. */
    private fun guard(
        tally: Tally,
        block: () -> Unit,
    ) {
        try {
            block()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw e
        } catch (
            @Suppress("TooGenericExceptionCaught") _: RuntimeException,
        ) {
            tally.failed.incrementAndGet()
        }
    }

    private fun <T> quietly(block: () -> T): T? =
        try {
            block()
        } catch (
            @Suppress("TooGenericExceptionCaught") _: RuntimeException,
        ) {
            null
        }

    private class SourceBatch(
        val datasourceId: String,
        val items: List<ClaimedWork>,
    ) {
        val started = AtomicInteger()

        @Volatile
        var abandoned = false
    }

    private class Tally {
        val repaired = AtomicInteger()
        val sources = AtomicInteger()
        val claimed = AtomicInteger()
        val committed = AtomicInteger()
        val refused = AtomicInteger()
        val cancelled = AtomicInteger()
        val alreadySettled = AtomicInteger()
        val deferred = AtomicInteger()
        val quarantined = AtomicInteger()
        val leaseLost = AtomicInteger()
        val released = AtomicInteger()
        val failed = AtomicInteger()
        val abandoned = AtomicInteger()
        val writerCalls = AtomicInteger()
        val transitionsCompleted = AtomicInteger()
        val transitionsTerminated = AtomicInteger()
        val transitionsFailed = AtomicInteger()
        val transitionsWaiting = AtomicInteger()
        val inFlight = AtomicInteger()
        val maxConcurrent = AtomicLong()

        fun settledAs(state: WriteAdmissionState) {
            when (state) {
                WriteAdmissionState.COMMITTED -> committed.incrementAndGet()
                WriteAdmissionState.REFUSED -> refused.incrementAndGet()
                WriteAdmissionState.CANCELLED -> cancelled.incrementAndGet()
                WriteAdmissionState.ADMITTED -> error("admitted is not a settlement")
            }
        }

        fun completed(result: FinalizeResult) {
            val counter =
                when (result) {
                    is FinalizeResult.Finished -> {
                        when (result.row.state) {
                            co.datapipelines.authorization.TransitionLifecycle.COMPLETED -> transitionsCompleted
                            co.datapipelines.authorization.TransitionLifecycle.TERMINATED -> transitionsTerminated
                            co.datapipelines.authorization.TransitionLifecycle.FAILED -> transitionsFailed
                            co.datapipelines.authorization.TransitionLifecycle.PENDING -> transitionsWaiting
                        }
                    }

                    else -> {
                        transitionsWaiting
                    }
                }
            counter.incrementAndGet()
        }

        fun report(
            elapsedMs: Long,
            overrunMs: Long,
            oldestPendingAgeMs: Long?,
            oldestTransitionAgeMs: Long?,
        ): WriteRecoveryTickReport =
            WriteRecoveryTickReport(
                active = true,
                repaired = repaired.get(),
                sources = sources.get(),
                claimed = claimed.get(),
                committed = committed.get(),
                refused = refused.get(),
                cancelled = cancelled.get(),
                alreadySettled = alreadySettled.get(),
                deferred = deferred.get(),
                quarantined = quarantined.get(),
                leaseLost = leaseLost.get(),
                released = released.get(),
                failed = failed.get(),
                abandoned = abandoned.get(),
                writerCalls = writerCalls.get(),
                transitionsCompleted = transitionsCompleted.get(),
                transitionsTerminated = transitionsTerminated.get(),
                transitionsFailed = transitionsFailed.get(),
                transitionsWaiting = transitionsWaiting.get(),
                maxConcurrent = maxConcurrent.get().toInt(),
                elapsedMs = elapsedMs,
                overrunMs = overrunMs,
                oldestPendingAgeMs = oldestPendingAgeMs,
                oldestTransitionAgeMs = oldestTransitionAgeMs,
            )
    }

    private companion object {
        val log = LoggerFactory.getLogger(WriteRecoverySweep::class.java)
    }
}

/** The completion phase's view of transitions: pending ones whose decisions are all terminal, and their finalization. */
internal interface TransitionCompletions {
    fun readyAfter(
        cursor: PendingCursor?,
        limit: Int,
    ): List<PendingCursor>

    fun finalize(transitionId: java.util.UUID): FinalizeResult

    fun oldestPendingAgeMs(): Long?
}
