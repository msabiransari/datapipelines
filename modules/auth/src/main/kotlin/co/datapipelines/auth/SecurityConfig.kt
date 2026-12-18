package co.datapipelines.auth

import jakarta.servlet.DispatcherType
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpMethod
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.oauth2.client.endpoint.RestClientAuthorizationCodeTokenResponseClient
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserService
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestRedirectFilter
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestResolver
import org.springframework.security.oauth2.client.web.OAuth2AuthorizedClientRepository
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.authentication.logout.LogoutFilter
import org.springframework.security.web.authentication.session.NullAuthenticatedSessionStrategy
import org.springframework.security.web.csrf.CookieCsrfTokenRepository
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler
import org.springframework.security.web.header.HeaderWriterFilter
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter.ReferrerPolicy
import org.springframework.web.servlet.config.annotation.InterceptorRegistry
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer

/**
 * Spring Security wiring (auth.md §8). Generic OIDC login → internal JWT, plus the
 * API-key path; both resolve to [AuthenticatedPrincipal] and are gated by the §7.6
 * scope matrix through [ScopeInterceptor].
 *
 * Filter order, as actually assembled: Spring's `CsrfFilter` (registered at its own
 * position in the chain, ahead of everything added below) → [PromotionServerKeyFilter] →
 * [LoginRateLimitFilter] →
 * [ApiKeyFilter] → [JwtAuthenticationFilter] → [WorkspaceResolutionFilter] →
 * `LogoutFilter` → OAuth2
 * login → authorization, and then
 * [ScopeInterceptor] on the MVC pipeline once a handler has been resolved. The
 * `addFilterBefore` calls below read in the reverse of the resulting order, which is
 * why this list is spelled out rather than inferred — and #802 is why the session
 * filter anchors ahead of `LogoutFilter`: a logout must be AUTHENTICATED before it
 * runs, or the audit row carries nobody (§6.5). The server is STATELESS; the
 * OIDC authorization request is carried in a signed cookie
 * ([CookieOAuth2AuthorizationRequestRepository]) rather than a server session.
 *
 * ## CSRF follows the credential, not the path (§8.4, v2.4)
 * - [ApiKeyCredentialMatcher]: `DP-API-Key`, or Bearer `dpk_` on `/mcp`, where cookies never authenticate.
 * - [PromotionRouteMatcher] (§10.6): a header credential a hostile browser context cannot forge;
 *   [PromotionServerKeyFilter] refuses without a valid server key.
 * - [UploadCapabilityRouteMatcher] (#353): the screenshot upload's single-use `DP-Upload-Token`
 *   is its one credential; no cookie authenticates there.
 * - [LogoutSameOriginMatcher] (#782): the logout posted from the app's own page — the browser's
 *   own `Sec-Fetch-Site: same-origin` attestation is that request's control, so a stale token
 *   there still clears the session and lands on /login (a refusal must not strand the person).
 * - [PublishedEndpointRouteMatcher] (#1037): the published subtree's ONE path-scoped exception —
 *   a machine surface where the serve handler refuses a session outright (the 401 key gate ahead
 *   of CSRF, published-mutation-apis §4.4), so no cookie-authenticated request exists there for
 *   the double-submit to protect; the product's own `v<n>` routes keep it everywhere.
 * Other cookie-authenticated state-changing requests need the `dp_csrf` double-submit token
 * **everywhere**, the `/api/v1` prefix included — `SameSite=Lax` (§5.5: Strict breaks the
 * cross-site login redirect) is defence-in-depth, not the control, because it stops neither a
 * same-site subdomain attacker nor a cross-site top-level GET.
 */
