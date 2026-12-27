package co.datapipelines.auth.oauth.web

import co.datapipelines.auth.AuthErrorWriter
import co.datapipelines.auth.oauth.AttemptCookie
import co.datapipelines.auth.oauth.AuthorizeOutcome
import co.datapipelines.auth.oauth.AuthorizeRequest
import co.datapipelines.auth.oauth.ClientBudget
import co.datapipelines.auth.oauth.ClientCharge
import co.datapipelines.auth.oauth.ClientEndpoint
import co.datapipelines.auth.oauth.ManagementSession
import co.datapipelines.auth.oauth.ManagementSessionReader
import co.datapipelines.auth.oauth.OauthBackend
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.OauthPaths
import co.datapipelines.auth.oauth.RevokeOutcome
import co.datapipelines.auth.oauth.RevokeRequest
import co.datapipelines.auth.oauth.TokenOutcome
import co.datapipelines.auth.oauth.TokenRequest
import jakarta.servlet.Filter
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.MDC
import org.springframework.security.authentication.AbstractAuthenticationToken
import org.springframework.security.authentication.AuthenticationManager
import org.springframework.security.core.authority.AuthorityUtils
import org.springframework.security.oauth2.core.AuthorizationGrantType
import org.springframework.security.oauth2.core.OAuth2AccessToken
import org.springframework.security.oauth2.core.OAuth2AuthenticationException
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2AccessTokenAuthenticationToken
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient
import org.springframework.security.oauth2.server.authorization.web.OAuth2AuthorizationEndpointFilter
import org.springframework.security.oauth2.server.authorization.web.OAuth2TokenEndpointFilter
import org.springframework.security.oauth2.server.authorization.web.OAuth2TokenRevocationEndpointFilter
import org.springframework.security.oauth2.server.authorization.web.authentication.OAuth2AccessTokenResponseAuthenticationSuccessHandler
import org.springframework.security.web.authentication.AuthenticationFailureHandler
import java.time.Instant
import java.util.UUID

/** One protocol request or its answer on its way through the library's endpoint filters. It grants nothing by itself. */
internal class OauthExchange<out T>(
    val request: HttpServletRequest,
    val value: T,
) : AbstractAuthenticationToken(AuthorityUtils.NO_AUTHORITIES) {
    init {
        isAuthenticated = true
    }

    override fun getCredentials(): Any? = null

    override fun getPrincipal(): Any = "oauth-protocol"

    override fun toString(): String = "OauthExchange"

    override fun equals(other: Any?): Boolean = this === other

    override fun hashCode(): Int = System.identityHashCode(this)
}

/** The library's answer types name a registration. This one only labels the answer; no decision reads it. */
private fun label(id: String): RegisteredClient =
    RegisteredClient
        .withId(id)
        .clientId(id)
        .authorizationGrantType(AuthorizationGrantType.CLIENT_CREDENTIALS)
        .build()

/** A subject token on its way through the library's token endpoint, which insists on its own answer type. */
private class SubjectAnswer(
    exchange: OauthExchange<*>,
    val outcome: TokenOutcome.Subject,
) : OAuth2AccessTokenAuthenticationToken(
        label("system-delegation"),
        exchange,
        OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, outcome.subjectToken, null, outcome.expiresAt),
    ) {
    override fun equals(other: Any?): Boolean = this === other

    override fun hashCode(): Int = System.identityHashCode(this)
}

/**
 * The library's authorize, token and revocation endpoints over [backend] (#1239 §A.1, §A.2, §A.4). The library owns the HTTP
 * mechanics; the closed forms, the budgets, every decision and the shape of each answer are this issuer's.
 */
