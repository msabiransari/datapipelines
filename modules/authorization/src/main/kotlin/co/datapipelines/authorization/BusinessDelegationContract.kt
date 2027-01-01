package co.datapipelines.authorization

import java.time.Instant
import java.util.UUID

/**
 * One confirmation of #1296 as its registry holds it: a person let one backend do one operation from the session they
 * confirmed it in. Every part is what the person reviewed, except [generation], which counts the pickups.
 */
data class LockedDelegationConsent(
    val authorizationId: UUID,
    val authorizationRevision: Long,
    val principalId: UUID,
    val sid: UUID,
    val sessionRevision: Long,
    val contextRevision: Long,
    /** The application the person confirmed it in. */
    val clientId: UUID,
    val assignmentId: UUID,
    val assignmentRevision: Long,
    val delegationClientId: UUID,
    /** The generation of the backend's owner at the confirmation. */
    val ownerEpoch: Long,
    /** The generation in which the backend was enabled; enabling it again is another one. */
    val enableEpoch: Long,
    val delegationKeyId: UUID,
    val operationGrantId: UUID,
    val operationGrantRevision: Long,
    val targetAudience: String,
    val operation: DelegatedOperation,
    val generation: Long,
    val expiresAt: Instant,
) {
    init {
        val revisions =
            listOf(
                authorizationRevision,
                sessionRevision,
                contextRevision,
                assignmentRevision,
                ownerEpoch,
                enableEpoch,
                operationGrantRevision,
            )
        require(revisions.all { it >= 1L } && generation >= 1L) { "Consent revisions are positive" }
    }
}

sealed interface DelegationConsentState {
    data class Live(
        val consent: LockedDelegationConsent,
    ) : DelegationConsentState

    /** Withdrawn, expired or resting on a backend that is not enabled any more. */
    data class Ended(
        val reason: String,
    ) : DelegationConsentState

    data class Unavailable(
        val reason: String,
    ) : DelegationConsentState
}

/**
 * #1296's primary reader of confirmations. It joins the caller's transaction and holds what it read in share mode, so a
 * withdrawal or a new pickup commits before or after the caller. [DelegationConsentState.Live] carries the current
 * generation and is answered only while the backend is enabled in the confirmed enable generation.
 */
fun interface BusinessDelegationConsents {
    fun current(authorizationId: UUID): DelegationConsentState

    companion object {
        /** The default: nobody can say what was confirmed, so nothing was. */
        val ABSENT = BusinessDelegationConsents { DelegationConsentState.Unavailable("delegation_consents_not_installed") }
    }
}

/** The checks a pickup needs before its transaction starts; it proves nothing by itself and is only read by its issuer. */
interface PreparedDelegation

sealed interface DelegationPreparation {
    class Ready(
        val prepared: PreparedDelegation,
    ) : DelegationPreparation

    data class Denied(
        val reason: String,
    ) : DelegationPreparation

    /** The session has moved since it was verified. */
    data class Conflict(
        val reason: String,
    ) : DelegationPreparation

    data class Unavailable(
        val reason: String,
    ) : DelegationPreparation
}

/** One pickup: a fresh request id with the digest of everything it asks for. */
class DelegationPickup(
    val requestId: UUID,
    val requestDigest: Digest32,
    val session: VerifiedBusinessSession,
    /** The confirmation as the caller holds it locked, with the generation it already advanced to in this transaction. */
    val consent: LockedDelegationConsent,
    val prepared: PreparedDelegation,
)

/** The exchange-only subject token; it works at the token endpoint and nowhere else. [toString] never shows it. */
class IssuedDelegationSubject(
    val subjectToken: String,
    val tokenId: UUID,
    val familyId: UUID,
    val generation: Long,
    val expiresAt: Instant,
) {
    override fun toString(): String = "IssuedDelegationSubject(tokenId=$tokenId, generation=$generation, expiresAt=$expiresAt)"
}

sealed interface DelegationSubjectOutcome {
    data class Issued(
        val subject: IssuedDelegationSubject,
    ) : DelegationSubjectOutcome

    data class Denied(
        val reason: String,
    ) : DelegationSubjectOutcome

    /** Another pickup took this generation, or the session moved; no credential and no change. */
    data class Conflict(
        val reason: String,
    ) : DelegationSubjectOutcome

    data class Unavailable(
        val reason: String,
    ) : DelegationSubjectOutcome
}

/**
 * Issues or replaces the subject token of one confirmed Business delegation (#1239 §A.2 for #1296). Replacing a token ends
 * every earlier generation and what was exchanged from it.
 *
 * The eligibility of a person is asked outside every metadata lock, so a pickup has two steps. [prepare] runs before the
 * caller's transaction. [issueOrReplace] runs inside it, on the metadata primary: the caller has recorded the request id,
 * holds the installation row, the session and the confirmation, taken in that order, and advanced the generation of the
 * confirmation. Anything but [DelegationSubjectOutcome.Issued] marks that transaction for rollback, so neither the request
 * nor the generation survives a refusal; the caller rolls back and never commits.
 */
interface BusinessDelegationSubjectIssuer {
    fun prepare(session: VerifiedBusinessSession): DelegationPreparation

    fun issueOrReplace(pickup: DelegationPickup): DelegationSubjectOutcome
}
