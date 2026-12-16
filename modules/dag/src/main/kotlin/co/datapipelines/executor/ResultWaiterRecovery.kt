package co.datapipelines.executor

import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.transaction.TransactionException
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Settles the executions that wait for a shared result on an instance that stopped reporting (#1289). Runs on every replica ahead
 * of the stale sweep, on its thread and cadence; each settlement is conditional, so two replicas cannot both make one.
 *
 * A waiter is judged by its recorded generation and the attempt it was assigned to:
 * - an older publication only held the slot: once it settles, the lost caller is released for the stale sweep;
 * - it succeeded: the execution is bound to it under its own recorded pins, and succeeds;
 * - it failed: the execution fails with the same safe code;
 * - it is still computed, or another instance waits for it too and will continue it: the waiter stays;
 * - nobody is left who could compute it: the waiter is released, and the stale sweep ends the execution as any other
 *   whose instance was lost. The request that could compute it again lived in that instance.
 */
class ResultWaiterRecovery(
    private val maintenance: ResultFillMaintenance,
    private val fills: ResultFillCoordinator,
    private val store: ResultStore,
    private val budget: ResultBudgetTracker = ResultBudgetTracker.NONE,
    private val metrics: ExecutorMetrics = ExecutorMetrics.inMemory(),
) {
    /**
     * One bounded pass; returns how many waiters and abandoned attempts it settled. One that cannot be settled stays for
     * the next pass and keeps none of the others, unless a store stopped answering: the rest would only wait for it too.
     *
     * @throws DataAccessResourceFailureException the metadata store does not answer. The sweep on the same thread needs
     *   the same store, so it must not wait for it a second time.
     */
    fun reconcileOnce(): Int =
        settleEach("waiter", pass("waiters") { maintenance.stranded(BATCH) }, { it.executionId }, ::settle) +
            settleEach("attempt", pass("attempts") { maintenance.orphans(BATCH) }, { it.attemptId }, ::clear)

    /** The hourly half: records past their retention, and bytes whose committed removal did not finish. */
    fun cleanUpOnce(): Int {
        val owed = pass("removals") { listOf(fills.removeOwed(BATCH)) }.sum()
        var records = 0
        var rounds = 0
        do {
            val removed = pass("records") { listOf(maintenance.cleanUp(BATCH).total) }.sum()
            records += removed
            rounds++
        } while (removed >= BATCH && rounds < CLEANUP_ROUNDS)
        return owed + records
    }

    private fun settle(waiter: StrandedWaiter): Boolean {
        if (!waiter.running) return release(waiter)
        if (waiter.parked) return settleParked(waiter)
        return when (waiter.attempt.state) {
            FillAttemptState.SUCCEEDED -> deliver(waiter)
            FillAttemptState.FAILED -> maintenance.settleFailed(waiter, waiter.attempt.failure ?: ResultFailure.UNCONFIRMED)
            FillAttemptState.SUPERSEDED -> false
            FillAttemptState.PUBLISHING -> settlePublishing(waiter)
            FillAttemptState.PRODUCING -> settleProducing(waiter)
        }
    }

    /** The execution ended already, or nobody can compute its result any more. */
    private fun release(waiter: StrandedWaiter): Boolean {
        fills.leave(waiter.executionId, ResultWaiterState.CANCELLED, null)
        return true
    }

    private fun deliver(waiter: StrandedWaiter): Boolean {
        if (waiter.parked) return false
        if (!fills.mayRead(waiter.executionId, waiter.pins)) return maintenance.settleFailed(waiter, WITHDRAWN)
        val authority = fills.of(waiter.attempt.reference)
        if (authority == FillAuthority.UNPROVEN) return false
        val view = if (authority == FillAuthority.GONE) null else readable(waiter)
        return if (view == null) {
            maintenance.settleFailed(waiter, ResultFailure.EXPIRED)
        } else {
            fills.bind(bindingOf(waiter, view), successOf(waiter, view))
        }
    }

    private fun readable(waiter: StrandedWaiter): StoredResultView? =
        try {
            fills.readable(waiter.attempt, firstPageRows = 1)
        } catch (e: DatapipelinesException) {
            LOG.warn("event=result.recovered_content_unreadable execution_id={} code={}", waiter.executionId, e.code)
            null
        }

    private fun settlePublishing(waiter: StrandedWaiter): Boolean {
        if (waiter.attempt.leased) return false
        fills.settlePublication(waiter.attempt)
        return false
    }

    private fun settleParked(waiter: StrandedWaiter): Boolean {
        if (waiter.attempt.state == FillAttemptState.PUBLISHING) {
            if (!waiter.attempt.leased) fills.settlePublication(waiter.attempt)
            if (waiter.attempt.leased && !waiter.overdue) return false
        }
        if (waiter.overdue) return maintenance.settleFailed(waiter, ResultFailure(PipelineErrorCodes.Execution.TIMEOUT))
        return release(waiter)
    }

    private fun settleProducing(waiter: StrandedWaiter): Boolean =
        when {
            waiter.overdue -> maintenance.settleFailed(waiter, ResultFailure(PipelineErrorCodes.Execution.TIMEOUT))
            waiter.attempt.leased || waiter.attended -> false
            else -> release(waiter)
        }

    /** An attempt nobody waits for or renews: settled from its manifest if it was publishing, and its bytes removed. */
    private fun clear(attempt: FillAttempt): Boolean {
        if (attempt.state == FillAttemptState.PUBLISHING && fills.settlePublication(attempt)) return true
        fills.end(attempt)
        store.discard(attempt.reference)
        budget.release(attempt.workspaceId, attempt.fillId)
        budget.forgetFill(attempt.workspaceId, attempt.fillId)
        metrics.resultCoordination(ExecutorMetrics.FILL_ORPHANED)
        return true
    }

    private fun bindingOf(
        waiter: StrandedWaiter,
        view: StoredResultView,
    ): ExecutionResultBinding {
        val retained = view.retained
        return ExecutionResultBinding(
            executionId = waiter.executionId,
            reference = waiter.attempt.reference,
            pins = waiter.pins,
            resource = PinnedResource(waiter.pipelineId, waiter.pipelineVersion, retained?.bodyHash),
            attribution =
                ResultAttribution(
                    triggeredVia = waiter.triggeredVia,
                    correlationId = waiter.correlationId,
                    keyKind = waiter.keyKind,
                    profile = retained?.profile,
                    pipelineName = retained?.pipelineName,
                    bodyHash = retained?.bodyHash,
                    writtenAt = view.writtenAt,
                ),
            expiresAt = view.expiresAt,
        )
    }

    private fun successOf(
        waiter: StrandedWaiter,
        view: StoredResultView,
    ): BoundSuccess {
        val completedAt = Instant.now()
        val elapsed = Duration.between(waiter.startedAt, completedAt).toMillis().coerceAtLeast(0)
        return BoundSuccess(completedAt, elapsed, view.totalRows, view.bytes, view.schema)
    }

    private fun <T> pass(
        what: String,
        read: () -> List<T>,
    ): List<T> =
        try {
            read()
        } catch (e: DataAccessResourceFailureException) {
            throw e
        } catch (e: DataAccessException) {
            LOG.warn("event=result.recovery_pass_failed of={} error={}", what, e.javaClass.simpleName)
            emptyList()
        } catch (e: TransactionException) {
            LOG.warn("event=result.recovery_pass_failed of={} error={}", what, e.javaClass.simpleName)
            emptyList()
        }

    private fun <T> settleEach(
        what: String,
        items: List<T>,
        idOf: (T) -> UUID,
        settle: (T) -> Boolean,
    ): Int {
        var settled = 0
        for (item in items) {
            try {
                if (settle(item)) settled++
            } catch (e: DataAccessResourceFailureException) {
                postponed(what, idOf(item), e)
                break
            } catch (
                @Suppress("TooGenericExceptionCaught") e: RuntimeException,
            ) {
                postponed(what, idOf(item), e)
            }
        }
        return settled
    }

    private fun postponed(
        what: String,
        id: UUID,
        cause: RuntimeException,
    ) = LOG.warn("event=result.recovery_postponed of={} id={} error={}", what, id, cause.javaClass.simpleName)

    private companion object {
        val LOG = LoggerFactory.getLogger(ResultWaiterRecovery::class.java)
        val WITHDRAWN = ResultFailure.storage("grant_withdrawn")
        const val BATCH = 100
        const val CLEANUP_ROUNDS = 10
    }
}
