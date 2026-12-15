package co.datapipelines.executor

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

/**
 * Per-workspace atomic capacity accounting and bounded expiry index for policy-controlled results (#1287).
 *
 * Counts in-flight reservations against all three limits (`max_bytes` reserved at the configured
 * single-result byte cap, `max_concurrent_fills`, and `max_results`), then charges actual retained
 * bytes on completion and releases on failure, discard, or expiry.
 */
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
