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
 * Prunes expired reservations/results, deletes undelivered results whose earlier delete failed, and rechecks
 * retained policy-controlled entries against current local configuration, tightening expiries or deleting
 * ineligible bytes without ever extending a stored expiry. Bytes are always deleted before their charge is released,
 * and a failed delete keeps the charge for the next pass.
 *
 * ## One bad entry never stops a pass
 *
 * Every store call is guarded on its own: a failure is logged (class name only), counted on
 * `job=result_retention`, and the pass goes on with the next entry or workspace. A header that cannot be
 * read can never be judged or served again, so its bytes are deleted and its charge released.
 *
 * ## Bounded, and still complete
 *
 * A pass visits at most [maxWorkspacesPerSweep] workspaces and inspects at most [maxEntriesPerWorkspace] retained
 * entries of each. A workspace whose index holds more keeps a position, and at most [maxEntryCursors] positions are
 * kept: while they are all taken, a pass continues the oldest unfinished workspace instead of starting a new one, so
 * no position is ever dropped. Each read of an index stops at its end, so a finished workspace frees its position at
 * once. When the walk over the directory wraps to its start, every workspace still unfinished is continued once
 * before the walk goes on, so a very large index never holds up the rest. Every visit inspects new entries, so `w`
 * workspaces holding at most `n` entries each are covered within `ceil(w * ceil(n / maxEntriesPerWorkspace) /
 * maxWorkspacesPerSweep)` passes plus one directory cycle. The positions are this instance's own and start over with
 * it: a replica or a restart repeats work, it never skips any.
 */
