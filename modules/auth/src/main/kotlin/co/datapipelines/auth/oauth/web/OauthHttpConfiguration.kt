package co.datapipelines.auth.oauth.web

import co.datapipelines.auth.AuthAdmissionLimiter
import co.datapipelines.auth.AuthFilters
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.ClientAddressResolver
import co.datapipelines.auth.SecurityHeaders
import co.datapipelines.auth.oauth.IssuerEndpoints
import co.datapipelines.auth.oauth.IssuerSigningKeys
import co.datapipelines.auth.oauth.SystemOauthBackend
import jakarta.servlet.Filter
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.access.intercept.AuthorizationFilter
import org.springframework.security.web.authentication.logout.LogoutFilter
import org.springframework.security.web.csrf.CsrfFilter
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter.ReferrerPolicy
import org.springframework.security.web.header.writers.StaticHeadersWriter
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
) {
    @Bean
    fun issuerEndpoints(): IssuerEndpoints =
        IssuerEndpoints(requireNotNull(authProperties.baseUrl) { "The issuer needs datapipelines.auth.base-url" })

    @Bean
    fun oauthBudgets(
        limiter: AuthAdmissionLimiter,
        addresses: ClientAddressResolver,
    ): OauthBudgets = OauthBudgets(limiter, authProperties.oauth, addresses::clientAddressOf)

    /** `GET /oauth2/authorize`: the one protocol route that reads the management session, and only to know who is signed in. */
    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE + AUTHORIZE_ORDER)
    fun oauthAuthorizeChain(
        http: HttpSecurity,
        filters: AuthFilters,
        endpoints: IssuerEndpoints,
        backend: SystemOauthBackend,
        budgets: OauthBudgets,
    ): SecurityFilterChain {
        val answers = OauthAnswers(endpoints.issuer)
        common(http, endpoints, budgets)
            .securityMatcher(OauthRoute.AUTHORIZE)
            .addFilterBefore(filters.jwt, LogoutFilter::class.java)
            .addFilterBefore(OauthEndpoints(backend, budgets, answers).authorize(), AuthorizationFilter::class.java)
        return http.build()
    }

    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE + PROTOCOL_ORDER)
    fun oauthProtocolChain(
        http: HttpSecurity,
        endpoints: IssuerEndpoints,
        backend: SystemOauthBackend,
        budgets: OauthBudgets,
        @Qualifier(SYSTEM_KEYS) keys: IssuerSigningKeys,
    ): SecurityFilterChain {
        val protocol = OauthEndpoints(backend, budgets, OauthAnswers(endpoints.issuer))
        val discovery = OauthDiscovery(endpoints)
        common(http, endpoints, budgets)
            .securityMatcher(OrRequestMatcher(OauthRoute.entries - OauthRoute.AUTHORIZE))
            .csrf { it.ignoringRequestMatchers(OauthRoute.TOKEN, OauthRoute.REVOKE) }
        listOf(protocol.token(), protocol.revoke(), discovery.issuer(), discovery.systemResource(), discovery.systemKeys(keys))
            .forEach { endpoint: Filter -> http.addFilterBefore(endpoint, AuthorizationFilter::class.java) }
        return http.build()
    }

    /** No session, no saved request, no anonymous caller and no handler behind the endpoint filters. */
    private fun common(
        http: HttpSecurity,
        endpoints: IssuerEndpoints,
        budgets: OauthBudgets,
    ): HttpSecurity =
        http
            .sessionManagement { it.sessionCreationPolicy(SessionCreationPolicy.STATELESS) }
            .requestCache { it.disable() }
            .logout { it.disable() }
            .headers { headers ->
                headers.referrerPolicy { it.policy(ReferrerPolicy.NO_REFERRER) }
                headers.permissionsPolicyHeader { it.policy(SecurityHeaders.PERMISSIONS_POLICY) }
                headers.httpStrictTransportSecurity { it.disable() }
                headers.addHeaderWriter(StaticHeadersWriter(SecurityHeaders.CSP_HEADER, PROTOCOL_CSP))
            }.authorizeHttpRequests { it.anyRequest().denyAll() }
            .addFilterBefore(
                OauthProtocolFilter(OauthDiscovery(endpoints).context(), budgets, OauthAnswers(endpoints.issuer)),
                CsrfFilter::class.java,
            )

    companion object {
        const val SYSTEM_KEYS = "systemIssuerSigningKeys"
        private const val AUTHORIZE_ORDER = 10
        private const val PROTOCOL_ORDER = 20

        /** An answer of the protocol loads nothing, frames nowhere and posts nowhere. */
        const val PROTOCOL_CSP = "default-src 'none'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'"
    }
}
