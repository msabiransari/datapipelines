package co.datapipelines.application.oauth

import co.datapipelines.authorization.EligibilityAnswerV1
import co.datapipelines.authorization.EligibilityHook
import co.datapipelines.authorization.EligibilityRequestV1
import co.datapipelines.authorization.EligibleCandidate
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** What an eligibility check settled: the end of each eligible candidate's interval, or that nobody could say. */
internal sealed interface EligibilityVerdict {
    class Eligible(
        val until: Map<UUID, Instant>,
    ) : EligibilityVerdict

    class Unknown(
        val reason: String,
    ) : EligibilityVerdict
}

/**
 * Asks [EligibilityHook.v1] outside every metadata transaction and lock (#1239 §A.3). The hook gets a bounded time on a
 * thread of its own; one that hangs keeps its permit until it really ends, so hung checks cannot pile up. An answer that is
 * late, malformed or outside what was asked denies as an outage and never as an eligibility.
 */
internal class EligibilityChecks(
    private val hook: EligibilityHook,
    private val timeout: Duration = EligibilityHook.TIMEOUT,
    parallel: Int = MAX_PARALLEL,
) {
    private val permits = Semaphore(parallel)

    fun ask(request: EligibilityRequestV1): EligibilityVerdict =
        when (val answer = bounded(request)) {
            is EligibilityAnswerV1.Unavailable -> EligibilityVerdict.Unknown(answer.reason)
            is EligibilityAnswerV1.Answered -> judged(request, answer.eligible)
        }

    private fun bounded(request: EligibilityRequestV1): EligibilityAnswerV1 {
        if (!permits.tryAcquire()) return EligibilityAnswerV1.Unavailable("eligibility_saturated")
        val task = FutureTask { hook.v1(request) }
        Thread.ofVirtual().name("eligibility-check").start {
            try {
                task.run()
            } finally {
                permits.release()
            }
        }
        return try {
            task.get(timeout.toMillis(), TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            task.cancel(true)
            EligibilityAnswerV1.Unavailable("eligibility_timeout")
        } catch (e: ExecutionException) {
            LOG.warn("event=oauth.eligibility_failed cause={}", e.cause?.javaClass?.simpleName)
            EligibilityAnswerV1.Unavailable("eligibility_failed")
        } catch (_: InterruptedException) {
            task.cancel(true)
            Thread.currentThread().interrupt()
            EligibilityAnswerV1.Unavailable("eligibility_interrupted")
        }
    }

    private fun judged(
        request: EligibilityRequestV1,
        eligible: List<EligibleCandidate>,
    ): EligibilityVerdict {
        val asked = request.candidates.associate { it.assignmentId to it.scope }
        val distinct = eligible.distinctBy { it.assignmentId }.size == eligible.size
        val sound = distinct && eligible.all { asked[it.assignmentId] == it.scope && it.validFrom.isBefore(it.validUntil) }
        if (!sound) return EligibilityVerdict.Unknown("eligibility_malformed")
        return EligibilityVerdict.Eligible(
            eligible.filter { it.covers(request.primaryTime) }.associate { it.assignmentId to it.validUntil },
        )
    }

    private companion object {
        const val MAX_PARALLEL = 64
        val LOG = LoggerFactory.getLogger(EligibilityChecks::class.java)
    }
}
