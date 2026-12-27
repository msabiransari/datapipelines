package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.AuthorizeOutcome
import co.datapipelines.auth.oauth.BusinessCallback
import co.datapipelines.auth.oauth.BusinessOpenOutcome
import co.datapipelines.auth.oauth.BusinessOpenRequest
import co.datapipelines.auth.oauth.BusinessSignInBackend
import co.datapipelines.auth.oauth.ClientBudget
import co.datapipelines.auth.oauth.OpaqueSecrets
import co.datapipelines.auth.oauth.OpenedSelection
import co.datapipelines.auth.oauth.OpeningGrantRow
import co.datapipelines.auth.oauth.OriginStanding
import co.datapipelines.auth.oauth.ProvidersOutcome
import co.datapipelines.auth.oauth.SignInProvider
import co.datapipelines.authorization.InteractiveClientResolution
import co.datapipelines.authorization.IssuedSessionCredentials
import co.datapipelines.authorization.SessionIssuer
import co.datapipelines.authorization.SessionOpenOutcome
import co.datapipelines.authorization.SessionOpenRequest
import co.datapipelines.authorization.SignInBindings
import co.datapipelines.authorization.VerifiedBusinessSession
import java.util.UUID

/** The Business sign-in routes over the flows; it only translates between the wire models and the ports. */
internal class BusinessSignInRuntime(
    private val parts: BusinessOauthParts,
    private val callbacks: BusinessCallbackFlow,
    private val sessions: SessionIssuer,
) : BusinessSignInBackend {
    /** Public configuration of a registered client. It stays readable while issuance is inactive and names no revision. */
    override fun providers(
        clientId: UUID,
        resource: String,
    ): ProvidersOutcome {
        val read = parts.transactions.read { listed(clientId, resource) }
        return when (read) {
            is Step.Done -> read.value
            is Step.Refused -> ProvidersOutcome.Refused
            is Step.Unavailable -> ProvidersOutcome.Unavailable
        }
    }

    private fun listed(
        clientId: UUID,
        resource: String,
    ): ProvidersOutcome {
        val client = parts.signIn.clients.read(clientId, resource)
        return when (val bindings = parts.signIn.clients.bindings(clientId, resource)) {
            is SignInBindings.Denied -> {
                ProvidersOutcome.Refused
            }

            is SignInBindings.Unavailable -> {
                ProvidersOutcome.Unavailable
            }

            is SignInBindings.Listed -> {
                ProvidersOutcome.Listed(
                    origin = (client as? InteractiveClientResolution.Resolved)?.client?.origin,
                    providers = bindings.bindings.map { SignInProvider(it.providerId, it.label) },
                )
            }
        }
    }

    override fun callback(callback: BusinessCallback): AuthorizeOutcome = callbacks.complete(callback)

    /** The client pays for an opening only while it is registered at the very origin the grant was made for. */
    override fun openingClient(openingGrant: String): ClientBudget {
        val bound =
            parts.transactions.read {
                val row =
                    parts.signIn.openings
                        .findByDigest(OpaqueSecrets.openingDigest(openingGrant))
                        ?.row
                BoundClient(row?.takeIf { parts.registrationRefusal(it, it.origin) == null })
            }
        return when (bound) {
            is Step.Done -> bound.value.row?.let { ClientBudget.Registered(it.clientId, it.origin) } ?: ClientBudget.Unknown
            is Step.Refused -> ClientBudget.Unknown
            is Step.Unavailable -> ClientBudget.Unavailable
        }
    }

    private class BoundClient(
        val row: OpeningGrantRow?,
    )

    override fun origin(origin: String): OriginStanding =
        when (val known = parts.transactions.read { parts.endpoints.sameSite(origin) && parts.credentials.hasBrowserAt(origin) }) {
            is Step.Done -> if (known.value) OriginStanding.REGISTERED else OriginStanding.UNKNOWN
            is Step.Refused -> OriginStanding.UNKNOWN
            is Step.Unavailable -> OriginStanding.UNAVAILABLE
        }

    override fun open(request: BusinessOpenRequest): BusinessOpenOutcome {
        val opening = SessionOpenRequest(request.openingGrant, request.origin, request.sessionLocators, request.attemptLocator)
        return when (val outcome = sessions.open(opening)) {
            is SessionOpenOutcome.Active -> opened(outcome.session, outcome.credentials)
            is SessionOpenOutcome.Restricted -> opened(outcome.session, outcome.credentials)
            is SessionOpenOutcome.Denied -> BusinessOpenOutcome.Refused
            is SessionOpenOutcome.Conflict -> BusinessOpenOutcome.Conflict(outcome.fallback?.statusUrl, outcome.fallback?.proof)
            is SessionOpenOutcome.Impaired -> BusinessOpenOutcome.Unavailable
        }
    }

    private fun opened(
        session: VerifiedBusinessSession,
        credentials: IssuedSessionCredentials,
    ) = BusinessOpenOutcome.Opened(
        clientId = session.clientId,
        state = session.state.wire,
        contextRevision = session.contextRevision,
        locator = credentials.locator,
        sessionBearer = credentials.sessionBearer,
        pageProof = credentials.pageProof,
        bearerExpiresAt = credentials.bearerExpiresAt,
        sessionExpiresAt = session.expiresAt,
        selected =
            session.selection?.let {
                OpenedSelection(it.principalId, it.assignmentId, it.roleCode, it.scope.kind.wire, it.scope.tenantId)
            },
    )
}