@Configuration
@EnableWebSecurity
@EnableConfigurationProperties(JwtProperties::class, AuthProperties::class)
@Suppress("LongParameterList") // the wiring class — every parameter is an @Bean reference (019 precedent)
class SecurityConfig(
    private val filters: AuthFilters,
    private val oidcSuccessHandler: OidcSuccessHandler,
    private val oauth2LoginFailureHandler: OAuth2LoginFailureHandler,
    private val oauth2IdentityUserService: OAuth2IdentityUserService,
    private val providerTokenResponseClient: RestClientAuthorizationCodeTokenResponseClient,
    private val providerOidcUserService: OidcUserService,
    private val authorizedClientRepository: OAuth2AuthorizedClientRepository,
    private val scopeInterceptor: ScopeInterceptor,
    private val forcedPasswordChangeInterceptor: ForcedPasswordChangeInterceptor,
    private val authEntryPoint: AuthEntryPoint,
    private val authAccessDeniedHandler: AuthAccessDeniedHandler,
    private val auditLogoutHandler: AuditLogoutHandler,
    private val authorizationRequestRepository: CookieOAuth2AuthorizationRequestRepository,
    private val authorizationRequestResolver: OAuth2AuthorizationRequestResolver,
    private val authProperties: AuthProperties,
    private val clientRegistrationRepository: ObjectProvider<ClientRegistrationRepository>,
) {
    @Bean
    // One line over detekt's LongMethod cap after the 027 CSRF-stability block landed
    // inline — same call as PipelineExecutor's suppress: the filter chain reads as one
    // vertical narrative (csrf → headers → authz → session → logout); splitting a
    // customizer out would hide the CSRF config's coupling to the repository/handler
    // lines above it.
    @Suppress("LongMethod")
    fun securityFilterChain(http: HttpSecurity): SecurityFilterChain {
        http
            .csrf { csrf ->
                // dp_csrf cookie (readable by JS), DP-CSRF-Token header (D10). The plain
                // (non-XOR) request handler keeps the cookie value equal to the header the
                // SPA sends back.
                csrf.csrfTokenRepository(csrfTokenRepository())
                csrf.csrfTokenRequestHandler(CsrfTokenRequestAttributeHandler())
                // The promotion route joins the exemption on the SAME grounds (§10.6): its
                // credential is a request header a hostile browser context cannot forge, and
                // no cookie authenticates there — PromotionServerKeyFilter refuses the route
                // outright without a valid server key, session or no session.
                // 353: the visualization test screenshot upload joins on the same grounds — its one
                // credential is the `DP-Upload-Token` header and no cookie authenticates there
                // (UploadCapabilityRouteMatcher's KDoc; the route's PublicPaths entry).
                csrf.ignoringRequestMatchers(
                    ApiKeyCredentialMatcher(),
                    PromotionRouteMatcher(),
                    UploadCapabilityRouteMatcher(),
                    // 782: a logout posted from the app's own page (the browser's Sec-Fetch-Site:
                    // same-origin) logs out on any token state — a stale tab's Log out must clear
                    // the session, not answer the raw JSON 403 (LogoutSameOriginMatcher's KDoc).
                    LogoutSameOriginMatcher(),
                    // 1037: the published subtree — the handler's 401 key gate must meet the
                    // caller BEFORE the CSRF filter would answer for it (§4.4; the matcher's
                    // KDoc carries the full grounds, including why no cookie is protected there).
                    PublishedEndpointRouteMatcher(),
                )
                // 027 (024 T41's browser family): Spring's default composite includes
                // CsrfAuthenticationStrategy, written for server-side session
                // repositories — it ROTATES the token, and DELETES the cookie when
                // loadToken() finds none. It fires whenever the security context changes
                // during a request, and with per-request JWT authentication (the 60s
                // AuthCache re-check) that is EVERY authenticated request: observed live,
                // any htmx partial response (the dashboard auto-loads two) wiped dp_csrf,
                // so every subsequent browser mutation 403'd auth.csrf.invalid against the
                // stale token its page had rendered. Double-submit needs the cookie
                // STABLE; this chain has no server session to protect, so the strategy
                // is neutered. The cookie is minted by the first render that materializes
                // the deferred token (the login page) and never rewritten afterwards.
                csrf.sessionAuthenticationStrategy(NullAuthenticatedSessionStrategy())
            }.headers { headers ->
                // 188 (#188): the app STATES its headers — the values and the reasoning
                // live in [SecurityHeaders]; this block only wires them. `nosniff` and
                // `X-XSS-Protection: 0` keep Spring's defaults, now pinned by
                // SecurityHeadersTest rather than assumed.
                // #1023: the default cache writer is replaced by the same framework writer
                // behind a matcher that leaves a font file out (SecurityHeaders' KDoc: the
                // eager writing below would otherwise keep `Pragma: no-cache` on the fonts a
                // browser may keep for a year); every other answer keeps all three headers.
                headers.cacheControl { it.disable() }
                headers.addHeaderWriter(SecurityHeaders.cacheControlWriter())
                headers.frameOptions { it.sameOrigin() }
                headers.referrerPolicy { it.policy(ReferrerPolicy.STRICT_ORIGIN_WHEN_CROSS_ORIGIN) }
                headers.permissionsPolicyHeader { it.policy(SecurityHeaders.PERMISSIONS_POLICY) }
                // No HSTS from the app — it cannot know it is behind TLS; the edge sets it
                // (deployment.md §6.2). Spring's writer only fires on a request the container
                // sees as secure, so this is explicit rather than a change in behaviour.
                headers.httpStrictTransportSecurity { it.disable() }
                // The CSP is ONE writer over every policed route (#195 retired the editor's
                // `'unsafe-eval'` exemption: the editor runs Alpine's CSP build), kept as a
                // list so a second policy, if one ever returns, lands beside it deliberately.
                SecurityHeaders.cspWriters().forEach { headers.addHeaderWriter(it) }
            }.authorizeHttpRequests { auth ->
                // Async re-dispatches (SSE completion, rest-api §6) and error dispatches
                // re-enter this chain with no SecurityContext: the auth filters are
                // OncePerRequestFilter and do not re-run on them. The REQUEST dispatch
                // already authenticated and authorized the request, so these dispatch
                // types are permitted — without this, every completed SSE stream dies
                // as Access Denied on the completion dispatch and the container aborts
                // the (already committed) response mid-chunk.
                auth.dispatcherTypeMatchers(DispatcherType.ASYNC, DispatcherType.ERROR).permitAll()
                // #231 item 1 (failure-flow record §17 row 11): on the MANAGEMENT port — loopback-bound by
                // default; NetworkPolicy/Service isolation documented in deployment.md §9 — the actuator
                // index, `/actuator/health` and `/actuator/prometheus` are anonymous: the port, not a
                // credential, is the boundary. Never a `PublicPaths` entry — this is not an application-port
                // contract (auth.md §8.3); the matcher never matches a request the application port serves
                // ([ManagementEndpointMatcher]'s KDoc says why it is not Boot's `EndpointRequest`).
                auth.requestMatchers(ManagementEndpointMatcher()).permitAll()
                // The permitAll allowlist lives in [PublicPaths] (096 §A, review F1): one row
                // per pattern WITH the sentence that justifies it, frozen by `PublicPathsTest`,
                // walked against every request mapping by `PublicRouteWalkerTest`, and rendered
                // into auth.md §8.3. Nothing else may be permitted here — an inline pattern
                // would be invisible to all three. Registered one at a time, in ENTRIES order:
                // a spread of the whole list into the vararg copies the array on every call and
                // detekt refuses it, and the resulting rules are identical either way.
                PublicPaths.PATTERNS.forEach { pattern ->
                    val methods = PublicPaths.PROTOCOL_PATH_METHODS[pattern]
                    if (methods == null) {
                        auth.requestMatchers(pattern).permitAll()
                    } else {
                        methods.forEach { method ->
                            auth.requestMatchers(HttpMethod.valueOf(method), pattern).permitAll()
                        }
                    }
                }
                auth.anyRequest().authenticated()
            }

        // #1293: OIDC login is wired whenever the dynamic provider registry is active OR static YAML
        // providers are configured, so providers added at runtime work immediately on local-only starts.
        val hasDynamicRegistry = clientRegistrationRepository.getIfAvailable() is RegistryClientRegistrationRepository
        if (hasDynamicRegistry || authProperties.oidc.providers.any { it.clientId.isNotBlank() }) {
            configureOidcLogin(http)
        }

        http
            // #802: the session filter anchors ahead of LogoutFilter, so POST /logout is
            // authenticated BEFORE the logout runs — the auth.logout row carries the
            // principal the credential produced (§6.5) instead of the anonymous marker.
            .addFilterBefore(filters.jwt, LogoutFilter::class.java)
            .addFilterBefore(filters.apiKey, JwtAuthenticationFilter::class.java)
            .addFilterBefore(filters.loginRateLimit, ApiKeyFilter::class.java)
            // versioning §10.6 — the promotion peer's gate, ahead of every credential filter:
            // on its own route it is the ONLY way through (an API key or a session cookie does
            // not open a deployment-to-deployment channel), and off that route it is inert, so
            // the server key authenticates nothing anywhere else.
            .addFilterBefore(filters.promotionServerKey, LoginRateLimitFilter::class.java)
            // Workspace resolution (design §5) runs once a credential has authenticated:
            // after the JWT filter, before OAuth2 login / authorization.
            .addFilterAfter(filters.workspaceResolution, JwtAuthenticationFilter::class.java)
            .sessionManagement { it.sessionCreationPolicy(SessionCreationPolicy.STATELESS) }
            .exceptionHandling {
                it.authenticationEntryPoint(authEntryPoint)
                it.accessDeniedHandler(authAccessDeniedHandler)
            }.logout { logout ->
                logout
                    .logoutUrl("/logout")
                    .addLogoutHandler(auditLogoutHandler)
                    .deleteCookies(OidcSuccessHandler.SESSION_COOKIE)
                    .logoutSuccessUrl("/login")
            }

        val chain = http.build()
        // An SSE worker can write while the servlet thread unwinds its filters. Finish
        // security headers before that handoff; deferred writes race Tomcat's header map.
        chain.filters
            .filterIsInstance<HeaderWriterFilter>()
            .single()
            .setShouldWriteHeadersEagerly(true)
        return chain
    }

    /**
     * The provider login wiring (auth.md §8), applied only when at least one provider is
     * configured — see the call site. The opaque `oidc_error` redirect never leaks
     * provider internals, but the failure itself is NOT swallowed (rules/02):
     * [OAuth2LoginFailureHandler] logs and audits every authorization-request-not-found,
     * invalid_grant or PKCE mismatch, which would otherwise be indistinguishable from a §4.2
     * rejection at the success handler.
     *
     * #655: `protocol: oauth2` registrations (no `openid` scope) resolve their identity through
     * [OAuth2IdentityUserService]; OIDC registrations use Spring's OIDC user service with a
     * bounded user-info delegate. Both protocols' token exchanges share the configured bound. The
     * authorized client — the provider's access token — is never stored
     * ([NoStoreAuthorizedClientRepository]).
     */
    private fun configureOidcLogin(http: HttpSecurity) {
        // 090 §C — ahead of the authorization redirect, which sits AFTER this chain's own
        // credential filters (#802 anchored them ahead of `LogoutFilter`, and Spring orders
        // the redirect after `LogoutFilter`). Installed only here, with the rest of the
        // OIDC wiring: a deployment with no providers has no authorization endpoint to guard.
        http.addFilterBefore(filters.oidcSignedInBounce, OAuth2AuthorizationRequestRedirectFilter::class.java)
        http.oauth2Login { oauth ->
            oauth.successHandler(oidcSuccessHandler)
            oauth.failureHandler(oauth2LoginFailureHandler)
            oauth.tokenEndpoint { it.accessTokenResponseClient(providerTokenResponseClient) }
            oauth.userInfoEndpoint {
                it.userService(oauth2IdentityUserService)
                it.oidcUserService(providerOidcUserService)
            }
            oauth.authorizedClientRepository(authorizedClientRepository)
            oauth.authorizationEndpoint {
                it.authorizationRequestRepository(authorizationRequestRepository)
                // PKCE (RFC 7636) is applied by this resolver — see OidcConfig.
                it.authorizationRequestResolver(authorizationRequestResolver)
            }
        }
    }

    /**
     * CSRF token in a JS-readable `dp_csrf` cookie; SPA echoes it in `DP-CSRF-Token`.
     * `Secure` follows the base-url scheme (T33) — see [AuthProperties.secureCookies].
     */
    @Suppress("DEPRECATION") // setSecure is the API this Spring Security version ships; the replacement ctor does not exist yet
    private fun csrfTokenRepository(): CookieCsrfTokenRepository =
        CookieCsrfTokenRepository.withHttpOnlyFalse().apply {
            setCookieName(CSRF_COOKIE)
            setHeaderName(CSRF_HEADER)
            setSecure(authProperties.secureCookies())
            // #202: the token cookie lives exactly as long as the session cookie it guards
            // (`dp_session`, jwt.ttl-hours). Spring's default is a browser-session cookie, so a
            // browser restart dropped `dp_csrf` while `dp_session` survived — every POST from a
            // tab restored from before the restart was then refused (missing, then mismatch on
            // the retry) until the page was reloaded. `SameSite=Lax` is stated rather than left
            // to the browser default: the double-submit pair is same-site by construction.
            setCookieMaxAge((authProperties.jwt.ttlHours * SECONDS_PER_HOUR).toInt())
            setCookieCustomizer { it.sameSite("Lax") }
        }

    /**
     * Registers both MVC interceptors, IN ORDER (auth.md §8.1, §5A.4).
     *
     * They were two configurer beans until RBAC round 1, which made the order load-bearing:
     * `ScopeInterceptor` now refuses a principal with no reachable workspace before it looks
     * at anything else (D-R5), and a user who must change their password may well have no
     * workspace — so with the scope gate first they got `workspace.not_found` instead of
     * "change your password", and the one instruction that could unstick them was unreachable.
     *
     * The forced-change gate goes first on the merits, not just to fix a test: it is about
     * whether the CREDENTIAL may be used at all, which is upstream of what its holder may do.
     * It is ahead of EVERY handler except [ForcedPasswordChangeInterceptor.EXCLUDE_PATTERNS],
     * so a future controller is gated by default and cannot forget it.
     */
    @Bean
    fun mvcInterceptorConfigurer(): WebMvcConfigurer =
        object : WebMvcConfigurer {
            override fun addInterceptors(registry: InterceptorRegistry) {
                registry
                    .addInterceptor(forcedPasswordChangeInterceptor)
                    .excludePathPatterns(ForcedPasswordChangeInterceptor.EXCLUDE_PATTERNS)
                registry.addInterceptor(scopeInterceptor)
            }
        }

    companion object {
        /** D10 — the CSRF cookie and header names (auth.md §8.4, rest-api §3.6). */
        const val CSRF_COOKIE = "dp_csrf"
        private const val SECONDS_PER_HOUR = 3600L
        const val CSRF_HEADER = "DP-CSRF-Token"
    }
}
