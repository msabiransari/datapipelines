package co.datapipelines.auth.oauth.web

import co.datapipelines.auth.AuthAdmissionLimiter
import co.datapipelines.auth.AuthFilters
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.ClientAddressResolver
import co.datapipelines.auth.oauth.IssuerEndpoints
import co.datapipelines.auth.oauth.IssuerSigningKeys
import co.datapipelines.auth.oauth.OauthBackend
import co.datapipelines.auth.oauth.OauthPaths
import co.datapipelines.auth.oauth.OauthSide
import jakarta.servlet.Filter
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.core.env.Environment
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.access.intercept.AuthorizationFilter
import org.springframework.security.web.util.matcher.OrRequestMatcher

/**
 * The issuer's own security chains (#1239 Security, auth.md §8.6.1), present only while `datapipelines.auth.oauth.enabled` is
 * true. They stand ahead of the management chain and match nothing but the exact rows of [OauthRoute]; with the issuer off
 * none of them exists and the management chain answers as it always did. The protocol handlers are filters of these chains,
 * built here by hand: no controller and no component scan can mount one elsewhere.
 *
 * ## CSRF
 * The two form posts are the only exemptions. A cookie authenticates nothing on them, so there is no ambient credential for a
 * double-submit to protect: the client proves itself with its registration, its verifier or its signed assertion.
 */
@Configuration
@ConditionalOnProperty(name = ["datapipelines.auth.oauth.enabled"], havingValue = "true")
class OauthHttpConfiguration(
    private val authProperties: AuthProperties,
    environment: Environment,
) {
    /** Business appears in the public documents exactly when its own rows are mounted. */
    private val sides =
        setOfNotNull(OauthSide.SYSTEM, OauthSide.BUSINESS.takeIf { BusinessOauthHttpConfiguration.isMounted(environment) })

    @Bean
    fun issuerEndpoints(): IssuerEndpoints =
        IssuerEndpoints(requireNotNull(authProperties.baseUrl) { "The issuer needs datapipelines.auth.base-url" })

    @Bean
    fun oauthBudgets(
        limiter: AuthAdmissionLimiter,
        addresses: ClientAddressResolver,
    ): OauthBudgets = OauthBudgets(limiter, authProperties.oauth, addresses::clientAddressOf)

    /**
     * `GET /oauth2/authorize`: the one protocol route that may read the management session, and only to know who is signed in.
     * No filter of this chain reads it: the System side asks for it after it verified the client and the return.
     */
    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE + AUTHORIZE_ORDER)
    fun oauthAuthorizeChain(
        http: HttpSecurity,
        filters: AuthFilters,
        endpoints: IssuerEndpoints,
        backend: OauthBackend,
        budgets: OauthBudgets,
    ): SecurityFilterChain {
        val answers = OauthAnswers(endpoints.issuer)
        http
            .protocolChain(door(endpoints, OauthDiscovery(endpoints, sides), budgets))
            .securityMatcher(OauthRoute.AUTHORIZE)
            .addFilterBefore(OauthEndpoints(backend, budgets, answers).authorize(filters.jwt::judge), AuthorizationFilter::class.java)
        return http.build()
    }

    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE + PROTOCOL_ORDER)
    fun oauthProtocolChain(
        http: HttpSecurity,
        endpoints: IssuerEndpoints,
        backend: OauthBackend,
        budgets: OauthBudgets,
        @Qualifier(SYSTEM_KEYS) keys: IssuerSigningKeys,
    ): SecurityFilterChain {
        val protocol = OauthEndpoints(backend, budgets, OauthAnswers(endpoints.issuer))
        val discovery = OauthDiscovery(endpoints, sides)
        http
            .protocolChain(door(endpoints, discovery, budgets))
            .securityMatcher(OrRequestMatcher(OauthRoute.entries - OauthRoute.AUTHORIZE))
            .csrf { it.ignoringRequestMatchers(OauthRoute.TOKEN, OauthRoute.REVOKE) }
        val documents = listOf(discovery.issuer(), discovery.systemResource(), discovery.keys(OauthPaths.SYSTEM_KEYS, keys))
        (listOf(protocol.token(), protocol.revoke()) + documents)
            .forEach { endpoint: Filter -> http.addFilterBefore(endpoint, AuthorizationFilter::class.java) }
        return http.build()
    }

    private fun door(
        endpoints: IssuerEndpoints,
        discovery: OauthDiscovery,
        budgets: OauthBudgets,
    ) = OauthProtocolFilter(discovery.context(), budgets, OauthAnswers(endpoints.issuer))

    companion object {
        const val SYSTEM_KEYS = "systemIssuerSigningKeys"
        private const val AUTHORIZE_ORDER = 10
        private const val PROTOCOL_ORDER = 20

        /** An answer of the protocol loads nothing, frames nowhere and posts nowhere. */
        const val PROTOCOL_CSP = "default-src 'none'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'"
    }
}