class ResultRetentionCleanup(
    private val resultStore: ResultStore,
    private val budgetTracker: ResultBudgetTracker,
    metrics: MeterRegistry? = null,
    private val maxWorkspacesPerSweep: Int = DEFAULT_MAX_WORKSPACES_PER_SWEEP,
    private val maxEntriesPerWorkspace: Int = DEFAULT_MAX_ENTRIES_PER_WORKSPACE,
    private val maxEntryCursors: Int = DEFAULT_MAX_ENTRY_CURSORS,
) {
    init {
        require(maxEntryCursors >= 1) { "maxEntryCursors must be at least 1" }
    }

    private val failedTicks: Counter? =
        metrics?.let { registry ->
            Counter
                .builder(ScheduledJob.FAILED_TICK_METER)
                .description(ScheduledJob.FAILED_TICK_DESCRIPTION)
                .tag(ScheduledJob.JOB_TAG, ScheduledJob.RESULT_RETENTION.tag)
                .register(registry)
        }

    /** The last workspace the walk over the directory swept. */
    private var workspaceCursor: UUID? = null

    /** Where each unfinished workspace stopped; insertion order is the order of last visit, oldest first. */
    private val entryCursors = LinkedHashMap<UUID, RetainedCursor>()

    /** Unfinished workspaces to continue before the walk passes the start of the directory again. */
    private val cycleDrainQueue = ArrayDeque<UUID>()

    /** Whether the wrap the walk stands at already queued its unfinished workspaces; cleared when the walk goes on. */
    private var wrapQueued = false

    /** Runs one bounded cleanup pass. Returns the count of inspected/pruned entries; never throws. */
    @Synchronized
    fun sweepOnce(): Int {
        val candidates = guarded { budgetTracker.trackedWorkspacesAfter(workspaceCursor, maxWorkspacesPerSweep) } ?: return 0
        val pass = Pass(candidates.iterator())
        pass.drainQueue()
        var more = true
        while (more && pass.hasRoom()) more = pass.advance()
        return pass.processed
    }

    private fun wrapsAround(next: UUID): Boolean {
        val last = workspaceCursor ?: return false
        return next.toString() <= last.toString() && entryCursors.isNotEmpty()
    }

    /** One pass's budget of workspace visits, and the workspaces whose index could not be read during it. */
    private inner class Pass(
        private val walk: Iterator<UUID>,
    ) {
        private val failed = HashSet<UUID>()
        private var visited = 0
        var processed = 0
            private set

        fun hasRoom() = visited < maxWorkspacesPerSweep

        /** Visits one workspace: the oldest unfinished one while no position is free, else the walk's next. False at the end. */
        @Suppress("ReturnCount")
        fun advance(): Boolean {
            if (entryCursors.size >= maxEntryCursors) {
                visit(entryCursors.keys.firstOrNull { it !in failed } ?: return false)
                return true
            }
            if (!walk.hasNext()) return false
            val next = walk.next()
            if (wrapsAround(next) && !finishWrap()) return false
            visit(next)
            workspaceCursor = next
            wrapQueued = false
            return true
        }

        /**
         * Continues every workspace unfinished at this wrap; true once the walk may go on. They are queued once per
         * wrap: queueing again after a drain spread over several passes would hold the walk at its start.
         */
        private fun finishWrap(): Boolean {
            if (!wrapQueued) cycleDrainQueue.addAll(entryCursors.keys)
            wrapQueued = true
            drainQueue()
            return cycleDrainQueue.isEmpty() && hasRoom()
        }

        private fun visit(workspaceId: UUID) {
            processed += sweepWorkspace(workspaceId, failed)
            visited++
        }

        fun drainQueue() {
            while (hasRoom() && cycleDrainQueue.isNotEmpty()) {
                val queued = cycleDrainQueue.removeFirst()
                if (queued in entryCursors && queued !in failed) visit(queued)
            }
        }
    }

    private fun sweepWorkspace(
        workspaceId: UUID,
        failed: MutableSet<UUID>,
    ): Int {
        val pruned = guarded { budgetTracker.pruneExpired(workspaceId, maxEntriesPerWorkspace) }.orEmpty()
        pruned.forEach { contentId -> guarded { discardContent(workspaceId, contentId) } }
        val discards = guarded { budgetTracker.pendingDiscards(workspaceId, maxEntriesPerWorkspace) }.orEmpty()
        discards.forEach { contentId -> guarded { discardThenRelease(workspaceId, contentId) } }
        val batch = guarded { budgetTracker.retainedExecutionsAfter(workspaceId, entryCursors[workspaceId], maxEntriesPerWorkspace) }
        // Removed and put back either way, so the map's order is the order of last visit.
        val position = entryCursors.remove(workspaceId)
        if (batch == null) {
            // Unread, not finished: the position is kept, and the pass does not come back to it.
            position?.let { entryCursors[workspaceId] = it }
            failed += workspaceId
            return pruned.size + discards.size
        }
        batch.nextCursor?.let { entryCursors[workspaceId] = it }
        batch.executionIds.forEach { contentId -> guarded { recheck(workspaceId, contentId) } }
        return pruned.size + discards.size + batch.executionIds.size
    }

    /**
     * Rechecks one entry. Whatever is not kept is deleted and released here by its INDEX identity: an
     * unreadable or missing header cannot name the workspace its charge belongs to. An undelivered result
     * waiting for its delete is never kept.
     */
    private fun recheck(
        workspaceId: UUID,
        contentId: UUID,
    ) {
        val reference = budgetTracker.referenceOf(workspaceId, contentId)
        val kept =
            try {
                !budgetTracker.isPendingDiscard(workspaceId, contentId) && resultStore.recheckPolicy(reference)
            } catch (e: DatapipelinesException) {
                recordFailure(e)
                false
            }
        if (!kept) discardThenRelease(workspaceId, contentId)
    }

    /** The bytes first; the charge only once they are gone, so a failed delete keeps it for the next pass. */
    private fun discardThenRelease(
        workspaceId: UUID,
        contentId: UUID,
    ) {
        discardContent(workspaceId, contentId)
        budgetTracker.release(workspaceId, contentId)
    }

    /** Deletes whatever [contentId] is charged for: an execution's own content, or the fill recorded under that id (#1288). */
    private fun discardContent(
        workspaceId: UUID,
        contentId: UUID,
    ) {
        val reference = budgetTracker.referenceOf(workspaceId, contentId)
        resultStore.discard(reference)
        if (reference is ResultReference.Reusable) budgetTracker.forgetFill(workspaceId, contentId)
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
        const val DEFAULT_MAX_ENTRY_CURSORS = 10_000
        private val LOG = LoggerFactory.getLogger(ResultRetentionCleanup::class.java)
    }
}
