package co.datapipelines.application.oauth

import co.datapipelines.auth.OauthSystemClientRow
import co.datapipelines.auth.oauth.AuthorizeOutcome
import co.datapipelines.auth.oauth.AuthorizeRequest
import co.datapipelines.auth.oauth.ClientBudget
import co.datapipelines.auth.oauth.ClientCharge
import co.datapipelines.auth.oauth.ClientEndpoint
import co.datapipelines.auth.oauth.ManagementSessionReader
import co.datapipelines.auth.oauth.OauthBackend
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.RevokeOutcome
import co.datapipelines.auth.oauth.RevokeRequest
import co.datapipelines.auth.oauth.TokenOutcome
import co.datapipelines.auth.oauth.TokenRequest
import java.util.UUID

/** The System issuer behind the protocol routes: the three flows over one set of [SystemOauthParts]. */
internal class SystemOauthRuntime(
    private val parts: SystemOauthParts,
) : OauthBackend {
    private val interactive = SystemInteractiveClients(parts.clients)
    private val authorization = SystemAuthorizationFlow(parts, interactive)
    private val ending = OauthFamilyEnd(parts.transactions, parts.families, parts::closer)
    private val mint = SystemMint(parts)
    private val codes = SystemCodeExchange(parts, interactive, mint, SystemOrigins(parts), ending)
    private val services = SystemServiceExchange(parts, mint)
    private val standing = SystemDelegationStanding(parts)
    private val pickups = SystemPickupFlow(parts, interactive, standing)
    private val redemptions = SystemPickupRedemption(parts, interactive, mint, standing)
    private val exchanges = SystemTokenExchange(parts, mint, standing)
    private val revocation = OauthRevocationFlow(parts.transactions, parts.revocable, ending)

    override fun clientBudget(
        clientId: UUID?,
        assertion: String?,
        endpoint: ClientEndpoint,
    ): ClientBudget {
        val payer = parts.transactions.read { Payer(if (assertion == null) registered(clientId) else proved(assertion, endpoint)) }
        return when (payer) {
            is Step.Done -> payer.value.client?.let { ClientBudget.Registered(it.id, it.origin) } ?: ClientBudget.Unknown
            is Step.Refused -> ClientBudget.Unknown
            is Step.Unavailable -> ClientBudget.Unavailable
        }
    }

    private class Payer(
        val client: OauthSystemClientRow?,
    )

    private fun registered(clientId: UUID?): OauthSystemClientRow? = clientId?.let(parts.clients::find)?.takeIf { it.kind in PUBLIC_KINDS }

    private fun proved(
        assertion: String,
        endpoint: ClientEndpoint,
    ): OauthSystemClientRow? {
        val audience =
            when (endpoint) {
                ClientEndpoint.TOKEN -> parts.endpoints.token
                ClientEndpoint.REVOKE -> parts.endpoints.revoke
            }
        return parts.confidentialClient(assertion, audience)?.let { parts.clients.find(it.clientId) }
    }

    override fun authorize(
        request: AuthorizeRequest,
        session: ManagementSessionReader,
    ): AuthorizeOutcome = request.pickup?.let { pickups.authorize(request, it, session) } ?: authorization.authorize(request, session)

    override fun resume(
        locator: String?,
        session: ManagementSessionReader,
    ): AuthorizeOutcome = authorization.resume(locator, session)

    override fun token(
        request: TokenRequest,
        correlationId: String,
    ): TokenOutcome {
        val step =
            when (request) {
                is TokenRequest.Code -> codes.exchange(request, correlationId)
                is TokenRequest.ClientCredentials -> services.exchange(request)
                is TokenRequest.Pickup -> redemptions.redeem(request)
                is TokenRequest.Exchange -> exchanges.exchange(request)
            }
        return when (step) {
            is Step.Done -> {
                step.value
            }

            is Step.Unavailable -> {
                TokenOutcome.Refused(OauthError.TEMPORARILY_UNAVAILABLE)
            }

            is Step.Refused -> {
                SystemOauthParts.noteRefusal("token", step.error, step.reason)
                TokenOutcome.Refused(step.error)
            }
        }
    }

    override fun revoke(
        request: RevokeRequest,
        charge: ClientCharge,
        correlationId: String,
    ): RevokeOutcome = revocation.revoke(request, charge, correlationId)

    private companion object {
        val PUBLIC_KINDS = setOf("browser", "native")
    }
}
