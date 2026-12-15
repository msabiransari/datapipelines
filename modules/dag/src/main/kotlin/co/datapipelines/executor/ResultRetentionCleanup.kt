package co.datapipelines.executor

import co.datapipelines.persistence.ScheduledJob
import co.datapipelines.typesystem.DatapipelinesException
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import java.util.UUID

/**
 * Bounded startup and scheduled cleanup over the workspace result expiry index (#1287).
 *
 * Prunes expired reservations/results and rechecks retained policy-controlled entries against
 * current local configuration, tightening expiries or deleting ineligible bytes without ever
 * extending a stored expiry.
 *
 * ## One bad entry never stops a pass
 *
 * Every store call is guarded on its own: a failure is logged (class name only), counted on
 * `job=result_retention`, and the pass goes on with the next entry or workspace. A header that cannot be
 * read can never be judged or served again, so its bytes are deleted and its charge released.
 *
 * ## Bounded, and still complete
 *
 * A pass inspects at most [maxWorkspacesPerSweep] workspaces and [maxEntriesPerWorkspace] retained entries
 * of each, and the next pass continues where it stopped, so `w` workspaces holding at most `n` entries each
 * are covered within `ceil(w / maxWorkspacesPerSweep) * ceil(n / maxEntriesPerWorkspace)` passes. The positions
 * are this instance's own and start over with it: a replica or a restart repeats work, it never skips any.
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

    /** The last workspace the previous pass inspected. */
    private var workspaceCursor: UUID? = null

    /** Where the previous pass stopped in each workspace it did not finish; least recently used dropped first. */
    private val entryCursors =
        object : LinkedHashMap<UUID, RetainedCursor>() {
            override fun removeEldestEntry(eldest: Map.Entry<UUID, RetainedCursor>): Boolean = size > MAX_ENTRY_CURSORS
        }

    /** Runs one bounded cleanup pass. Returns the count of inspected/pruned entries; never throws. */
    @Synchronized
    fun sweepOnce(): Int {
        val workspaces =
            guarded { budgetTracker.trackedWorkspacesAfter(workspaceCursor, maxWorkspacesPerSweep) }.orEmpty()
        val processed = workspaces.sumOf { sweepWorkspace(it) }
        workspaces.lastOrNull()?.let { workspaceCursor = it }
        return processed
    }

    private fun sweepWorkspace(workspaceId: UUID): Int {
        val pruned = guarded { budgetTracker.pruneExpired(workspaceId, maxEntriesPerWorkspace) }.orEmpty()
        pruned.forEach { executionId -> guarded { resultStore.discard(resultStore.keyFor(executionId)) } }
        val batch =
            guarded { budgetTracker.retainedExecutionsAfter(workspaceId, entryCursors[workspaceId], maxEntriesPerWorkspace) }
                ?: return pruned.size
        // Removed and put back, so the map's order is the order of last use.
        entryCursors.remove(workspaceId)
        batch.nextCursor?.let { entryCursors[workspaceId] = it }
        batch.executionIds.forEach { executionId -> guarded { recheck(workspaceId, executionId) } }
        return pruned.size + batch.executionIds.size
    }

    /**
     * Rechecks one entry. Whatever is not kept is deleted and released here by its INDEX identity: an
     * unreadable or missing header cannot name the workspace its charge belongs to.
     */
    private fun recheck(
        workspaceId: UUID,
        executionId: UUID,
    ) {
        val key = resultStore.keyFor(executionId)
        val kept =
            try {
                resultStore.recheckPolicy(key)
            } catch (e: DatapipelinesException) {
                recordFailure(e)
                false
            }
        if (kept) return
        resultStore.discard(key)
        budgetTracker.release(workspaceId, executionId)
    }

    /** Runs one step; a failure is counted and answered with null, so the caller continues. */
    private inline fun <T : Any> guarded(step: () -> T): T? =
        try {
            step()
        } catch (
            @Suppress("TooGenericExceptionCaught") e: RuntimeException,
        ) {
            recordFailure(e)
            null
        }

    private fun recordFailure(e: RuntimeException) {
        LOG.warn("event=result.retention_cleanup_failed error={}", e.javaClass.simpleName)
        failedTicks?.increment()
    }

    companion object {
        const val DEFAULT_MAX_WORKSPACES_PER_SWEEP = 200
        const val DEFAULT_MAX_ENTRIES_PER_WORKSPACE = 500
        private const val MAX_ENTRY_CURSORS = 10_000
        private val LOG = LoggerFactory.getLogger(ResultRetentionCleanup::class.java)
    }
}
