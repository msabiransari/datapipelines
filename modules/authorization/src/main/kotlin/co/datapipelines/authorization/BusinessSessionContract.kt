package co.datapipelines.authorization

import java.time.Instant
import java.util.UUID

/**
 * The exact sign-in a session or grant came through (#1239 §A.3). A person may hold several live links; this names the one
 * that was verified, with the binding of the provider that verified it, so ending another link never touches this session
 * and ending this one never leaves it alive.
 */
data class BusinessSignInLineage(
    val providerId: UUID,
    val providerRevision: Long,
    val providerBindingId: UUID,
    val providerBindingRevision: Long,
    val identityLinkId: UUID,
    val identityLinkRevision: Long,
    val entryId: UUID,
)

/** The selected assignment of an active session or grant, at the exact revision it was selected. */
data class BusinessSelection(
    val principalId: UUID,
    val assignmentId: UUID,
    val assignmentRevision: Long,
    val roleId: UUID,
    val roleCode: String,
    val roleVersion: Int,
    val scope: BusinessScope,
)

/** One protocol session as verified on primary at the instant it was asked. */
data class VerifiedBusinessSession(
    val sid: UUID,
    val clientId: UUID,
    val audience: String,
    /** Null for a native session, which has no browser and no cookie. */
    val origin: String?,
    val state: BusinessSessionState,
    /** Null only for an unbound session. */
    val subjectPrincipalId: UUID?,
    val actorPrincipalId: UUID?,
    val lineage: BusinessSignInLineage?,
    /** Present exactly while the session is active or acting. */
    val selection: BusinessSelection?,
    val sessionRevision: Long,
    val contextRevision: Long,
    val expiresAt: Instant,
    val verifiedAt: Instant,
) {
    init {
        val selected = state == BusinessSessionState.ACTIVE || state == BusinessSessionState.ACTING
        require(selected == (selection != null)) { "Exactly an active or acting session has a selection" }
        require((subjectPrincipalId == null) == (state == BusinessSessionState.UNBOUND)) { "Only an unbound session has no subject" }
        require((actorPrincipalId != null) == (state == BusinessSessionState.ACTING)) { "Exactly an acting session has an actor" }
    }
}

/** The credentials a browser holds after an open. [toString] never shows one. */
class IssuedSessionCredentials(
    /** The value of the `__Host-dpa-` cookie of this client. */
    val locator: String,
    val sessionBearer: String,
    val bearerExpiresAt: Instant,
    /** Lower-case hex of the page proof of the session's current context. */
    val pageProof: String,
) {
    override fun toString(): String = "IssuedSessionCredentials(bearerExpiresAt=$bearerExpiresAt)"
}

/** The status-only fallback of a refused open: where the pending transition is watched, and the one proof that may. */
class TransitionStatusFallback(
    val statusUrl: String,
    val proof: String,
) {
    override fun toString(): String = "TransitionStatusFallback(statusUrl=$statusUrl)"
}

/** What a browser presents to open its session: the one-use opening credential, its origin, and the cookies it still holds. */
class SessionOpenRequest(
    val openingGrant: String,
    val origin: String,
    /** The locator in this client's session cookie, when the browser presents exactly one. */
    val previousLocators: Map<UUID, String>,
    /** The locator of the sign-in attempt this browser started, if it still holds it. */
    val attemptLocator: String?,
) {
    override fun toString(): String = "SessionOpenRequest(origin=$origin)"
}

sealed interface SessionOpenOutcome {
    val session: VerifiedBusinessSession?

    /** One assignment was selected; the session can be given resource grants. */
    data class Active(
        override val session: VerifiedBusinessSession,
        val credentials: IssuedSessionCredentials,
    ) : SessionOpenOutcome

    /** The session exists but carries no resource authority: several choices, none, or no link yet. */
    data class Restricted(
        override val session: VerifiedBusinessSession,
        val credentials: IssuedSessionCredentials,
    ) : SessionOpenOutcome

    data class Denied(
        val reason: String,
    ) : SessionOpenOutcome {
        override val session: VerifiedBusinessSession? = null
    }

    /** An earlier session of this browser and client is not settled. The opening credential is spent; nothing was opened. */
    data class Conflict(
        val reason: String,
        val clientId: UUID,
        val fallback: TransitionStatusFallback?,
    ) : SessionOpenOutcome {
        override val session: VerifiedBusinessSession? = null
    }

    data class Impaired(
        val reason: String,
    ) : SessionOpenOutcome {
        override val session: VerifiedBusinessSession? = null
    }
}

/**
 * Opens a browser session from exactly one opening credential (#1239 §A.2). The application's `OAuthBrowserSessionWriter`
 * stores the session, its bearer and its page proof in the very transaction that spends the credential.
 */
fun interface SessionIssuer {
    fun open(request: SessionOpenRequest): SessionOpenOutcome
}

/** The proofs of one browser call. A field is null when the browser did not present it. */
class BrowserSessionProofs(
    val clientId: UUID,
    val locator: String?,
    val sessionBearer: String?,
    /** The raw `X-Page-Context` value. */
    val pageProof: String?,
    val origin: String?,
) {
    override fun toString(): String = "BrowserSessionProofs(client=$clientId, origin=$origin)"
}

/** Which proofs a call must present (#1239 §A.2, step 4). */
enum class BrowserProofProfile {
    /** `GET /session`: the cookie and the exact origin; nothing else exists yet. */
    BOOTSTRAP,

    /** Every other session call: the cookie, the origin, the live bearer and the current page proof. */
    FULL,
}

