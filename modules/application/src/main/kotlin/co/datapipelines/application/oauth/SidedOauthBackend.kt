package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.AuthorizeOutcome
import co.datapipelines.auth.oauth.AuthorizeRequest
import co.datapipelines.auth.oauth.ClientBudget
import co.datapipelines.auth.oauth.ClientCharge
import co.datapipelines.auth.oauth.ClientEndpoint
import co.datapipelines.auth.oauth.ManagementSessionReader
import co.datapipelines.auth.oauth.OauthBackend
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.OauthSideBackend
import co.datapipelines.auth.oauth.RevokeOutcome
import co.datapipelines.auth.oauth.RevokeRequest
import co.datapipelines.auth.oauth.TokenOutcome
import co.datapipelines.auth.oauth.TokenRequest
import java.util.UUID

/** The Business half of the issuer. A management session means nothing to it, so it is never given one to read. */
internal interface BusinessOauthBackend : OauthSideBackend {
    fun authorize(request: AuthorizeRequest): AuthorizeOutcome
}

/**
 * One issuer over two sides that never read each other (#1239 §A.1). Exactly the System resource belongs to System; a request
 * for any other resource is Business's to verify against its own registry. A revocation names no resource and goes to the
 * side that knows the client.
 */
internal class SidedOauthBackend(
    private val system: OauthBackend,
    private val business: BusinessOauthBackend,
    private val systemResource: String,
) : OauthBackend {
    override fun clientBudget(
        clientId: UUID?,
        assertion: String?,
        endpoint: ClientEndpoint,
    ): ClientBudget =
        when (val payer = system.clientBudget(clientId, assertion, endpoint)) {
            ClientBudget.Unknown -> business.clientBudget(clientId, assertion, endpoint)
            is ClientBudget.Registered, ClientBudget.Unavailable -> payer
        }

    override fun authorize(
        request: AuthorizeRequest,
        session: ManagementSessionReader,
    ): AuthorizeOutcome = if (request.resource == systemResource) system.authorize(request, session) else business.authorize(request)

    override fun resume(
        locator: String?,
        session: ManagementSessionReader,
    ): AuthorizeOutcome = system.resume(locator, session)

    override fun token(
        request: TokenRequest,
        correlationId: String,
    ): TokenOutcome = sideOf(request.resource).token(request, correlationId)

    override fun revoke(
        request: RevokeRequest,
        charge: ClientCharge,
        correlationId: String,
    ): RevokeOutcome {
        val known = { side: OauthSideBackend -> side.clientBudget(request.clientId, request.assertion, ClientEndpoint.REVOKE) }
        return when (known(system)) {
            is ClientBudget.Registered -> {
                system.revoke(request, charge, correlationId)
            }

            ClientBudget.Unavailable -> {
                RevokeOutcome.Refused(OauthError.TEMPORARILY_UNAVAILABLE)
            }

            ClientBudget.Unknown -> {
                business.revoke(request, charge, correlationId)
            }
        }
    }

    private fun sideOf(resource: String): OauthSideBackend = if (resource == systemResource) system else business
}
