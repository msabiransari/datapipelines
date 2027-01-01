package co.datapipelines.auth

import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotBeBlank
import io.kotest.matchers.string.shouldNotContain
import jakarta.servlet.ServletContext
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder
import org.springframework.boot.resttestclient.TestRestTemplate
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.http.HttpEntity
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Controller
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.ResponseBody
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * AU-TEST-5: the auth contract asserted **at the wire**, over the real filter chain
 * assembled by [AuthTestApplication] — the class that proves A1 (`/mcp` refuses
 * cookies; CSRF exemption follows the credential), A5 (the full error envelope),
 * B4 (default deny), B9 (session codes at the boundary) and B12 (no double filter
 * registration) together rather than one mock at a time.
 *
 * A probe controller stands in for the endpoints P6a will ship: this module owns the
 * gate, not the endpoints, so the gate is what gets exercised.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@AutoConfigureTestRestTemplate // Boot 4 registers TestRestTemplate only on request (#834)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AuthHttpBoundaryTest {
    @Autowired private lateinit var restTemplate: TestRestTemplate

    @Autowired private lateinit var jdbc: NamedParameterJdbcTemplate

    @Autowired private lateinit var jwtService: JwtService

    @Autowired private lateinit var apiKeyService: ApiKeyService

    @Autowired private lateinit var servletContext: ServletContext

    @Autowired private lateinit var authFilters: AuthFilters

    @Autowired private lateinit var mfaRepository: MfaRepository

    @Autowired private lateinit var mfaSealer: MfaSealer

    @Autowired private lateinit var faultable: FaultableSecretHasher

    @LocalServerPort
    private var port: Int = 0

    private val mapper = ObjectMapper()

    private lateinit var user: User
    private lateinit var readKey: String
    private lateinit var expiredKey: String
    private lateinit var revokedKey: String
    private lateinit var session: String
    private lateinit var mustChangeSession: String

    /**
     * #847 — the production bounded hasher with a fault switch: while [failing] is on, `verify`
     * throws the native-fault exception (no real memory pressure anywhere). Every call is counted,
     * so a case can prove the fault was actually REACHED rather than bypassed by the outcome cache.
     */
    class FaultableSecretHasher(
        private val real: SecretHasher,
    ) : SecretHasher by real {
        val failing = AtomicBoolean(false)
        val verifyCalls = AtomicInteger()

        override fun verify(
            encodedHash: String,
            raw: String,
        ): Boolean {
            verifyCalls.incrementAndGet()
            if (failing.get()) {
                throw SecretVerificationUnavailableException(
                    Argon2SecretHasher.MEMORY_ALLOCATION_ERROR,
                    IllegalStateException("argon2id_verify failed: Memory allocation error (-22)"),
                )
            }
            return real.verify(encodedHash, raw)
        }
    }

    /**
     * Probe endpoints standing in for the controllers P6a will ship — this module owns
     * the gate, not the endpoints, so the gate is what gets exercised.
     *
     * Two wiring facts this arrangement depends on, both verified the hard way:
     * `@Controller` is required (Spring 6.2's `RequestMappingHandlerMapping.isHandler`
     * detects only `@Controller`, no longer a bare `@RequestMapping`), and a
     * `@Component`-meta-annotated class nested inside a `@Configuration` is registered
     * by `ConfigurationClassParser`'s member-class processing — so it needs no `@Bean`
     * method, and adding one registers it TWICE (ambiguous mapping). Nesting it inside
     * this test's `@TestConfiguration` also keeps it out of every other context, since
     * Boot's `TestTypeExcludeFilter` bars test-nested classes from component scanning.
     */
    @TestConfiguration
    class ProbeConfiguration {
        /**
         * #847 — @Primary under its OWN name, with the production bean injected BY NAME, so the
         * wrapper never injects itself and every SecretHasher consumer (ApiKeyService included)
         * gets it. With the switch off it is the production hasher.
         */
        @Bean
        @Primary
        fun faultableSecretHasher(
            @Qualifier("secretHasher") real: SecretHasher,
        ): FaultableSecretHasher = FaultableSecretHasher(real)

        @Controller
        class ProbeController {
            /** Public probe — §8.3 permitAll. */
            @GetMapping("/health")
            @ResponseBody
            fun health() = mapOf("status" to "UP")

            @GetMapping("/api/v1/probe")
            @ResponseBody
            @RequiredScope(Permission.PIPELINE_READ)
            fun read() = principalPayload()

            @PostMapping("/api/v1/probe")
            @ResponseBody
            @RequiredScope(Permission.PIPELINE_READ)
            fun write() = principalPayload()

            @GetMapping("/api/v1/admin-probe")
            @ResponseBody
            @RequiredScope(Permission.DATASOURCE_GRANT)
            fun adminOnly() = principalPayload()

            /** Deliberately unannotated — the default-deny case (AUTH-SEC-9). */
            @GetMapping("/api/v1/unannotated")
            @ResponseBody
            fun unannotated() = principalPayload()

            /**
             * A route no allowlist has ever heard of — the §5A.4 pin: the forced password
             * change gate must catch it WITHOUT being told about it, because that is the
             * whole point of running ahead of every handler.
             *
             * It carries the read floor since 096 §C: `ScopeInterceptor` now default-denies
             * ANY handler the §8.3 allowlist does not make public, so an unannotated one is
             * a wiring bug everywhere rather than only under `/api` and `/partials`, and
             * this probe would be one. The pin it exists for is untouched — the gate is
             * still told nothing about this path.
             */
            @GetMapping("/brand-new-route")
            @ResponseBody
            @RequiredScope(Permission.PIPELINE_READ)
            @Suppress("FunctionOnlyReturningConstant") // the body is irrelevant — the GATE before it is the assertion
            fun brandNew() = "ok"

            /**
             * Two MUTATION-floor probes mapped at screen paths, so the 401/403 boundary is
             * asserted at the WIRE (096 §C). The pipeline editor route itself left the
             * mutation floor in #348 (its real handler is a read-floor redirect now); this
             * fixture stays a synthetic `PIPELINE_UPDATE` probe at the same path — what it
             * tests is the gate's behaviour for an annotated route, not the product's floor.
             * The template editor keeps its authoring writes; the probe pair is unchanged.
             */
            @GetMapping("/pipelines/{id}/editor")
            @ResponseBody
            @RequiredScope(Permission.PIPELINE_UPDATE)
            fun pipelineEditor() = principalPayload()

            @GetMapping("/templates/editor")
            @ResponseBody
            @RequiredScope(Permission.PIPELINE_UPDATE)
            fun templateEditor() = principalPayload()

            /**
             * A read-floor page beside them: 096 §C must NOT change what a read key can
             * render, and the only way to say that is to assert the unchanged case too.
             */
            @GetMapping("/pipelines")
            @ResponseBody
            @RequiredScope(Permission.PIPELINE_READ)
            fun pipelineList() = principalPayload()

            @PostMapping("/mcp")
            @ResponseBody
            @RequiredScope(Permission.PIPELINE_READ)
            fun mcp() = principalPayload()

            /**
             * 188: an SSE probe — the security headers must be on a streamed response too,
             * which is what `setShouldWriteHeadersEagerly` in [SecurityConfig] exists for.
             * Authenticated like the real events route, so the stream is opened with a key.
             */
            @GetMapping("/api/v1/probe/stream", produces = [org.springframework.http.MediaType.TEXT_EVENT_STREAM_VALUE])
            @RequiredScope(Permission.PIPELINE_READ)
            fun probeStream(): org.springframework.web.servlet.mvc.method.annotation.SseEmitter =
                org.springframework.web.servlet.mvc.method.annotation.SseEmitter().apply {
                    send("ok")
                    complete()
                }

            private fun principalPayload(): Map<String, String?> {
                val principal =
                    SecurityContextHolder.getContext().authentication?.principal as? AuthenticatedPrincipal
                return mapOf(
                    "email" to principal?.email,
                    "auth_method" to principal?.authMethod?.name,
                    "key_id" to principal?.keyId,
                )
            }
        }
    }

    /**
     * A live MCP key row with a fixed plaintext — keys v2 (A13): the key acts as its own
     * `service` identity, carrying the member role chosen at creation (`author`: enough for the
     * `/mcp` probe's `pipeline.read`), seeded the way `ApiKeyService.issue` would write it.
     */
    private fun seedUserKey(
        id: String,
        owner: UUID,
        name: String,
        expiresAt: Instant?,
    ): String {
        val plaintext = "$id.${"A".repeat(SECRET_CHARS)}"
        val identity =
            UserRepository(
                jdbc,
            ).insert("$id@keys.invalid", name, null, UserService.KEY_PROVIDER, id, isAdmin = false, kind = UserKind.SERVICE)
        ApiKeyRepository(jdbc).insert(
            id,
            identity.id,
            owner,
            name,
            Argon2SecretHasher().hash(plaintext),
            KeyRole.AUTHOR,
            expiresAt,
            DEFAULT_WORKSPACE_ID,
            ApiKeyKind.MCP,
        )
        return plaintext
    }

    @BeforeAll
    fun seed() {
        // Boot picks Apache HttpClient where it finds it, and that one repeats a request answered 429 or 503 by itself. This
        // suite counts requests, so it names a client that sends each one once.
        restTemplate.restTemplate.requestFactory = ClientHttpRequestFactoryBuilder.jdk().build()
        // The shared container arrives migrated — but a TRUNCATE users CASCADE from an
        // earlier suite in this JVM takes `workspaces` with it (the FK cascade is by
        // constraint, not by data), and apiKeyService.issue writes api_keys.workspace_id
        // (the V4 pin). The fixture makes its own world instead of assuming one (#146).
        DefaultWorkspaceFixture.ensure(jdbc)
        user = UserRepository(jdbc).insertHumanFixture("agent@company.com", "Agent", null, "keycloak", "sub-1", isAdmin = true)
        // Keys pin the seeded `default` workspace and act as their OWN identities (keys v2
        // A13) — the owner named in `created_by` is who may revoke them, and is never consulted
        // at validation. Each key carries its own identity row, so the dead keys this fixture
        // needs belong to OTHER creators; the revoked one is inserted live BEFORE its revoke.
        val deadKeyOwner =
            UserRepository(
                jdbc,
            ).insertHumanFixture("agent-dead@company.com", "Agent Dead", null, "keycloak", "sub-2", isAdmin = false)
        val revokedKeyOwner =
            UserRepository(jdbc)
                .insertHumanFixture("agent-revoked@company.com", "Agent Revoked", null, "keycloak", "sub-3", isAdmin = false)
        // #215 slice (b): `issue` mints only identity-acting kinds, and these are MCP (`user`)
        // keys — the login hook's kind — so they are seeded as rows with a known plaintext.
        readKey = seedUserKey("dpk_READKEYAAAAA", user.id, "read-key", expiresAt = null)
        expiredKey = seedUserKey("dpk_EXPIREDKEYAA", deadKeyOwner.id, "expired-key", Instant.now().minusSeconds(3600))
        revokedKey = seedUserKey("dpk_REVOKEDKEYAA", revokedKeyOwner.id, "revoked-key", expiresAt = null)
        apiKeyService.revokeOwn(revokedKey.substringBefore('.'), revokedKeyOwner.id)
        session = TestMfaSupport.issueAssuredSession(jwtService, TestMfaSupport.signIns(jdbc), mfaRepository, mfaSealer, user)

        // A user mid forced-change (§5A.4): the gate reads must_change_password
        // from the row on every request, so seeding it here is enough.
        val mustChangeUser =
            UserRepository(
                jdbc,
            ).insertHumanFixture("mustchange@company.com", "Must Change", null, "local", "mustchange@company.com", isAdmin = false)
        UserRepository(jdbc).setPassword(mustChangeUser.id, "not-a-real-hash", mustChange = true)
        val signIns = TestMfaSupport.signIns(jdbc)
        mustChangeSession = TestMfaSupport.issueAssuredSession(jwtService, signIns, mfaRepository, mfaSealer, mustChangeUser)
    }

    // ---------------------------------------------------------------- helpers

    private fun call(
        method: HttpMethod,
        path: String,
        headers: HttpHeaders = HttpHeaders(),
    ): ResponseEntity<String> = restTemplate.exchange(path, method, HttpEntity<Any>(headers), String::class.java)

    private fun headers(
        apiKey: String? = null,
        bearer: String? = null,
        cookies: List<String> = emptyList(),
        csrfToken: String? = null,
        correlationId: String? = null,
    ): HttpHeaders =
        HttpHeaders().apply {
            apiKey?.let { set(ApiKeyCredential.HEADER, it) }
            bearer?.let { set("Authorization", "Bearer $it") }
            if (cookies.isNotEmpty()) set("Cookie", cookies.joinToString("; "))
            csrfToken?.let { set(SecurityConfig.CSRF_HEADER, it) }
            correlationId?.let { set(AuthErrorWriter.CORRELATION_HEADER, it) }
        }

    private fun error(response: ResponseEntity<String>): Map<*, *> {
        val body = mapper.readValue(response.body, Map::class.java)
        body["schema_version"] shouldBe 1
        (body["correlation_id"] as String).shouldNotBeBlank()
        return body["error"] as Map<*, *>
    }

    private fun code(response: ResponseEntity<String>): Any? = error(response)["code"]

    // ------------------------------------------------------------- public path

    @Test
    fun `the csrf cookie lives as long as the session cookie and is SameSite=Lax (#202)`() {
        // A browser restart drops session cookies; dp_session persists for jwt.ttl-hours. If
        // dp_csrf were a session cookie (Spring's default) a restored tab would fail every POST
        // with "missing", then "mismatch" — the 2026-09-21 logout/switch report.
        // The repository writes the cookie when the deferred token is first resolved: this test
        // app renders no login page, so the shortest path that resolves it is a CSRF-guarded
        // POST without a token — the filter loads (and therefore mints) the expected token
        // before it refuses, which is exactly how the live 403 handed the owner a fresh cookie.
        val response = call(HttpMethod.POST, "/login")

        response.statusCode.value() shouldBe 403
        val csrf = response.headers[HttpHeaders.SET_COOKIE].orEmpty().firstOrNull { it.startsWith("dp_csrf=") }
        csrf.shouldNotBeNull()
        csrf shouldContain "Max-Age=${8 * 3600}"
        csrf shouldContain "SameSite=Lax"
        csrf shouldContain "Path=/"
    }

    @Test
    fun `the health probe is anonymous and 200`() {
        call(HttpMethod.GET, "/health").statusCode.value() shouldBe 200
    }

    // ------------------------------------------------- the headers the app states (#188)

    /**
     * Every response — a 200 page, a 401 envelope, the MCP refusal and an SSE stream —
     * carries the [SecurityHeaders] set, read off the wire through the real chain. The
     * 401s matter most: an entry point that wrote its envelope BEFORE the header writers
     * ran would ship the refusal without them. Falsified at birth by dropping one writer
     * from `SecurityConfig` (188's evidence).
     */
    @Test
    fun `every response carries the stated security headers, 401s and the SSE stream included`() {
        data class Case(
            val method: HttpMethod,
            val path: String,
            val expected: Int,
            val headers: HttpHeaders = HttpHeaders(),
        )
        val cases =
            listOf(
                Case(HttpMethod.GET, "/health", 200),
                Case(HttpMethod.GET, "/api/v1/probe", 401),
                Case(HttpMethod.POST, "/mcp", 401),
                Case(HttpMethod.GET, "/pipelines/abc-123/editor", 401),
                Case(HttpMethod.GET, "/api/v1/probe/stream", 200, headers(cookies = listOf("dp_session=$session"))),
            )
        cases.forEach { case ->
            val path = case.path
            val response = call(case.method, path, case.headers)
            withClue("${case.method} $path") {
                response.statusCode.value() shouldBe case.expected
                val h = response.headers
                h.getFirst("X-Content-Type-Options") shouldBe "nosniff"
                h.getFirst("X-Frame-Options") shouldBe SecurityHeaders.FRAME_OPTIONS
                h.getFirst("X-XSS-Protection") shouldBe "0"
                h.getFirst("Referrer-Policy") shouldBe SecurityHeaders.REFERRER_POLICY
                h.getFirst("Permissions-Policy") shouldBe SecurityHeaders.PERMISSIONS_POLICY
                h.getFirst("Cache-Control").shouldNotBeBlank()
                // No HSTS from the app — the edge's header (deployment.md §6.2).
                h.getFirst("Strict-Transport-Security") shouldBe null
                h[SecurityHeaders.CSP_HEADER]?.size shouldBe 1
                // 195: ONE policy on every policed route — the editor's old eval
                // exemption is retired, so the path never picks a variant.
                h.getFirst(SecurityHeaders.CSP_HEADER) shouldBe SecurityHeaders.CSP_POLICY
            }
        }
    }

    // ------------------------------------------------- API-key rejection codes

    @Test
    fun `an anonymous api call is 401 auth-api_key-missing with the full envelope`() {
        // UUID-shaped so the §3.4 adoption gate echoes it (a non-UUID inbound value is
        // attacker-controlled text and is replaced — covered in AuthErrorWriterTest).
        val correlationId = UUID.randomUUID().toString()
        val response = call(HttpMethod.GET, "/api/v1/probe", headers(correlationId = correlationId))

        response.statusCode.value() shouldBe 401
        val error = error(response)
        error["code"] shouldBe "auth.api_key.missing"
        error["user_message"] shouldBe "You are not signed in. Sign in and try again."
        error["doc_url"] shouldBe "https://datapipelines.co/docs/pipeline-contract#137-authentication--authorization"
        mapper.readValue(response.body, Map::class.java)["correlation_id"] shouldBe correlationId
        response.headers.getFirst(AuthErrorWriter.CORRELATION_HEADER) shouldBe correlationId
    }

    @Test
    fun `an unrecognized api key is 401 auth-api_key-invalid`() {
        val response = call(HttpMethod.GET, "/api/v1/probe", headers(apiKey = "dpk_ZZZZZZZZZZZZ.${"A".repeat(48)}"))

        response.statusCode.value() shouldBe 401
        code(response) shouldBe "auth.api_key.invalid"
    }

    @Test
    fun `an expired api key is 401 auth-api_key-expired`() {
        val response = call(HttpMethod.GET, "/api/v1/probe", headers(apiKey = expiredKey))

        response.statusCode.value() shouldBe 401
        code(response) shouldBe "auth.api_key.expired"
    }

    @Test
    fun `a valid api key authenticates and reaches the handler - on mcp, its whole surface`() {
        val response = call(HttpMethod.POST, "/mcp", headers(apiKey = readKey))

        response.statusCode.value() shouldBe 200
        mapper.readValue(response.body, Map::class.java)["auth_method"] shouldBe "API_KEY"
    }

    /**
     * #847 — the only proof through the real chain: the real [ApiKeyService] → an UNCACHED
     * verification → [ApiKeyFilter] → [AuthEntryPoint]. The key is minted HERE, never a class-wide
     * seeded one: `AuthCache.verifiedSecret` answers a warmed key from the cache before calling the
     * verifier, so a key another case already used would bypass the fault.
     */
    @Test
    fun `a native verification fault answers 503 through the real chain and is not cached`() {
        val freshKey = seedUserKey("dpk_FAULTKEYAAAA", user.id, "fault-key", expiresAt = null)
        val correlationId = "00000000-2200-4000-8000-000000000001"
        val callsBefore = faultable.verifyCalls.get()
        val response =
            try {
                faultable.failing.set(true)
                call(HttpMethod.POST, "/mcp", headers(apiKey = freshKey, correlationId = correlationId))
            } finally {
                faultable.failing.set(false)
            }

        response.statusCode.value() shouldBe 503
        val error = error(response)
        error["code"] shouldBe AuthErrorCodes.SECRET_VERIFICATION_UNAVAILABLE
        error["message"] shouldBe "Secret verification is temporarily unavailable"
        mapper.readValue(response.body, Map::class.java)["correlation_id"] shouldBe correlationId
        response.body.orEmpty() shouldNotContain "emory"
        mapper.writeValueAsString(error) shouldNotContain "-22"
        withClue("the throwing verify must have been REACHED, not bypassed by the outcome cache") {
            faultable.verifyCalls.get() shouldBe callsBefore + 1
        }

        // The failure was not cached: the same key answers 200 once the native side recovers.
        val recovered = call(HttpMethod.POST, "/mcp", headers(apiKey = freshKey))
        recovered.statusCode.value() shouldBe 200
        mapper.readValue(recovered.body, Map::class.java)["auth_method"] shouldBe "API_KEY"
    }

    /**
     * #215 B2 (owner ruling 2026-09-24, "MCP key should be only MCP"): the MCP key is refused on
     * every route off `/mcp` — REST, UI pages, partials, an unannotated handler — by the REST key
     * filter, before any permission is judged, with the confinement code. A non-vacuity count is
     * the route list's size.
     */
    @Test
    fun `an MCP key is refused on every route off mcp with the confinement code, before its permission is judged (B2)`() {
        val routes =
            listOf(
                HttpMethod.GET to "/api/v1/probe",
                HttpMethod.POST to "/api/v1/probe",
                HttpMethod.GET to "/api/v1/admin-probe",
                HttpMethod.GET to "/api/v1/unannotated",
                HttpMethod.GET to "/pipelines",
                HttpMethod.GET to "/brand-new-route",
            )
        routes.forEach { (method, path) ->
            val response = call(method, path, headers(apiKey = readKey))
            withClue("$method $path") {
                response.statusCode.value() shouldBe 403
                code(response) shouldBe "endpoint.key_kind_refused"
                (error(response)["details"] as Map<*, *>)["reason"] shouldBe "mcp_key_off_surface"
            }
        }
        routes.size shouldBe 6
    }

    @Test
    fun `a key off its surface is 403 endpoint-key_kind_refused, never a permission refusal`() {
        val response = call(HttpMethod.GET, "/api/v1/admin-probe", headers(apiKey = readKey))

        response.statusCode.value() shouldBe 403
        code(response) shouldBe "endpoint.key_kind_refused"
    }

    @Test
    fun `an unannotated api handler is denied by default (AUTH-SEC-9)`() {
        val response = call(HttpMethod.GET, "/api/v1/unannotated", headers(cookies = listOf("dp_session=$session")))

        response.statusCode.value() shouldBe 403
        code(response) shouldBe "auth.permission.undeclared"
        (error(response)["details"] as Map<*, *>)["reason"] shouldBe "handler_not_annotated"
    }

    // -------------------------------------------------- session codes (AU-TEST-3)

    @Test
    fun `a valid session cookie authenticates on the api surface`() {
        val response = call(HttpMethod.GET, "/api/v1/probe", headers(cookies = listOf("dp_session=$session")))

        response.statusCode.value() shouldBe 200
        mapper.readValue(response.body, Map::class.java)["auth_method"] shouldBe "OIDC"
    }

    @Test
    fun `an expired session cookie is 401 auth-session-expired, not api_key-missing`() {
        val response = call(HttpMethod.GET, "/api/v1/probe", headers(cookies = listOf("dp_session=${expiredSession()}")))

        response.statusCode.value() shouldBe 401
        code(response) shouldBe "auth.session.expired"
    }

    /**
     * The tamper lands on the signature's **first** character, deliberately.
     *
     * An HS256 signature is 32 bytes → 43 unpadded base64url characters → 258 encoded
     * bits, so the **last** character carries only 4 significant bits and its low 2 bits
     * are padding: `…A`, `…B`, `…C` and `…D` all decode to the SAME 32 signature bytes.
     * Flipping the last character therefore produces a cookie that is not tampered at
     * all roughly 1 run in 16 (whenever the signature happens to end in that group), and
     * the token validates — a 6% flake that reads as an auth bypass. The first character
     * carries all 6 of its bits, so changing it always changes the MAC.
     */
    @Test
    fun `a tampered session cookie is 401 auth-session-invalid`() {
        val parts = session.split(".")
        val signature = parts[2]
        val tampered = "${parts[0]}.${parts[1]}.${if (signature.first() == 'A') 'B' else 'A'}${signature.drop(1)}"

        val response = call(HttpMethod.GET, "/api/v1/probe", headers(cookies = listOf("dp_session=$tampered")))

        response.statusCode.value() shouldBe 401
        code(response) shouldBe "auth.session.invalid"
    }

    /**
     * #834: a session in the pre-upgrade issuer's exact layout ([SessionTokenCrafter], which `JwtServiceTest` proves
     * byte-equal to that issuer's committed output), signed under this context's key and still inside its window,
     * names no recorded sign-in, so since #1239 the upgraded chain asks it for a fresh proof (`auth.mfa_required`). The
     * positive control is the same member under a recorded sign-in. Once the member is deactivated the SAME token is
     * `auth.principal_deactivated`, the cookie cleared exactly once, and the handler never reached.
     */
    @Test
    fun `a pre-upgrade session is asked for a fresh proof, and the same token is refused as deactivated once its member is`() {
        // A super admin like this class's own session user, so the probe's workspace resolution admits it without a membership.
        val member =
            UserRepository(jdbc)
                .insertHumanFixture("pre-upgrade@company.com", "Pre Upgrade", null, "keycloak", "sub-834", isAdmin = true)
        val recorded = TestMfaSupport.issueAssuredSession(jwtService, TestMfaSupport.signIns(jdbc), mfaRepository, mfaSealer, member)
        val epoch = checkNotNull(mfaRepository.findAuthenticator(member.id)).epoch
        val token = SessionTokenCrafter.preUpgradeSession(Base64.getDecoder().decode(JWT_SECRET), member, epoch)
        val cookie = headers(cookies = listOf("dp_session=$token"))

        val live = call(HttpMethod.GET, "/api/v1/probe", headers(cookies = listOf("dp_session=$recorded")))
        live.statusCode.value() shouldBe 200
        mapper.readValue(live.body, Map::class.java)["email"] shouldBe member.email
        clearsSession(live) shouldBe false

        val unbound = call(HttpMethod.GET, "/api/v1/probe", cookie)
        unbound.statusCode.value() shouldBe 401
        code(unbound) shouldBe AuthErrorCodes.MFA_REQUIRED

        jdbc.update("UPDATE users SET is_active = FALSE WHERE id = :id", mapOf("id" to member.id))
        val revoked = call(HttpMethod.GET, "/api/v1/probe", cookie)

        revoked.statusCode.value() shouldBe 401
        code(revoked) shouldBe AuthErrorCodes.PRINCIPAL_DEACTIVATED
        revoked.headers[HttpHeaders.SET_COOKIE]
            .orEmpty()
            .count { it.startsWith("${OidcSuccessHandler.SESSION_COOKIE}=") && deletesCookie(it) } shouldBe 1
    }

    /**
     * #834: the token never chooses how it is checked. Each is signed under this context's own key, so only the header
     * differs from a valid session: another HMAC algorithm, a compressed payload, a critical extension or another
     * token type is `auth.session.invalid` at the wire, and the cookie is cleared.
     */
    @Test
    fun `a session token whose header asks for another algorithm, compression, crit or type is 401 auth-session-invalid`() {
        val key = Base64.getDecoder().decode(JWT_SECRET)
        val now = Instant.now().epochSecond
        val members =
            arrayOf<Pair<String, Any>>(
                "sub" to user.id.toString(),
                "email" to user.email,
                "name" to user.displayName,
                "iss" to "datapipelines",
                "iat" to now,
                "exp" to now + 600,
            )
        val headers =
            mapOf(
                """{"alg":"HS512"}""" to "HmacSHA512",
                """{"alg":"HS384"}""" to "HmacSHA384",
                """{"alg":"HS256","zip":"DEF"}""" to "HmacSHA256",
                """{"alg":"HS256","crit":["x-dp"],"x-dp":1}""" to "HmacSHA256",
                """{"alg":"HS256","typ":"at+jwt"}""" to "HmacSHA256",
            )
        headers.forEach { (header, mac) ->
            withClue(header) {
                val token = SessionTokenCrafter.signed(key, header, *members, mac = mac)
                val response = call(HttpMethod.GET, "/api/v1/probe", headers(cookies = listOf("dp_session=$token")))
                response.statusCode.value() shouldBe 401
                code(response) shouldBe "auth.session.invalid"
                clearsSession(response) shouldBe true
            }
        }
    }

    /**
     * #834 r4 (834-r3.2): an unauthenticated 401 never echoes caller-written header text. The headers are the ones
     * `JwtServiceTest` sends ([UntrustedSessionHeaders.cases]); the same claims under the plain HS256 header first pass the
     * chain, so only the header decides each refusal. Every input's assertions are collected, so one leak cannot hide
     * another; the message is read after JSON decoding and the marker is searched in the raw body too.
     */
    @Test
    fun `a session token whose alg or typ is caller text is refused with the fixed reason on the wire`() {
        val key = Base64.getDecoder().decode(JWT_SECRET)
        val now = Instant.now().epochSecond
        val epoch = checkNotNull(mfaRepository.findAuthenticator(user.id)).epoch
        val signIn = TestMfaSupport.signIns(jdbc).open(user.id, LoginMethod.PWD, null, epoch, Instant.now()).id
        val mfa =
            arrayOf<Pair<String, Any>>(
                "mfa_at" to now,
                "mfa_epoch" to epoch,
                "primary_at" to now,
                JwtService.SIGN_IN_CLAIM to signIn.toString(),
            )
        val members = UntrustedSessionHeaders.liveMembers(user.id.toString(), user.email, user.displayName, *mfa)
        val controlToken = SessionTokenCrafter.hs256(key, *members)
        val control = call(HttpMethod.GET, "/api/v1/probe", headers(cookies = listOf("dp_session=$controlToken")))
        withClue("positive control: the same claims under the plain HS256 header") { control.statusCode.value() shouldBe 200 }
        assertSoftly {
            UntrustedSessionHeaders.cases.forEach { (header, marker) ->
                withClue(marker) {
                    val token = SessionTokenCrafter.signed(key, header, *members)
                    val response = call(HttpMethod.GET, "/api/v1/probe", headers(cookies = listOf("dp_session=$token")))
                    response.statusCode.value() shouldBe 401
                    code(response) shouldBe "auth.session.invalid"
                    clearsSession(response) shouldBe true
                    error(response)["message"] shouldBe UntrustedSessionHeaders.SESSION_INVALID
                    response.body.orEmpty() shouldNotContain marker
                    response.headers.toString() shouldNotContain marker
                }
            }
        }
    }

    @Test
    fun `an api key wins over a session cookie when both are present (AU-TEST-11)`() {
        // On `/mcp`, the MCP key's own surface (B2) — where both credentials could be honoured.
        val response =
            call(
                HttpMethod.POST,
                "/mcp",
                headers(apiKey = readKey, cookies = listOf("dp_session=$session")),
            )

        response.statusCode.value() shouldBe 200
        val body = mapper.readValue(response.body, Map::class.java)
        body["auth_method"] shouldBe "API_KEY"
        (body["key_id"] as String) shouldBe readKey.substringBefore('.')
    }

    /**
     * 096 §E (review finding F9): "the API key wins" has to mean it wins when it LOSES too.
     *
     * [ApiKeyFilter] stashed its rejection and continued; the context was empty, so
     * [JwtAuthenticationFilter] authenticated the cookie and served the request at SESSION
     * privilege — at least `author` (§6.1) — on a credential the server had just refused,
     * with no signal anywhere that the key was dead. Revoking a key did not end the session
     * a client held beside it.
     */
    @Test
    fun `a revoked api key ends the request even with a live session cookie`() {
        val response =
            call(
                HttpMethod.GET,
                "/api/v1/probe",
                headers(apiKey = revokedKey, cookies = listOf("dp_session=$session")),
            )

        response.statusCode.value() shouldBe 401
        code(response) shouldBe "auth.api_key.invalid"
    }

    @Test
    fun `an expired api key ends the request even with a live session cookie`() {
        val response =
            call(
                HttpMethod.GET,
                "/api/v1/probe",
                headers(apiKey = expiredKey, cookies = listOf("dp_session=$session")),
            )

        response.statusCode.value() shouldBe 401
        code(response) shouldBe "auth.api_key.expired"
    }

    /** The same cookie alone still authenticates — the change refuses a rejected KEY, not the session. */
    @Test
    fun `the session cookie still authenticates when no key is presented`() {
        val response = call(HttpMethod.GET, "/api/v1/probe", headers(cookies = listOf("dp_session=$session")))

        response.statusCode.value() shouldBe 200
        mapper.readValue(response.body, Map::class.java)["auth_method"] shouldBe "OIDC"
    }

    // ------------------------------------------------- the authoring screens (096 §C)

    @Test
    fun `a read key is refused at the pipeline editor and the template editor`() {
        listOf("/pipelines/42/editor", "/templates/editor").forEach { path ->
            val response = call(HttpMethod.GET, path, headers(apiKey = readKey))

            withClue(path) {
                response.statusCode.value() shouldBe 403
                code(response) shouldBe "endpoint.key_kind_refused"
            }
        }
    }

    @Test
    fun `an anonymous request to an editor is 401, not a scope refusal`() {
        val response = call(HttpMethod.GET, "/templates/editor")

        response.statusCode.value() shouldBe 401
        code(response) shouldBe "auth.api_key.missing"
    }

    @Test
    fun `an author session reaches both editors, and a key renders no page at all (B2)`() {
        listOf("/pipelines/42/editor", "/templates/editor").forEach { path ->
            withClue(path) {
                call(HttpMethod.GET, path, headers(cookies = listOf("dp_session=$session")))
                    .statusCode
                    .value() shouldBe 200
            }
        }
        // #215 B2: a key renders no screen — the MCP key's surface is `/mcp` alone.
        call(HttpMethod.GET, "/pipelines", headers(apiKey = readKey)).statusCode.value() shouldBe 403
    }

    // ---------------------------------------------------------- /mcp (AUTH-SEC-1)

    @Test
    fun `a session cookie authenticates nobody on the mcp endpoint`() {
        val response = call(HttpMethod.POST, "/mcp", headers(cookies = listOf("dp_session=$session")))

        response.statusCode.value() shouldBe 401
        code(response) shouldBe "auth.api_key.missing"
    }

    @Test
    fun `the mcp endpoint accepts DP-API-Key and the Bearer dpk_ carrier`() {
        call(HttpMethod.POST, "/mcp", headers(apiKey = readKey)).statusCode.value() shouldBe 200
        call(HttpMethod.POST, "/mcp", headers(bearer = readKey)).statusCode.value() shouldBe 200
    }

    // ---------------------------------------------- CSRF by credential (AUTH-SEC-1)

    @Test
    fun `a cookie-authenticated state change with no csrf token is 403 reason=missing`() {
        val response = call(HttpMethod.POST, "/api/v1/probe", headers(cookies = listOf("dp_session=$session")))

        response.statusCode.value() shouldBe 403
        val error = error(response)
        error["code"] shouldBe "auth.csrf.invalid"
        (error["details"] as Map<*, *>)["reason"] shouldBe "missing"
    }

    @Test
    fun `a cookie-authenticated state change with the wrong csrf token is 403 reason=mismatch`() {
        val response =
            call(
                HttpMethod.POST,
                "/api/v1/probe",
                headers(cookies = listOf("dp_session=$session", "dp_csrf=the-real-token"), csrfToken = "a-different-token"),
            )

        response.statusCode.value() shouldBe 403
        val error = error(response)
        error["code"] shouldBe "auth.csrf.invalid"
        (error["details"] as Map<*, *>)["reason"] shouldBe "mismatch"
    }

    @Test
    fun `a cookie-authenticated state change with the matching double-submit token succeeds`() {
        val response =
            call(
                HttpMethod.POST,
                "/api/v1/probe",
                headers(cookies = listOf("dp_session=$session", "dp_csrf=the-real-token"), csrfToken = "the-real-token"),
            )

        response.statusCode.value() shouldBe 200
    }

    /**
     * 027 (024 T41's browser family): the dp_csrf cookie must SURVIVE authenticated
     * responses untouched. Spring's default composite runs CsrfAuthenticationStrategy
     * whenever the security context changes during a request — with per-request JWT
     * authentication that is every authenticated request — and that strategy ROTATES
     * the token or DELETES the cookie outright (observed live: htmx partial responses
     * wiped dp_csrf, so every subsequent browser mutation 403'd against the token its
     * page had rendered). A double-submit cookie is only usable if it is stable, so
     * this asserts NO dp_csrf Set-Cookie at all leaves an authenticated response.
     */
    @Test
    fun `an authenticated response leaves the dp_csrf cookie untouched - no rotate, no delete`() {
        val response =
            call(
                HttpMethod.GET,
                "/api/v1/probe",
                headers(cookies = listOf("dp_session=$session", "dp_csrf=the-real-token")),
            )

        response.statusCode.value() shouldBe 200
        val csrfCookies = response.headers[HttpHeaders.SET_COOKIE].orEmpty().filter { it.startsWith("dp_csrf") }
        csrfCookies.shouldBeEmpty()
    }

    @Test
    fun `an api-key state change needs no csrf token at all`() {
        call(HttpMethod.POST, "/mcp", headers(apiKey = readKey)).statusCode.value() shouldBe 200
    }

    // ------------------------------------ browser-shaped refusals (#782 option a)
    //
    // The CSRF refusal of a BROWSER navigation (Accept: text/html, no HX-Request, non-
    // machine path) must answer through a FORWARD to /error — a page, not the §13.7
    // envelope. The guard pins the outcome independently of dispatch registration:
    // a refusal of a logout must not clear the session, whatever the wiring becomes.

    private fun browserHeaders(
        cookies: List<String>,
        csrfToken: String? = "a-different-token",
        fetchSite: String? = null,
    ): HttpHeaders =
        headers(cookies = cookies, csrfToken = csrfToken).apply {
            set("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            set("User-Agent", "Mozilla/5.0 (lane-782 boundary)")
            fetchSite?.let { set("Sec-Fetch-Site", it) }
        }

    /** True only when the response explicitly EXPIRES dp_session, never for a mint. */
    private fun clearsSession(response: ResponseEntity<String>): Boolean =
        response.headers[HttpHeaders.SET_COOKIE].orEmpty().any {
            it.startsWith("dp_session=") && deletesCookie(it)
        }

    /**
     * Whether a `Set-Cookie` line deletes its cookie, read as RFC 6265 §5.3 does: a `Max-Age` of zero or less, or, with
     * no `Max-Age`, an `Expires` already past. Tomcat 11 writes only `Expires` (its fixed 1970 date) for a cookie whose
     * max age is 0; Tomcat 10 also wrote `Max-Age=0` (#834). A minted cookie is never a deletion.
     */
    private fun deletesCookie(setCookie: String): Boolean {
        val attributes =
            setCookie.split(';').drop(1).associate { part ->
                part.substringBefore('=').trim().lowercase() to part.substringAfter('=', "").trim()
            }
        return attributes["max-age"]?.toLongOrNull()?.let { it <= 0 }
            ?: attributes["expires"]?.let { ZonedDateTime.parse(it, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant() < Instant.now() }
            ?: false
    }

    @Test
    fun `a browser-shaped csrf refusal of an app route answers html - not the envelope`() {
        val response =
            call(HttpMethod.POST, "/workspace/switch", browserHeaders(cookies = listOf("dp_session=$session")))

        response.statusCode.value() shouldBe 403
        response.headers.contentType.toString() shouldContain "text/html"
        response.body.shouldNotBeNull().shouldNotContain("auth.csrf.invalid")
        clearsSession(response) shouldBe false
    }

    @Test
    fun `a refused logout clears nothing - not the session, not a redirect`() {
        // No Sec-Fetch-Site at all: a form POST missing the attestation is NOT exempt.
        val response = call(HttpMethod.POST, "/logout", browserHeaders(cookies = listOf("dp_session=$session")))

        response.statusCode.value() shouldBe 403
        response.headers.contentType.toString() shouldContain "text/html"
        response.headers.location.shouldBeNull()
        clearsSession(response) shouldBe false
        response.body.shouldNotBeNull().shouldNotContain("auth.csrf.invalid")
    }

    @Test
    fun `a same-site logout with a stale token is refused and clears nothing`() {
        // The exemption's attestation boundary: same-site (a sibling origin the browser
        // labels distinctly) is NOT the app's own page, so the refusal stands.
        val response =
            call(
                HttpMethod.POST,
                "/logout",
                browserHeaders(cookies = listOf("dp_session=$session"), fetchSite = "same-site"),
            )

        response.statusCode.value() shouldBe 403
        response.headers.location.shouldBeNull()
        clearsSession(response) shouldBe false
    }

    // ----------------------------------- filter execution count (B12 behavioral, 015)
    //
    // AU-API-10 proven BEHAVIORALLY, not by the presence of a workaround: each
    // auth filter must execute EXACTLY ONCE per request. Spring Boot auto-registers
    // every `Filter` bean with the servlet container on top of the security chain —
    // the hazard the deleted `AuthFilterRegistrationConfig` used to suppress and the
    // zero-bean wiring (015) removes structurally. Each test below fails the moment
    // its filter executes twice for one request, whatever the wiring mechanism that
    // caused it.

    /**
     * The container's own registration table must name none of the three auth
     * filter classes. Since 015 the filters are not beans at all, so there is
     * nothing for Boot to auto-register; a registration here means a second,
     * container-level execution path exists.
     */
    @Test
    fun `the servlet container holds no registration for any auth filter class`() {
        val authFilterClasses =
            setOf(
                ApiKeyFilter::class.java.name,
                JwtAuthenticationFilter::class.java.name,
                LoginRateLimitFilter::class.java.name,
            )
        servletContext.filterRegistrations.values
            .filter { it.className in authFilterClasses }
            .shouldBeEmpty()
    }

    /**
     * The login rate limit is pinned to 4 ([props]). Five `/login` calls must yield
     * exactly one 429 — the FIFTH. A double-executed [LoginRateLimitFilter] counts
     * two per request and 429s on the third call instead.
     *
     * The window is reset first (034 F4): the budget is per-IP, in-memory and SHARED
     * by the whole context, so a second consumer of `/login` or `/oauth2/` in this
     * class would pre-consume it and make the resulting early-429 mimic the very
     * double-execution this test detects.
     */
    @Test
    fun `the login rate limiter meters each request exactly once`() {
        authFilters.loginRateLimit.resetWindowsForTest()
        repeat(LOGIN_LIMIT) {
            call(HttpMethod.GET, "/login").statusCode.value() shouldNotBe 429
        }
        call(HttpMethod.GET, "/login").statusCode.value() shouldBe 429
    }

    /**
     * One well-shaped-but-unknown key is validated once and refused once: exactly
     * one `auth.api_key.rejected` audit row (§10.1). A double-executed
     * [ApiKeyFilter] — the AU-API-10 "two Argon2 verifications" hazard — writes two.
     */
    @Test
    fun `one rejected api key produces exactly one audit row`() {
        val before = rejectionCount()
        val response =
            call(HttpMethod.GET, "/api/v1/probe", headers(apiKey = "dpk_ZZZZZZZZZZZZ.${"A".repeat(48)}"))
        response.statusCode.value() shouldBe 401
        rejectionCount() shouldBe before + 1
    }

    /**
     * A rejected session cookie is cleared by exactly one `Set-Cookie` header. A
     * double-executed [JwtAuthenticationFilter] clears it twice.
     */
    @Test
    fun `a rejected session cookie is cleared exactly once`() {
        val response =
            call(HttpMethod.GET, "/api/v1/probe", headers(cookies = listOf("dp_session=${expiredSession()}")))

        response.statusCode.value() shouldBe 401
        response.headers[HttpHeaders.SET_COOKIE]
            .orEmpty()
            .count { it.startsWith("${OidcSuccessHandler.SESSION_COOKIE}=") } shouldBe 1
    }

    // ------------------------------------------ forced password change gate (§5A.4)

    @Test
    fun `a brand-new route is still gated for a must-change user - the gate cannot be forgotten by a future controller`() {
        // java.net.http with redirects NEVER followed: TestRestTemplate's default
        // factory follows GET redirects (HttpURLConnection), so the 302 would
        // surface as the target's 404 in this context — the redirect IS the
        // assertion, so it must be observed raw.
        val request =
            HttpRequest
                .newBuilder(URI.create("http://localhost:$port/brand-new-route"))
                .header("Cookie", "dp_session=$mustChangeSession")
                .GET()
                .build()
        val response =
            HttpClient
                .newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .build()
                .send(request, HttpResponse.BodyHandlers.ofString())

        response.statusCode() shouldBe 302
        response
            .headers()
            .firstValue("Location")
            .orElse("")
            .endsWith("/settings/password") shouldBe true
    }

    @Test
    fun `the must-change gate answers the change-required envelope on the api surface`() {
        val response =
            call(HttpMethod.GET, "/api/v1/probe", headers(cookies = listOf("dp_session=$mustChangeSession")))

        response.statusCode.value() shouldBe 403
        code(response) shouldBe "auth.password.change_required"
    }

    @Test
    fun `a compliant session is not gated`() {
        call(HttpMethod.GET, "/brand-new-route", headers(cookies = listOf("dp_session=$session")))
            .statusCode
            .value() shouldBe 200
    }

    private fun rejectionCount(): Int =
        checkNotNull(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM audit_log WHERE event = 'auth.api_key.rejected'",
                emptyMap<String, Any>(),
                Int::class.java,
            ),
        ) { "COUNT(*) returned no row" }

    private fun expiredSession(): String {
        val past = Instant.now().minusSeconds(3600).epochSecond
        return SessionTokenCrafter.hs256(
            Base64.getDecoder().decode(JWT_SECRET),
            "sub" to user.id.toString(),
            "email" to user.email,
            "name" to user.displayName,
            "scopes" to listOf("read"),
            "iss" to "datapipelines",
            "iat" to past - 60,
            "exp" to past,
        )
    }

    private companion object {
        val JWT_SECRET: String = Base64.getEncoder().encodeToString(ByteArray(32) { (it + 11).toByte() })

        /** Pinned login rate limit for the filter-once test — see [props]. */
        const val LOGIN_LIMIT = 4

        /** A key's secret half is 48 base32 characters (auth.md §7.1). */
        const val SECRET_CHARS = 48

        // The module's shared container: already started and migrated by the time any
        // @DynamicPropertySource supplier resolves (first touch starts it).
        val postgres get() = SharedPostgres.postgres

        val discovery = OidcDiscoveryStub()

        @JvmStatic
        @DynamicPropertySource
        fun props(registry: DynamicPropertyRegistry) {
            registry.add("spring.datasource.url", postgres::getJdbcUrl)
            registry.add("spring.datasource.username", postgres::getUsername)
            registry.add("spring.datasource.password", postgres::getPassword)
            registry.add("datapipelines.jwt.secret") { JWT_SECRET }
            // Pinned low so the filter-once test (B12) needs only five /login calls.
            registry.add("datapipelines.auth.rate-limit.login-per-minute") { LOGIN_LIMIT }
            // Required once a provider is configured (§5.2); no OIDC login happens here.
            registry.add("datapipelines.auth.base-url") { "https://dp.example.com" }
            registry.add("datapipelines.auth.oidc.providers[0].name") { "stub" }
            registry.add("datapipelines.auth.oidc.providers[0].client-id") { "dp-client" }
            registry.add("datapipelines.auth.oidc.providers[0].client-secret") { "dp-secret" }
            registry.add("datapipelines.auth.oidc.providers[0].issuer-uri") { discovery.issuer }
        }
    }
}

/** The V4-seeded `default` workspace (metadata-db §4.11) — a legitimate test pin: these suites seed the default world. */
private val DEFAULT_WORKSPACE_ID: java.util.UUID = java.util.UUID.fromString("defa0000-0000-0000-0000-000000000001")