sealed interface BrowserSessionVerdict {
    data class Active(
        val session: VerifiedBusinessSession,
    ) : BrowserSessionVerdict

    /** The browser is known; the session has no selected authority. */
    data class Restricted(
        val session: VerifiedBusinessSession,
    ) : BrowserSessionVerdict

    /** No live session for these proofs; the caller answers 401 without the [reason]. */
    data class Denied(
        val reason: String,
    ) : BrowserSessionVerdict

    /** The browser's page or bearer belongs to an earlier context of a live session. */
    data class Conflict(
        val reason: String,
    ) : BrowserSessionVerdict

    data class Impaired(
        val reason: String,
    ) : BrowserSessionVerdict
}

/** Verifies a browser session on primary, every time. It never extends the idle time (#1294 records qualifying use). */
fun interface BrowserSessionVerifier {
    fun verify(
        proofs: BrowserSessionProofs,
        profile: BrowserProofProfile,
    ): BrowserSessionVerdict
}

/** A `dp-business+jwt` as handed to its client, once. [toString] never shows it. */
class IssuedResourceGrant(
    val grantId: UUID,
    val accessToken: String,
    val scope: BusinessScope,
    val expiresAt: Instant,
    val expiresInSeconds: Long,
) {
    override fun toString(): String = "IssuedResourceGrant(grantId=$grantId, expiresAt=$expiresAt)"
}

sealed interface ResourceGrantOutcome {
    data class Active(
        val grant: IssuedResourceGrant,
    ) : ResourceGrantOutcome

    /** The session is live but nothing is selected, so there is nothing to issue a grant for. */
    data class Restricted(
        val state: BusinessSessionState,
    ) : ResourceGrantOutcome

    data class Denied(
        val reason: String,
    ) : ResourceGrantOutcome

    /** The session moved on since it was verified. */
    data class Conflict(
        val reason: String,
    ) : ResourceGrantOutcome

    data class Impaired(
        val reason: String,
    ) : ResourceGrantOutcome
}

/** Issues one resource grant from a verified session (#1239 §A.2, for #1294). Every fact is read again before the commit. */
fun interface ResourceGrantIssuer {
    fun issue(session: VerifiedBusinessSession): ResourceGrantOutcome
}

/** Which resource bearer a route expects. The two kinds never stand in for each other. */
enum class BusinessBearerMode {
    /** A person's or a service's own resource token. */
    ORDINARY,

    /** A token a reviewed backend got for one confirmed operation. */
    DELEGATED,
}

/**
 * A stored Business grant whose whole lineage held on primary at [verifiedAt]. [fenceTargets] are the fences of that
 * lineage: closing any of them ends this authority.
 */
@Suppress("LongParameterList") // one verified lineage, read whole
class VerifiedBusinessGrant(
    val reference: OauthGrantReference,
    /** The application the person signed in to, or the service itself; a delegated grant names its backend in [delegation]. */
    val clientId: UUID,
    val audience: String,
    val subjectPrincipalId: UUID,
    val subjectKind: BusinessPrincipalKind,
    val actorPrincipalId: UUID?,
    val selection: BusinessSelection,
    /** Null exactly for a service. */
    val session: BusinessGrantSession?,
    val lineage: BusinessSignInLineage?,
    val delegation: BusinessDelegationPin?,
    val fenceTargets: Set<FenceTarget>,
    val expiresAt: Instant,
    val verifiedAt: Instant,
) {
    init {
        val service = subjectKind == BusinessPrincipalKind.SERVICE
        require(reference.side == RegistrySide.BUSINESS) { "A Business grant is stored on the Business side" }
        require(service == (session == null) && service == (lineage == null)) { "A person's grant has a sign-in, a service's has none" }
        require(actorPrincipalId == null || (!service && delegation == null)) { "Only a person's own session acts" }
        require(fenceTargets.isNotEmpty()) { "A verified grant links fences" }
    }
}

data class BusinessGrantSession(
    val sid: UUID,
    val sessionRevision: Long,
    val contextRevision: Long,
)

/** The one confirmed operation a delegated grant is confined to, and the backend that holds it. */
data class BusinessDelegationPin(
    /** The person's confirmation, which outlives any one token. */
    val authorizationId: UUID,
    val delegationClientId: UUID,
    val operationGrantId: UUID,
    val generation: Long,
    val operation: DelegatedOperation,
)

/** One reviewed operation tuple; every part must match exactly. */
data class DelegatedOperation(
    val operationId: String,
    val version: Int,
    val channel: String,
    val action: String,
    val resourceId: String,
)

sealed interface BusinessGrantVerdict {
    data class Active(
        val grant: VerifiedBusinessGrant,
    ) : BusinessGrantVerdict

    /** The credential lives but its session has no selected authority any more. */
    data class Restricted(
        val state: BusinessSessionState,
    ) : BusinessGrantVerdict

    /** Not a live credential of this resource; the caller answers 401 without the [reason]. */
    data class Denied(
        val reason: String,
    ) : BusinessGrantVerdict

    /** The credential belongs to an earlier context of a live session. */
    data class Conflict(
        val reason: String,
    ) : BusinessGrantVerdict

    data class Impaired(
        val reason: String,
    ) : BusinessGrantVerdict
}

/**
 * Verifies one Business resource bearer on primary, every time: at admission and again before each disclosure (#1239
 * §A.3). It keeps no answer of an earlier call. What the bearer may do there is #1295's decision, never this one.
 */
fun interface GrantVerifier {
    fun verify(
        bearer: String,
        audience: String,
        mode: BusinessBearerMode,
    ): BusinessGrantVerdict
}
