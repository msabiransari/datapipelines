package co.datapipelines.executor

import co.datapipelines.persistence.ScheduledJob
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException

/**
 * Bounded startup and scheduled cleanup over the workspace result expiry index (#1287).
 *
 * Prunes expired reservations/results and rechecks retained policy-controlled entries against
 * current local configuration, tightening expiries or deleting ineligible bytes without ever
 * extending a stored expiry.
 */
class ResultRetentionCleanup(
    private val resultStore: ResultStore,
    private val budgetTracker: ResultBudgetTracker,
    metrics: MeterRegistry? = null,
    private val maxWorkspacesPerSweep: Int = DEFAULT_MAX_WORKSPACES_PER_SWEEP,
    private val maxEntriesPerWorkspace: Int = DEFAULT_MAX_ENTRIES_PER_WORKSPACE,
) {
    private val failedTicks: Counter? =
        metrics?.let { registry ->
            Counter
                .builder(ScheduledJob.FAILED_TICK_METER)
                .description(ScheduledJob.FAILED_TICK_DESCRIPTION)
                .tag(ScheduledJob.JOB_TAG, ScheduledJob.RESULT_RETENTION.tag)
                .register(registry)
        }

    /** Runs one bounded cleanup pass. Returns the count of inspected/pruned entries. */
    @Suppress("SwallowedException")
    fun sweepOnce(): Int =
        try {
            var processed = 0
            budgetTracker.trackedWorkspaces(maxWorkspacesPerSweep).forEach { workspaceId ->
                val pruned = budgetTracker.pruneExpired(workspaceId, maxEntriesPerWorkspace)
                pruned.forEach { executionId ->
                    resultStore.discard(resultStore.keyFor(executionId))
                    processed++
                }
                budgetTracker.retainedExecutions(workspaceId, maxEntriesPerWorkspace).forEach { executionId ->
                    resultStore.recheckPolicy(resultStore.keyFor(executionId))
                    processed++
                }
            }
            processed
        } catch (e: DataAccessException) {
            LOG.warn("event=result.retention_cleanup_failed error={}", e.javaClass.simpleName)
            failedTicks?.increment()
            0
        }

    companion object {
        const val DEFAULT_MAX_WORKSPACES_PER_SWEEP = 200
        const val DEFAULT_MAX_ENTRIES_PER_WORKSPACE = 500
        private val LOG = LoggerFactory.getLogger(ResultRetentionCleanup::class.java)
    }
}
