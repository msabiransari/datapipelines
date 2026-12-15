package co.datapipelines.application.admission

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * One remaining-deadline budget shared by every step of a metadata or writer operation (#1285 §A.2–§A.3).
 *
 * Tracks monotonic elapsed time from construction AND the wall clock, and reports the smaller remainder, so
 * neither a wall-clock step backwards nor time spent before the first statement can extend the operation.
 */
internal class OperationBudget private constructor(
    private val clock: Clock,
    private val deadline: Instant,
) {
    private val startedNanos = System.nanoTime()
    private val initialMs = wallClockRemainingMs()

    val expired: Boolean get() = remainingMs() <= 0L

    fun remainingMs(): Long {
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos)
        return minOf(initialMs - elapsedMs, wallClockRemainingMs())
    }

    private fun wallClockRemainingMs(): Long = Duration.between(clock.instant(), deadline).toMillis()

    companion object {
        const val MAX_LOCK_TIMEOUT_MS = 2_000L
        const val MAX_STATEMENT_TIMEOUT_MS = 5_000L
        private const val MILLIS_PER_SECOND = 1_000L

        fun until(
            clock: Clock,
            deadline: Instant,
        ): OperationBudget = OperationBudget(clock, deadline)

        fun ofDuration(
            clock: Clock,
            timeout: Duration,
        ): OperationBudget = OperationBudget(clock, clock.instant().plus(timeout))

        fun lockTimeoutMs(remainingMs: Long): Long = minOf(MAX_LOCK_TIMEOUT_MS, remainingMs).coerceAtLeast(1L)

        fun statementTimeoutMs(remainingMs: Long): Long = minOf(MAX_STATEMENT_TIMEOUT_MS, remainingMs).coerceAtLeast(1L)

        /** JDBC query timeouts are whole seconds, rounded up; zero would mean "no limit". */
        fun queryTimeoutSeconds(remainingMs: Long): Int =
            ((statementTimeoutMs(remainingMs) + MILLIS_PER_SECOND - 1) / MILLIS_PER_SECOND).toInt()
    }
}
