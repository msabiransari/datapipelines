package co.datapipelines.auth

import java.time.Duration
import java.time.Instant

/**
 * Which TOTP step a test submits for a factor, and how long it waits first (#1394).
 *
 * The verifier admits the current step and one either side, each only once and in rising order. A test takes the OLDEST
 * step still admitted, so that one factor can be given up to three codes inside one step. That oldest step leaves the
 * window when the current step ends; close to that end the test waits for it instead.
 */
internal data class TotpStepChoice(
    val step: Long,
    val wait: Duration,
) {
    companion object {
        /** A code chosen after [wait] is still admitted this long afterwards. */
        val GUARD: Duration = Duration.ofSeconds(2)

        /** Recheck after each pause in case the clock moved past the expected boundary. */
        fun next(
            lastAccepted: Long?,
            clock: () -> Instant = Instant::now,
            pause: (Duration) -> Unit = Thread::sleep,
        ): Long {
            var choice = of(clock(), lastAccepted)
            while (choice.wait > Duration.ZERO) {
                pause(choice.wait)
                choice = of(clock(), lastAccepted)
            }
            return choice.step
        }

        /** The step to submit at [now], after [wait], for a factor whose last accepted step is [lastAccepted]. */
        fun of(
            now: Instant,
            lastAccepted: Long?,
        ): TotpStepChoice {
            val current = TotpEngine.stepFor(now)
            val oldest = current - TotpEngine.WINDOW_RADIUS
            val step = maxOf(oldest, (lastAccepted ?: (oldest - 1L)) + 1L).coerceAtMost(current + TotpEngine.WINDOW_RADIUS)
            val stepEnd = Instant.ofEpochSecond((current + 1L) * TotpEngine.PERIOD_SECONDS)
            val left = Duration.between(now, stepEnd)
            val expiring = step == oldest && left <= GUARD
            return if (expiring) of(stepEnd, lastAccepted).copy(wait = left) else TotpStepChoice(step, Duration.ZERO)
        }
    }
}
