package co.datapipelines.auth.oauth.web

import co.datapipelines.auth.AuthErrorWriter
import co.datapipelines.auth.business.BusinessProperties
import co.datapipelines.auth.oauth.BusinessSignInBackend
import co.datapipelines.auth.oauth.IssuerEndpoints
import co.datapipelines.auth.oauth.IssuerSigningKeys
import co.datapipelines.auth.oauth.OauthPaths
import co.datapipelines.auth.oauth.OauthSide
import com.fasterxml.jackson.databind.ObjectMapper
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
 * The Business chain of the issuer (#1239 Security, auth.md §8.6.1), present only while both the issuer and Business are
 * enabled. It matches nothing but the exact rows of [BusinessRoute]; without either switch none of it exists.
 *
 * ## CSRF
 * Opening a session is the only exemption. It is proved by a credential that works once and by the exact registered origin,
 * and the cookies it reads can only end or replace a session of the same browser, never authorize anything.
 */
@Configuration
@ConditionalOnProperty(name = ["datapipelines.auth.oauth.enabled", BusinessProperties.ENABLED_KEY], havingValue = "true")
class BusinessOauthHttpConfiguration {
    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE + BUSINESS_ORDER)
    @Suppress("LongParameterList") // the assembly: every parameter is one collaborator of the chain
    fun oauthBusinessChain(
        http: HttpSecurity,
        endpoints: IssuerEndpoints,
        backend: BusinessSignInBackend,
        budgets: OauthBudgets,
        @Qualifier(BUSINESS_KEYS) keys: IssuerSigningKeys,
        errors: AuthErrorWriter,
        mapper: ObjectMapper,
    ): SecurityFilterChain {
        val answers = BusinessRouteAnswers(errors, mapper)
        val discovery = OauthDiscovery(endpoints, OauthSide.entries.toSet())
        http
            .protocolChain(BusinessProtocolFilter(discovery.context(), budgets, answers))
            .securityMatcher(OrRequestMatcher(BusinessRoute.entries))
            .csrf { it.ignoringRequestMatchers(BusinessRoute.OPEN) }
        listOf(
            BusinessEndpoints(backend, budgets, answers, OauthAnswers(endpoints.issuer), mapper),
            discovery.businessResource(),
            discovery.keys(OauthPaths.BUSINESS_KEYS, keys),
        ).forEach { endpoint: Filter -> http.addFilterBefore(endpoint, AuthorizationFilter::class.java) }
        return http.build()
    }

    companion object {
        const val BUSINESS_KEYS = "businessIssuerSigningKeys"
        private const val BUSINESS_ORDER = 30
        private const val ISSUER_ENABLED_KEY = "datapipelines.auth.oauth.enabled"

        /** Whether this chain exists, for what has to know it without holding one of its beans. */
        fun isMounted(environment: Environment): Boolean =
            listOf(ISSUER_ENABLED_KEY, BusinessProperties.ENABLED_KEY).all { environment.getProperty(it, Boolean::class.java, false) }
    }
}
