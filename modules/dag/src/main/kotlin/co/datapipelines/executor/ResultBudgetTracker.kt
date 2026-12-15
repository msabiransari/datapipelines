package co.datapipelines.executor

import java.time.Duration
import java.time.Instant
import java.util.UUID

/** Outcome of attempting an atomic workspace result-capacity reservation (#1287). */
sealed interface BudgetReservationOutcome {
    /** Capacity reserved in-flight; caller must commit on materialization or release on any exit. */
    data object Admitted : BudgetReservationOutcome

    /** One of the three workspace limits (`max_bytes`, `max_concurrent_fills`, `max_results`) is saturated. */
    data class Exhausted(
        val limit: String,
    ) : BudgetReservationOutcome
}

/** A position in a workspace's expiry index, ordered by expiry and then by member (#1287). */
data class RetainedCursor(
    val expiresAtMs: Long,
    val member: String,
)

/** One bounded read of a workspace's expiry index (#1287). */
data class RetainedBatch(
    val executionIds: List<UUID>,
    /** Where the next read continues; null when this one held the whole index. */
    val nextCursor: RetainedCursor?,
)

/**
 * Per-workspace atomic capacity accounting and bounded expiry index for policy-controlled results (#1287).
 *
 * Counts in-flight reservations against all three limits (`max_bytes` reserved at the configured
 * single-result byte cap, `max_concurrent_fills`, and `max_results`), then charges actual retained
 * bytes on completion and releases on failure, discard, or expiry.
 *
 * Every id below is a [ResultReference.contentId]: the execution for its own content, the fill for a reusable one
 * (#1288). One fill is one charge, however many executions are bound to it.
 */
@Suppress("TooManyFunctions") // One contract the store, the executor and the cleanup share; every addition has a default.
interface ResultBudgetTracker {
    fun reserve(
        workspaceId: UUID,
        executionId: UUID,
        reservedBytes: Long,
        budget: WorkspaceResultBudget,
        leaseExpiresAt: Instant,
    ): BudgetReservationOutcome

    fun commit(
        workspaceId: UUID,
        executionId: UUID,
        actualBytes: Long,
        expiresAt: Instant,
    )

    fun updateExpiry(
        workspaceId: UUID,
        executionId: UUID,
        newExpiresAt: Instant,
    )

    fun release(
        workspaceId: UUID,
        executionId: UUID,
    )

    /** Lists up to [maxWorkspaces] workspace IDs currently holding tracked policy-controlled entries. */
    fun trackedWorkspaces(maxWorkspaces: Int): List<UUID>

    /**
     * Up to [maxWorkspaces] tracked workspaces following [afterWorkspace] in one fixed order, continuing from
     * the start when the end is reached and never naming one twice. The default has no position to resume from.
     */
    fun trackedWorkspacesAfter(
        afterWorkspace: UUID?,
        maxWorkspaces: Int,
    ): List<UUID> = trackedWorkspaces(maxWorkspaces)

    /** Prunes expired inflight/retained entries for [workspaceId] and returns expired execution IDs removed. */
    fun pruneExpired(
        workspaceId: UUID,
        maxEntries: Int,
    ): List<UUID>

    /** Returns up to [maxEntries] currently retained execution IDs for [workspaceId] from the expiry index. */
    fun retainedExecutions(
        workspaceId: UUID,
        maxEntries: Int,
    ): List<UUID>

    /**
     * Up to [maxEntries] retained executions of [workspaceId] strictly following [cursor] in the expiry index,
     * never wrapping to the start within one call. [RetainedBatch.nextCursor] is null once this read reached the
     * end of the index, so a finished workspace holds no position. [cursor]'s own entry may be gone or moved
     * meanwhile. The default has no position to resume from.
     */
    fun retainedExecutionsAfter(
        workspaceId: UUID,
        cursor: RetainedCursor?,
        maxEntries: Int,
    ): RetainedBatch = RetainedBatch(retainedExecutions(workspaceId, maxEntries), nextCursor = null)

    /**
     * Records that the undelivered result of [executionId] could not be deleted: its charge stays, and the
     * retention cleanup deletes its bytes and releases it once the store answers again (#1287).
     */
    fun markPendingDiscard(
        workspaceId: UUID,
        executionId: UUID,
    ) = Unit

    /** Up to [maxEntries] executions of [workspaceId] whose undelivered result still waits for its delete. */
    fun pendingDiscards(
        workspaceId: UUID,
        maxEntries: Int,
    ): List<UUID> = emptyList()

    /** Whether [executionId]'s result is an undelivered one waiting for its delete: it is never served. */
    fun isPendingDiscard(
        workspaceId: UUID,
        executionId: UUID,
    ): Boolean = false

    /**
     * Records that the charge filed under [fill]'s id belongs to a reusable fill of [workspaceId] (#1288): the other
     * methods name content by id alone, which is enough for an execution's own content and not for a fill. Forgotten
     * when the charge is released, and on its own no sooner than [lifetime], the longest the fill can be charged for.
     */
    fun recordFill(
        workspaceId: UUID,
        fill: ResultReference.Reusable,
        lifetime: Duration,
    ) = Unit

    /** The content charged under [contentId]: a recorded fill, otherwise the execution of that id's own content. */
    fun referenceOf(
        workspaceId: UUID,
        contentId: UUID,
    ): ResultReference = ResultReference.ExecutionSpecific(contentId)

    /** Drops the record [recordFill] made once the fill's bytes are gone. */
    fun forgetFill(
        workspaceId: UUID,
        contentId: UUID,
    ) = Unit

    /**
     * Keeps [executionId]'s whole reservation while a caller node abandoned at its deadline can still write:
     * the fill slot and the byte charge stay until [leaseExpiresAt] unless renewed or released (#1287).
     */
    fun holdAbandoned(
        workspaceId: UUID,
        executionId: UUID,
        leaseExpiresAt: Instant,
    ) = Unit

    companion object {
        /** No-op implementation for unit tests that do not exercise Redis budget tracking. */
        val NONE: ResultBudgetTracker =
            object : ResultBudgetTracker {
                override fun reserve(
                    workspaceId: UUID,
                    executionId: UUID,
                    reservedBytes: Long,
                    budget: WorkspaceResultBudget,
                    leaseExpiresAt: Instant,
                ): BudgetReservationOutcome = BudgetReservationOutcome.Admitted

                override fun commit(
                    workspaceId: UUID,
                    executionId: UUID,
                    actualBytes: Long,
                    expiresAt: Instant,
                ) = Unit

                override fun updateExpiry(
                    workspaceId: UUID,
                    executionId: UUID,
                    newExpiresAt: Instant,
                ) = Unit

                override fun release(
                    workspaceId: UUID,
                    executionId: UUID,
                ) = Unit

                override fun trackedWorkspaces(maxWorkspaces: Int): List<UUID> = emptyList()

                override fun pruneExpired(
                    workspaceId: UUID,
                    maxEntries: Int,
                ): List<UUID> = emptyList()

                override fun retainedExecutions(
                    workspaceId: UUID,
                    maxEntries: Int,
                ): List<UUID> = emptyList()
            }
    }
}
