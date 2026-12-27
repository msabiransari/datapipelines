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

/**
 * The upstream identity a provider verified. It is sealed at rest, and neither [verifiedEmail] nor anything [toString] leaves
 * out ever reaches a browser or a log. The address selects nobody: a person is found by issuer and subject only.
 */
data class VerifiedUpstreamIdentity(
    val issuer: String,
    val subject: String,
    val authenticatedAt: Instant,
    /** The `email` claim, only when `email_verified` was the JSON boolean true; null when absent, false or not a boolean. */
    val verifiedEmail: String?,
    /** The `exp` of the ID token the callback verified. */
    val assertionExpiresAt: Instant,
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

/**
 * The one-use link intent #1254 owns, read on primary inside the caller's transaction. It states what the holder of one
 * session asked for when it was written, and nothing about the present.
 */
data class LinkIntent(
    val intentId: UUID,
    val principalId: UUID,
    val sessionId: UUID,
    val sessionRevision: Long,
    val clientId: UUID,
    val origin: String,
    val providerId: UUID,
    val expiresAt: Instant,
)

sealed interface LinkIntentReading {
    data class Live(
        val intent: LinkIntent,
    ) : LinkIntentReading

    /** Unknown, spent, expired or foreign. */
    data class Denied(
        val reason: String,
    ) : LinkIntentReading

    /** Nothing was decided; the same read may succeed later. */
    data class Unavailable(
        val reason: String,
    ) : LinkIntentReading
}

/**
 * Reads a link intent for a link sign-in. It runs inside transactions of the issuer and of the completion's owner, so it
 * reads on the calling transaction's connection, opens no transaction of its own, takes no row lock and calls no network.
 */
fun interface LinkIntentReader {
    fun current(intentId: UUID): LinkIntentReading

    companion object {
        /** The default until #1254 installs its own: no link sign-in can be started. */
        val NONE = LinkIntentReader { LinkIntentReading.Denied("link_intent_reader_absent") }
    }
}

/** A protected link start: the intent it wrote, and where the browser returns to. [state] is the application's own. */
class LinkStart(
    val intentId: UUID,
    val redirectUri: String,
    val state: String,
) {
    override fun toString(): String = "LinkStart(intentId=$intentId)"
}

sealed interface LinkBegin {
    /** Send the browser to [location] with the attempt cookie for [attemptLocator]. [toString] shows neither. */
    class Redirect(
        val location: String,
        val attemptLocator: String,
        val ttlSeconds: Long,
    ) : LinkBegin {
        override fun toString(): String = "Redirect(ttlSeconds=$ttlSeconds)"
    }

    data class Denied(
        val reason: String,
    ) : LinkBegin

    data class Unavailable(
        val reason: String,
    ) : LinkBegin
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
 * The link sign-in of a signed-in person (#1239 §A.2, for #1254). Its proof comes from the one callback this issuer recorded
 * for the intent; a caller names no identity, no purpose and no target. The session must be active and not acting from the
 * start until the proof is spent.
 */
interface SignInProofIssuer {
    /**
     * Starts the one provider transaction of the intent, for the session the caller verified in this request. The caller has
     * committed the intent and holds no transaction of its own: the provider may be asked for its description here.
     */
    fun begin(
        session: VerifiedBusinessSession,
        start: LinkStart,
    ): LinkBegin

    /**
     * Seals the one link proof of the link sign-in this browser completed, for the same verified session. It joins the
     * caller's transaction and fails the caller without one. Before it is called, the transaction holds the installation row
     * and every parent row it needs, in the governing lock order; the session, attempt and proof rows come last.
     */
    fun issue(
        session: VerifiedBusinessSession,
        intentId: UUID,
        binding: SignInProofBinding,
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
    /** Exclusive: at this instant the proof is over. */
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
