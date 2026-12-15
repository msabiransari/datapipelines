package co.datapipelines.application.transition

import java.time.Duration

/**
 * The worker's bounds (#1286 §A.2.1). Code constants, not configuration keys: a knob nobody should turn.
 */
data class WriteRecoveryLimits(
    val tickBudget: Duration = Duration.ofSeconds(DEFAULT_TICK_BUDGET_SECONDS),
    val maxDecisions: Int = 32,
    val sourcesPerTick: Int = 8,
    val decisionsPerSource: Int = 4,
    val maxRepairs: Int = 32,
    val maxCompletions: Int = 32,
    val concurrency: Int = 4,
    val leaseSeconds: Long = 30,
    val attemptBound: Duration = Duration.ofSeconds(DEFAULT_ATTEMPT_BOUND_SECONDS),
    val phaseReserve: Duration = Duration.ofSeconds(2),
    val abandonGrace: Duration = Duration.ofSeconds(1),
    val overrunAlert: Duration = Duration.ofSeconds(DEFAULT_OVERRUN_ALERT_SECONDS),
    val backlogAlert: Duration = Duration.ofSeconds(DEFAULT_BACKLOG_ALERT_SECONDS),
    /** How long a transition's continuation or receipt is valid, on the primary's clock; five minutes at most. */
    val proofTtl: Duration = MAX_PROOF_TTL,
    /** Upper bound on a Stage-2 restore-hold commit-window permit deadline; five seconds at most (#1286 D1.2). */
    val commitPermitWindow: Duration = MAX_COMMIT_PERMIT_WINDOW,
) {
    init {
        require(proofTtl.toMillis() >= 1L && proofTtl <= MAX_PROOF_TTL) { "Proof lifetime must be positive and at most $MAX_PROOF_TTL" }
        require(commitPermitWindow.toMillis() >= 1L && commitPermitWindow <= MAX_COMMIT_PERMIT_WINDOW) {
            "Commit permit window must be positive and at most $MAX_COMMIT_PERMIT_WINDOW"
        }
        require(maxDecisions >= 1 && sourcesPerTick >= 1 && decisionsPerSource >= 1 && concurrency >= 1) { "Limits must be positive" }
        require(maxRepairs >= 1 && maxCompletions >= 1 && leaseSeconds >= 1) { "Limits must be positive" }
        require(phaseReserve.multipliedBy(2) < tickBudget) { "The two reserves must leave dispatch time" }
    }

    /** Seconds to wait after a deferred attempt: 1, 2, 4, 8, 16, then 30 at most. */
    fun backoffSeconds(attempts: Int): Long = BACKOFF_SECONDS[attempts.coerceIn(0, BACKOFF_SECONDS.size - 1)]

    companion object {
        const val DEFAULT_TICK_BUDGET_SECONDS = 10L
        const val DEFAULT_ATTEMPT_BOUND_SECONDS = 5L
        const val DEFAULT_OVERRUN_ALERT_SECONDS = 5L
        const val DEFAULT_BACKLOG_ALERT_SECONDS = 60L
        private const val MAX_PROOF_TTL_MINUTES = 5L

        /** The longest a proof may live; `chk_write_transitions_proof_expiry` holds the same bound. */
        val MAX_PROOF_TTL: Duration = Duration.ofMinutes(MAX_PROOF_TTL_MINUTES)

        /** The longest Stage-2 commit-window permit deadline; never auto-expires permits (#1286 D1). */
        val MAX_COMMIT_PERMIT_WINDOW: Duration = Duration.ofSeconds(DEFAULT_ATTEMPT_BOUND_SECONDS)
        val BACKOFF_SECONDS = listOf(1L, 2L, 4L, 8L, 16L, 30L)
        val MAX_BACKOFF_SECONDS: Long = BACKOFF_SECONDS.last()
    }
}

/** What one tick did; counts only, for the bounded-outcome metrics. */
data class WriteRecoveryTickReport(
    val active: Boolean,
    val repaired: Int = 0,
    val sources: Int = 0,
    val claimed: Int = 0,
    val committed: Int = 0,
    val refused: Int = 0,
    val cancelled: Int = 0,
    val alreadySettled: Int = 0,
    val deferred: Int = 0,
    val quarantined: Int = 0,
    val leaseLost: Int = 0,
    val released: Int = 0,
    val failed: Int = 0,
    val abandoned: Int = 0,
    val writerCalls: Int = 0,
    val transitionsCompleted: Int = 0,
    val transitionsTerminated: Int = 0,
    val transitionsFailed: Int = 0,
    val transitionsWaiting: Int = 0,
    val maxConcurrent: Int = 0,
    val elapsedMs: Long = 0,
    val overrunMs: Long = 0,
    val oldestPendingAgeMs: Long? = null,
    val oldestTransitionAgeMs: Long? = null,
) {
    val settled: Int get() = committed + refused + cancelled + alreadySettled

    companion object {
        /** A tick with no verified runtime adapter: no database work, no writer lease, no activation. */
        val INACTIVE = WriteRecoveryTickReport(active = false)
    }
}
