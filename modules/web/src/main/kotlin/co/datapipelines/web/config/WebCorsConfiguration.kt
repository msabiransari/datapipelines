package co.datapipelines.web.config

import co.datapipelines.auth.ApiKeyCredential
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.SecurityConfig
import co.datapipelines.auth.oauth.web.BusinessOauthHttpConfiguration
import co.datapipelines.auth.oauth.web.BusinessRoute
import co.datapipelines.web.CorrelationIdFilter
import co.datapipelines.web.api.CorrelationId
import co.datapipelines.web.ratelimit.RateLimitHeaders
import jakarta.servlet.http.HttpServletRequest
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.http.HttpHeaders
import org.springframework.web.cors.CorsConfiguration
import org.springframework.web.cors.CorsConfigurationSource
import org.springframework.web.cors.UrlBasedCorsConfigurationSource
import org.springframework.web.filter.CorsFilter

/**
 * CORS for the API and the SSE stream (rest-api.md §13), plus the registration of the correlation
 * filter that must run ahead of it.
 *
 * ## Why a `CorsFilter`, not `HttpSecurity.cors()`
 * `auth`'s [SecurityConfig] owns the one `SecurityFilterChain` bean and does not call `.cors()`,
 * so a `CorsConfigurationSource` bean alone would never be consulted. A container filter
 * registered **ahead** of the Spring Security chain both applies the headers and short-circuits
 * the preflight `OPTIONS` — which matters because a preflight carries no credentials and would
 * otherwise be 401'd by `.anyRequest().authenticated()` before any CORS header was written,
 * surfacing in the browser as an unexplained network failure rather than an auth error.
 *
 * ## Allowed origin
 * configuration.md defines **no** CORS key, and §13.1's default is same-origin. The deployment's
 * exact external origin is already configured — `datapipelines.auth.base-url` (§3.4), which exists
 * to be the one trusted origin — so that is the allowed origin, and when it is unset nothing
 * cross-origin is allowed. `allowCredentials` is `true` for the cookie UI, which makes a wildcard
 * origin illegal anyway: no configuration of this filter can open the API to an arbitrary site.
 *
 * ## Exposed headers
 * A browser can only read a response header that is exposed, so the correlation id (§3.4) and the
 * rate-limit headers (§12.2) are listed — they are useless to a browser client otherwise.
 */
@Configuration
class WebCorsConfiguration(
    private val authProperties: AuthProperties,
) {
    private val log = LoggerFactory.getLogger(WebCorsConfiguration::class.java)

    @Bean
    fun corsConfigurationSource(): CorsConfigurationSource {
        val origin =
            authProperties.baseUrl
                ?.trim()
                ?.trimEnd('/')
                ?.takeIf { it.isNotEmpty() }
        if (origin == null) {
            log.info("CORS: datapipelines.auth.base-url unset — no cross-origin request is allowed (same-origin only).")
        }
        val config =
            CorsConfiguration().apply {
                allowedOrigins = listOfNotNull(origin)
                allowedMethods = ALLOWED_METHODS
                allowedHeaders = allowedHeaders()
                exposedHeaders = exposedHeaders()
                allowCredentials = true
                maxAge = PREFLIGHT_MAX_AGE_SECONDS
            }
        return UrlBasedCorsConfigurationSource().apply {
            registerCorsConfiguration(API_PATTERN, config)
            registerCorsConfiguration(ApiKeyCredential.MCP_PATH, config)
        }
    }

    /**
     * Just after [CorrelationIdFilter] and the configuration latch (#1365 L6), and well before Spring Security.
     *
     * The parameter is `@Qualifier`-pinned: in the full application context Spring MVC's
     * `HandlerMappingIntrospector` bean *implements* `CorsConfigurationSource`, so an unqualified
     * by-type injection is ambiguous there (web's slice tests never had the introspector bean,
     * which is why this only surfaced at app wiring time).
     *
     * The issuer's one registered preflight passes by where its Business chain is mounted (#1239): which origins may open a
     * session is that chain's registry, and this filter would answer for it and allow none.
     */
    @Bean
    fun corsFilterRegistration(
        @Qualifier("corsConfigurationSource") source: CorsConfigurationSource,
        environment: Environment,
    ): FilterRegistrationBean<CorsFilter> =
        FilterRegistrationBean(
            if (BusinessOauthHttpConfiguration.isMounted(environment)) IssuerAwareCorsFilter(source) else CorsFilter(source),
        ).apply {
            order = CorrelationIdFilter.ORDER + 2
            isAsyncSupported = true
        }

    private class IssuerAwareCorsFilter(
        source: CorsConfigurationSource,
    ) : CorsFilter(source) {
        override fun shouldNotFilter(request: HttpServletRequest): Boolean = BusinessRoute.OPEN_PREFLIGHT.matches(request)
    }

    /** The first thing that touches a request, so every response carries a quotable id. */
    @Bean
    fun correlationIdFilter(): CorrelationIdFilter = CorrelationIdFilter()

    /**
     * Container-wide registration with the order stated (rest-api.md §3.4) — the one
     * filter that genuinely belongs on EVERY path, so unlike the auth filters it is
     * deliberately registered with the servlet container.
     */
    @Bean
    fun correlationIdFilterRegistration(filter: CorrelationIdFilter): FilterRegistrationBean<CorrelationIdFilter> =
        FilterRegistrationBean(filter).apply {
            order = CorrelationIdFilter.ORDER
            isAsyncSupported = true
        }

    /** rest-api §13.1, verbatim — every §3.6 `DP-` header plus the standards it lists. */
    private fun allowedHeaders(): List<String> =
        listOf(
            HttpHeaders.AUTHORIZATION,
            ApiKeyCredential.HEADER,
            CorrelationId.HEADER,
            SecurityConfig.CSRF_HEADER,
            WebHeaders.RESULT_TTL,
            // R-EP4 (074) — a browser client of the execute surface may size its inline page.
            WebHeaders.RESULT_PAGE_ROWS,
            HttpHeaders.CONTENT_TYPE,
            WebHeaders.IDEMPOTENCY_KEY,
            HttpHeaders.ACCEPT,
        )

    private fun exposedHeaders(): List<String> =
        listOf(
            CorrelationId.HEADER,
            RateLimitHeaders.LIMIT,
            RateLimitHeaders.REMAINING,
            RateLimitHeaders.RESET,
            HttpHeaders.RETRY_AFTER,
        )

    private companion object {
        const val API_PATTERN = "/api/v1/**"
        const val PREFLIGHT_MAX_AGE_SECONDS = 3600L
        val ALLOWED_METHODS = listOf("GET", "POST", "PUT", "DELETE", "OPTIONS")
    }
}
