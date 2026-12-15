package co.datapipelines.application.transition

import co.datapipelines.authorization.EligibilityEvidence
import co.datapipelines.authorization.TransitionPins
import java.time.Duration
import java.time.Instant

/**
 * The time rules of a transition (#1286 D6), judged only against the metadata primary's clock read inside the final
 * transaction. An expired pin or an ended eligibility is final; evidence that is missing or too old is uncertainty and
 * is gathered again.
 */
internal object TransitionTimeRules {
    /** How far ahead of the primary an observation may be stamped before it is distrusted. */
    val CLOCK_SKEW_BOUND: Duration = Duration.ofSeconds(1)
    const val REASON_PIN_EXPIRED = "pin_expired"
    const val REASON_ELIGIBILITY_EXPIRED = "eligibility_expired"
    const val REASON_EVIDENCE_STALE = "evidence_stale"

    /** [Revalidation.Fail], [Revalidation.Retry], or null when neither the pins nor the evidence refuse. */
    fun refusal(
        pins: TransitionPins,
        evidence: EligibilityEvidence,
        databaseNow: Instant,
    ): Revalidation? =
        when {
            passed(pins.expiresAt, databaseNow) -> Revalidation.Fail(REASON_PIN_EXPIRED)
            evidence is EligibilityEvidence.Unavailable -> Revalidation.Retry(evidence.reason)
            evidence is EligibilityEvidence.Observed -> observedRefusal(evidence, databaseNow)
            else -> null
        }

    private fun observedRefusal(
        evidence: EligibilityEvidence.Observed,
        databaseNow: Instant,
    ): Revalidation? =
        when {
            passed(evidence.validUntil, databaseNow) -> Revalidation.Fail(REASON_ELIGIBILITY_EXPIRED)
            stale(evidence.observedAt, databaseNow) -> Revalidation.Retry(REASON_EVIDENCE_STALE)
            else -> null
        }

    private fun passed(
        limit: Instant?,
        databaseNow: Instant,
    ): Boolean = limit != null && !databaseNow.isBefore(limit)

    private fun stale(
        observedAt: Instant,
        databaseNow: Instant,
    ): Boolean =
        Duration.between(observedAt, databaseNow) > TransitionFinalizer.EVIDENCE_BOUND ||
            observedAt.isAfter(databaseNow.plus(CLOCK_SKEW_BOUND))
}
