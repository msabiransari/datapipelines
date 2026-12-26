package co.datapipelines.authorization

import java.time.Instant
import java.util.UUID

/**
 * The confirmed authorization #1296 holds locked while a subject token is issued: which backend may do which one operation
 * for the person, until when, and the generation the new token gets.
 */
data class LockedDelegationConsent(
    val authorizationId: UUID,
    val authorizationRevision: Long,
    val principalId: UUID,
    val sid: UUID,
    val clientId: UUID,
    val assignmentId: UUID,
    val delegationClientId: UUID,
    val delegationKeyId: UUID,
    val operationGrantId: UUID,
    val targetAudience: String,
    val operation: DelegatedOperation,
    /** Already advanced by the caller in this transaction. */
    val generation: Long,
    val enableEpoch: Long,
    val expiresAt: Instant,
) {
    init {
        require(authorizationRevision >= 1L && generation >= 1L && enableEpoch >= 1L) { "Consent revisions are positive" }
    }
}

/** One pickup: a fresh request id with the digest of everything it asks for. */
class DelegationPickup(
    val requestId: UUID,
    val requestDigest: Digest32,
    val session: VerifiedBusinessSession,
    val consent: LockedDelegationConsent,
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

    /** This request id already issued a token, or the generation moved; no credential and no change. */
    data class Conflict(
        val reason: String,
    ) : DelegationSubjectOutcome

    data class Unavailable(
        val reason: String,
    ) : DelegationSubjectOutcome
}

/**
 * Issues or replaces the subject token of one confirmed Business delegation (#1239 §A.2 for #1296). It runs inside the
 * pickup transaction of its caller, which advanced the generation and records the request; a refusal must roll that
 * transaction back. Replacing a token ends every earlier generation and what was exchanged from it.
 */
fun interface BusinessDelegationSubjectIssuer {
    fun issueOrReplace(pickup: DelegationPickup): DelegationSubjectOutcome
}

/** #1296's enable epoch and key state of one delegation backend, read on primary under the caller's locks. */
fun interface DelegationEnablement {
    /** The current enable epoch of [delegationClientId], or null when it is not enabled or nobody can say. */
    fun currentEpoch(delegationClientId: UUID): Long?

    companion object {
        val ABSENT = DelegationEnablement { null }
    }
}
