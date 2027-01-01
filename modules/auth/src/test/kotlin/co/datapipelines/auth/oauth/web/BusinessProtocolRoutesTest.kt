package co.datapipelines.auth.oauth.web

import co.datapipelines.auth.AuthAdmissionLimiter.Decision
import co.datapipelines.auth.MetadataLogins
import co.datapipelines.auth.SharedPostgres
import co.datapipelines.auth.TestMfaSupport
import co.datapipelines.auth.business.BusinessAuthSchema
import co.datapipelines.auth.oauth.AuthorizeOutcome
import co.datapipelines.auth.oauth.BusinessCallback
import co.datapipelines.auth.oauth.BusinessOpenOutcome
import co.datapipelines.auth.oauth.BusinessOpenRequest
import co.datapipelines.auth.oauth.BusinessSignInBackend
import co.datapipelines.auth.oauth.ClientBudget
import co.datapipelines.auth.oauth.IssuerKeyFactory
import co.datapipelines.auth.oauth.IssuerSigningKeyRepository
import co.datapipelines.auth.oauth.IssuerSigningKeys
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.auth.oauth.OpenedSelection
import co.datapipelines.auth.oauth.OriginStanding
import co.datapipelines.auth.oauth.ProvidersOutcome
import co.datapipelines.auth.oauth.SignInProvider
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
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
import org.springframework.dao.QueryTimeoutException
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.CannotCreateTransactionException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The HTTP half of the Business sign-in over the real chains and a scripted backend (#1239 §A.2, Security): what reaches the
 * backend, who pays, and which page may read an answer. The decisions themselves have their suites in `modules/application`.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(OauthProtocolRoutesTest.Issuer::class, BusinessProtocolRoutesTest.Business::class)
class BusinessProtocolRoutesTest {
    @LocalServerPort
    private var port = 0

    @Autowired
    private lateinit var backend: ScriptedSignIn

    @Autowired
    private lateinit var issuer: ScriptedBackend

    @Autowired
    private lateinit var limiter: ScriptedLimiter

    @BeforeEach
    fun reset() {
        backend.reset()
        issuer.reset()
        limiter.reset()
    }

    // ------------------------------------------------------------------ the public documents

    @Test
    fun `the documents name both resources, are readable by any page and cost nobody anything`() {
        val metadata = get("/.well-known/oauth-protected-resource/api/business/v1/", "Origin" to "https://anyone.example")
        json(metadata) shouldBe
            tree(
                """{"resource":"$ISSUER/api/business/v1/","authorization_servers":["$ISSUER"],
                   "scopes_supported":["business:session"],"bearer_methods_supported":["header"]}""",
            )
        json(get("/.well-known/business-jwks.json")) shouldBe tree("""{"keys":[]}""")
        val document = json(get("/.well-known/oauth-authorization-server"))
        document["protected_resources"] shouldBe tree("""["$ISSUER/api/system/v1/","$ISSUER/api/business/v1/"]""")
        document["scopes_supported"] shouldBe tree("""["workspace","system","business:session"]""")
        listOf(metadata, get("/.well-known/business-jwks.json"), get("/.well-known/system-jwks.json")).forEach {
            it.header("Access-Control-Allow-Origin") shouldBe "*"
            it.header("Access-Control-Allow-Credentials") shouldBe null
        }
        limiter.charged.shouldBeEmpty()
    }

    // ------------------------------------------------------------------ the provider list

    @Test
    fun `the provider list shows id and label in the order given, to the application's own page and without credentials`() {
        val answer = get(providers(), "Origin" to ORIGIN)
        answer.statusCode() shouldBe 200
        json(answer) shouldBe
            tree("""{"providers":[{"provider_id":"$PROVIDER","label":"Corp"},{"provider_id":"$CLIENT","label":"Zeta"}]}""")
        answer.header("Access-Control-Allow-Origin") shouldBe ORIGIN
        answer.header("Access-Control-Allow-Credentials") shouldBe null
        answer.headers().allValues("Vary") shouldContainExactly listOf("Origin")
        answer.header("Cache-Control").orEmpty() shouldContain "no-store"
        limiter.charged shouldContainExactly listOf("oauth-ip" to 10)
        // A native application sends no origin.
        get(providers()).header("Access-Control-Allow-Origin") shouldBe null
    }

    @Test
    fun `another page, an unknown client and an outage get no list`() {
        val foreign = get(providers(), "Origin" to "https://other.example.test")
        refusal(foreign) shouldBe (403 to "application.not_allowed")
        foreign.header("Access-Control-Allow-Origin") shouldBe null
        foreign.body() shouldNotContain "Corp"
        backend.onProviders = { ProvidersOutcome.Refused }
        refusal(get(providers())) shouldBe (403 to "application.not_allowed")
        backend.onProviders = { ProvidersOutcome.Unavailable }
        refusal(get(providers())) shouldBe (503 to "application.unavailable")
        backend.onProviders = { throw QueryTimeoutException("select secret_column") }
        val outage = get(providers())
        refusal(outage) shouldBe (503 to "application.unavailable")
        outage.body() shouldNotContain "secret_column"
        backend.onProviders = { throw CannotCreateTransactionException("no connection") }
        refusal(get(providers())) shouldBe (503 to "application.unavailable")
    }

    @ParameterizedTest
    @ValueSource(
        strings = ["", "?client_id=corp&resource=r", "?resource=r", "?client_id=$CLIENT_ID", "?client_id=$CLIENT_ID&resource=r&x=1"],
    )
    fun `a provider list outside its form is refused after its address paid`(query: String) {
        refusal(get("/api/business/v1/providers$query")) shouldBe (400 to "application.invalid_input")
        backend.calls.shouldBeEmpty()
        limiter.charged shouldContainExactly listOf("oauth-ip" to 10)
    }

    // ------------------------------------------------------------------ the provider's return

    @Test
    fun `a return reaches the backend with this browser's attempt and leaves for the application`() {
        backend.onCallback = { AuthorizeOutcome.Code(RETURN, "the-code", "s1") }
        val answer = get("/oauth2/business/callback/corp?state=st&code=c&iss=https%3A%2F%2Fidp&session_state=x", "Cookie" to ATTEMPT)
        answer.statusCode() shouldBe 302
        answer.header("Location") shouldBe "$RETURN?code=the-code&state=s1&iss=https%3A%2F%2Fdp.example.com"
        answer.header("Referrer-Policy") shouldBe "no-referrer"
        val seen = backend.calls.single() as BusinessCallback
        listOf(seen.registrationId, seen.state, seen.code, seen.issuer, seen.locator) shouldBe
            listOf("corp", "st", "c", "https://idp", LOCATOR)
        // Opening the session reads the attempt once more, so the return leaves the cookie where it is.
        answer
            .headers()
            .allValues("Set-Cookie")
            .filter { it.startsWith("__Host-dp_business") }
            .shouldBeEmpty()
        limiter.charged shouldContainExactly listOf("oauth-ip" to 10)
    }

    @Test
    fun `a finished link sign-in returns with nothing to redeem and keeps the attempt cookie`() {
        backend.onCallback = { AuthorizeOutcome.LinkCompleted("$RETURN?x=1", "s 1") }
        val answer = get("/oauth2/business/callback/corp?state=st&code=c", "Cookie" to ATTEMPT)
        answer.statusCode() shouldBe 302
        answer.header("Location") shouldBe "$RETURN?x=1&state=s%201&iss=https%3A%2F%2Fdp.example.com"
        answer.header("Cache-Control").orEmpty() shouldContain "no-store"
        answer
            .headers()
            .allValues("Set-Cookie")
            .filter { it.startsWith("__Host-dp_business") }
            .shouldBeEmpty()
        backend.onCallback = { AuthorizeOutcome.LinkCompleted(RETURN, "s1") }
        get("/oauth2/business/callback/corp?state=st&code=c", "Cookie" to ATTEMPT).header("Location") shouldBe
            "$RETURN?state=s1&iss=https%3A%2F%2Fdp.example.com"
    }

    @Test
    fun `an unverified return stays on this server and an error of the provider carries no code`() {
        backend.onCallback = { AuthorizeOutcome.Local(OauthError.INVALID_REQUEST) }
        val refused = get("/oauth2/business/callback/corp?state=st&error=access_denied")
        refusal(refused) shouldBe (400 to "application.invalid_input")
        refused.header("Location") shouldBe null
        (backend.calls.single() as BusinessCallback).run { listOf(code, issuer, locator) } shouldBe listOf(null, null, null)
        backend.onCallback = { AuthorizeOutcome.Local(OauthError.TEMPORARILY_UNAVAILABLE) }
        refusal(get("/oauth2/business/callback/corp?state=st&code=c")) shouldBe (503 to "application.unavailable")
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "",
            "?state=st",
            "?code=c",
            "?state=st&code=c&error=e",
            "?state=st&state=st&code=c",
            "?state=st&code=c&code=d",
            "?state=&code=c",
        ],
    )
    fun `a return that does not say one thing reaches nobody`(query: String) {
        refusal(get("/oauth2/business/callback/corp$query")) shouldBe (400 to "application.invalid_input")
        backend.calls.shouldBeEmpty()
    }

    @Test
    fun `an over-long state and two attempt cookies are no attempt`() {
        refusal(get("/oauth2/business/callback/corp?code=c&state=" + "s".repeat(1025))) shouldBe (400 to "application.invalid_input")
        get("/oauth2/business/callback/corp?state=st&code=c", "Cookie" to "$ATTEMPT; __Host-dp_business_attempt=${"M".repeat(43)}")
        (backend.calls.single() as BusinessCallback).locator shouldBe null
    }

    // ------------------------------------------------------------------ the opening

    @Test
    fun `an opened session is answered once, with a cookie of its client alone`() {
        val answer = open()
        answer.statusCode() shouldBe 200
        json(answer) shouldBe
            tree(
                """{"state":"ACTIVE","context_revision":3,"page_proof":"dpa_proof_p","session_bearer":"dpa_session_b",
                   "expires_at":${END.epochSecond},"selected":{"principal_id":"$PROVIDER","assignment_id":"$CLIENT",
                   "role":"reader","scope":"tenant","tenant_id":"$PROVIDER"}}""",
            )
        val cookie = answer.headers().allValues("Set-Cookie").single { it.startsWith("__Host-dpa-") }
        listOf("__Host-dpa-$CLIENT=$LOCATOR", "Path=/", "Secure", "HttpOnly", "SameSite=Strict").forEach { cookie shouldContain it }
        cookie shouldNotContain "Domain"
        answer.header("Access-Control-Allow-Origin") shouldBe ORIGIN
        answer.header("Access-Control-Allow-Credentials") shouldBe "true"
        answer.headers().allValues("Vary") shouldContainExactly listOf("Origin")
        answer.header("Cache-Control").orEmpty() shouldContain "no-store"
        limiter.charged shouldContainExactly listOf("oauth-client" to 60)
    }

    @Test
    fun `the backend is given the grant, the origin, and the session cookies of every client`() {
        val other = UUID.randomUUID()
        val cookies = "__Host-dpa-$CLIENT=$LOCATOR; __Host-dpa-$other=${"N".repeat(43)}; $ATTEMPT; __Host-dpa-corp=$LOCATOR"
        open("Cookie" to cookies)
        val seen = backend.calls.single() as BusinessOpenRequest
        listOf(seen.openingGrant, seen.origin, seen.attemptLocator) shouldBe listOf(GRANT, ORIGIN, LOCATOR)
        seen.sessionLocators shouldBe mapOf(CLIENT to LOCATOR, other to "N".repeat(43))
        seen.toString() shouldNotContain GRANT
    }

    @Test
    fun `a restricted session shows no selection`() {
        backend.onOpen = { opened("CHOOSING", null) }
        json(open()).has("selected") shouldBe false
    }

    @Test
    fun `only the browser of the earlier session learns where to follow its end`() {
        backend.onOpen = { BusinessOpenOutcome.Conflict("$ISSUER/api/business/v1/transitions/7", "dpa_status_x") }
        val known = open()
        refusal(known) shouldBe (409 to "application.conflict")
        known.header("Location") shouldBe "$ISSUER/api/business/v1/transitions/7"
        known.header("X-Transition-Proof") shouldBe "dpa_status_x"
        known.header("Access-Control-Expose-Headers") shouldBe "Location, X-Transition-Proof"
        json(known)["error"]["details"] shouldBe tree("{}")
        known.body() shouldNotContain "dpa_status_x"
        backend.onOpen = { BusinessOpenOutcome.Conflict(null, null) }
        val unknown = open()
        refusal(unknown) shouldBe (409 to "application.conflict")
        listOf("Location", "X-Transition-Proof").forEach { unknown.header(it) shouldBe null }
        listOf(known, unknown).forEach { sessionCookies(it).shouldBeEmpty() }
    }

    @Test
    fun `a spent grant and an outage answer their kind and open nothing`() {
        backend.onOpen = { BusinessOpenOutcome.Refused }
        val refused = open()
        refusal(refused) shouldBe (401 to "application.invalid_token")
        refused.header("WWW-Authenticate") shouldBe "Bearer error=\"invalid_token\""
        backend.onOpen = { BusinessOpenOutcome.Unavailable }
        val outage = open()
        refusal(outage) shouldBe (503 to "application.unavailable")
        listOf(refused, outage).forEach { sessionCookies(it).shouldBeEmpty() }
    }

    @ParameterizedTest
    @ValueSource(
        strings = ["", "Bearer", "Bearer dpa_open_short", "Basic abc", "bearer $GRANT", "Bearer $GRANT x", "Bearer dpa_session_$SECRET"],
    )
    fun `anything but one opening grant is no credential and costs its address`(authorization: String) {
        val answer = send("POST", OPEN, "{}", "Origin" to ORIGIN, "Content-Type" to JSON, "Authorization" to authorization)
        refusal(answer) shouldBe (401 to "application.invalid_token")
        answer.header("Access-Control-Allow-Origin") shouldBe null
        backend.calls.shouldBeEmpty()
        limiter.charged shouldContainExactly listOf("oauth-ip" to 10)
    }

    @ParameterizedTest
    @CsvSource(
        "application/json, '{\"a\":1}'",
        "application/json, '[]'",
        "application/json, '{} {}'",
        "application/json, '{'",
        "application/json, ''",
        "text/plain, '{}'",
        "application/x-www-form-urlencoded, '{}'",
    )
    fun `an opening takes the empty object as JSON and nothing else`(
        type: String,
        body: String,
    ) {
        val answer = send("POST", OPEN, body, "Origin" to ORIGIN, "Content-Type" to type, "Authorization" to "Bearer $GRANT")
        refusal(answer) shouldBe (400 to "application.invalid_input")
        backend.calls.shouldBeEmpty()
    }

    @Test
    fun `an opening without an origin, with a query, over the size or of another page opens nothing for a reader`() {
        refusal(send("POST", OPEN, "{}", "Content-Type" to JSON, "Authorization" to "Bearer $GRANT")) shouldBe
            (400 to "application.invalid_input")
        limiter.charged shouldContainExactly listOf("oauth-ip" to 10)
        refusal(send("POST", "$OPEN?a=1", "{}", *headers())) shouldBe (400 to "application.invalid_input")
        val padded = "{" + " ".repeat(16_383) + "}"
        refusal(send("POST", OPEN, padded, *headers())) shouldBe (413 to "application.too_large")
        backend.calls.shouldBeEmpty()

        backend.payer = ClientBudget.Registered(CLIENT, "https://registered.example.test")
        backend.onOpen = { BusinessOpenOutcome.Refused }
        val foreign = open()
        refusal(foreign) shouldBe (401 to "application.invalid_token")
        foreign.header("Access-Control-Allow-Origin") shouldBe null
        foreign.header("Access-Control-Allow-Credentials") shouldBe null
    }

    @Test
    fun `only the page of a registration that still stands may read an opening or its refusal`() {
        val readers = { answer: HttpResponse<String> ->
            listOf("Access-Control-Allow-Origin", "Access-Control-Allow-Credentials").map { answer.header(it) }
        }
        listOf({ opened("ACTIVE", null) }, { BusinessOpenOutcome.Refused }).forEach { outcome ->
            backend.onOpen = { outcome() }
            backend.payer = ClientBudget.Registered(CLIENT, ORIGIN)
            readers(open()) shouldContainExactly listOf(ORIGIN, "true")
            backend.payer = ClientBudget.Registered(CLIENT, "https://registered.example.test")
            readers(open()) shouldContainExactly listOf(null, null)
            backend.payer = ClientBudget.Unknown
            readers(open()) shouldContainExactly listOf(null, null)
        }
    }

    @Test
    fun `an unknown grant is charged to its address and an unreadable one runs nothing`() {
        backend.payer = ClientBudget.Unknown
        backend.onOpen = { BusinessOpenOutcome.Refused }
        refusal(open()) shouldBe (401 to "application.invalid_token")
        limiter.charged shouldContainExactly listOf("oauth-ip" to 10)
        backend.reset()
        backend.payer = ClientBudget.Unavailable
        refusal(open()) shouldBe (503 to "application.unavailable")
        backend.calls.shouldBeEmpty()
    }

    // ------------------------------------------------------------------ budgets and the preflight

    @Test
    fun `an exhausted or lost budget answers before anything protected runs`() {
        val requests =
            mapOf(
                "list" to { get(providers()) },
                "return" to { get("/oauth2/business/callback/corp?state=s&code=c") },
                "open" to { open() },
            )
        requests.forEach { (name, send) ->
            withClue(name) {
                limiter.decide = { Decision.Exhausted(17) }
                val limited = send()
                refusal(limited) shouldBe (429 to "application.rate_limited")
                limited.header("Retry-After") shouldBe "17"
                limiter.decide = { Decision.Unavailable("redis") }
                refusal(send()) shouldBe (503 to "application.unavailable")
            }
        }
        backend.calls.shouldBeEmpty()
    }

    @Test
    fun `the preflight allows a registered origin exactly what the opening takes`() {
        val answer = preflight(ORIGIN, "authorization, Content-Type,accept")
        answer.statusCode() shouldBe 204
        answer.header("Access-Control-Allow-Origin") shouldBe ORIGIN
        answer.header("Access-Control-Allow-Credentials") shouldBe "true"
        answer.header("Access-Control-Allow-Methods") shouldBe "POST"
        answer.header("Access-Control-Allow-Headers") shouldBe "Authorization, Content-Type, Accept"
        answer.headers().allValues("Vary") shouldContainExactly listOf("Origin")
        limiter.charged.shouldBeEmpty()
    }

    @Test
    fun `a preflight for more, or from an unregistered origin, allows nothing`() {
        val refused = mutableListOf(preflight(ORIGIN, "x-page-context"), preflight(ORIGIN, "authorization", method = "DELETE"))
        backend.standing = OriginStanding.UNKNOWN
        refused += preflight(ORIGIN, "authorization")
        refused.forEach {
            refusal(it) shouldBe (403 to "application.not_allowed")
            it.header("Access-Control-Allow-Origin") shouldBe null
        }
        backend.standing = OriginStanding.UNAVAILABLE
        refusal(preflight(ORIGIN, "authorization")) shouldBe (503 to "application.unavailable")
    }

    @ParameterizedTest
    @CsvSource(
        "POST, /api/business/v1/providers",
        "GET, /api/business/v1/open",
        "GET, /api/business/v1/",
        "GET, /oauth2/business/callback/",
        "GET, /oauth2/business/callback/Corp",
        "GET, /oauth2/business/callback/corp/more",
        "OPTIONS, /api/business/v1/providers",
    )
    fun `another method or spelling is no route of the issuer`(
        method: String,
        path: String,
    ) {
        val answer = send(method, path, if (method == "POST") "{}" else null, "Content-Type" to JSON)
        withClue("${answer.statusCode()}") { (answer.statusCode() in setOf(302, 401, 403, 404, 405)) shouldBe true }
        answer.header("Content-Security-Policy") shouldNotBe OauthHttpConfiguration.PROTOCOL_CSP
        backend.calls.shouldBeEmpty()
    }

    // ------------------------------------------------------------------ authorize of a Business person

    @Test
    fun `an authorization that needs a provider leaves with this attempt's own cookie`() {
        issuer.onAuthorize = { _, _ -> AuthorizeOutcome.UpstreamRequired("https://idp.example/authorize?x=1", LOCATOR, 600) }
        val answer =
            get(
                "/oauth2/authorize?response_type=code&client_id=$CLIENT&redirect_uri=https%3A%2F%2Fapp.example.test%2Fcallback&state=s" +
                    "&code_challenge_method=S256&code_challenge=${"A".repeat(43)}&resource=https%3A%2F%2Fapp.example.test%2Fapi",
            )
        answer.header("Location") shouldBe "https://idp.example/authorize?x=1"
        val cookie = answer.headers().allValues("Set-Cookie").single { it.startsWith("__Host-dp_business_attempt=") }
        listOf(LOCATOR, "Max-Age=600", "Path=/", "Secure", "HttpOnly", "SameSite=Lax").forEach { cookie shouldContain it }
        cookie shouldNotContain "Domain"
    }

    // ------------------------------------------------------------------ helpers

    private fun providers() = "/api/business/v1/providers?client_id=$CLIENT&resource=https%3A%2F%2Fapp.example.test%2Fapi"

    private fun headers() = arrayOf("Origin" to ORIGIN, "Content-Type" to JSON, "Authorization" to "Bearer $GRANT")

    private fun open(vararg more: Pair<String, String>) = send("POST", OPEN, "{}", *headers(), *more)

    private fun preflight(
        origin: String,
        headers: String,
        method: String = "POST",
    ) = send(
        "OPTIONS",
        OPEN,
        null,
        "Origin" to origin,
        "Access-Control-Request-Method" to method,
        "Access-Control-Request-Headers" to headers,
    )

    private fun get(
        path: String,
        vararg headers: Pair<String, String>,
    ) = send("GET", path, null, *headers)

    private fun send(
        method: String,
        path: String,
        body: String?,
        vararg headers: Pair<String, String>,
    ): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI("http://localhost:$port$path"))
        val publisher = body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody()
        headers.forEach { (name, value) -> request.header(name, value) }
        return HTTP.send(request.method(method, publisher).build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun HttpResponse<*>.header(name: String): String? = headers().firstValue(name).orElse(null)

    private fun sessionCookies(answer: HttpResponse<*>) = answer.headers().allValues("Set-Cookie").filter { it.startsWith("__Host-dpa-") }

    private fun json(answer: HttpResponse<String>): JsonNode = MAPPER.readTree(answer.body())

    private fun tree(text: String): JsonNode = MAPPER.readTree(text)

    private fun refusal(answer: HttpResponse<String>) = answer.statusCode() to json(answer).path("error").path("code").asText()

    /** Records what reaches it and answers as scripted. */
    class ScriptedSignIn : BusinessSignInBackend {
        val calls = CopyOnWriteArrayList<Any>()

        @Volatile lateinit var payer: ClientBudget

        @Volatile lateinit var standing: OriginStanding

        @Volatile lateinit var onProviders: () -> ProvidersOutcome

        @Volatile lateinit var onCallback: (BusinessCallback) -> AuthorizeOutcome

        @Volatile lateinit var onOpen: (BusinessOpenRequest) -> BusinessOpenOutcome

        init {
            reset()
        }

        fun reset() {
            calls.clear()
            payer = ClientBudget.Registered(CLIENT, ORIGIN)
            standing = OriginStanding.REGISTERED
            onProviders = { ProvidersOutcome.Listed(ORIGIN, listOf(SignInProvider(PROVIDER, "Corp"), SignInProvider(CLIENT, "Zeta"))) }
            onCallback = { AuthorizeOutcome.Local(OauthError.INVALID_REQUEST) }
            onOpen = { opened("ACTIVE", OpenedSelection(PROVIDER, CLIENT, "reader", "tenant", PROVIDER)) }
        }

        override fun providers(
            clientId: UUID,
            resource: String,
        ): ProvidersOutcome {
            calls += resource
            return onProviders()
        }

        override fun callback(callback: BusinessCallback): AuthorizeOutcome {
            calls += callback
            return onCallback(callback)
        }

        override fun openingClient(openingGrant: String): ClientBudget = payer

        override fun origin(origin: String): OriginStanding = standing

        override fun open(request: BusinessOpenRequest): BusinessOpenOutcome {
            calls += request
            return onOpen(request)
        }
    }

    @TestConfiguration
    class Business {
        @Bean
        fun scriptedSignIn() = ScriptedSignIn()

        @Bean(BusinessOauthHttpConfiguration.BUSINESS_KEYS)
        fun businessIssuerSigningKeys(jdbc: NamedParameterJdbcTemplate): IssuerSigningKeys =
            IssuerSigningKeys(
                IssuerSigningKeyRepository(jdbc, OauthSide.BUSINESS),
                IssuerKeyFactory(TestMfaSupport.sealer, OauthSide.BUSINESS),
            )
    }

    private companion object {
        const val ISSUER = "https://dp.example.com"
        const val ORIGIN = "https://app.example.test"
        const val RETURN = "https://app.example.test/callback"
        const val OPEN = "/api/business/v1/open"
        const val JSON = "application/json"
        const val SECRET = "GGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGG"
        const val GRANT = "dpa_open_$SECRET"
        const val CLIENT_ID = "5f0c1c1e-52a5-4c0f-9a51-0c6d2f6b7a11"
        val LOCATOR = "L".repeat(43)
        val ATTEMPT = "__Host-dp_business_attempt=$LOCATOR"
        val CLIENT: UUID = UUID.fromString(CLIENT_ID)
        val PROVIDER: UUID = UUID.fromString("5f0c1c1e-52a5-4c0f-9a51-0c6d2f6b7a22")
        val END: Instant = Instant.now().plusSeconds(900)
        val MAPPER = ObjectMapper()
        val HTTP: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
        val JWT_SECRET: String = Base64.getEncoder().encodeToString(ByteArray(32) { (it + 11).toByte() })

        fun opened(
            state: String,
            selected: OpenedSelection?,
        ) = BusinessOpenOutcome.Opened(CLIENT, state, 3, LOCATOR, "dpa_session_b", "dpa_proof_p", END, END.plusSeconds(60), selected)

        @JvmStatic
        @DynamicPropertySource
        fun props(registry: DynamicPropertyRegistry) {
            val schema = BusinessAuthSchema.create("business_routes_1239")
            registry.add("spring.datasource.url") { requireNotNull((schema.runtime.dataSource as DriverManagerDataSource).url) }
            registry.add("spring.datasource.username") { MetadataLogins.RUNTIME }
            registry.add("spring.datasource.password") { SharedPostgres.postgres.password }
            registry.add("datapipelines.jwt.secret") { JWT_SECRET }
            registry.add("datapipelines.auth.base-url") { ISSUER }
            registry.add("datapipelines.auth.oauth.enabled") { "true" }
            registry.add("datapipelines.business.enabled") { "true" }
            registry.add("datapipelines.auth.local.enabled") { "true" }
        }
    }
}
