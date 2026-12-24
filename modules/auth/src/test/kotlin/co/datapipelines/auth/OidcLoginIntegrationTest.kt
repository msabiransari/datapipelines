package co.datapipelines.auth

import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.ApplicationContext
import org.springframework.core.ResolvableType
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.authentication.ProviderManager
import org.springframework.security.oauth2.client.oidc.authentication.OidcAuthorizationCodeAuthenticationProvider
import org.springframework.security.oauth2.client.registration.ClientRegistration
import org.springframework.security.oauth2.client.web.OAuth2LoginAuthenticationFilter
import org.springframework.security.oauth2.jwt.JwtDecoderFactory
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.header.HeaderWriterFilter
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.util.ReflectionTestUtils
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.Base64

/**
 * The spec-named OIDC login integration test (auth.md §5): a **real** OIDC provider
 * (Keycloak Testcontainer) with **real** issuer discovery and the **real** authorization
 * -code flow through the browser redirect, ending in the internal `dp_session` JWT.
 * Also proves bootstrap-admin (§4.4): the configured email logs in and lands as admin.
 *
 * The flow is driven with a cookie-carrying HTTP client that follows redirects
 * manually — exactly what a browser does: kick off `/oauth2/authorization/keycloak`,
 * authenticate at Keycloak, come back on the callback, receive `dp_session`.
 *
 * ## Why the network hop is real, and what that costs the test's clock (083 §C)
 *
 * auth.md §5 makes the *real* provider normative: real issuer discovery, the real
 * authorization-code exchange, the real JWKS fetch. Every one of those is an HTTP round
 * trip from this JVM to a container and back, and the callback hop is three of them behind
 * one request. The token exchange, user-info and the ID-token decoder's JWKS fetch now use
 * the configured provider timeout (#682, #686). The driver also has its own
 * [HttpRequest.timeout]; when that fires the failure is an `HttpTimeoutException`
 * from the driver rather than a provider-timeout verdict from the product.
 *
 * That is exactly what happened: at a 30 s per-request budget the suite failed
 * intermittently during loaded full gates while passing in isolation every time. The
 * budget is now [REQUEST_TIMEOUT], deliberately generous — **the waits are generous, the
 * assertions are exact**. A slow box must make this test slower, never red; a broken login
 * flow is caught by the assertions on the status codes, the cookie, the claims, the user
 * row and the audit events, none of which a longer wait can paper over. If the flow ever
 * genuinely hangs, [followUntilSession]'s trail names the hop it died on.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
class OidcLoginIntegrationTest {
    /**
     * Every assertion names the STABLE origin (the forwarder's port, = base-url), never the
     * app's own kernel-allocated port — the redirect_uri on the wire and the callback URL
     * the driver follows are the origin, and the forwarder carries them to the app.
     */
    private val port: Int get() = origin.originPort

    /** The app's own port; used only to aim the origin's forwarder before the first request. */
    @LocalServerPort private var appPort: Int = 0

    @BeforeEach
    fun aimOriginAtTheApp() {
        SharedPostgres.resetProviderRegistry()
        authProviderConfigImporter.importOnceOrCheckDrift()
        // #802: the credential filters anchor ahead of LogoutFilter, which also moves the
        // login rate limiter ahead of the OAuth2 handlers — this class's /oauth2/ and
        // /login/oauth2/code requests are now METERED, and the per-IP window is shared by
        // the whole context (AuthHttpBoundaryTest's exact-once case owns the same budget).
        // A fresh window per case, the documented seam (034 F4), so an early 429 can never
        // masquerade as a flow regression.
        authFilters.loginRateLimit.resetWindowsForTest()
        origin.forwardTo(appPort)
    }

    /** The origin's listener is closed on success and failure alike. */
    @AfterAll
    fun closeOrigin() {
        origin.close()
    }

    @Autowired private lateinit var jwtService: JwtService

    @Autowired private lateinit var jdbc: NamedParameterJdbcTemplate

    @Autowired private lateinit var securityFilterChain: SecurityFilterChain

    @Autowired private lateinit var applicationContext: ApplicationContext

    @Autowired private lateinit var authProperties: AuthProperties

    @Autowired private lateinit var authFilters: AuthFilters

    @Autowired private lateinit var authProviderConfigImporter: AuthProviderConfigImporter

    @Autowired private lateinit var mfaService: MfaService

    @Autowired private lateinit var mfaRepository: MfaRepository

    @Autowired private lateinit var mfaSealer: MfaSealer

    /**
     * The #686 wiring proof: Spring's login config must hand the OIDC authentication
     * provider THE context's `JwtDecoderFactory<ClientRegistration>` bean — the bounded
     * one — not its own default factory. The walk starts at the live filter chain and
     * reads the provider's `jwtDecoderFactory` field, so the assertion is about the objects
     * a real login uses. Identity (`===`), not type: a fresh factory of the same type would
     * carry Spring's unbounded client and still pass a type check. The bean is resolved by
     * generic type (`JwtDecoderFactory<ClientRegistration>`) because the raw interface is
     * the only type Spring publishes the bean under.
     */
    @Test
    fun `the OIDC authentication provider decodes ID tokens through the context's bounded decoder factory`() {
        val filter = securityFilterChain.filters.filterIsInstance<OAuth2LoginAuthenticationFilter>().single()
        val manager = ReflectionTestUtils.getField(filter, "authenticationManager").shouldBeInstanceOf<ProviderManager>()
        val provider = manager.providers.filterIsInstance<OidcAuthorizationCodeAuthenticationProvider>().single()
        val wired = ReflectionTestUtils.getField(provider, "jwtDecoderFactory").shouldBeInstanceOf<JwtDecoderFactory<*>>()
        val factoryType = ResolvableType.forClassWithGenerics(JwtDecoderFactory::class.java, ClientRegistration::class.java)
        val beanNames = applicationContext.getBeanNamesForType(factoryType)
        beanNames.size shouldBe 1
        val bean = applicationContext.getBean(beanNames.single()) as JwtDecoderFactory<*>
        (wired === bean).shouldBeTrue()
    }

    @Test
    fun `security headers finish before downstream work can own an asynchronous response`() {
        val filter = securityFilterChain.filters.filterIsInstance<HeaderWriterFilter>().single()
        var downstreamOwnsResponse = false
        val response =
            object : MockHttpServletResponse() {
                override fun containsHeader(name: String): Boolean {
                    check(!downstreamOwnsResponse) { "Late security-header access after async handoff" }
                    return super.containsHeader(name)
                }
            }
        val request = MockHttpServletRequest("POST", "/api/v1/pipelines/example/execute")
        request.addHeader("Accept", "text/event-stream")
        filter.doFilter(request, response) { _, _ ->
            // Force the servlet-unwind order: downstream work already owns the response.
            // Deferred headers must not inspect its mutable header collection at this point.
            downstreamOwnsResponse = true
        }
        response.getHeader("X-Content-Type-Options") shouldBe "nosniff"
        // 188: SAMEORIGIN is the product's stated value (SecurityHeaders), not Spring's DENY.
        response.getHeader("X-Frame-Options") shouldBe SecurityHeaders.FRAME_OPTIONS
        response.getHeader("Cache-Control") shouldBe "no-cache, no-store, max-age=0, must-revalidate"
        response.getHeader(SecurityHeaders.CSP_HEADER) shouldBe SecurityHeaders.CSP_POLICY
    }

    private val jar = mutableMapOf<String, String>()
    private val http: HttpClient =
        HttpClient
            .newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(CONNECT_TIMEOUT)
            .build()

    @Test
    fun `a full OIDC code flow issues dp_session and provisions the bootstrap admin`() {
        val base = "http://localhost:$port"

        // 1. Kick off login → 302 to Keycloak's authorization endpoint (discovery-derived).
        val start = send("GET", "$base/oauth2/authorization/keycloak")
        start.statusCode() shouldBe 302
        val kcAuthorize = location(start)
        // PKCE (AUTH-SEC-8) is on the wire, and the redirect_uri is the configured
        // absolute base-url (§5.2) — not one derived from this request's Host header.
        kcAuthorize shouldContain "code_challenge_method=S256"
        kcAuthorize shouldContain "code_challenge="
        kcAuthorize shouldContain "redirect_uri=http://localhost:$port/login/oauth2/code/keycloak"

        // 2. Load Keycloak's login page and extract the login form action.
        val loginPage = send("GET", kcAuthorize)
        loginPage.statusCode() shouldBe 200
        val formAction = extractFormAction(loginPage.body())

        // 3. Submit credentials → 302 back to our callback with ?code=&state=.
        val afterLogin =
            send("POST", formAction, body = "username=alice&password=alice-password&credentialId=")
        afterLogin.statusCode() shouldBe 302

        // 4. Follow redirects until our callback runs and sets dp_session.
        followUntilSession(location(afterLogin))

        // dp_session was issued and is a valid internal JWT for the provisioned user.
        val session = jar["dp_session"]
        session.shouldNotBeNull()
        val claims = jwtService.validate(session)
        claims["email"] shouldBe "alice@datapipelines.co"

        // The `scopes` claim is GONE (D-R1): a session's capability is its membership, and
        // the one global answer left — `is_admin` — is read from the live user row on every
        // request rather than frozen into an 8h token. The bootstrap grant is asserted on that
        // row below, which is where it actually lives.
        claims["scopes"].shouldBeNull()

        // The user row was created with the OIDC identity and is_admin true.
        val row =
            jdbc.jdbcTemplate.queryForList(
                "SELECT provider, is_admin FROM users WHERE email = 'alice@datapipelines.co'",
            )
        row.size shouldBe 1
        row.first()["provider"] shouldBe "keycloak"
        row.first()["is_admin"] shouldBe true

        // Both the login and the admin grant were audited (§10.1).
        events() shouldContain "auth.login.success"
        events() shouldContain "auth.user.admin_granted"
    }

    private fun events(): List<String> =
        jdbc.jdbcTemplate.queryForList("SELECT event FROM audit_log", String::class.java).map {
            checkNotNull(it) { "audit_log.event is NOT NULL" }
        }

    /**
     * #197 — the avatar CSP narrowing, over the real login. The auth slice scans only
     * `co.datapipelines.auth` (AuthTestApplication), so `GET /avatar` itself is not routed
     * here — the fetch-and-serve fence is proven over the real transport in web's
     * `AvatarControllerTest`, and the browser suite's CSP collector stays the guard that
     * every real page holds zero console violations. What THIS test proves is what only a
     * real provider boot can:
     *
     * 1. the full OIDC code flow still works with `picture-hosts` configured — the new key
     *    changes nothing about login;
     * 2. the key binds through the real relaxed binding into the live [AuthProperties] bean
     *    the avatar allowlist is built from;
     * 3. a real signed-in response carries the narrowed `img-src 'self' data:` policy —
     *    no scheme wildcard, so no host a provider URL names could ever be loaded by the
     *    browser even before the page's `<img>` points at the app's own proxy.
     *
     * The cookie jar is SHARED across this class's tests (@TestInstance PER_CLASS): the
     * sibling flow must not inherit this test's `dp_session` (a live session turns the
     * authorization hop into a bounce to `/dashboard`), so the jar is snapshotted and
     * restored around this test.
     */
    @Test
    fun `the avatar CSP narrowing rides the real login and the picture-host allowlist binds`() {
        val savedJar = jar.toMap()
        val base = "http://localhost:$port"
        try {
            jar.clear()

            // Real OIDC login → dp_session (the same three hops the sibling test proves).
            // The kick-off 302 is a real response through the whole booted chain: the
            // slice routes no app pages of its own (its other responses are 302s and
            // 401s — AuthHttpBoundaryTest already proves the headers on those), and THIS
            // one says the narrowed policy rides the live login surface.
            val start = send("GET", "$base/oauth2/authorization/keycloak")
            start.statusCode() shouldBe 302
            val csp = start.headers().firstValue("Content-Security-Policy").orElse("")
            csp shouldBe SecurityHeaders.CSP_POLICY
            csp shouldContain "img-src 'self' data:"
            csp shouldNotContain "https:"
            val loginPage = send("GET", location(start))
            loginPage.statusCode() shouldBe 200
            val afterLogin =
                send("POST", extractFormAction(loginPage.body()), body = "username=alice&password=alice-password&credentialId=")
            afterLogin.statusCode() shouldBe 302
            followUntilSession(location(afterLogin))
            jar.containsKey("dp_session").shouldBeTrue()

            // The allowlist key reached the bean the AvatarHosts allowlist is built from.
            authProperties.oidc.providers
                .single()
                .pictureHosts shouldBe listOf("127.0.0.1")
        } finally {
            jar.clear()
            jar.putAll(savedJar)
        }
    }

    /**
     * Follows the redirect chain back from the IdP until `dp_session` is set.
     *
     * Giving up **fails loudly with the trail** rather than returning quietly: a silent
     * return turns every login-flow regression into the same opaque "dp_session was
     * null" assertion, with no way to tell a rejected callback (`/login?error=…`) from a
     * chain that simply ran long. The trail names the last status, location and error
     * parameter, which is what actually identifies the fault.
     */
    private fun followUntilSession(firstLocation: String) {
        val trail = mutableListOf<String>()
        var next: String? = firstLocation
        var hops = 0
        while (next != null && hops < MAX_HOPS) {
            val resp = send("GET", next)
            trail += "${resp.statusCode()} $next -> ${resp.headers().firstValue("Location").orElse("(no Location)")}"
            if (jar.containsKey("dp_session")) return
            val mfaTx = jar[MfaTokens.TRANSACTION_COOKIE]
            if (mfaTx != null) {
                jar["dp_session"] = TestMfaSupport.completePreSessionMfa(mfaService, mfaRepository, mfaSealer, mfaTx)
                jar.remove(MfaTokens.TRANSACTION_COOKIE)
                return
            }
            next = if (resp.statusCode() in 300..399) location(resp) else null
            hops++
        }
        throw AssertionError(
            "The OIDC callback chain never set dp_session after $hops hop(s). Trail:\n" +
                trail.joinToString("\n") { "  $it" },
        )
    }

    /** Sends a request carrying the accumulated cookie jar; records Set-Cookie back. */
    private fun send(
        method: String,
        url: String,
        body: String? = null,
    ): HttpResponse<String> {
        val builder = HttpRequest.newBuilder(URI.create(url)).timeout(REQUEST_TIMEOUT)
        if (jar.isNotEmpty()) builder.header("Cookie", jar.entries.joinToString("; ") { "${it.key}=${it.value}" })
        when (method) {
            "POST" -> {
                builder.header("Content-Type", "application/x-www-form-urlencoded")
                builder.POST(HttpRequest.BodyPublishers.ofString(body ?: ""))
            }

            else -> {
                builder.GET()
            }
        }
        val response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        response.headers().allValues("Set-Cookie").forEach(::storeCookie)
        return response
    }

    private fun storeCookie(setCookie: String) {
        val pair = setCookie.substringBefore(';')
        val name = pair.substringBefore('=').trim()
        val value = pair.substringAfter('=', "").trim()
        val expired = Regex("(?i)max-age=0|expires=Thu, 01 Jan 1970").containsMatchIn(setCookie)
        if (name.isEmpty()) return
        if (value.isEmpty() || expired) jar.remove(name) else jar[name] = value
    }

    private fun location(response: HttpResponse<String>): String =
        response.headers().firstValue("Location").orElseThrow { AssertionError("no Location on ${response.statusCode()}") }

    private fun extractFormAction(html: String): String {
        val match =
            Regex("""<form[^>]*\baction="([^"]+)"""", RegexOption.IGNORE_CASE).find(html)
                ?: error("no login form action in Keycloak page")
        return match.groupValues[1].replace("&amp;", "&")
    }

    /**
     * Restores alice's row to the bootstrap placeholder (`provider = 'bootstrap'`,
     * `provider_subject` = the email — the shape `UserService` pre-provisions and the
     * identity-reset verb writes). This suite claims that row through ITS provider
     * registration; the sibling OIDC suite claims it through a differently named one against
     * the same shared Postgres. Since #187 an identity links ONCE — a login under another
     * provider name is refused as `identity_mismatch` — so whichever suite runs second would
     * be refused unless the first hands the placeholder back (MISTAKES: a suite that changes
     * shared state restores it in @AfterAll).
     */
    @AfterAll
    fun restoreAliceBootstrapIdentity() {
        jdbc.update(
            "UPDATE users SET provider = 'bootstrap', provider_subject = email WHERE email = 'alice@datapipelines.co'",
            emptyMap<String, Any>(),
        )
    }

    private companion object {
        /**
         * How long ONE hop of the flow may take before the driver gives up (083 §C).
         *
         * A ceiling, not a budget: nothing here is asserting that login is fast. The callback
         * hop makes three real HTTP round trips to a Keycloak container behind a single request
         * of ours, on a box that may be running several other suites' containers at the same
         * time, and the previous 30 s ceiling turned that contention into `HttpTimeoutException`
         * during loaded gates. Two minutes is far past anything a working flow reaches and far
         * short of letting a genuinely hung flow stall a gate — `MAX_HOPS` bounds the chain, so
         * the worst case is bounded too.
         */
        val REQUEST_TIMEOUT: Duration = Duration.ofMinutes(2)

        /** Connecting is to loopback and to a mapped container port; slow here means down. */
        val CONNECT_TIMEOUT: Duration = Duration.ofSeconds(20)

        const val MAX_HOPS = 10
        const val SECRET_BYTES = 32

        /**
         * The suite's STABLE ORIGIN (#334, second round): [StableOriginForwarder] binds a
         * loopback port at class-load and owns it — in the kernel — until [closeOrigin] in
         * @AfterAll. Nothing is ever released, so there is no window for a contender to win:
         * the first #334 delivery released inside the `server.port` supplier (the last read
         * before the bind) and an independent witness owned the port immediately after that
         * release — a smaller gap, not a closed one. The origin this listener serves is the
         * origin every assertion names: `datapipelines.auth.base-url` (auth.md §5.2) is
         * absolute and configured, so the redirect URI must exist before the context starts,
         * and the callback stays a real end-to-end round trip — the driver connects to the
         * origin listener, whose bytes are forwarded over real TCP to the application's own
         * kernel-allocated loopback port (`server.port=0`, aimed with [forwardTo] once
         * startup reports it).
         */
        private val origin = StableOriginForwarder.open()

        // The module's shared, already-started containers: any @DynamicPropertySource
        // supplier resolves them lazily, so no explicit static-init ordering is needed.
        // Keycloak is shared too (SharedKeycloak): this suite's provider is the
        // `datapipelines` realm, a namespace no other suite logs into.
        val postgres get() = SharedPostgres.postgres

        @JvmStatic
        @DynamicPropertySource
        fun props(registry: DynamicPropertyRegistry) {
            registry.add("spring.datasource.url", postgres::getJdbcUrl)
            registry.add("spring.datasource.username", postgres::getUsername)
            registry.add("spring.datasource.password", postgres::getPassword)

            // The app binds its OWN kernel-allocated loopback port — allocation is atomic,
            // there is nothing to race and nothing changes hands (#334, second round).
            registry.add("server.port") { 0 }
            registry.add("server.address") { "127.0.0.1" }
            registry.add("datapipelines.jwt.secret") { Base64.getEncoder().encodeToString(ByteArray(SECRET_BYTES) { 9 }) }
            // §5.2 / configuration.md §3.4: the redirect URI is built absolutely from this —
            // the stable origin, owned by the forwarder for the suite's whole life.
            registry.add("datapipelines.auth.base-url") { "http://localhost:${origin.originPort}" }
            registry.add("datapipelines.auth.bootstrap-admin-email") { "Alice@Datapipelines.CO" }
            registry.add("datapipelines.auth.allowlist.domains") { "datapipelines.co" }
            registry.add("datapipelines.auth.oidc.providers[0].name") { "keycloak" }
            registry.add("datapipelines.auth.oidc.providers[0].client-id") { "dp-client" }
            registry.add("datapipelines.auth.oidc.providers[0].client-secret") { "dp-secret" }
            // Lazy — the mapped port only exists after the shared container has started.
            registry.add("datapipelines.auth.oidc.providers[0].issuer-uri") {
                SharedKeycloak.issuerUri("datapipelines")
            }
            registry.add("datapipelines.auth.oidc.providers[0].display-name") { "Company SSO" }
            // #197: the avatar proxy's allowlist — the integration test's picture is served
            // by the in-JVM image server bound to the loopback address below.
            registry.add("datapipelines.auth.oidc.providers[0].picture-hosts") { "127.0.0.1" }
        }
    }
}
