package co.datapipelines.authorization

import java.time.Instant
import java.util.UUID

/** What one sealed sign-in proof may be used for (#1239 §A.2). A proof of one purpose never works for another. */
enum class SignInProofPurpose(
    val wire: String,
) {
    /** A verified person without a usable account asks for managed onboarding (#1254). */
    MANAGED_ONBOARDING("managed_onboarding"),

    /** A signed-in person adds a second identity (#1254). */
    IDENTITY_LINK("identity_link"),

    /** The original person watches the one transition that blocks their new session (#1294); read-only. */
    TRANSITION_STATUS("transition_status"),
    ;

    companion object {
        fun fromWire(value: String): SignInProofPurpose =
            requireNotNull(entries.singleOrNull { it.wire == value }) { "Unsupported proof purpose: $value" }
    }
}

/** The upstream identity a provider verified; sealed at rest and never part of an answer to a browser. */
data class VerifiedUpstreamIdentity(
    val issuer: String,
    val subject: String,
    val authenticatedAt: Instant,
) {
    init {
        require(issuer.isNotBlank() && subject.isNotBlank()) { "A verified identity has an issuer and a subject" }
    }

    override fun toString(): String = "VerifiedUpstreamIdentity(authenticatedAt=$authenticatedAt)"
}

/** Where a proof is valid: the side, client, origin and browser it was issued to. [browser] is the attempt's locator. */
class SignInProofBinding(
    val side: RegistrySide,
    val clientId: UUID,
    val origin: String,
    val browser: String,
) {
    override fun toString(): String = "SignInProofBinding(side=$side, client=$clientId, origin=$origin)"
}

/** The verified existing session and one-use intent a link proof belongs to. */
data class LinkProofSubject(
    val principalId: UUID,
    val intentId: UUID,
    val sessionId: UUID,
    val sessionRevision: Long,
)

/** What a proof is issued for, beyond the verified sign-in itself. */
sealed interface SignInProofTarget {
    val purpose: SignInProofPurpose

    data object ManagedOnboarding : SignInProofTarget {
        override val purpose = SignInProofPurpose.MANAGED_ONBOARDING
    }

    data class IdentityLink(
        val subject: LinkProofSubject,
    ) : SignInProofTarget {
        override val purpose = SignInProofPurpose.IDENTITY_LINK
    }

    data class TransitionStatus(
        val transitionId: UUID,
        val principalId: UUID,
        val identityLinkId: UUID,
    ) : SignInProofTarget {
        override val purpose = SignInProofPurpose.TRANSITION_STATUS
    }
}

/** An opaque proof, released once. [toString] never shows it. */
class IssuedSignInProof(
    val proofId: UUID,
    val value: String,
    val expiresAt: Instant,
) {
    override fun toString(): String = "IssuedSignInProof(proofId=$proofId, expiresAt=$expiresAt)"
}

sealed interface SignInProofIssue {
    data class Issued(
        val proof: IssuedSignInProof,
    ) : SignInProofIssue

    data class Denied(
        val reason: String,
    ) : SignInProofIssue

    data class Unavailable(
        val reason: String,
    ) : SignInProofIssue
}

/**
 * Seals a proof from the verified sign-in of one consumed attempt. The attempt must be this browser's own, for this client
 * and origin, consumed by its callback, and still fresh; [identity] is what that callback verified.
 */
fun interface SignInProofIssuer {
    fun issue(
        attemptId: UUID,
        binding: SignInProofBinding,
        identity: VerifiedUpstreamIdentity,
        target: SignInProofTarget,
    ): SignInProofIssue
}

/** One verified proof with everything it was bound to. */
data class VerifiedSignInProof(
    val proofId: UUID,
    val purpose: SignInProofPurpose,
    val clientId: UUID,
    val providerId: UUID,
    val providerRevision: Long,
    val attemptId: UUID,
    val identity: VerifiedUpstreamIdentity,
    val principalId: UUID?,
    val identityLinkId: UUID?,
    val link: LinkProofSubject?,
    val transitionId: UUID?,
    val expiresAt: Instant,
)

sealed interface SignInProofVerdict {
    data class Verified(
        val proof: VerifiedSignInProof,
    ) : SignInProofVerdict

    /** Unknown, foreign, spent, expired or for another purpose; the caller learns none of it. */
    data class Denied(
        val reason: String,
    ) : SignInProofVerdict

    data class Unavailable(
        val reason: String,
    ) : SignInProofVerdict
}

/** Verifies and spends sign-in proofs on primary (#1239 §A.2, for #1254 and #1294). */
interface SignInProofVerifier {
    /**
     * Spends an onboarding or link proof inside the caller's transaction, so the proof and what it paid for commit together
     * or not at all. A status proof cannot be spent and is refused here.
     */
    fun consume(
        proof: String,
        purpose: SignInProofPurpose,
        binding: SignInProofBinding,
    ): SignInProofVerdict

    /**
     * Spends the sealed evidence behind an unbound [session], which has no proof value of its own: only the verified
     * session reaches it. Joins the caller's transaction like [consume].
     */
    fun consumeEvidence(session: VerifiedBusinessSession): SignInProofVerdict

    /** Reads a status proof for exactly [transitionId]; it stays valid until it expires and changes nothing. */
    fun readStatus(
        proof: String,
        transitionId: UUID,
        binding: SignInProofBinding,
    ): SignInProofVerdict
}