class OauthEndpoints(
    private val backend: OauthBackend,
    private val budgets: OauthBudgets,
    private val answers: OauthAnswers,
) {
    /** The bare return of a completed login has no request of its own. */
    private class Asked(
        val request: AuthorizeRequest?,
    )

    private class Answered(
        val outcome: AuthorizeOutcome,
        val resumed: Boolean,
    )

    /** [judge] reads the management session of a request; it is only handed on, and the System side decides when to use it. */
    fun authorize(judge: (HttpServletRequest, HttpServletResponse) -> ManagementSession): Filter {
        val endpoint = authorizeEndpoint()
        return Filter { request, response, chain ->
            val reader = ManagementSessionReader { judge(request as HttpServletRequest, response as HttpServletResponse) }
            request.setAttribute(SESSION, reader)
            endpoint.doFilter(request, response, chain)
        }
    }

    private fun authorizeEndpoint(): Filter =
        OAuth2AuthorizationEndpointFilter(
            AuthenticationManager { asked ->
                val exchange = asked.asExchange()
                val request = (exchange.value as Asked).request
                OauthExchange(exchange.request, Answered(decide(exchange.request, request), request == null))
            },
            OauthPaths.AUTHORIZE,
        ).apply {
            setAuthenticationConverter { OauthExchange(it, Asked(OauthForms.authorize(it))) }
            setAuthenticationSuccessHandler { request, response, answer ->
                val answered = answer.asExchange().value as Answered
                answers.authorize(request, response, answered.outcome, answered.resumed)
            }
            setAuthenticationFailureHandler(failure())
        }

    private fun decide(
        http: HttpServletRequest,
        request: AuthorizeRequest?,
    ): AuthorizeOutcome {
        val session = http.getAttribute(SESSION) as ManagementSessionReader
        return if (request == null) backend.resume(AttemptCookie.read(http), session) else backend.authorize(request, session)
    }

    fun token(): Filter =
        OAuth2TokenEndpointFilter(
            AuthenticationManager { asked ->
                val exchange = asked.asExchange()
                val request = exchange.value as TokenRequest
                charge(exchange.request, request)
                when (val outcome = backend.token(request, correlationId())) {
                    is TokenOutcome.Refused -> throw OauthRefusal(outcome.error)
                    is TokenOutcome.Issued -> issued(exchange, outcome)
                    is TokenOutcome.Subject -> SubjectAnswer(exchange, outcome)
                }
            },
            OauthPaths.TOKEN,
        ).apply {
            setAuthenticationConverter { OauthExchange(it, OauthForms.token(it)) }
            val written = OAuth2AccessTokenResponseAuthenticationSuccessHandler()
            setAuthenticationSuccessHandler { request, response, answer ->
                OauthBrowserOrigin.write(request, response)
                if (answer is SubjectAnswer) {
                    answers.subject(response, answer.outcome)
                } else {
                    written.onAuthenticationSuccess(request, response, answer)
                }
            }
            setAuthenticationFailureHandler(failure())
        }

    private fun charge(
        http: HttpServletRequest,
        request: TokenRequest,
    ) {
        val payer =
            when (request) {
                is TokenRequest.Code -> backend.clientBudget(request.clientId, null, ClientEndpoint.TOKEN)
                is TokenRequest.Pickup -> backend.clientBudget(request.clientId, null, ClientEndpoint.TOKEN)
                is TokenRequest.Exchange -> backend.clientBudget(request.clientId, request.assertion, ClientEndpoint.TOKEN)
                is TokenRequest.ClientCredentials -> backend.clientBudget(request.clientId, request.assertion, ClientEndpoint.TOKEN)
            }
        when (payer) {
            is ClientBudget.Registered -> named(http, payer)
            ClientBudget.Unknown -> budgets.chargeAddress(http)
            ClientBudget.Unavailable -> refuseRequest(OauthError.TEMPORARILY_UNAVAILABLE)
        }
    }

    private fun named(
        http: HttpServletRequest,
        payer: ClientBudget.Registered,
    ) {
        OauthBrowserOrigin.remember(http, payer)
        budgets.chargeClient(http, payer.clientId)
    }

    private fun issued(
        exchange: OauthExchange<*>,
        outcome: TokenOutcome.Issued,
    ): OAuth2AccessTokenAuthenticationToken {
        val now = Instant.now()
        val end = now.plusSeconds(outcome.expiresInSeconds)
        val token = OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, outcome.accessToken, now, end, setOf(outcome.scope))
        val extra: Map<String, Any> = if (outcome.exchanged) mapOf(ISSUED_TYPE to OauthForms.ACCESS_TOKEN_TYPE) else emptyMap()
        return OAuth2AccessTokenAuthenticationToken(label(outcome.clientId.toString()), exchange, token, null, extra)
    }

    fun revoke(): Filter =
        OAuth2TokenRevocationEndpointFilter(
            AuthenticationManager { asked ->
                val exchange = asked.asExchange()
                val request = exchange.value as RevokeRequest
                nameRevoker(exchange.request, request)
                val charge = ClientCharge { client -> budgets.askClient(exchange.request, client) }
                when (val outcome = backend.revoke(request, charge, correlationId())) {
                    is RevokeOutcome.Refused -> throw OauthRefusal(outcome.error, outcome.retryAfterSeconds)
                    RevokeOutcome.Done -> exchange
                }
            },
            OauthPaths.REVOKE,
        ).apply {
            setAuthenticationConverter { OauthExchange(it, OauthForms.revoke(it)) }
            setAuthenticationSuccessHandler { request, response, _ ->
                OauthBrowserOrigin.write(request, response)
                answers.empty(response)
            }
            setAuthenticationFailureHandler(failure())
        }

    /**
     * The address already paid at the door. A client the store knows may read the answer from its registered origin only; its
     * own allowance is charged later, by the side that finds something of the client's to end.
     */
    private fun nameRevoker(
        http: HttpServletRequest,
        request: RevokeRequest,
    ) {
        val payer = backend.clientBudget(request.clientId, request.assertion, ClientEndpoint.REVOKE)
        if (payer is ClientBudget.Unavailable) refuseRequest(OauthError.TEMPORARILY_UNAVAILABLE)
        if (payer !is ClientBudget.Registered) return
        OauthBrowserOrigin.remember(http, payer)
        val origin = OauthForms.originOf(http)
        if (origin != null && origin != payer.origin) refuseRequest()
    }

    private fun failure() =
        AuthenticationFailureHandler { request, response, failure ->
            val refusal =
                try {
                    budgets.chargeUnnamed(request)
                    refusalOf(failure)
                } catch (e: OauthRefusal) {
                    e
                }
            OauthBrowserOrigin.write(request, response)
            answers.error(response, refusal.error, refusal.retryAfterSeconds)
        }

    /** The library raises its own errors for a missing or repeated `grant_type`; every other error is already ours. */
    private fun refusalOf(failure: Exception): OauthRefusal =
        failure as? OauthRefusal
            ?: (failure as? OAuth2AuthenticationException)
                ?.let { known -> OauthError.entries.firstOrNull { it.code == known.error.errorCode } }
                ?.let(::OauthRefusal)
            ?: OauthRefusal(OauthError.INVALID_REQUEST)

    private fun Any.asExchange(): OauthExchange<*> = this as OauthExchange<*>

    private fun correlationId(): String = MDC.get(MDC_CORRELATION)?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()

    private companion object {
        /** The request attribute that carries the reader of this request's management session. */
        const val SESSION = "co.datapipelines.auth.oauth.session"
        const val ISSUED_TYPE = "issued_token_type"
        const val MDC_CORRELATION = AuthErrorWriter.MDC_KEY
    }
}
