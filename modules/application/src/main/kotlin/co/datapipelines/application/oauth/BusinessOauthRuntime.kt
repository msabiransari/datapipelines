package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.AuthorizeOutcome
import co.datapipelines.auth.oauth.AuthorizeRequest
import co.datapipelines.auth.oauth.BusinessClientProfile
import co.datapipelines.auth.oauth.ClientBudget
import co.datapipelines.auth.oauth.ClientEndpoint
import co.datapipelines.auth.oauth.OauthBackend
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.PresentedSignIn
import co.datapipelines.auth.oauth.RevokeOutcome
import co.datapipelines.auth.oauth.RevokeRequest
import co.datapipelines.auth.oauth.TokenOutcome
import co.datapipelines.auth.oauth.TokenRequest
import java.util.UUID

/** The Business issuer behind the protocol routes, over one set of [BusinessOauthParts]. */
internal class BusinessOauthRuntime(
    private val parts: BusinessOauthParts,
    people: BusinessPeople,
    selections: BusinessSelections,
    native: BusinessNativeGrant,
) : OauthBackend {
    private val ending = OauthFamilyEnd(parts.transactions, parts.families, parts::closer)
    private val mint = BusinessMint(parts)
    private val services = BusinessServiceExchange(parts, mint)
    private val authorization = BusinessAuthorizationFlow(parts)
    private val codes = BusinessCodeExchange(parts, people, selections, native, ending)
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
        val client: BusinessClientProfile?,
    )

    private fun registered(clientId: UUID?): BusinessClientProfile? =
        clientId?.let(parts.credentials::findClient)?.takeIf { it.kind != CONFIDENTIAL }

    private fun proved(
        assertion: String,
        endpoint: ClientEndpoint,
    ): BusinessClientProfile? {
        val audience =
            when (endpoint) {
                ClientEndpoint.TOKEN -> parts.endpoints.token
                ClientEndpoint.REVOKE -> parts.endpoints.revoke
            }
        return parts.assertions.verify(assertion, audience, parts.grants.primaryNow())?.let { parts.credentials.findClient(it.clientId) }
    }

    /** A management session means nothing to a Business application; the person signs in at the application's own provider. */
    override fun authorize(
        request: AuthorizeRequest,
        signIn: PresentedSignIn?,
    ): AuthorizeOutcome = authorization.authorize(request)

    /** Business never continues a management login. */
    override fun resume(
        locator: String?,
        signIn: PresentedSignIn?,
    ): AuthorizeOutcome = AuthorizeOutcome.NothingToResume

    override fun token(
        request: TokenRequest,
        correlationId: String,
    ): TokenOutcome {
        val step =
            when (request) {
                is TokenRequest.Code -> codes.exchange(request, correlationId)
                is TokenRequest.ClientCredentials -> services.exchange(request, correlationId)
            }
        return when (step) {
            is Step.Done -> {
                step.value
            }

            is Step.Unavailable -> {
                TokenOutcome.Refused(OauthError.TEMPORARILY_UNAVAILABLE)
            }

            is Step.Refused -> {
                SystemOauthParts.noteRefusal("business_token", step.error, step.reason)
                TokenOutcome.Refused(step.error)
            }
        }
    }

    override fun revoke(
        request: RevokeRequest,
        correlationId: String,
    ): RevokeOutcome = revocation.revoke(request, correlationId)

    private companion object {
        const val CONFIDENTIAL = "confidential"
    }
}
