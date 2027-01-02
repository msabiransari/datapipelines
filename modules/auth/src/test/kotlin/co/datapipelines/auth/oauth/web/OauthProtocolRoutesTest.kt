package co.datapipelines.auth.oauth.web

import co.datapipelines.auth.AuthAdmissionLimiter.Decision
import co.datapipelines.auth.JwtService
import co.datapipelines.auth.MetadataLogins
import co.datapipelines.auth.MfaRepository
import co.datapipelines.auth.SharedPostgres
import co.datapipelines.auth.TestMfaSupport
import co.datapipelines.auth.oauth.AuthorizeOutcome
import co.datapipelines.auth.oauth.AuthorizeRequest
import co.datapipelines.auth.oauth.ClientBudget
import co.datapipelines.auth.oauth.IssuerKeyFactory
import co.datapipelines.auth.oauth.IssuerSigningKeyRepository
import co.datapipelines.auth.oauth.IssuerSigningKeys
import co.datapipelines.auth.oauth.ManagementSession
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.auth.oauth.RevokeOutcome
import co.datapipelines.auth.oauth.RevokeRequest
import co.datapipelines.auth.oauth.TokenOutcome
import co.datapipelines.auth.oauth.TokenRequest
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.maps.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.spyk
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
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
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

    @Autowired
    private lateinit var store: MfaRepository

    @Autowired
    private lateinit var jwt: JwtService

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
        val sessions = CopyOnWriteArrayList<ManagementSession>()
        backend.onAuthorize = { _, session ->
            sessions += session.read()
            AuthorizeOutcome.Code("$RETURN?a=1", "the-code", "s &#=1")
        }
        val answer = get("/oauth2/authorize?" + ordinary())
        answer.statusCode() shouldBe 302
        answer.header("Location") shouldBe "$RETURN?a=1&code=the-code&state=s%20%26%23%3D1&iss=https%3A%2F%2Fdp.example.com"
        answer.header("Cache-Control").orEmpty() shouldContain "no-store"
        answer.header("Referrer-Policy") shouldBe "no-referrer"
        sessions shouldContainExactly listOf(ManagementSession.Absent)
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

    @Test
    fun `the route itself never reads, judges or clears a management session`() {
        val sessions = ScriptedSessions(store, jwt)
        backend.onAuthorize = { request, _ ->
            if (request.resource == BUSINESS) AuthorizeOutcome.UpstreamRequired(PROVIDER, LOCATOR, 600) else INVALID_SIDE
        }
        val queries =
            listOf(
                "?" + form(authorizeForm() + ("resource" to BUSINESS)),
                "?" + form(authorizeForm() + ("resource" to "https://nobody.example.test/")),
                "?" + ordinary() + "&prompt=login",
                "",
            )
        val expected = queries.map { timedAnswer("/oauth2/authorize$it") }
        expected.map { it.first } shouldContainExactly listOf(302, 400, 400, 302)
        expected[0].third.second shouldContainExactly
            listOf("__Host-dp_business_attempt=$LOCATOR; Expires=<Max-Age=600>; Max-Age=600; Path=/; Secure; HttpOnly; SameSite=Lax")
        expected[1].third.second.shouldBeEmpty()
        expected[2].third.second.shouldBeEmpty()
        expected[3].third.second shouldContainExactly
            listOf("__Host-dp_oauth_attempt=; Expires=Thu, 01 Jan 1970 00:00:10 GMT; Path=/; Secure; HttpOnly; SameSite=Lax")
        listOf(sessions::live, sessions::over, sessions::impaired).forEach { become ->
            become()
            queries.map { timedAnswer("/oauth2/authorize$it", "Cookie" to sessions.cookie) } shouldContainExactly expected
            sessions.verifyReads(0)
        }
        verifyCookieExpiryControls(sessions, queries.first(), expected.first())
    }

    /** Forced second-boundary determinism and lifetime-change / drift controls (#1295 R6-1 / #1436). */
    private fun verifyCookieExpiryControls(
        sessions: ScriptedSessions,
        businessQuery: String,
        expectedBusiness: Triple<Int, String?, Pair<String, List<String>>>,
    ) {
        val t0 = Instant.parse("2026-12-30T09:06:15Z").epochSecond
        val tail = "Max-Age=600; Path=/; Secure; HttpOnly; SameSite=Lax"
        val atT0 =
            normalizeCookie("__Host-dp_business_attempt=$LOCATOR; Expires=Wed, 30 Dec 2026 09:16:15 GMT; $tail", t0..t0)
        val atT1 =
            normalizeCookie("__Host-dp_business_attempt=$LOCATOR; Expires=Wed, 30 Dec 2026 09:16:16 GMT; $tail", (t0 + 1)..(t0 + 1))
        atT1 shouldBe atT0

        backend.onAuthorize = { _, _ -> AuthorizeOutcome.UpstreamRequired(PROVIDER, LOCATOR, 599) }
        sessions.live()
        val shorter = timedAnswer("/oauth2/authorize$businessQuery", "Cookie" to sessions.cookie)
        shorter shouldNotBe expectedBusiness
        shorter.third.second.single() shouldContain "Max-Age=599"
        sessions.verifyReads(0)

        shouldThrow<AssertionError> {
            normalizeCookie("__Host-dp_business_attempt=$LOCATOR; Expires=Wed, 30 Dec 2026 09:16:13 GMT; $tail", t0..t0)
        }
        shouldThrow<AssertionError> {
            normalizeCookie("__Host-dp_business_attempt=$LOCATOR; $tail", t0..t0)
        }
    }

    private fun timedAnswer(
        path: String,
        vararg headers: Pair<String, String>,
    ): Triple<Int, String?, Pair<String, List<String>>> {
        val before = Instant.now().epochSecond
        val response = get(path, *headers)
        val after = maxOf(before, Instant.now().epochSecond)
        return answerOf(response, before..after)
    }

    /** Everything of an answer that could depend on who is signed in. */
    private fun answerOf(
        response: HttpResponse<String>,
        window: LongRange,
    ) = Triple(
        response.statusCode(),
        response.header("Location"),
        response.body() to response.headers().allValues("Set-Cookie").map { normalizeCookie(it, window) },
    )

    private fun normalizeCookie(
        raw: String,
        window: LongRange,
    ): String {
        val parts = raw.split("; ")
        val maxAge = parts.singleOrNull { it.startsWith("Max-Age=") }?.removePrefix("Max-Age=")?.toLong()
        if (maxAge == null || maxAge <= 0L) return raw
        val expiresParts = parts.filter { it.startsWith("Expires=") }
        expiresParts.size shouldBe 1
        val expiresEpoch =
            ZonedDateTime
                .parse(expiresParts.single().removePrefix("Expires="), DateTimeFormatter.RFC_1123_DATE_TIME)
                .toInstant()
                .epochSecond
        (expiresEpoch in (window.first + maxAge)..(window.last + maxAge)) shouldBe true
        return parts.joinToString("; ") { if (it.startsWith("Expires=")) "Expires=<Max-Age=$maxAge>" else it }
    }

    @Test
    fun `a session is judged once when it is asked for, cleared only when it is over`() {
        val sessions = ScriptedSessions(store, jwt)
        val read = CopyOnWriteArrayList<ManagementSession>()
        backend.onAuthorize = { _, session ->
            read += session.read()
            INVALID_SIDE
        }
        val cleared =
            listOf(sessions::live, sessions::over, sessions::impaired).map { become ->
                become()
                val answer = get("/oauth2/authorize?" + ordinary(), "Cookie" to sessions.cookie)
                sessions.verifyReads(1)
                answer
                    .headers()
                    .allValues("Set-Cookie")
                    .filter { it.startsWith("dp_session=;") }
                    .size
            }
        cleared shouldContainExactly listOf(0, 1, 0)
        (read[0] as ManagementSession.Present).signIn.pin.ceremonyId shouldBe sessions.signIn
        read.drop(1) shouldContainExactly listOf(ManagementSession.Absent, ManagementSession.Unavailable)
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
    fun `a revocation pays with its address, tells its registered page the answer and says nothing about the token`() {
        backend.payer = ClientBudget.Registered(CLIENT, ORIGIN)
        val answer = post("/oauth2/revoke", revokeForm(), "Origin" to ORIGIN)
        answer.statusCode() shouldBe 200
        json(answer) shouldContainExactly emptyMap()
        answer.header("Access-Control-Allow-Origin") shouldBe ORIGIN
        answer.headers().allValues("Vary") shouldContainExactly listOf("Origin")
        limiter.charged shouldContainExactly listOf("oauth-ip" to 10)

        limiter.reset()
        backend.reset()
        post("/oauth2/revoke", revokeForm()).statusCode() shouldBe 200
        limiter.charged shouldContainExactly listOf("oauth-ip" to 10)
    }

    @Test
    fun `the client of a revocation pays once and only when the issuer finds something to end`() {
        backend.payer = ClientBudget.Registered(CLIENT, ORIGIN)
        backend.onRevoke = { charge ->
            when (val paid = List(2) { charge.charge(CLIENT) }.first()) {
                Decision.Allowed -> RevokeOutcome.Done
                is Decision.Exhausted -> RevokeOutcome.Refused(OauthError.RATE_LIMITED, paid.retryAfterSeconds)
                is Decision.Unavailable -> RevokeOutcome.Refused(OauthError.TEMPORARILY_UNAVAILABLE)
            }
        }
        post("/oauth2/revoke", revokeForm()).statusCode() shouldBe 200
        limiter.charged shouldContainExactly listOf("oauth-ip" to 10, "oauth-client" to 60)

        limiter.decide = { bucket -> if (bucket == "oauth-client") Decision.Exhausted(23) else Decision.Allowed }
        val limited = post("/oauth2/revoke", revokeForm(), "Origin" to ORIGIN)
        limited.statusCode() shouldBe 429
        limited.header("Retry-After") shouldBe "23"
        limited.header("Access-Control-Allow-Origin") shouldBe ORIGIN
        json(limited) shouldContainExactly mapOf("error" to "rate_limited")
        limiter.decide = { bucket -> if (bucket == "oauth-client") Decision.Unavailable("down") else Decision.Allowed }
        json(post("/oauth2/revoke", revokeForm())) shouldContainExactly mapOf("error" to "temporarily_unavailable")
    }

    @Test
    fun `a revocation that cannot be charged to its address or whose payer cannot be read ends nothing`() {
        backend.payer = ClientBudget.Registered(CLIENT, ORIGIN)
        limiter.decide = { bucket -> if (bucket == "oauth-ip") Decision.Unavailable("down") else Decision.Allowed }
        post("/oauth2/revoke", revokeForm()).statusCode() shouldBe 503
        backend.payerReads.get() shouldBe 0

        limiter.reset()
        backend.payer = ClientBudget.Unavailable
        post("/oauth2/revoke", revokeForm()).statusCode() shouldBe 503
        limiter.charged shouldContainExactly listOf("oauth-ip" to 10)
        backend.calls.shouldBeEmpty()
    }

    @Test
    fun `a revocation from another origin than the registered one closes nothing`() {
        backend.payer = ClientBudget.Registered(CLIENT, ORIGIN)
        val answer = post("/oauth2/revoke", revokeForm(), "Origin" to "https://other.example.test")
        answer.statusCode() shouldBe 400
        answer.header("Access-Control-Allow-Origin") shouldBe null
        backend.calls.filterIsInstance<RevokeRequest>().shouldBeEmpty()
        limiter.charged shouldContainExactly listOf("oauth-ip" to 10)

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

    @TestConfiguration
    class Issuer {
        @Bean
        fun scriptedBackend() = ScriptedBackend()

        @Bean
        @Primary
        fun scriptedLimiter() = ScriptedLimiter()

        @Bean
        @Primary
        fun spiedMfaRepository(jdbc: NamedParameterJdbcTemplate): MfaRepository = spyk(MfaRepository(jdbc))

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
        const val BUSINESS = "https://dp.example.com/api/business/v1/"
        const val PROVIDER = "https://idp.example.test/authorize?x=1"
        val INVALID_SIDE = AuthorizeOutcome.Local(OauthError.INVALID_TARGET)
        val CLIENT: UUID = ScriptedBackend.CLIENT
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
