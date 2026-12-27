package co.datapipelines.auth.oauth.web

import co.datapipelines.auth.AuthAdmissionLimiter
import co.datapipelines.auth.AuthAdmissionLimiter.Decision
import co.datapipelines.auth.MetadataLogins
import co.datapipelines.auth.SharedPostgres
import co.datapipelines.auth.TestMfaSupport
import co.datapipelines.auth.oauth.AuthorizeOutcome
import co.datapipelines.auth.oauth.AuthorizeRequest
import co.datapipelines.auth.oauth.ClientBudget
import co.datapipelines.auth.oauth.ClientEndpoint
import co.datapipelines.auth.oauth.IssuerKeyFactory
import co.datapipelines.auth.oauth.IssuerSigningKeyRepository
import co.datapipelines.auth.oauth.IssuerSigningKeys
import co.datapipelines.auth.oauth.OauthBackend
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.auth.oauth.PresentedSignIn
import co.datapipelines.auth.oauth.RevokeOutcome
import co.datapipelines.auth.oauth.RevokeRequest
import co.datapipelines.auth.oauth.TokenOutcome
import co.datapipelines.auth.oauth.TokenRequest
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.maps.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.dao.QueryTimeoutException
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The HTTP half of the System issuer over the real chains and a scripted backend (#1239 §A.1, §A.2, Security). The backend's
 * decisions have their own suites in `modules/application`; here the subject is what reaches it and what leaves the server.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(OauthProtocolRoutesTest.Issuer::class)
class OauthProtocolRoutesTest {
    @LocalServerPort
    private var port = 0

    @Autowired
    private lateinit var backend: ScriptedBackend

    @Autowired
    private lateinit var limiter: ScriptedLimiter

    @BeforeEach
    fun reset() {
        backend.reset()
        limiter.reset()
    }

    @Test
    fun `the issuer document states exactly what this issuer does`() {
        val answer = get("/.well-known/oauth-authorization-server")
        answer.statusCode() shouldBe 200
        json(answer) shouldContainExactly
            mapOf(
                "issuer" to ISSUER,
                "authorization_endpoint" to "$ISSUER/oauth2/authorize",
                "token_endpoint" to "$ISSUER/oauth2/token",
                "revocation_endpoint" to "$ISSUER/oauth2/revoke",
                "jwks_uri" to "$ISSUER/.well-known/system-jwks.json",
                "response_types_supported" to listOf("code"),
                "grant_types_supported" to
                    listOf("authorization_code", "client_credentials", "urn:ietf:params:oauth:grant-type:token-exchange"),
                "code_challenge_methods_supported" to listOf("S256"),
                "token_endpoint_auth_methods_supported" to listOf("none", "private_key_jwt"),
                "token_endpoint_auth_signing_alg_values_supported" to listOf("RS256"),
                "revocation_endpoint_auth_methods_supported" to listOf("none", "private_key_jwt"),
                "revocation_endpoint_auth_signing_alg_values_supported" to listOf("RS256"),
                "scopes_supported" to listOf("workspace", "system"),
                "authorization_response_iss_parameter_supported" to true,
                "protected_resources" to listOf("$ISSUER/api/system/v1/"),
            )
        limiter.charged.shouldBeEmpty()
    }

    @Test
    fun `the resource document and the empty key set answer from the configured origin`() {
        json(get("/.well-known/oauth-protected-resource/api/system/v1/")) shouldContainExactly
            mapOf(
                "resource" to "$ISSUER/api/system/v1/",
                "authorization_servers" to listOf(ISSUER),
                "scopes_supported" to listOf("workspace", "system"),
                "bearer_methods_supported" to listOf("header"),
            )
        json(get("/.well-known/system-jwks.json")) shouldContainExactly mapOf("keys" to emptyList<Any>())
        limiter.charged.shouldBeEmpty()
    }

    @Test
    fun `a code answer leaves by redirect with its state and issuer`() {
        backend.onAuthorize = { _, _ -> AuthorizeOutcome.Code("$RETURN?a=1", "the-code", "s &#=1") }
        val answer = get("/oauth2/authorize?" + ordinary())
        answer.statusCode() shouldBe 302
        answer.header("Location") shouldBe "$RETURN?a=1&code=the-code&state=s%20%26%23%3D1&iss=https%3A%2F%2Fdp.example.com"
        answer.header("Cache-Control").orEmpty() shouldContain "no-store"
        answer.header("Referrer-Policy") shouldBe "no-referrer"
        backend.signIns.single() shouldBe null
        limiter.charged shouldContainExactly listOf("oauth-ip" to 10)
    }

    @Test
    fun `an error leaves for the verified return and a request without a session waits for the login`() {
        backend.onAuthorize = { _, _ -> AuthorizeOutcome.Return(RETURN, OauthError.ACCESS_DENIED, "s1") }
        get("/oauth2/authorize?" + ordinary()).header("Location") shouldBe
            "$RETURN?error=access_denied&state=s1&iss=https%3A%2F%2Fdp.example.com"

        backend.onAuthorize = { _, _ -> AuthorizeOutcome.LoginRequired(LOCATOR, 600) }
        val waiting = get("/oauth2/authorize?" + ordinary())
        waiting.header("Location").orEmpty() shouldContain "/login"
        val cookie = waiting.headers().allValues("Set-Cookie").single { it.startsWith("__Host-dp_oauth_attempt=") }
        listOf(LOCATOR, "Max-Age=600", "Path=/", "Secure", "HttpOnly", "SameSite=Lax").forEach { cookie shouldContain it }
        cookie shouldNotContain "Domain"
    }

    @Test
    fun `the bare return of a login resumes this browser's attempt as a page of this origin`() {
        backend.onResume = { locator, _ -> if (locator == LOCATOR) AuthorizeOutcome.Code(RETURN, "c&\"1", "s") else nothing() }
        val answer = get("/oauth2/authorize", "Cookie" to "__Host-dp_oauth_attempt=$LOCATOR")
        answer.statusCode() shouldBe 200
        answer.header("Location") shouldBe null
        answer.body() shouldContain "content=\"0;url=$RETURN?code=c%26%221&amp;state=s&amp;iss=https%3A%2F%2Fdp.example.com\""
        answer.header("Content-Security-Policy") shouldBe OauthHttpConfiguration.PROTOCOL_CSP
        answer.headers().allValues("Set-Cookie").single { it.startsWith("__Host-dp_oauth_attempt=") } shouldContain
            "Expires=Thu, 01 Jan 1970"

        val other = get("/oauth2/authorize", "Cookie" to "__Host-dp_oauth_attempt=${"B".repeat(43)}")
        other.statusCode() shouldBe 302
        other.header("Location").orEmpty() shouldContain "/dashboard"
    }

    private fun nothing(): AuthorizeOutcome = AuthorizeOutcome.NothingToResume

    @ParameterizedTest
    @ValueSource(
        strings = [
            "&prompt=login",
            "&state=again",
            "&workspace_id=1-1-1-1-1",
            "&purpose=system_delegation_pickup",
            "&provider_id=nobody",
            "&scope=a&scope=b",
            "&action=link&intent=5f0c1c1e-52a5-4c0f-9a51-0c6d2f6b7a11",
        ],
    )
    fun `an authorize request outside the closed form stays on this server`(extra: String) {
        val answer = get("/oauth2/authorize?" + ordinary() + extra)
        answer.statusCode() shouldBe 400
        answer.header("Location") shouldBe null
        json(answer) shouldContainExactly mapOf("error" to "invalid_request")
        backend.calls.shouldBeEmpty()
    }

    @ParameterizedTest
    @CsvSource(
        "response_type, token, unsupported_response_type",
        "response_type, '', invalid_request",
        "code_challenge_method, plain, invalid_request",
        "code_challenge, short, invalid_request",
        "client_id, 1-1-1-1-1, invalid_request",
        "redirect_uri, '', invalid_request",
        "state, '', invalid_request",
        "resource, '', invalid_request",
    )
    fun `a wrong or missing authorize value stays on this server`(
        name: String,
        value: String,
        error: String,
    ) {
        val answer = get("/oauth2/authorize?" + form(authorizeForm() + (name to value)))
        answer.statusCode() shouldBe 400
        json(answer) shouldContainExactly mapOf("error" to error)
        backend.calls.shouldBeEmpty()
    }

    @Test
    fun `a token is answered as a bearer that only its registered origin may read`() {
        backend.payer = ClientBudget.Registered(CLIENT, ORIGIN)
        val answer = post("/oauth2/token", codeForm(), "Origin" to ORIGIN)
        answer.statusCode() shouldBe 200
        val token = json(answer)
        token - "expires_in" shouldContainExactly
            mapOf("access_token" to "header.claims.signature", "token_type" to "Bearer", "scope" to "workspace")
        // The library counts the remaining whole seconds at the moment it writes.
        (token["expires_in"] in setOf(899, 900)) shouldBe true
        answer.header("Access-Control-Allow-Origin") shouldBe ORIGIN
        answer.header("Access-Control-Allow-Credentials") shouldBe null
        answer.headers().allValues("Vary") shouldContainExactly listOf("Origin")
        answer.header("Cache-Control").orEmpty() shouldContain "no-store"
        limiter.charged shouldContainExactly listOf("oauth-client" to 60)

        post("/oauth2/token", codeForm(), "Origin" to "https://other.example.test").header("Access-Control-Allow-Origin") shouldBe null
    }

    @Test
    fun `an unknown client pays with its address and a refusal keeps the protocol's own error`() {
        backend.onToken = { TokenOutcome.Refused(OauthError.INVALID_CLIENT) }
        val answer = post("/oauth2/token", codeForm())
        answer.statusCode() shouldBe 401
        json(answer) shouldContainExactly mapOf("error" to "invalid_client")
        limiter.charged shouldContainExactly listOf("oauth-ip" to 10)
    }

    @ParameterizedTest
    @CsvSource(
        "grant_type, refresh_token, unsupported_grant_type",
        "grant_type, urn:ietf:params:oauth:grant-type:jwt-bearer, unsupported_grant_type",
        "purpose, system_delegation, invalid_request",
        "purpose, '', invalid_request",
        "grant_type, '', invalid_request",
        "client_id, not-a-uuid, invalid_client",
        "code_verifier, short, invalid_request",
        "client_secret, hunter2, invalid_request",
        "code, '', invalid_request",
    )
    fun `a wrong token form reaches nothing and costs its sender`(
        name: String,
        value: String,
        error: String,
    ) {
        json(post("/oauth2/token", codeForm() + (name to value))) shouldContainExactly mapOf("error" to error)
        backend.calls.shouldBeEmpty()
        limiter.charged shouldContainExactly listOf("oauth-ip" to 10)
    }

    @Test
    fun `a form that is not one bounded form body is refused before it is read`() {
        listOf(
            send("POST", "/oauth2/token?grant_type=x", form(codeForm())),
            send("POST", "/oauth2/token", "{}", "Content-Type" to "application/json"),
            send("POST", "/oauth2/token", form(codeForm() + ("code" to "x".repeat(17_000)))),
            send("POST", "/oauth2/token", ""),
            post("/oauth2/token", codeForm(), "Authorization" to "Basic YTpi"),
            post("/oauth2/revoke", revokeForm(), "Authorization" to "Bearer abc"),
        ).forEach {
            it.statusCode() shouldBe 400
            json(it) shouldContainExactly mapOf("error" to "invalid_request")
        }
        backend.calls.shouldBeEmpty()
        limiter.charged shouldHaveSize 6
    }

    @Test
    fun `a service proves itself with a signed assertion of the one known type`() {
        val service = mapOf("grant_type" to "client_credentials", "resource" to "$ISSUER/api/system/v1/")
        val proof = mapOf("client_assertion_type" to ASSERTION_TYPE, "client_assertion" to "a.b.c")
        backend.payer = ClientBudget.Registered(CLIENT, null)
        post("/oauth2/token", service + proof).statusCode() shouldBe 200
        (backend.calls.single { it is TokenRequest } as TokenRequest.ClientCredentials).assertion shouldBe "a.b.c"

        json(post("/oauth2/token", service)) shouldContainExactly mapOf("error" to "invalid_client")
        json(post("/oauth2/token", service + proof + ("client_assertion_type" to "urn:other"))) shouldContainExactly
            mapOf("error" to "invalid_client")
        json(post("/oauth2/token", service + ("client_assertion" to "a.b.c"))) shouldContainExactly mapOf("error" to "invalid_request")
    }

    @Test
    fun `a pickup is asked with every selector, once, and reaches the backend whole`() {
        backend.onAuthorize = { _, _ -> AuthorizeOutcome.Code(RETURN, "the-code", "s1") }
        get("/oauth2/authorize?" + form(pickupForm())).statusCode() shouldBe 302
        val asked = requireNotNull((backend.calls.single() as AuthorizeRequest).pickup)
        asked.version shouldBe 3
        asked.kid shouldBe "backend-key-1"
        asked.channel shouldBe "REST"
        backend.reset()

        val wrong =
            SELECTORS.map { pickupForm() - it } +
                listOf("version" to "0", "version" to "03", "version" to "9999999999", "purpose" to "other", "backend_id" to "x").map {
                    pickupForm() + it
                } + listOf("scope" to "workspace", "provider_id" to CLIENT.toString()).map { pickupForm() + it }
        (wrong.map(::form) + (form(pickupForm()) + "&kid=again")).forEach { query ->
            json(get("/oauth2/authorize?$query")) shouldContainExactly mapOf("error" to "invalid_request")
        }
        backend.calls.shouldBeEmpty()
    }

    @Test
    fun `a redeemed pickup answers its subject token and nothing a resource would take`() {
        backend.payer = ClientBudget.Registered(CLIENT, ORIGIN)
        backend.onToken = { TokenOutcome.Subject("subject.token.value", Instant.ofEpochSecond(1_800_000_000), 2) }
        val answer = post("/oauth2/token", codeForm() + ("purpose" to "system_delegation_pickup"), "Origin" to ORIGIN)
        answer.statusCode() shouldBe 200
        json(answer) shouldContainExactly
            mapOf("subject_token" to "subject.token.value", "expires_at" to 1_800_000_000, "generation" to 2)
        answer.header("Cache-Control").orEmpty() shouldContain "no-store"
        answer.header("Access-Control-Allow-Origin") shouldBe ORIGIN
        (backend.calls.single() is TokenRequest.Pickup) shouldBe true
        limiter.charged shouldContainExactly listOf("oauth-client" to 60)
    }

    @Test
    fun `an exchange states the kind of token it takes and returns`() {
        backend.payer = ClientBudget.Registered(CLIENT, null)
        backend.onToken = { TokenOutcome.Issued(CLIENT, "header.claims.signature", 900, "workspace", exchanged = true) }
        val answer = post("/oauth2/token", exchangeForm())
        answer.statusCode() shouldBe 200
        json(answer) - "expires_in" shouldContainExactly
            mapOf(
                "access_token" to "header.claims.signature",
                "token_type" to "Bearer",
                "scope" to "workspace",
                "issued_token_type" to TOKEN_TYPE,
            )
        (backend.calls.single() as TokenRequest.Exchange).subjectToken shouldBe "s.s.s"
        limiter.charged shouldContainExactly listOf("oauth-client" to 60)

        backend.reset()
        mapOf(
            "subject_token_type" to "urn:ietf:params:oauth:token-type:id_token",
            "subject_token" to "",
            "actor_token" to "a.a.a",
            "audience" to "x",
        ).forEach { json(post("/oauth2/token", exchangeForm() + it.toPair())) shouldContainExactly mapOf("error" to "invalid_request") }
        json(post("/oauth2/token", exchangeForm() - setOf("client_assertion", "client_assertion_type"))) shouldContainExactly
            mapOf("error" to "invalid_client")
        backend.calls.shouldBeEmpty()
    }

    @Test
    fun `a revocation pays both budgets and says nothing about the token`() {
        backend.payer = ClientBudget.Registered(CLIENT, ORIGIN)
        val answer = post("/oauth2/revoke", revokeForm(), "Origin" to ORIGIN)
        answer.statusCode() shouldBe 200
        json(answer) shouldContainExactly emptyMap()
        answer.header("Access-Control-Allow-Origin") shouldBe ORIGIN
        limiter.charged shouldContainExactly listOf("oauth-ip" to 10, "oauth-client" to 60)

        limiter.reset()
        backend.reset()
        post("/oauth2/revoke", revokeForm()).statusCode() shouldBe 200
        limiter.charged shouldContainExactly listOf("oauth-ip" to 10)
    }

    @Test
    fun `a revocation from another origin than the registered one closes nothing`() {
        backend.payer = ClientBudget.Registered(CLIENT, ORIGIN)
        val answer = post("/oauth2/revoke", revokeForm(), "Origin" to "https://other.example.test")
        answer.statusCode() shouldBe 400
        answer.header("Access-Control-Allow-Origin") shouldBe null
        backend.calls.filterIsInstance<RevokeRequest>().shouldBeEmpty()

        json(post("/oauth2/revoke", revokeForm() + ("token_type_hint" to "refresh_token"))) shouldContainExactly
            mapOf("error" to "unsupported_token_type")
    }

    @Test
    fun `an exhausted or lost budget stops the request before the backend acts`() {
        limiter.decide = { bucket -> if (bucket == "oauth-ip") Decision.Exhausted(17) else Decision.Allowed }
        listOf(get("/oauth2/authorize?" + ordinary()), post("/oauth2/token", codeForm()), post("/oauth2/revoke", revokeForm())).forEach {
            it.statusCode() shouldBe 429
            it.header("Retry-After") shouldBe "17"
        }
        limiter.decide = { Decision.Unavailable("down") }
        backend.payer = ClientBudget.Registered(CLIENT, null)
        listOf(get("/oauth2/authorize?" + ordinary()), post("/oauth2/token", codeForm()), post("/oauth2/revoke", revokeForm())).forEach {
            it.statusCode() shouldBe 503
            json(it) shouldContainExactly mapOf("error" to "temporarily_unavailable")
        }
        backend.calls.shouldBeEmpty()
        get("/.well-known/oauth-authorization-server").statusCode() shouldBe 200
    }

    @Test
    fun `a client the store cannot read costs nothing and is told to retry`() {
        backend.payer = ClientBudget.Unavailable
        post("/oauth2/token", codeForm()).statusCode() shouldBe 503
        backend.calls.shouldBeEmpty()
    }

    @Test
    fun `an outage below a route answers in the protocol's terms`() {
        backend.onToken = { throw QueryTimeoutException("select secret_column") }
        val answer = post("/oauth2/token", codeForm())
        answer.statusCode() shouldBe 503
        json(answer) shouldContainExactly mapOf("error" to "temporarily_unavailable")
    }

    @ParameterizedTest
    @CsvSource(
        "POST, /oauth2/authorize",
        "GET, /oauth2/token",
        "PUT, /oauth2/token",
        "OPTIONS, /oauth2/token",
        "GET, /oauth2/revoke",
        "HEAD, /.well-known/system-jwks.json",
        "GET, /oauth2/authorize/",
        "GET, /oauth2/%61uthorize",
        "GET, /oauth2/authorize;x=1",
        "POST, /oauth2//token",
        "GET, /.well-known/oauth-authorization-server/tenant",
        "GET, /.well-known/oauth-protected-resource",
        "GET, /.well-known/business-jwks.json",
        "GET, /oauth2/jwks",
    )
    fun `another method or spelling of a route is not that route`(
        method: String,
        path: String,
    ) {
        val answer = send(method, path, if (method in setOf("POST", "PUT")) form(codeForm()) else null)
        answer.statusCode() shouldNotBe 200
        backend.calls.shouldBeEmpty()
        limiter.charged.shouldBeEmpty()
    }

    // --- requests ---

    private fun get(
        path: String,
        vararg headers: Pair<String, String>,
    ) = send("GET", path, null, *headers)

    private fun post(
        path: String,
        form: Map<String, String>,
        vararg headers: Pair<String, String>,
    ) = send("POST", path, form(form), *headers)

    private fun send(
        method: String,
        path: String,
        body: String?,
        vararg headers: Pair<String, String>,
    ): HttpResponse<String> {
        val content = body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody()
        val request = HttpRequest.newBuilder(URI("http://localhost:$port$path")).method(method, content)
        if (body != null && headers.none { it.first == "Content-Type" }) request.header("Content-Type", "application/x-www-form-urlencoded")
        headers.forEach { (name, value) -> request.header(name, value) }
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun HttpResponse<*>.header(name: String): String? = headers().firstValue(name).orElse(null)

    @Suppress("UNCHECKED_CAST")
    private fun json(response: HttpResponse<String>): Map<String, Any> =
        MAPPER.readValue(response.body(), Map::class.java) as Map<String, Any>

    private fun form(values: Map<String, String>) =
        values.entries.joinToString("&") { (name, value) -> "$name=${URLEncoder.encode(value, Charsets.UTF_8)}" }

    private fun ordinary() = form(authorizeForm())

    private fun authorizeForm() =
        mapOf(
            "response_type" to "code",
            "client_id" to CLIENT.toString(),
            "redirect_uri" to RETURN,
            "state" to "s1",
            "code_challenge_method" to "S256",
            "code_challenge" to "A".repeat(43),
            "resource" to "$ISSUER/api/system/v1/",
        )

    private fun codeForm() =
        mapOf(
            "grant_type" to "authorization_code",
            "code" to "C".repeat(43),
            "client_id" to CLIENT.toString(),
            "redirect_uri" to RETURN,
            "resource" to "$ISSUER/api/system/v1/",
            "code_verifier" to "V".repeat(43),
        )

    private fun pickupForm() =
        authorizeForm() +
            mapOf(
                "purpose" to "system_delegation_pickup",
                "workspace_id" to CLIENT.toString(),
                "backend_id" to CLIENT.toString(),
                "kid" to "backend-key-1",
                "resource_id" to CLIENT.toString(),
                "operation_id" to "dashboard.op",
                "version" to "3",
                "channel" to "REST",
                "action" to "dashboard.execute",
            )

    private fun exchangeForm() =
        mapOf(
            "grant_type" to "urn:ietf:params:oauth:grant-type:token-exchange",
            "client_assertion_type" to ASSERTION_TYPE,
            "client_assertion" to "a.b.c",
            "subject_token" to "s.s.s",
            "subject_token_type" to TOKEN_TYPE,
            "resource" to "$ISSUER/api/system/v1/",
        )

    private fun revokeForm() = mapOf("token" to "a.b.c", "client_id" to CLIENT.toString())

    /** Records what reaches it and answers as scripted. */
    class ScriptedBackend : OauthBackend {
        val calls = CopyOnWriteArrayList<Any>()
        val signIns = CopyOnWriteArrayList<PresentedSignIn?>()

        @Volatile lateinit var payer: ClientBudget

        @Volatile lateinit var onAuthorize: (AuthorizeRequest, PresentedSignIn?) -> AuthorizeOutcome

        @Volatile lateinit var onResume: (String?, PresentedSignIn?) -> AuthorizeOutcome

        @Volatile lateinit var onToken: (TokenRequest) -> TokenOutcome

        init {
            reset()
        }

        fun reset() {
            calls.clear()
            signIns.clear()
            payer = ClientBudget.Unknown
            onAuthorize = { _, _ -> AuthorizeOutcome.Local(OauthError.INVALID_REQUEST) }
            onResume = { _, _ -> AuthorizeOutcome.NothingToResume }
            onToken = { TokenOutcome.Issued(CLIENT, "header.claims.signature", 900, "workspace") }
        }

        override fun clientBudget(
            clientId: UUID?,
            assertion: String?,
            endpoint: ClientEndpoint,
        ): ClientBudget = payer

        override fun authorize(
            request: AuthorizeRequest,
            signIn: PresentedSignIn?,
        ): AuthorizeOutcome {
            calls += request
            signIns.add(signIn)
            return onAuthorize(request, signIn)
        }

        override fun resume(
            locator: String?,
            signIn: PresentedSignIn?,
        ): AuthorizeOutcome = onResume(locator, signIn)

        override fun token(
            request: TokenRequest,
            correlationId: String,
        ): TokenOutcome {
            calls += request
            return onToken(request)
        }

        override fun revoke(
            request: RevokeRequest,
            correlationId: String,
        ): RevokeOutcome {
            calls += request
            return RevokeOutcome.Done
        }
    }

    /** Records each charge by bucket and limit, and decides as scripted. */
    class ScriptedLimiter : AuthAdmissionLimiter {
        val charged = CopyOnWriteArrayList<Pair<String, Int>>()

        @Volatile var decide: (String) -> Decision = { Decision.Allowed }

        fun reset() {
            charged.clear()
            decide = { Decision.Allowed }
        }

        override fun tryAcquire(
            bucket: String,
            key: String,
            limitPerMinute: Int,
        ): Decision {
            charged += bucket to limitPerMinute
            return decide(bucket)
        }
    }

    @TestConfiguration
    class Issuer {
        @Bean
        fun scriptedBackend() = ScriptedBackend()

        @Bean
        @Primary
        fun scriptedLimiter() = ScriptedLimiter()

        @Bean(OauthHttpConfiguration.SYSTEM_KEYS)
        fun systemIssuerSigningKeys(jdbc: NamedParameterJdbcTemplate): IssuerSigningKeys =
            IssuerSigningKeys(
                IssuerSigningKeyRepository(jdbc, OauthSide.SYSTEM),
                IssuerKeyFactory(TestMfaSupport.sealer, OauthSide.SYSTEM),
            )
    }

    private companion object {
        const val ISSUER = "https://dp.example.com"
        const val RETURN = "https://app.example.test/callback"
        const val ORIGIN = "https://app.example.test"
        const val ASSERTION_TYPE = "urn:ietf:params:oauth:client-assertion-type:jwt-bearer"
        const val TOKEN_TYPE = "urn:ietf:params:oauth:token-type:access_token"
        val SELECTORS = listOf("workspace_id", "backend_id", "kid", "resource_id", "operation_id", "version", "channel", "action")
        val LOCATOR = "L".repeat(43)
        val CLIENT: UUID = UUID.fromString("5f0c1c1e-52a5-4c0f-9a51-0c6d2f6b7a11")
        val MAPPER = ObjectMapper()

        val HTTP: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
        val JWT_SECRET: String = Base64.getEncoder().encodeToString(ByteArray(32) { (it + 11).toByte() })

        @JvmStatic
        @DynamicPropertySource
        fun props(registry: DynamicPropertyRegistry) {
            registry.add("spring.datasource.url") { SharedPostgres.postgres.jdbcUrl }
            registry.add("spring.datasource.username") { MetadataLogins.RUNTIME }
            registry.add("spring.datasource.password") { SharedPostgres.postgres.password }
            registry.add("datapipelines.jwt.secret") { JWT_SECRET }
            registry.add("datapipelines.auth.base-url") { ISSUER }
            registry.add("datapipelines.auth.oauth.enabled") { "true" }
            registry.add("datapipelines.auth.local.enabled") { "true" }
        }
    }
}
