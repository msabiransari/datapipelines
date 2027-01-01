package co.datapipelines.auth.oauth

import java.time.Instant
import java.util.UUID

/** One provider a person may pick. Only its id and label leave the server. */
data class SignInProvider(
    val providerId: UUID,
    val label: String,
)

/** The answer of the provider list. */
sealed interface ProvidersOutcome {
    /** [origin] is the client's registered browser origin, or null for a native client. */
    data class Listed(
        val origin: String?,
        val providers: List<SignInProvider>,
    ) : ProvidersOutcome

    data object Refused : ProvidersOutcome

    data object Unavailable : ProvidersOutcome
}

/** A provider's return to the Business callback. Nothing in it is trusted before its attempt and browser are found. */
class BusinessCallback(
    val registrationId: String,
    val state: String,
    /** Null when the provider reports an error or the person cancelled. */
    val code: String?,
    /** The RFC 9207 `iss` of the answer, when the provider sends one. */
    val issuer: String?,
    /** The locator of the Business attempt cookie. */
    val locator: String?,
) {
    override fun toString(): String = "BusinessCallback(registrationId=$registrationId)"
}

/** What a browser presents at `POST /api/business/v1/open`. */
class BusinessOpenRequest(
    val openingGrant: String,
    val origin: String,
    /** The session cookies this browser holds, by the client each one names. */
    val sessionLocators: Map<UUID, String>,
    val attemptLocator: String?,
) {
    override fun toString(): String = "BusinessOpenRequest(origin=$origin)"
}

/** The selection of an active session as the open answer shows it. */
data class OpenedSelection(
    val principalId: UUID,
    val assignmentId: UUID,
    val role: String,
    val scope: String,
    val tenantId: UUID?,
)

/** The answer of the open route. */
sealed interface BusinessOpenOutcome {
    @Suppress("LongParameterList") // the closed answer, field by field
    class Opened(
        val clientId: UUID,
        val state: String,
        val contextRevision: Long,
        val locator: String,
        val sessionBearer: String,
        val pageProof: String,
        val bearerExpiresAt: Instant,
        /** The absolute end of the session, which the cookie never outlives. */
        val sessionExpiresAt: Instant,
        val selected: OpenedSelection?,
    ) : BusinessOpenOutcome {
        override fun toString(): String = "Opened(client=$clientId, state=$state)"
    }

    data object Refused : BusinessOpenOutcome

    /** An earlier session is not settled. [statusUrl] and [statusProof] are present only for its own original browser. */
    class Conflict(
        val statusUrl: String?,
        val statusProof: String?,
    ) : BusinessOpenOutcome {
        override fun toString(): String = "Conflict(fallback=${statusUrl != null})"
    }

    data object Unavailable : BusinessOpenOutcome
}

/** Whether some live browser application is registered at an origin. */
enum class OriginStanding { REGISTERED, UNKNOWN, UNAVAILABLE }

/** The Business routes a person's sign-in needs beside the shared issuer; mounted only where Business is enabled (#1239 §A.2). */
interface BusinessSignInBackend {
    fun providers(
        clientId: UUID,
        resource: String,
    ): ProvidersOutcome

    fun callback(callback: BusinessCallback): AuthorizeOutcome

    /** Who pays for an opening: the client the credential is bound to. An invented credential names nobody. */
    fun openingClient(openingGrant: String): ClientBudget

    /** Answers a browser's preflight, which names an origin and no client. */
    fun origin(origin: String): OriginStanding

    fun open(request: BusinessOpenRequest): BusinessOpenOutcome
}
