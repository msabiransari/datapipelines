package co.datapipelines.integration

import ch.qos.logback.classic.Logger
import co.datapipelines.integration.E2eSession.asSession
import co.datapipelines.logcapture.capturingLogEvents
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.restassured.response.Response
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.ApplicationContext
import org.springframework.test.context.TestPropertySource
import java.sql.DriverManager
import java.time.Instant
import java.util.Base64
import java.util.UUID

/**
 * End-to-end acceptance suite for management member MFA (#1237, dp-auth-spec §§3–8):
 * - Deferred login side effects until verified TOTP (local login, `must_change_password`, invitations, demo join)
 * - Blank enrollment GET, authorized start/verify, replay/expiry/exhaustion/cancel/method/same-origin guards
 * - Voluntary replacement (local + OIDC fresh vs stale `primary_at`, zero-workspace member)
 * - Workspace switch preservation (`mfa_at`, `mfa_epoch`, `primary_at`, `exp`)
 * - Super-admin assisted recovery RBAC + live session assurance enforcement (REST/HTML/htmx) + machine-key control
 * - Shared Redis admission limit (429 + `Retry-After`), bounded retention purge, and zero secret leakage in logs/audit
 */
@TestPropertySource(
    properties = [
        "datapipelines.auth.oauth.enabled=false",
        "datapipelines.auth.oauth.mfa-per-account=5",
        "datapipelines.auth.rate-limit.login-per-minute=100",
        // C1: the test client is the "edge"; it may connect over either loopback family.
        "datapipelines.auth.trusted-proxies=127.0.0.1/32,::1/128",
    ],
)
@Suppress("LargeClass") // one MFA acceptance suite over one booted context; a split would boot the app again per piece
class MemberMfaE2eTest : SharedLocalAuthE2eBase() {
    @LocalServerPort
    private var port: Int = 0

    @Autowired
    private lateinit var context: ApplicationContext

    private val mapper = ObjectMapper()

    @BeforeEach
    fun seedWorkspaceOnce() {
        ensureSeeded()
    }

    @Test
    fun `primary login defers all side effects until verified MFA and enforces forced password change before enrollment`() {
        val email = "mfa-defer-${UUID.randomUUID().toString().take(8)}@e2e.test"
        val userId = insertLocalUser(email, INITIAL_PASSWORD, mustChange = true)
        insertWorkspaceInvitation(WORKSPACE_ID, email, "author")

        val primary = primaryLogin(email, INITIAL_PASSWORD)
        primary.statusCode shouldBe 302
        primary.header("Location") shouldBe "/auth/mfa/password"
        primary.cookies["dp_session"].isNullOrEmpty() shouldBe true
        val firstTx = primary.cookies["dp_mfa_tx"].shouldNotBeNull()

        assertDeferredSideEffectsUnwritten(userId)

        val enrollCookies = completeForcedPasswordAndVerifyRotation(primary, firstTx)
        assertBlankAndUnauthorizedEnrollRefused(enrollCookies)

        val outcome = completeAuthorizedEnrollmentWithRedactionCheck(email, userId, enrollCookies)
        outcome.cookies["dp_session"].shouldNotBeNull()
        sqlNullable("SELECT last_login_at::text FROM public.users WHERE id = '$userId'").shouldNotBeNull()
        sqlInt("SELECT COUNT(*) FROM public.audit_log WHERE user_id = '$userId' AND event = 'auth.login.success'") shouldBe 1
        enrolledRows(userId, "start") shouldBe 1
        enrolledRows(userId, "verified") shouldBe 1
        sqlInt("SELECT COUNT(*) FROM public.workspace_members WHERE user_id = '$userId' AND workspace_id = '$WORKSPACE_ID'") shouldBe 1

        // Activating TOTP step replay is rejected on immediate re-login.
        val relogin = primaryLogin(email, CHOSEN_PASSWORD)
        relogin.header("Location") shouldBe "/auth/mfa/challenge"
        postForm("/auth/mfa/challenge", relogin.cookies, mapOf("code" to outcome.activatingCode)).statusCode shouldBe 400
    }

    /**
     * #1237 r8 D10: a successful start writes `auth.factor.enrolled` with `stage=start` and the
     * authorization's `via`, in the transaction that consumed it; a refused start writes nothing.
     * Counted by `details_json->>'stage'`, never by the event name alone.
     */
    @Test
    fun `enrollment start writes one start audit row with stage and via only, and a refused start writes none`() {
        val abandonEmail = "mfa-abandon-${UUID.randomUUID().toString().take(8)}@e2e.test"
        val abandonId = insertLocalUser(abandonEmail, CHOSEN_PASSWORD, mustChange = false)
        val abandon = primaryLogin(abandonEmail, CHOSEN_PASSWORD)
        abandon.header("Location") shouldBe "/auth/mfa/enroll"

        postForm("/auth/mfa/enroll", abandon.cookies, mapOf("stage" to "start", "enrollmentToken" to "not-an-authorization"))
            .statusCode shouldBe 400
        enrolledRows(abandonId, "start") shouldBe 0

        val token = E2eMfa.grantEnrollmentAuthorization(postgres.jdbcUrl, postgres.username, postgres.password, abandonEmail, 15L)
        val started = postForm("/auth/mfa/enroll", abandon.cookies, mapOf("stage" to "start", "enrollmentToken" to token))
        started.statusCode shouldBe 200
        enrolledRows(abandonId, "start") shouldBe 1
        enrolledRows(abandonId, "verified") shouldBe 0
        val startDetails =
            sqlNullable(
                "SELECT details_json::text FROM public.audit_log " +
                    "WHERE user_id = '$abandonId' AND event = 'auth.factor.enrolled' AND details_json->>'stage' = 'start'",
            ).shouldNotBeNull()
        mapper.readValue(startDetails, Map::class.java) shouldBe mapOf("stage" to "start", "via" to "host_bootstrap")

        postForm("/auth/mfa/enroll", abandon.cookies, mapOf("stage" to "start", "enrollmentToken" to token)).statusCode shouldBe 400
        enrolledRows(abandonId, "start") shouldBe 1

        // Abandoned: the member never verifies. The start stays on record; no session was issued.
        E2eMfa.assertRedactedAbsent(started.cookie("dp_session"), "dp_session after abandoned enroll start")
        enrolledRows(abandonId, "start") shouldBe 1
        enrolledRows(abandonId, "verified") shouldBe 0

        val verifierEmail = "mfa-verifier-${UUID.randomUUID().toString().take(8)}@e2e.test"
        val verifierId = insertLocalUser(verifierEmail, CHOSEN_PASSWORD, mustChange = false)
        val verifier = primaryLogin(verifierEmail, CHOSEN_PASSWORD)
        val outcome = completeAuthorizedEnrollmentWithRedactionCheck(verifierEmail, verifierId, verifier.cookies)
        outcome.cookies["dp_session"].shouldNotBeNull()
        enrolledRows(verifierId, "start") shouldBe 1
        enrolledRows(verifierId, "verified") shouldBe 1
        val verifiedDetails =
            sqlNullable(
                "SELECT details_json::text FROM public.audit_log " +
                    "WHERE user_id = '$verifierId' AND event = 'auth.factor.enrolled' AND details_json->>'stage' = 'verified'",
            ).shouldNotBeNull()
        val verified = mapper.readTree(verifiedDetails)
        verified.path("reason").asText() shouldBe "initial"
        verified.path("epoch").isInt shouldBe true
    }

    /**
     * #1237 r8 D12, over HTTP with a cookie jar that honours Max-Age. Time passes in the jar and on
     * the server row together: the jar's clock moves forward and the row's `created_at` and
     * `expires_at` move back by the same seconds.
     */
    @Test
    fun `a successful enrollment start renews the setup cookie for the server's five minutes and a refused one does not`() {
        // Member 1: starts 240 s after sign-in and verifies 360 s after it, past the first cookie's deadline.
        val renewed = signInToEnrollment("mfa-cookie-renew")
        val firstTx = renewed.jar.setCookie("dp_mfa_tx").shouldNotBeNull()
        firstTx.attributes["max-age"] shouldBe "300"
        renewed.advance(240)
        val token = grantFor(renewed.email)
        val start = postForm("/auth/mfa/enroll", renewed.jar.present(), mapOf("stage" to "start", "enrollmentToken" to token))
        start.statusCode shouldBe 200
        renewed.jar.absorb(start)
        renewed.advance(120)
        val presented = renewed.jar.present()
        val secret = E2eMfa.extractManualSecret(start.asString())
        val code = E2eMfa.totpCode(secret, E2eMfa.currentStep())
        val verified = postForm("/auth/mfa/enroll", presented, mapOf("stage" to "verify", "code" to code))
        // The behaviour first (360 s after sign-in the setup still completes), then the cookie that carries it.
        verified.statusCode shouldBe 302
        verified.header("Location") shouldBe "/dashboard"
        presented.containsKey("dp_mfa_tx") shouldBe true
        val renewedTx = SetCookie.find(start, "dp_mfa_tx").shouldNotBeNull()
        (renewedTx.value == firstTx.value) shouldBe true
        renewedTx.attributes.filterKeys { it != "expires" } shouldBe firstTx.attributes.filterKeys { it != "expires" }

        // Member 2: the renewed cookie ends with the server's deadline, and the server refuses past it.
        val lapsed = signInToEnrollment("mfa-cookie-lapse")
        val lapsedToken =
            lapsed.jar
                .setCookie("dp_mfa_tx")
                .shouldNotBeNull()
                .value
        lapsed.advance(240)
        val lapsedStart =
            postForm("/auth/mfa/enroll", lapsed.jar.present(), mapOf("stage" to "start", "enrollmentToken" to grantFor(lapsed.email)))
        lapsedStart.statusCode shouldBe 200
        lapsed.jar.absorb(lapsedStart)
        lapsed.advance(301)
        lapsed.jar.present().containsKey("dp_mfa_tx") shouldBe false
        val lapsedCode = E2eMfa.totpCode(E2eMfa.extractManualSecret(lapsedStart.asString()), E2eMfa.currentStep())
        val byHand =
            postForm(
                "/auth/mfa/enroll",
                lapsed.jar.present() + ("dp_mfa_tx" to lapsedToken),
                mapOf(
                    "stage" to "verify",
                    "code" to lapsedCode,
                ),
            )
        byHand.statusCode shouldBe 302
        byHand.header("Location").shouldNotBeNull() shouldContain "/login"

        // Member 3: a refused start sends no cookie and leaves the server deadline where it was.
        val refused = signInToEnrollment("mfa-cookie-refused")
        refused.advance(240)
        val deadlineBefore = challengeDeadline(refused.userId)
        val refusedStart =
            postForm("/auth/mfa/enroll", refused.jar.present(), mapOf("stage" to "start", "enrollmentToken" to "not-an-authorization"))
        refusedStart.statusCode shouldBe 400
        E2eMfa.assertRedactedAbsent(SetCookie.find(refusedStart, "dp_mfa_tx"), "dp_mfa_tx on refused start")
        refused.jar.absorb(refusedStart)
        challengeDeadline(refused.userId) shouldBe deadlineBefore
        refused.advance(61)
        refused.jar.present().containsKey("dp_mfa_tx") shouldBe false
    }

    private inner class EnrollingMember(
        val email: String,
        val userId: String,
        val jar: CookieJar,
    ) {
        /** Moves the jar's clock forward and the member's open challenge back by [seconds]. */
        fun advance(seconds: Long) {
            jar.advance(seconds)
            sqlExec(
                "UPDATE public.member_mfa_challenges " +
                    "SET created_at = created_at - INTERVAL '$seconds seconds', expires_at = expires_at - INTERVAL '$seconds seconds' " +
                    "WHERE member_id = '$userId' AND consumed_at IS NULL",
            )
        }
    }

    private fun signInToEnrollment(prefix: String): EnrollingMember {
        val email = "$prefix-${UUID.randomUUID().toString().take(8)}@e2e.test"
        val userId = insertLocalUser(email, CHOSEN_PASSWORD, mustChange = false)
        val jar = CookieJar()
        val page = given().port(port).get("/login")
        page.statusCode shouldBe 200
        jar.absorb(page)
        val csrf = Regex("""name="_csrf" value="([^"]+)"""").find(page.asString()).shouldNotBeNull().groupValues[1]
        val login =
            given()
                .port(port)
                .cookies(jar.present())
                .contentType(ContentType.URLENC)
                .formParam("_csrf", csrf)
                .formParam("email", email)
                .formParam("password", CHOSEN_PASSWORD)
                .redirects()
                .follow(false)
                .post("/login")
        login.header("Location") shouldBe "/auth/mfa/enroll"
        jar.absorb(login)
        return EnrollingMember(email, userId, jar)
    }

    private fun grantFor(email: String): String =
        E2eMfa.grantEnrollmentAuthorization(postgres.jdbcUrl, postgres.username, postgres.password, email, 15L)

    private fun challengeDeadline(userId: String): String =
        sqlNullable(
            "SELECT expires_at::text FROM public.member_mfa_challenges WHERE member_id = '$userId' AND consumed_at IS NULL",
        ).shouldNotBeNull()

    private fun enrolledRows(
        userId: String,
        stage: String,
    ): Int =
        sqlInt(
            "SELECT COUNT(*) FROM public.audit_log " +
                "WHERE user_id = '$userId' AND event = 'auth.factor.enrolled' AND details_json->>'stage' = '$stage'",
        )

    private fun assertDeferredSideEffectsUnwritten(userId: String) {
        sqlNullable("SELECT last_login_at::text FROM public.users WHERE id = '$userId'").shouldBeNull()
        sqlInt("SELECT COUNT(*) FROM public.audit_log WHERE user_id = '$userId' AND event = 'auth.login.success'") shouldBe 0
        sqlInt("SELECT COUNT(*) FROM public.workspace_members WHERE user_id = '$userId'") shouldBe 0
    }

    private fun completeForcedPasswordAndVerifyRotation(
        primary: PrimaryResult,
        firstTx: String,
    ): Map<String, String> {
        val pwResp =
            postForm(
                "/auth/mfa/password",
                primary.cookies,
                mapOf(
                    "currentPassword" to INITIAL_PASSWORD,
                    "newPassword" to CHOSEN_PASSWORD,
                    "confirmPassword" to CHOSEN_PASSWORD,
                ),
            )
        pwResp.statusCode shouldBe 302
        pwResp.header("Location") shouldBe "/auth/mfa/enroll"
        E2eMfa.assertRedactedAbsent(pwResp.cookie("dp_session"), "dp_session after forced password change")
        val rotatedTx = pwResp.cookie("dp_mfa_tx").shouldNotBeNull()
        (rotatedTx != firstTx) shouldBe true
        given()
            .port(port)
            .cookies(primary.cookies)
            .redirects()
            .follow(false)
            .get("/auth/mfa/enroll")
            .statusCode shouldBe 302
        return primary.cookies + mapOf("dp_mfa_tx" to rotatedTx)
    }

    private fun assertBlankAndUnauthorizedEnrollRefused(enrollCookies: Map<String, String>) {
        val blankGet =
            given()
                .port(port)
                .cookies(enrollCookies)
                .redirects()
                .follow(false)
                .get("/auth/mfa/enroll")
        blankGet.statusCode shouldBe 200
        blankGet.header("Cache-Control") shouldContain "no-store"
        E2eMfa.assertRedactedDoesNotContain(blankGet.asString(), "mfa-manual-secret", "blank enrollment form (mfa-manual-secret)")
        E2eMfa.assertRedactedDoesNotContain(blankGet.asString(), "otpauth://", "blank enrollment form (otpauth://)")
        E2eMfa.assertRedactedDoesNotContain(blankGet.asString(), "data:image/svg+xml", "blank enrollment form (data:image/svg+xml)")

        val unauthEmail = "mfa-unauth-${UUID.randomUUID().toString().take(8)}@e2e.test"
        insertLocalUser(unauthEmail, CHOSEN_PASSWORD, mustChange = false)
        val unauthCookies = primaryLogin(unauthEmail, CHOSEN_PASSWORD).cookies
        val badStart = postForm("/auth/mfa/enroll", unauthCookies, mapOf("stage" to "start", "enrollmentToken" to "not-valid"))
        badStart.statusCode shouldBe 400
        E2eMfa.assertRedactedDoesNotContain(badStart.asString(), "mfa-manual-secret", "refused enrollment form (mfa-manual-secret)")

        val expiredToken = E2eMfa.grantEnrollmentAuthorization(postgres.jdbcUrl, postgres.username, postgres.password, unauthEmail, -5L)
        postForm("/auth/mfa/enroll", unauthCookies, mapOf("stage" to "start", "enrollmentToken" to expiredToken)).statusCode shouldBe 400
    }

    private data class EnrollOutcome(
        val cookies: Map<String, String>,
        val activatingCode: String,
    )

    private fun completeAuthorizedEnrollmentWithRedactionCheck(
        email: String,
        userId: String,
        enrollCookies: Map<String, String>,
    ): EnrollOutcome {
        val rawAuthToken = E2eMfa.grantEnrollmentAuthorization(postgres.jdbcUrl, postgres.username, postgres.password, email, 15L)
        val rootLogger = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
        lateinit var manualSecret: String
        lateinit var activatingCode: String
        lateinit var verifiedCookies: Map<String, String>
        val logLines =
            capturingLogEvents(rootLogger) {
                val started = postForm("/auth/mfa/enroll", enrollCookies, mapOf("stage" to "start", "enrollmentToken" to rawAuthToken))
                started.statusCode shouldBe 200
                started.header("Cache-Control") shouldContain "no-store"
                E2eMfa.assertRedactedContains(started.asString(), "data:image/svg+xml;base64,", "authorized enrollment form")
                E2eMfa.assertRedactedContains(started.asString(), "otpauth://totp/", "authorized enrollment form")
                manualSecret = E2eMfa.extractManualSecret(started.asString())

                postForm("/auth/mfa/enroll", enrollCookies, mapOf("stage" to "start", "enrollmentToken" to rawAuthToken))
                    .statusCode shouldBe 400

                val wrongCode = E2eMfa.codeRejectedAt(E2eMfa.currentStep(), manualSecret)
                val wrongVerify = postForm("/auth/mfa/enroll", enrollCookies, mapOf("stage" to "verify", "code" to wrongCode))
                wrongVerify.statusCode shouldBe 400
                E2eMfa.assertRedactedDoesNotContain(wrongVerify.asString(), manualSecret, "enroll retry body")
                E2eMfa.assertRedactedDoesNotContain(wrongVerify.asString(), "data:image/svg+xml", "enrollment retry QR")

                activatingCode = E2eMfa.totpCode(manualSecret, E2eMfa.currentStep())
                val verified = postForm("/auth/mfa/enroll", enrollCookies, mapOf("stage" to "verify", "code" to activatingCode))
                verified.statusCode shouldBe 302
                verified.header("Location") shouldBe "/dashboard"
                verifiedCookies = enrollCookies + verified.detailedCookies().asList().associate { it.name to it.value }
            }.map { it.formattedMessage }

        val auditBlob = sqlNullable("SELECT string_agg(details_json::text, ' ') FROM public.audit_log WHERE user_id = '$userId'").orEmpty()
        listOf(rawAuthToken, manualSecret, activatingCode, "otpauth://").forEach { secret ->
            logLines.forEach { E2eMfa.assertRedactedDoesNotContain(it, secret, "application log line") }
            E2eMfa.assertRedactedDoesNotContain(auditBlob, secret, "audit_log details")
        }
        return EnrollOutcome(verifiedCookies, activatingCode)
    }

    private fun assertExactMfaHttpMethods() {
        given()
            .port(port)
            .accept("application/json")
            .cookie(E2eSession.CSRF_COOKIE, E2eSession.CSRF_TOKEN)
            .header(E2eSession.CSRF_HEADER, E2eSession.CSRF_TOKEN)
            .redirects()
            .follow(false)
            .put("/auth/mfa/challenge")
            .statusCode shouldBe 401
        given()
            .port(port)
            .accept("application/json")
            .cookie(E2eSession.CSRF_COOKIE, E2eSession.CSRF_TOKEN)
            .header(E2eSession.CSRF_HEADER, E2eSession.CSRF_TOKEN)
            .redirects()
            .follow(false)
            .delete("/auth/mfa/enroll")
            .statusCode shouldBe 401
        given()
            .port(port)
            .accept("application/json")
            .redirects()
            .follow(false)
            .get("/auth/mfa/cancel")
            .statusCode shouldBe 401
    }

    @Test
    fun `challenge enforces expiry, five-failure exhaustion, cancellation, exact HTTP methods, and same-origin`() {
        val email = "mfa-chal-${UUID.randomUUID().toString().take(8)}@e2e.test"
        val userId = insertLocalUser(email, CHOSEN_PASSWORD, mustChange = false)
        val secret = E2eMfa.seedActiveFactorForEmail(postgres.jdbcUrl, postgres.username, postgres.password, email, ENCRYPTION_KEY)

        assertExactMfaHttpMethods()

        // Cross-origin and cross-site POSTs are refused 403.
        val first = primaryLogin(email, CHOSEN_PASSWORD)
        first.header("Location") shouldBe "/auth/mfa/challenge"
        postForm("/auth/mfa/challenge", first.cookies, mapOf("code" to "123456"), origin = "https://evil.example")
            .statusCode shouldBe 403
        postForm("/auth/mfa/challenge", first.cookies, mapOf("code" to "123456"), fetchSite = "cross-site")
            .statusCode shouldBe 403

        // Cancellation consumes dp_mfa_tx and returns to /login; cancelled tx cannot be reused.
        val cancelled = postForm("/auth/mfa/cancel", first.cookies, emptyMap())
        cancelled.statusCode shouldBe 302
        cancelled.header("Location") shouldBe "/login"
        given()
            .port(port)
            .cookies(first.cookies)
            .redirects()
            .follow(false)
            .get("/auth/mfa/challenge")
            .header("Location") shouldBe
            "/login?error=mfa_required"

        // Expiry (>5 min) invalidates an active challenge.
        val expiring = primaryLogin(email, CHOSEN_PASSWORD)
        sqlExec(
            "UPDATE public.member_mfa_challenges " +
                "SET created_at = NOW() - INTERVAL '2 minutes', expires_at = NOW() - INTERVAL '1 minute' " +
                "WHERE member_id = '$userId'",
        )
        postForm("/auth/mfa/challenge", expiring.cookies, mapOf("code" to "123456")).header("Location") shouldBe "/login?error=mfa_required"

        // Five consecutive wrong codes exhaust the challenge.
        val exhaust = primaryLogin(email, CHOSEN_PASSWORD)
        val wrongCode = E2eMfa.codeRejectedAt(E2eMfa.currentStep(), secret)
        repeat(4) {
            postForm("/auth/mfa/challenge", exhaust.cookies, mapOf("code" to wrongCode)).statusCode shouldBe 400
        }
        val fifth = postForm("/auth/mfa/challenge", exhaust.cookies, mapOf("code" to wrongCode))
        fifth.statusCode shouldBe 302
        fifth.header("Location") shouldBe "/login?error=mfa_failed"
    }

    /**
     * C1 (#1237 r2): behind a TLS-terminating edge the app sees plain http while the browser sends
     * `Origin: https://<host>`. With no `base-url` and the edge (loopback here) declared in
     * `trusted-proxies`, the challenge POST in that exact shape — portless `Host`, `https` Origin,
     * `Sec-Fetch-Site: same-origin` — reaches the challenge; a foreign `https` origin does not.
     */
    @Test
    fun `challenge behind a TLS edge - trusted peer admits the https origin of its own Host and refuses a foreign one`() {
        val email = "mfa-edge-${UUID.randomUUID().toString().take(8)}@e2e.test"
        insertLocalUser(email, CHOSEN_PASSWORD, mustChange = false)
        val secret = E2eMfa.seedActiveFactorForEmail(postgres.jdbcUrl, postgres.username, postgres.password, email, ENCRYPTION_KEY)
        val primary = primaryLogin(email, CHOSEN_PASSWORD)
        primary.header("Location") shouldBe "/auth/mfa/challenge"

        val foreign =
            postForm(
                "/auth/mfa/challenge",
                primary.cookies,
                mapOf("code" to "123456"),
                origin = "https://evil.example.test",
                host = EDGE_HOST,
            )
        foreign.statusCode shouldBe 403
        E2eMfa.assertRedactedContains(foreign.asString(), "auth.csrf.invalid", "foreign-origin verification response")

        val edgeOrigin = "https://$EDGE_HOST"
        val wrongCode = E2eMfa.codeRejectedAt(E2eMfa.currentStep(), secret)
        val wrong = postForm("/auth/mfa/challenge", primary.cookies, mapOf("code" to wrongCode), origin = edgeOrigin, host = EDGE_HOST)
        wrong.statusCode shouldBe 400
        E2eMfa.assertRedactedDoesNotContain(wrong.asString(), "auth.csrf.invalid", "same-origin code rejection (auth.csrf.invalid)")

        val code = E2eMfa.totpCode(secret, E2eMfa.currentStep())
        val admitted = postForm("/auth/mfa/challenge", primary.cookies, mapOf("code" to code), origin = edgeOrigin, host = EDGE_HOST)
        admitted.statusCode shouldBe 302
        admitted.header("Location") shouldBe "/dashboard"
        admitted.cookie("dp_session").shouldNotBeNull()
    }

    /** C5 (#1237 r2): the attributes of the `dp_session` cookie minted when the MFA ceremony completes. */
    @Test
    fun `completed challenge mints dp_session HttpOnly, Secure per posture, SameSite Lax, Path root, host-only, Max-Age of the JWT ttl`() {
        val email = "mfa-cookie-${UUID.randomUUID().toString().take(8)}@e2e.test"
        insertLocalUser(email, CHOSEN_PASSWORD, mustChange = false)
        val secret = E2eMfa.seedActiveFactorForEmail(postgres.jdbcUrl, postgres.username, postgres.password, email, ENCRYPTION_KEY)
        val primary = primaryLogin(email, CHOSEN_PASSWORD)
        val completed =
            postForm("/auth/mfa/challenge", primary.cookies, mapOf("code" to E2eMfa.totpCode(secret, E2eMfa.currentStep())))
        completed.statusCode shouldBe 302

        val raw = completed.headers.getValues("Set-Cookie").single { it.startsWith("dp_session=") && !it.startsWith("dp_session=;") }
        val attributes = raw.split(";").drop(1).map { it.trim() }
        val names = attributes.map { it.substringBefore("=").lowercase() }
        // The auth module is not on this module's compile classpath (app depends on it as
        // implementation), so the context's own AuthProperties bean is read reflectively.
        val authProperties = context.getBean(Class.forName("co.datapipelines.auth.AuthProperties"))
        val secure = authProperties.javaClass.getMethod("secureCookies").invoke(authProperties) as Boolean
        val jwt = authProperties.javaClass.getMethod("getJwt").invoke(authProperties)
        val ttlHours = jwt.javaClass.getMethod("getTtlHours").invoke(jwt) as Long
        ("httponly" in names) shouldBe true
        ("secure" in names) shouldBe secure
        attributes.single { it.startsWith("SameSite=", ignoreCase = true) }.substringAfter("=") shouldBe "Lax"
        attributes.single { it.startsWith("Path=", ignoreCase = true) }.substringAfter("=") shouldBe "/"
        ("domain" in names) shouldBe false
        attributes.single { it.startsWith("Max-Age=", ignoreCase = true) }.substringAfter("=").toLong() shouldBe
            ttlHours * SECONDS_PER_HOUR
    }

    /**
     * C6 (#1237 r2): every MFA transaction takes its locks in one order — challenge rows, then the
     * authenticator row, then enrollment authorizations. A code verification holds its challenge and
     * then asks for the authenticator; assisted recovery must not hold the authenticator while it
     * waits for that challenge. Driven deterministically: the "verifier" connection takes the two
     * locks a verify takes, in the verify's order, with recovery parked on the challenge in between
     * (synchronised on `pg_stat_activity`, never on time). Under the reversed recovery order this
     * is a deadlock (SQLSTATE 40P01) and recovery is its victim.
     */
    @Test
    fun `assisted recovery racing a code verification takes the challenge lock first and never deadlocks`() {
        val email = "mfa-lock-${UUID.randomUUID().toString().take(8)}@e2e.test"
        val userId = insertLocalUser(email, CHOSEN_PASSWORD, mustChange = false)
        E2eMfa.seedActiveFactorForEmail(postgres.jdbcUrl, postgres.username, postgres.password, email, ENCRYPTION_KEY)
        primaryLogin(email, CHOSEN_PASSWORD).header("Location") shouldBe "/auth/mfa/challenge"
        val challengeId =
            sqlNullable("SELECT id::text FROM public.member_mfa_challenges WHERE member_id = '$userId' AND consumed_at IS NULL")
                .shouldNotBeNull()

        val outcome =
            E2eLockRace.holdThenRace(
                jdbcUrl = postgres.jdbcUrl,
                username = postgres.username,
                password = postgres.password,
                firstLock = "SELECT id FROM public.member_mfa_challenges WHERE id = '$challengeId' FOR UPDATE",
                secondLock = "SELECT member_id FROM public.member_authenticators WHERE member_id = '$userId' FOR UPDATE",
                waitingOnTable = "member_mfa_challenges",
            ) { recoverViaService(UUID.fromString(userId)) }

        outcome.secondLockFailure.shouldBeNull()
        outcome.racerFailure.shouldBeNull()
        sqlInt("SELECT epoch FROM public.member_authenticators WHERE member_id = '$userId'") shouldBe 2
        sqlNullable("SELECT status FROM public.member_authenticators WHERE member_id = '$userId'") shouldBe "INACTIVE"
        sqlInt("SELECT COUNT(*) FROM public.member_mfa_challenges WHERE member_id = '$userId' AND consumed_at IS NULL") shouldBe 0
    }

    /** `MfaService.recoverMember` on this context's bean (the auth module is not on this module's compile classpath). */
    private fun recoverViaService(memberId: UUID) {
        val serviceType = Class.forName("co.datapipelines.auth.MfaService")
        val service = context.getBean(serviceType)
        val recover = serviceType.getMethod("recoverMember", UUID::class.java, UUID::class.java, String::class.java)
        try {
            recover.invoke(service, memberId, UUID.fromString(SUPER_ADMIN_ID), "admin_recovery").shouldNotBeNull()
        } catch (e: java.lang.reflect.InvocationTargetException) {
            throw e.targetException
        }
    }

    @Test
    fun `voluntary replacement works for local zero-workspace member and rejects old factor and activating step replay`() {
        val zeroWsEmail = "mfa-zerows-${UUID.randomUUID().toString().take(8)}@e2e.test"
        val zeroWsId = insertLocalUser(zeroWsEmail, CHOSEN_PASSWORD, mustChange = false)
        val oldSecret = E2eMfa.seedActiveFactorForEmail(postgres.jdbcUrl, postgres.username, postgres.password, zeroWsEmail, ENCRYPTION_KEY)
        val session = E2eSession.jwt(JWT_SECRET, zeroWsId, zeroWsEmail, workspace = null, seedAuthenticator = false, loginMethod = "pwd")
        val cookies = mapOf("dp_session" to session, "dp_csrf" to E2eSession.CSRF_TOKEN)

        given()
            .port(port)
            .cookies(cookies)
            .get("/auth/mfa/replace")
            .statusCode shouldBe 200
        val currentStep = E2eMfa.currentStep()
        val start =
            postForm(
                "/auth/mfa/replace",
                cookies,
                mapOf(
                    "stage" to "start",
                    "currentPassword" to CHOSEN_PASSWORD,
                    "currentCode" to E2eMfa.totpCode(oldSecret, currentStep),
                ),
            )
        start.statusCode shouldBe 200
        start.header("Cache-Control") shouldContain "no-store"
        val newSecret = E2eMfa.extractManualSecret(start.asString())
        val txCookies = cookies + start.detailedCookies().asList().associate { it.name to it.value }

        val activatingCode = E2eMfa.totpCode(newSecret, currentStep)
        val verified = postForm("/auth/mfa/replace", txCookies, mapOf("stage" to "verify", "code" to activatingCode))
        verified.statusCode shouldBe 302
        verified.header("Location") shouldBe "/workspaces?ok=mfa_replaced"
        val rotatedSession = verified.cookie("dp_session").shouldNotBeNull()
        decodeJwtPayload(rotatedSession)["mfa_epoch"].asInt() shouldBe 2
        given()
            .port(port)
            .cookie("dp_session", session)
            .get("/api/v1/workspaces")
            .statusCode shouldBe 401
        given()
            .port(port)
            .cookie("dp_session", rotatedSession)
            .get("/api/v1/workspaces")
            .statusCode shouldBe 200

        val next = primaryLogin(zeroWsEmail, CHOSEN_PASSWORD)
        val oldCode = E2eMfa.oldFactorCodeRejectedByNew(currentStep, oldSecret, newSecret)
        postForm("/auth/mfa/challenge", next.cookies, mapOf("code" to oldCode)).statusCode shouldBe 400
        postForm("/auth/mfa/challenge", next.cookies, mapOf("code" to activatingCode)).statusCode shouldBe 400
    }

    @Test
    fun `voluntary replacement for OIDC sessions requires fresh primary_at within 5 minutes`() {
        val oidcEmail = "mfa-oidc-rep-${UUID.randomUUID().toString().take(8)}@e2e.test"
        val oidcId = insertOidcUser(oidcEmail)
        val providerPin = insertActiveProvider()
        val bindingPin = insertProviderBinding(oidcId, providerPin)
        val secret = E2eMfa.seedActiveFactorForEmail(postgres.jdbcUrl, postgres.username, postgres.password, oidcEmail, ENCRYPTION_KEY)
        val now = Instant.now().epochSecond
        val step = E2eMfa.currentStep()

        val staleSession =
            E2eSession.jwt(
                JWT_SECRET,
                oidcId,
                oidcEmail,
                workspace = null,
                mfaAt = now,
                primaryAt = now - 310,
                seedAuthenticator = false,
                loginMethod = "oidc",
                providerPin = providerPin,
                bindingPin = bindingPin,
            )
        val staleStart =
            postForm(
                "/auth/mfa/replace",
                mapOf("dp_session" to staleSession, "dp_csrf" to E2eSession.CSRF_TOKEN),
                mapOf("stage" to "start", "currentCode" to E2eMfa.totpCode(secret, step - 1)),
            )
        staleStart.statusCode shouldBe 400

        val freshSession =
            E2eSession.jwt(
                JWT_SECRET,
                oidcId,
                oidcEmail,
                workspace = null,
                mfaAt = now,
                primaryAt = now - 290,
                seedAuthenticator = false,
                loginMethod = "oidc",
                providerPin = providerPin,
                bindingPin = bindingPin,
            )
        val freshStart =
            postForm(
                "/auth/mfa/replace",
                mapOf("dp_session" to freshSession, "dp_csrf" to E2eSession.CSRF_TOKEN),
                mapOf("stage" to "start", "currentCode" to E2eMfa.totpCode(secret, step)),
            )
        freshStart.statusCode shouldBe 200
        E2eMfa.assertRedactedContains(freshStart.asString(), "mfa-manual-secret", "fresh enrollment form")
        // The context is shared with suites that sign in with passwords only: leave no provider on their login page.
        sqlExec("DELETE FROM public.auth_identity_bindings WHERE id = '${bindingPin.first}'")
        sqlExec("DELETE FROM public.auth_provider_namespaces WHERE provider_id = '${providerPin.first}'")
        sqlExec("DELETE FROM public.auth_providers WHERE id = '${providerPin.first}'")
    }

    @Test
    fun `workspace switch preserves mfa_at, mfa_epoch, primary_at, and exp verbatim`() {
        val email = "mfa-sw-${UUID.randomUUID().toString().take(8)}@e2e.test"
        val userId = insertLocalUser(email, CHOSEN_PASSWORD, mustChange = false)
        addWorkspaceMember(WORKSPACE_ID, userId, "author")
        addWorkspaceMember(WORKSPACE_B_ID, userId, "author")
        val now = Instant.now().epochSecond
        val original =
            E2eSession.jwt(
                JWT_SECRET,
                userId,
                email,
                workspace = WORKSPACE_NAME,
                mfaAt = now - 30,
                mfaEpoch = 1,
                primaryAt = now - 45,
            )
        val originalPayload = decodeJwtPayload(original)

        val switched =
            postForm(
                "/workspace/switch",
                mapOf("dp_session" to original, "dp_csrf" to E2eSession.CSRF_TOKEN),
                mapOf("name" to WORKSPACE_B_NAME),
            )
        switched.statusCode shouldBe 302
        val reissued = switched.cookie("dp_session").shouldNotBeNull()
        val reissuedPayload = decodeJwtPayload(reissued)
        reissuedPayload["active_workspace"].asText() shouldBe WORKSPACE_B_NAME
        reissuedPayload["mfa_at"].asLong() shouldBe originalPayload["mfa_at"].asLong()
        reissuedPayload["mfa_epoch"].asInt() shouldBe originalPayload["mfa_epoch"].asInt()
        reissuedPayload["primary_at"].asLong() shouldBe originalPayload["primary_at"].asLong()
        reissuedPayload["exp"].asLong() shouldBe originalPayload["exp"].asLong()
    }

    @Test
    fun `assisted recovery enforces RBAC, live assurance rejects invalid sessions across REST HTML htmx, and API key passes`() {
        val targetEmail = "mfa-target-${UUID.randomUUID().toString().take(8)}@e2e.test"
        val targetId = insertLocalUser(targetEmail, CHOSEN_PASSWORD, mustChange = false)
        val targetSession = E2eSession.jwt(JWT_SECRET, targetId, targetEmail, workspace = WORKSPACE_NAME)

        // Viewer and workspace_admin are refused 403 auth.role_required; API key refused 403 endpoint.key_kind_refused.
        val wsAdminSession = E2eSession.jwt(JWT_SECRET, WS_ADMIN_ID, "mfa-wsadmin@e2e.test", workspace = WORKSPACE_NAME)
        val refusedMember =
            given()
                .port(port)
                .asSession(wsAdminSession)
                .header("Origin", "http://localhost:$port")
                .post("/api/v1/auth/mfa/members/$targetId/recovery")
        refusedMember.statusCode shouldBe 403
        E2eMfa.assertRedactedContains(refusedMember.asString(), "auth.role_required", "member recovery refusal")

        val refusedKey =
            given()
                .port(port)
                .header("DP-API-Key", MCP_KEY.plaintext)
                .post("/api/v1/auth/mfa/members/$targetId/recovery")
        refusedKey.statusCode shouldBe 403
        E2eMfa.assertRedactedContains(refusedKey.asString(), "endpoint.key_kind_refused", "key recovery refusal")

        // Super admin recovers target -> 200 no-store, increments epoch, invalidates target session immediately.
        val superSession = E2eSession.jwt(JWT_SECRET, SUPER_ADMIN_ID, "mfa-super@e2e.test", workspace = WORKSPACE_NAME)
        val recovered =
            given()
                .port(port)
                .asSession(superSession)
                .header("Origin", "http://localhost:$port")
                .post("/api/v1/auth/mfa/members/$targetId/recovery")
        recovered.statusCode shouldBe 200
        recovered.header("Cache-Control") shouldContain "no-store"
        recovered.jsonPath().getString("data.enrollment_token").shouldNotBeNull()
        recovered.jsonPath().getInt("data.epoch") shouldBe 2

        // Reset session rejected across REST (401 auth.mfa_required), HTML (302 /login?error=mfa_required), htmx (401 + HX-Redirect).
        assertMfaRequiredAcrossSurfaces(targetSession)

        // Legacy (missing MFA claims), future mfa_at (>+60s), and stale mfa_at (>24h) all rejected.
        val now = Instant.now().epochSecond
        val healthyEmail = "mfa-live-${UUID.randomUUID().toString().take(8)}@e2e.test"
        val healthyId = insertLocalUser(healthyEmail, CHOSEN_PASSWORD, mustChange = false)
        E2eSession.seedAuthenticator(postgres.jdbcUrl, postgres.username, postgres.password, healthyId)
        assertMfaRequiredAcrossSurfaces(
            E2eSession.jwt(JWT_SECRET, healthyId, healthyEmail, includeMfaClaims = false, seedAuthenticator = false),
        )
        assertMfaRequiredAcrossSurfaces(
            E2eSession.jwt(JWT_SECRET, healthyId, healthyEmail, mfaAt = now + 300, seedAuthenticator = false),
        )
        assertMfaRequiredAcrossSurfaces(
            E2eSession.jwt(JWT_SECRET, healthyId, healthyEmail, mfaAt = now - 90_000, seedAuthenticator = false),
        )

        // Machine API key control still passes unaffected on /mcp.
        val mcpResp =
            given()
                .port(port)
                .header("DP-API-Key", MCP_KEY.plaintext)
                .contentType(ContentType.JSON)
                .accept("application/json, text/event-stream")
                .body("""{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}""")
                .post("/mcp")
        mcpResp.statusCode shouldBe 200
    }

    @Test
    fun `shared admission rate limit returns 429 with Retry-After and retention purge keeps unexpired replay rows`() {
        // 1. Admission limiter (default 5 per 60s): 6th MFA POST for the same member gets 429 + Retry-After.
        val email = "mfa-rl-${UUID.randomUUID().toString().take(8)}@e2e.test"
        insertLocalUser(email, CHOSEN_PASSWORD, mustChange = false)
        val secret = E2eMfa.seedActiveFactorForEmail(postgres.jdbcUrl, postgres.username, postgres.password, email, ENCRYPTION_KEY)
        val first = primaryLogin(email, CHOSEN_PASSWORD)
        val wrongCode = E2eMfa.codeRejectedAt(E2eMfa.currentStep(), secret)
        repeat(4) { postForm("/auth/mfa/challenge", first.cookies, mapOf("code" to wrongCode)).statusCode shouldBe 400 }
        postForm("/auth/mfa/challenge", first.cookies, mapOf("code" to wrongCode)).statusCode shouldBe 302
        val second = primaryLogin(email, CHOSEN_PASSWORD)
        val throttled = postForm("/auth/mfa/challenge", second.cookies, mapOf("code" to wrongCode))
        throttled.statusCode shouldBe 429
        throttled.header("Retry-After").toInt() shouldBeGreaterThanOrEqual 1

        // 2. Retention purge deletes expired rows only, keeping unexpired consumed rows intact.
        val purgeEmail = "mfa-purge-${UUID.randomUUID().toString().take(8)}@e2e.test"
        val purgeUser = insertLocalUser(purgeEmail, CHOSEN_PASSWORD, mustChange = false)
        E2eSession.seedAuthenticator(postgres.jdbcUrl, postgres.username, postgres.password, purgeUser)
        val expiredAuthId = UUID.randomUUID()
        val liveConsumedAuthId = UUID.randomUUID()
        sqlExec(
            """
            INSERT INTO public.member_mfa_enrollment_authorizations (
                id, token_digest, member_id, issued_via, created_at, expires_at, consumed_at
            )
            VALUES
              ('$expiredAuthId', '${UUID.randomUUID()}', '$purgeUser', 'host_bootstrap',
               NOW() - INTERVAL '30 minutes', NOW() - INTERVAL '5 minutes', NOW() - INTERVAL '10 minutes'),
              ('$liveConsumedAuthId', '${UUID.randomUUID()}', '$purgeUser', 'host_bootstrap',
               NOW() - INTERVAL '1 minute', NOW() + INTERVAL '14 minutes', NOW())
            """.trimIndent(),
        )
        val purgeBean = context.getBean(Class.forName("co.datapipelines.auth.MfaRetentionPurge"))
        purgeBean.javaClass.getMethod("purgeOnce").invoke(purgeBean)

        sqlInt("SELECT COUNT(*) FROM public.member_mfa_enrollment_authorizations WHERE id = '$expiredAuthId'") shouldBe 0
        sqlInt("SELECT COUNT(*) FROM public.member_mfa_enrollment_authorizations WHERE id = '$liveConsumedAuthId'") shouldBe 1
        sqlInt("SELECT COUNT(*) FROM public.member_authenticators WHERE member_id = '$purgeUser'") shouldBe 1
    }

    private data class CsrfCase(
        val name: String,
        val userId: String,
        val path: String,
        val cookies: Map<String, String>,
        val params: Map<String, String>,
    )

    @Test
    fun `every MFA POST enforces CSRF double-submit regardless of DP-API-Key header (#1237 r9 C2)`() {
        val carriers =
            listOf(
                "none" to null,
                "garbage" to "garbage",
                "unknown-shape" to "dpk_AAAAAAAAAAAA.bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                "valid-mcp" to MCP_KEY.plaintext,
            )
        val tokenModes = listOf("absent" to null, "wrong" to "wrong-csrf-token")
        val (pwId, pwHashBefore, cases) = buildPreSessionCsrfCases()

        cases.forEach { c ->
            val snapshotBefore = challengeSnapshot(c.userId)
            carriers.forEach { (carrierName, keyHeader) ->
                tokenModes.forEach { (tokenMode, csrfParam) ->
                    val resp = postWithoutValidCsrf(c.path, c.cookies, c.params, csrfParam, keyHeader)
                    io.kotest.assertions.withClue("route=${c.name} carrier=$carrierName token=$tokenMode") {
                        resp.statusCode shouldBe 403
                        E2eMfa.assertRedactedContains(resp.asString(), "auth.csrf.invalid", "MFA CSRF refusal")
                        challengeSnapshot(c.userId) shouldBe snapshotBefore
                    }
                }
            }
        }
        (sqlNullable("SELECT password_hash FROM public.users WHERE id = '$pwId'") == pwHashBefore) shouldBe true
        assertReplaceCsrfWithKeyHeaders(carriers)
    }

    private fun buildPreSessionCsrfCases(): Triple<String, String, List<CsrfCase>> {
        val pwEmail = "mfa-csrf-pw-${UUID.randomUUID().toString().take(8)}@e2e.test"
        val pwId = insertLocalUser(pwEmail, INITIAL_PASSWORD, mustChange = true)
        val pwHashBefore = sqlNullable("SELECT password_hash FROM public.users WHERE id = '$pwId'").shouldNotBeNull()
        val pwLogin = primaryLogin(pwEmail, INITIAL_PASSWORD)

        val enrollStartEmail = "mfa-csrf-es-${UUID.randomUUID().toString().take(8)}@e2e.test"
        val enrollStartId = insertLocalUser(enrollStartEmail, CHOSEN_PASSWORD, mustChange = false)
        val enrollStartLogin = primaryLogin(enrollStartEmail, CHOSEN_PASSWORD)
        val enrollStartAuth = grantFor(enrollStartEmail)

        val enrollVerifyEmail = "mfa-csrf-ev-${UUID.randomUUID().toString().take(8)}@e2e.test"
        val enrollVerifyId = insertLocalUser(enrollVerifyEmail, CHOSEN_PASSWORD, mustChange = false)
        val enrollVerifyLogin = primaryLogin(enrollVerifyEmail, CHOSEN_PASSWORD)
        val evStarted =
            postForm(
                "/auth/mfa/enroll",
                enrollVerifyLogin.cookies,
                mapOf("stage" to "start", "enrollmentToken" to grantFor(enrollVerifyEmail)),
            )
        evStarted.statusCode shouldBe 200
        val evCode = E2eMfa.totpCode(E2eMfa.extractManualSecret(evStarted.asString()), E2eMfa.currentStep())

        val chalEmail = "mfa-csrf-ch-${UUID.randomUUID().toString().take(8)}@e2e.test"
        val chalId = insertLocalUser(chalEmail, CHOSEN_PASSWORD, mustChange = false)
        val chalSecret = E2eMfa.seedActiveFactorForEmail(postgres.jdbcUrl, postgres.username, postgres.password, chalEmail, ENCRYPTION_KEY)
        val chalLogin = primaryLogin(chalEmail, CHOSEN_PASSWORD)
        val chalCode = E2eMfa.totpCode(chalSecret, E2eMfa.currentStep())

        val cancelEmail = "mfa-csrf-ca-${UUID.randomUUID().toString().take(8)}@e2e.test"
        val cancelId = insertLocalUser(cancelEmail, CHOSEN_PASSWORD, mustChange = false)
        val cancelLogin = primaryLogin(cancelEmail, CHOSEN_PASSWORD)

        val cases =
            listOf(
                CsrfCase(
                    "password",
                    pwId,
                    "/auth/mfa/password",
                    pwLogin.cookies,
                    mapOf("currentPassword" to INITIAL_PASSWORD, "newPassword" to CHOSEN_PASSWORD, "confirmPassword" to CHOSEN_PASSWORD),
                ),
                CsrfCase(
                    "enroll-start",
                    enrollStartId,
                    "/auth/mfa/enroll",
                    enrollStartLogin.cookies,
                    mapOf("stage" to "start", "enrollmentToken" to enrollStartAuth),
                ),
                CsrfCase(
                    "enroll-verify",
                    enrollVerifyId,
                    "/auth/mfa/enroll",
                    enrollVerifyLogin.cookies,
                    mapOf("stage" to "verify", "code" to evCode),
                ),
                CsrfCase("challenge", chalId, "/auth/mfa/challenge", chalLogin.cookies, mapOf("code" to chalCode)),
                CsrfCase("cancel", cancelId, "/auth/mfa/cancel", cancelLogin.cookies, emptyMap()),
            )
        return Triple(pwId, pwHashBefore, cases)
    }

    private fun assertReplaceCsrfWithKeyHeaders(carriers: List<Pair<String, String?>>) {
        val repEmail = "mfa-csrf-rep-${UUID.randomUUID().toString().take(8)}@e2e.test"
        val repId = insertLocalUser(repEmail, CHOSEN_PASSWORD, mustChange = false)
        val repSecret = E2eMfa.seedActiveFactorForEmail(postgres.jdbcUrl, postgres.username, postgres.password, repEmail, ENCRYPTION_KEY)
        val repSession = E2eSession.jwt(JWT_SECRET, repId, repEmail, workspace = null, seedAuthenticator = false, loginMethod = "pwd")
        val repCode = E2eMfa.totpCode(repSecret, E2eMfa.currentStep())
        carriers.filter { it.second != null }.forEach { (carrierName, keyHeader) ->
            val resp =
                postWithoutValidCsrf(
                    "/auth/mfa/replace",
                    mapOf("dp_session" to repSession, "dp_csrf" to E2eSession.CSRF_TOKEN),
                    mapOf("stage" to "start", "currentPassword" to CHOSEN_PASSWORD, "currentCode" to repCode),
                    csrfParam = null,
                    apiKeyHeader = keyHeader,
                )
            io.kotest.assertions.withClue("replace carrier=$carrierName") {
                resp.statusCode shouldBe 403
                E2eMfa.assertRedactedContains(resp.asString(), "auth.csrf.invalid", "MFA CSRF refusal")
                sqlInt("SELECT COUNT(*) FROM public.member_mfa_challenges WHERE member_id = '$repId'") shouldBe 0
            }
        }
    }

    @Test
    fun `GET enroll after start preserves the pending seed without re-displaying it and second start replaces it (#1237 r9 C6a)`() {
        val email = "mfa-c6-get-${UUID.randomUUID().toString().take(8)}@e2e.test"
        val userId = insertLocalUser(email, CHOSEN_PASSWORD, mustChange = false)
        val login = primaryLogin(email, CHOSEN_PASSWORD)
        val firstStart = postForm("/auth/mfa/enroll", login.cookies, mapOf("stage" to "start", "enrollmentToken" to grantFor(email)))
        firstStart.statusCode shouldBe 200
        val firstSecret = E2eMfa.extractManualSecret(firstStart.asString())

        // Second GET with same cookie: 200 blank page, no secret/QR/URI, pending seed preserved in DB.
        val secondGet =
            given()
                .port(port)
                .cookies(login.cookies)
                .redirects()
                .follow(false)
                .get("/auth/mfa/enroll")
        secondGet.statusCode shouldBe 200
        E2eMfa.assertRedactedDoesNotContain(secondGet.asString(), "mfa-manual-secret", "second enrollment GET (mfa-manual-secret)")
        E2eMfa.assertRedactedDoesNotContain(secondGet.asString(), "otpauth://", "second enrollment GET (otpauth://)")
        E2eMfa.assertRedactedDoesNotContain(secondGet.asString(), "data:image/svg+xml", "second enrollment GET (data:image/svg+xml)")
        E2eMfa.assertRedactedDoesNotContain(secondGet.asString(), firstSecret, "second GET enroll body")
        sqlBool(
            "SELECT pending_secret_sealed IS NOT NULL FROM public.member_mfa_challenges " +
                "WHERE member_id = '$userId' AND consumed_at IS NULL",
        ) shouldBe true

        // Verify with the first seed still succeeds and mints the session.
        val verified =
            postForm(
                "/auth/mfa/enroll",
                login.cookies,
                mapOf("stage" to "verify", "code" to E2eMfa.totpCode(firstSecret, E2eMfa.currentStep())),
            )
        verified.statusCode shouldBe 302
        verified.header("Location") shouldBe "/dashboard"
        verified.cookie("dp_session").shouldNotBeNull()

        // Second start in same pre-session with a second authorization replaces the pending seed.
        val email2 = "mfa-c6-restart-${UUID.randomUUID().toString().take(8)}@e2e.test"
        insertLocalUser(email2, CHOSEN_PASSWORD, mustChange = false)
        val login2 = primaryLogin(email2, CHOSEN_PASSWORD)
        val start1 = postForm("/auth/mfa/enroll", login2.cookies, mapOf("stage" to "start", "enrollmentToken" to grantFor(email2)))
        start1.statusCode shouldBe 200
        val seed1 = E2eMfa.extractManualSecret(start1.asString())
        val start2 = postForm("/auth/mfa/enroll", login2.cookies, mapOf("stage" to "start", "enrollmentToken" to grantFor(email2)))
        start2.statusCode shouldBe 200
        val seed2 = E2eMfa.extractManualSecret(start2.asString())
        val step = E2eMfa.currentStep()
        val staleCode = E2eMfa.oldFactorCodeRejectedByNew(step, seed1, seed2)
        postForm("/auth/mfa/enroll", login2.cookies, mapOf("stage" to "verify", "code" to staleCode)).statusCode shouldBe 400
        val done2 = postForm("/auth/mfa/enroll", login2.cookies, mapOf("stage" to "verify", "code" to E2eMfa.totpCode(seed2, step)))
        done2.statusCode shouldBe 302
        done2.header("Location") shouldBe "/dashboard"
    }

    @Test
    fun `replacement cancel consumes pending setup, clears cookie, requires CSRF, and retry screen carries cancel form (#1237 r9 C6b)`() {
        val email = "mfa-c6-repcan-${UUID.randomUUID().toString().take(8)}@e2e.test"
        val userId = insertLocalUser(email, CHOSEN_PASSWORD, mustChange = false)
        addWorkspaceMember(WORKSPACE_ID, userId, "author")
        val oldSecret = E2eMfa.seedActiveFactorForEmail(postgres.jdbcUrl, postgres.username, postgres.password, email, ENCRYPTION_KEY)
        val session = E2eSession.jwt(JWT_SECRET, userId, email, workspace = WORKSPACE_NAME, seedAuthenticator = false, loginMethod = "pwd")
        val cookies = mapOf("dp_session" to session, "dp_csrf" to E2eSession.CSRF_TOKEN)
        val step = E2eMfa.currentStep()

        val started =
            postForm(
                "/auth/mfa/replace",
                cookies,
                mapOf("stage" to "start", "currentPassword" to CHOSEN_PASSWORD, "currentCode" to E2eMfa.totpCode(oldSecret, step - 1L)),
            )
        started.statusCode shouldBe 200
        val newSecret = E2eMfa.extractManualSecret(started.asString())
        val txCookies = cookies + started.detailedCookies().asList().associate { it.name to it.value }

        // Wrong code on replacement -> retry page contains the cancel form too.
        val wrongRetry =
            postForm("/auth/mfa/replace", txCookies, mapOf("stage" to "verify", "code" to E2eMfa.codeRejectedAt(step, newSecret)))
        wrongRetry.statusCode shouldBe 400
        E2eMfa.assertRedactedContains(wrongRetry.asString(), """name="stage" value="cancel"""", "replacement retry form")

        // stage=cancel without CSRF token -> 403, row untouched.
        val snapshotBefore = challengeSnapshot(userId)
        val noCsrf = postWithoutValidCsrf("/auth/mfa/replace", txCookies, mapOf("stage" to "cancel"), csrfParam = null, apiKeyHeader = null)
        noCsrf.statusCode shouldBe 403
        challengeSnapshot(userId) shouldBe snapshotBefore

        // stage=cancel with CSRF -> 302 /settings, dp_mfa_tx cleared, row consumed, seed NULL.
        val cancelled = postForm("/auth/mfa/replace", txCookies, mapOf("stage" to "cancel"))
        cancelled.statusCode shouldBe 302
        cancelled.header("Location") shouldBe "/settings"
        val clearedCookie = SetCookie.find(cancelled, "dp_mfa_tx").shouldNotBeNull()
        clearedCookie.attributes["max-age"] shouldBe "0"
        sqlBool(
            "SELECT consumed_at IS NOT NULL AND pending_secret_sealed IS NULL " +
                "FROM public.member_mfa_challenges WHERE member_id = '$userId' ORDER BY created_at DESC LIMIT 1",
        ) shouldBe true

        // Verifying with the cancelled new seed's right code -> expired path, epoch unchanged.
        val afterCancelVerify =
            postForm("/auth/mfa/replace", txCookies, mapOf("stage" to "verify", "code" to E2eMfa.totpCode(newSecret, step)))
        afterCancelVerify.statusCode shouldBe 302
        afterCancelVerify.header("Location") shouldBe "/auth/mfa/replace?error=expired"
        sqlInt("SELECT epoch FROM public.member_authenticators WHERE member_id = '$userId'") shouldBe 1

        // Old authenticator still signs in cleanly.
        val signIn = primaryLogin(email, CHOSEN_PASSWORD)
        val verifiedOld = postForm("/auth/mfa/challenge", signIn.cookies, mapOf("code" to E2eMfa.totpCode(oldSecret, step)))
        verifiedOld.statusCode shouldBe 302
        verifiedOld.header("Location") shouldBe "/dashboard"
    }

    @Test
    fun `mid-sign-in state changes restart sign-in in one hop to login mfa_required and consume the old transaction (#1237 r9 C7)`() {
        // 1-3: must_change_password set after LOGIN_ENROLL pre-session began (GET, POST stage=start, POST stage=verify).
        assertSingleHopRestart("c7-en-pw-get", mustChange = false, withFactor = false, mutate = { id, _ ->
            sqlExec("UPDATE public.users SET must_change_password = TRUE WHERE id = '$id'")
        }, expectedNewLanding = "/auth/mfa/password") { cookies, _, _ ->
            getNoFollow("/auth/mfa/enroll", cookies)
        }

        assertSingleHopRestart("c7-en-pw-start", mustChange = false, withFactor = false, mutate = { id, _ ->
            sqlExec("UPDATE public.users SET must_change_password = TRUE WHERE id = '$id'")
        }, expectedNewLanding = "/auth/mfa/password") { cookies, email, _ ->
            postForm("/auth/mfa/enroll", cookies, mapOf("stage" to "start", "enrollmentToken" to grantFor(email)))
        }

        assertSingleHopRestart("c7-en-pw-verify", mustChange = false, withFactor = false, prepare = { cookies, email ->
            val st = postForm("/auth/mfa/enroll", cookies, mapOf("stage" to "start", "enrollmentToken" to grantFor(email)))
            st.statusCode shouldBe 200
            E2eMfa.extractManualSecret(st.asString())
        }, mutate = { id, _ ->
            sqlExec("UPDATE public.users SET must_change_password = TRUE WHERE id = '$id'")
        }, expectedNewLanding = "/auth/mfa/password") { cookies, _, secret ->
            postForm("/auth/mfa/enroll", cookies, mapOf("stage" to "verify", "code" to E2eMfa.totpCode(secret!!, E2eMfa.currentStep())))
        }

        // 4-5: must_change_password set after LOGIN_CHALLENGE pre-session began (GET, POST).
        assertSingleHopRestart("c7-ch-pw-get", mustChange = false, withFactor = true, mutate = { id, _ ->
            sqlExec("UPDATE public.users SET must_change_password = TRUE WHERE id = '$id'")
        }, expectedNewLanding = "/auth/mfa/password") { cookies, _, _ ->
            getNoFollow("/auth/mfa/challenge", cookies)
        }

        assertSingleHopRestart("c7-ch-pw-post", mustChange = false, withFactor = true, mutate = { id, _ ->
            sqlExec("UPDATE public.users SET must_change_password = TRUE WHERE id = '$id'")
        }, expectedNewLanding = "/auth/mfa/password") { cookies, _, secret ->
            postForm("/auth/mfa/challenge", cookies, mapOf("code" to E2eMfa.totpCode(secret!!, E2eMfa.currentStep())))
        }

        // 6-7: factor activated behind LOGIN_ENROLL pre-session (GET, POST stage=start).
        assertSingleHopRestart("c7-en-act-get", mustChange = false, withFactor = false, mutate = { _, email ->
            E2eMfa.seedActiveFactorForEmail(postgres.jdbcUrl, postgres.username, postgres.password, email, ENCRYPTION_KEY)
        }, expectedNewLanding = "/auth/mfa/challenge") { cookies, _, _ ->
            getNoFollow("/auth/mfa/enroll", cookies)
        }

        assertSingleHopRestart("c7-en-act-start", mustChange = false, withFactor = false, mutate = { _, email ->
            E2eMfa.seedActiveFactorForEmail(postgres.jdbcUrl, postgres.username, postgres.password, email, ENCRYPTION_KEY)
        }, expectedNewLanding = "/auth/mfa/challenge") { cookies, email, _ ->
            postForm("/auth/mfa/enroll", cookies, mapOf("stage" to "start", "enrollmentToken" to grantFor(email)))
        }

        // 8: factor made inactive behind LOGIN_CHALLENGE pre-session (GET).
        assertSingleHopRestart("c7-ch-inact-get", mustChange = false, withFactor = true, mutate = { id, _ ->
            sqlExec(
                "UPDATE public.member_authenticators " +
                    "SET status = 'INACTIVE', secret_sealed = NULL, encryption_key_version = NULL " +
                    "WHERE member_id = '$id'",
            )
        }, expectedNewLanding = "/auth/mfa/enroll") { cookies, _, _ ->
            getNoFollow("/auth/mfa/challenge", cookies)
        }
    }

    @Test
    fun `redaction assertion helpers never include the guarded sentinel in their failure message (#1237 r9 C12)`() {
        val sentinel = "SENTINEL-SECRET-VALUE-991237"
        val errAbsent =
            io.kotest.assertions.throwables.shouldThrow<AssertionError> {
                E2eMfa.assertRedactedAbsent(sentinel, "synthetic cookie")
            }
        errAbsent.message.shouldNotBeNull() shouldNotContain sentinel

        val errContains =
            io.kotest.assertions.throwables.shouldThrow<AssertionError> {
                E2eMfa.assertRedactedDoesNotContain("prefix $sentinel suffix", sentinel, "synthetic body")
            }
        errContains.message.shouldNotBeNull() shouldNotContain sentinel
    }

    @Test
    fun `redacted contains failure omits the guarded body`() {
        val sentinel = "SYNTHETIC-GUARDED-BODY"
        val failure =
            shouldThrow<AssertionError> {
                E2eMfa.assertRedactedContains(sentinel, "public marker", "synthetic body")
            }
        failure.message.orEmpty().contains(sentinel) shouldBe false
    }

    @Test
    fun `redacted equality failure omits both guarded values`() {
        val sentinel = "SYNTHETIC-GUARDED-VALUE"
        val failure =
            shouldThrow<AssertionError> {
                E2eMfa.assertRedactedEquals("actual $sentinel", "expected $sentinel", "synthetic comparison")
            }
        failure.message.orEmpty().contains(sentinel) shouldBe false
    }

    @Test
    fun `redacted empty failure omits the guarded output`() {
        val sentinel = "SYNTHETIC-GUARDED-OUTPUT"
        val failure =
            shouldThrow<AssertionError> {
                E2eMfa.assertRedactedEmpty(sentinel, "synthetic output")
            }
        failure.message.orEmpty().contains(sentinel) shouldBe false
    }

    @Test
    fun `redacted pattern failure omits the guarded output`() {
        val sentinel = "SYNTHETIC-GUARDED-OUTPUT"
        val failure =
            shouldThrow<AssertionError> {
                E2eMfa.assertRedactedMatches(sentinel, Regex("[0-9]+"), "synthetic output")
            }
        failure.message.orEmpty().contains(sentinel) shouldBe false
    }

    @Test
    fun `redacted not-blank failure omits the guarded whitespace`() {
        val sentinel = "\t \t"
        val failure =
            shouldThrow<AssertionError> {
                E2eMfa.assertRedactedNotBlank(sentinel, "synthetic output")
            }
        failure.message.orEmpty().contains(sentinel) shouldBe false
    }

    @Suppress("LongParameterList")
    private fun assertSingleHopRestart(
        prefix: String,
        mustChange: Boolean,
        withFactor: Boolean,
        prepare: (Map<String, String>, String) -> String? = { _, _ -> null },
        mutate: (String, String) -> Unit,
        expectedNewLanding: String,
        action: (Map<String, String>, String, String?) -> Response,
    ) {
        val email = "$prefix-${UUID.randomUUID().toString().take(8)}@e2e.test"
        val userId = insertLocalUser(email, CHOSEN_PASSWORD, mustChange = mustChange)
        val factorSecret =
            if (withFactor) {
                E2eMfa.seedActiveFactorForEmail(postgres.jdbcUrl, postgres.username, postgres.password, email, ENCRYPTION_KEY)
            } else {
                null
            }
        val login = primaryLogin(email, CHOSEN_PASSWORD)
        val preparedSecret = prepare(login.cookies, email) ?: factorSecret
        mutate(userId, email)

        val first = action(login.cookies, email, preparedSecret)
        io.kotest.assertions.withClue("$prefix first response") {
            first.statusCode shouldBe 302
            first.header("Location") shouldBe "/login?error=mfa_required"
            E2eMfa.assertRedactedAbsent(first.cookie("dp_session"), "$prefix dp_session")
            val cleared = SetCookie.find(first, "dp_mfa_tx").shouldNotBeNull()
            cleared.attributes["max-age"] shouldBe "0"
            sqlInt("SELECT COUNT(*) FROM public.member_mfa_challenges WHERE member_id = '$userId' AND consumed_at IS NULL") shouldBe 0
        }
        // Follow Location: must land directly on 200 (exactly one redirect hop).
        val landing = getNoFollow(first.header("Location")!!, login.cookies - "dp_mfa_tx")
        landing.statusCode shouldBe 200

        // A fresh primary login lands on the page for the new state.
        val nextLogin = primaryLogin(email, CHOSEN_PASSWORD)
        nextLogin.statusCode shouldBe 302
        nextLogin.header("Location") shouldBe expectedNewLanding
    }

    private fun getNoFollow(
        path: String,
        cookies: Map<String, String>,
    ): Response =
        given()
            .port(port)
            .cookies(cookies)
            .redirects()
            .follow(false)
            .get(path)

    private fun postWithoutValidCsrf(
        path: String,
        cookies: Map<String, String>,
        params: Map<String, String>,
        csrfParam: String?,
        apiKeyHeader: String?,
    ): Response {
        val spec =
            given()
                .port(port)
                .cookies(cookies)
                .header("Origin", "http://localhost:$port")
                .header("Sec-Fetch-Site", "same-origin")
                .accept("application/json")
                .contentType(ContentType.URLENC)
                .redirects()
                .follow(false)
        apiKeyHeader?.let { spec.header("DP-API-Key", it) }
        csrfParam?.let { spec.formParam("_csrf", it) }
        params.forEach { (k, v) -> spec.formParam(k, v) }
        return spec.post(path)
    }

    private fun challengeSnapshot(userId: String): String =
        sqlNullable(
            "SELECT COALESCE(consumed_at::text, 'NULL') || '|' || failed_attempts || '|' || expires_at::text || '|' || " +
                "(pending_secret_sealed IS NOT NULL)::text " +
                "FROM public.member_mfa_challenges WHERE member_id = '$userId' ORDER BY created_at DESC LIMIT 1",
        ).shouldNotBeNull()

    private fun sqlBool(sql: String): Boolean =
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { c ->
            c.createStatement().use { s ->
                s.executeQuery(sql).use { rs ->
                    rs.next()
                    rs.getBoolean(1)
                }
            }
        }

    // ------------------------------------------------------------------ helpers

    private fun assertMfaRequiredAcrossSurfaces(session: String) {
        val api =
            given()
                .port(port)
                .cookie("dp_session", session)
                .accept("application/json")
                .get("/api/v1/auth/me")
        api.statusCode shouldBe 401
        E2eMfa.assertRedactedContains(api.asString(), "auth.mfa_required", "stale session API response")
        api.headers.getValues("Set-Cookie").any { it.startsWith("dp_session=;") || it.contains("Max-Age=0") } shouldBe true

        val html =
            given()
                .port(port)
                .cookie("dp_session", session)
                .accept("text/html")
                .redirects()
                .follow(false)
                .get("/dashboard")
        html.statusCode shouldBe 302
        html.header("Location") shouldBe "/login?error=mfa_required"

        val htmx =
            given()
                .port(port)
                .cookie("dp_session", session)
                .header("HX-Request", "true")
                .redirects()
                .follow(false)
                .get("/partials/dashboard-stats")
        htmx.statusCode shouldBe 401
        htmx.header("HX-Redirect") shouldBe "/login?error=mfa_required"
    }

    private data class PrimaryResult(
        val statusCode: Int,
        val location: String?,
        val cookies: Map<String, String>,
    ) {
        fun header(name: String): String? = if (name == "Location") location else null
    }

    private fun primaryLogin(
        email: String,
        password: String,
    ): PrimaryResult {
        val page =
            given()
                .port(port)
                .get("/login")
                .then()
                .statusCode(200)
                .extract()
        val csrf = Regex("""name="_csrf" value="([^"]+)"""").find(page.asString())!!.groupValues[1]
        val initialCookies = page.detailedCookies().asList().associate { it.name to it.value }
        val resp =
            given()
                .port(port)
                .cookies(initialCookies)
                .contentType(ContentType.URLENC)
                .formParam("_csrf", csrf)
                .formParam("email", email)
                .formParam("password", password)
                .redirects()
                .follow(false)
                .post("/login")
        val merged = initialCookies + resp.detailedCookies().asList().associate { it.name to it.value }
        return PrimaryResult(resp.statusCode, resp.header("Location"), merged)
    }

    private fun postForm(
        path: String,
        cookies: Map<String, String>,
        params: Map<String, String>,
        origin: String = "http://localhost:$port",
        fetchSite: String = "same-origin",
        host: String? = null,
    ): Response {
        val csrf = cookies["dp_csrf"] ?: E2eSession.CSRF_TOKEN
        val spec =
            given()
                .port(port)
                .cookies(cookies + ("dp_csrf" to csrf))
                .header("Origin", origin)
                .header("Sec-Fetch-Site", fetchSite)
                .contentType(ContentType.URLENC)
                .formParam("_csrf", csrf)
                .redirects()
                .follow(false)
        // An edge passes the browser's portless Host through unchanged (deployment.md §6.2).
        host?.let { spec.header("Host", it) }
        params.forEach { (k, v) -> spec.formParam(k, v) }
        return spec.post(path)
    }

    private fun decodeJwtPayload(jwt: String) = mapper.readTree(String(Base64.getUrlDecoder().decode(jwt.split(".")[1]), Charsets.UTF_8))

    private fun insertLocalUser(
        email: String,
        password: String,
        mustChange: Boolean,
    ): String {
        val id = UUID.randomUUID().toString()
        val hash = E2eAuth.argon2Hash(password)
        sqlExec(
            SharedE2e.withHumanDirectory(
                """
                INSERT INTO public.users (
                    id, email, display_name, provider, provider_subject, is_active, is_admin, password_hash, must_change_password
                )
                VALUES ('$id', '$email', 'MFA Member', 'local', '$email', TRUE, FALSE, '$hash', $mustChange)
                """.trimIndent(),
            ),
        )
        return id
    }

    private fun insertOidcUser(email: String): String {
        val id = UUID.randomUUID().toString()
        sqlExec(
            SharedE2e.withHumanDirectory(
                """
                INSERT INTO public.users (id, email, display_name, provider, provider_subject, is_active, is_admin)
                VALUES ('$id', '$email', 'OIDC Member', 'google', 'sub-$id', TRUE, FALSE)
                """.trimIndent(),
            ),
        )
        return id
    }

    /** An ACTIVE, System-enabled provider at revision 1, for a forged provider session to be pinned to (#1293). */
    private fun insertActiveProvider(): Pair<String, Long> {
        val id = UUID.randomUUID().toString()
        val name = "mfa-idp-${id.take(8)}"
        sqlExec(
            """
            INSERT INTO public.auth_providers (
                id, registration_id, protocol, state, system_enabled, display_name, issuer_uri, discovery_uri, jwks_uri,
                authorization_uri, token_uri, callback_uri, client_id, credential_ref, credential_version, owner_id, current_version, revision,
                metadata_expires_at, created_at, updated_at
            ) VALUES ('$id', '$name', 'oidc', 'ACTIVE', TRUE, '$name', 'https://$name.example',
                      'https://$name.example/.well-known/openid-configuration', 'https://$name.example/jwks',
                      'https://$name.example/authorize', 'https://$name.example/token',
                      'http://localhost:8080/login/oauth2/code/$name', 'e2e-client', 'e2e-cred', 1, 'system', 1, 1,
                      NOW() + INTERVAL '1 hour', NOW(), NOW())
            """.trimIndent(),
        )
        return id to 1L
    }

    /** The sign-in credential the directory writer stores for [userId] at [providerPin], for a forged session to be pinned to (#1337). */
    private fun insertProviderBinding(
        userId: String,
        providerPin: Pair<String, Long>,
    ): Pair<String, Long> {
        val id = UUID.randomUUID().toString()
        val (providerId, providerRevision) = providerPin
        sqlExec(
            """
            INSERT INTO public.auth_provider_namespaces (
                provider_id, provider_revision, namespace_kind, namespace_value, subject_rule_id, evidence_revision, state
            ) SELECT id, $providerRevision, 'oidc_issuer', issuer_uri, 'oidc-sub', 'e2e', 'VERIFIED'
                FROM public.auth_providers WHERE id = '$providerId'
            """.trimIndent(),
        )
        sqlExec(
            """
            INSERT INTO public.auth_identity_bindings (
                id, identity_id, side, local_account_id, provider_id, provider_revision, namespace_kind, namespace_value,
                subject, state, ever_active, generation, revision
            ) SELECT '$id', u.auth_identity_id, 'system', u.id, '$providerId', $providerRevision, 'oidc_issuer', p.issuer_uri,
                     u.provider_subject, 'ACTIVE', TRUE, nextval('public.auth_directory_generation_seq'), 1
                FROM public.users u CROSS JOIN public.auth_providers p
               WHERE u.id = '$userId' AND p.id = '$providerId'
            """.trimIndent(),
        )
        return id to 1L
    }

    private fun insertWorkspaceInvitation(
        workspaceId: String,
        email: String,
        role: String,
    ) {
        sqlExec(
            """
            INSERT INTO public.workspace_invitations (workspace_id, email, role, invited_by)
            VALUES ('$workspaceId', '$email', '$role', '$SUPER_ADMIN_ID')
            """.trimIndent(),
        )
    }

    private fun addWorkspaceMember(
        workspaceId: String,
        userId: String,
        role: String,
    ) {
        sqlExec(
            """
            INSERT INTO public.workspace_members (workspace_id, user_id, role)
            VALUES ('$workspaceId', '$userId', '$role')
            ON CONFLICT (workspace_id, user_id) DO NOTHING
            """.trimIndent(),
        )
    }

    private fun sqlExec(sql: String) {
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { c ->
            c.createStatement().use { it.execute(sql) }
        }
    }

    private fun sqlInt(sql: String): Int =
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { c ->
            c.createStatement().use { s ->
                s.executeQuery(sql).use { rs ->
                    rs.next()
                    rs.getInt(1)
                }
            }
        }

    private fun sqlNullable(sql: String): String? =
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { c ->
            c.createStatement().use { s -> readFirstStringOrNull(s, sql) }
        }

    private fun readFirstStringOrNull(
        statement: java.sql.Statement,
        sql: String,
    ): String? = statement.executeQuery(sql).use { rs -> if (rs.next()) rs.getString(1) else null }

    companion object {
        private const val WORKSPACE_ID = "fa123700-0000-0000-0000-000000000001"
        private const val WORKSPACE_NAME = "mfa-ws-a"
        private const val WORKSPACE_B_ID = "fa123700-0000-0000-0000-000000000002"
        private const val WORKSPACE_B_NAME = "mfa-ws-b"
        private const val SUPER_ADMIN_ID = "fa123700-0000-0000-0000-000000000010"
        private const val WS_ADMIN_ID = "fa123700-0000-0000-0000-000000000011"
        private const val MCP_KEY_IDENTITY = "fa123700-0000-0000-0000-000000000012"
        private const val INITIAL_PASSWORD = "Initial-Temp-Password-1237!"
        private const val CHOSEN_PASSWORD = "Chosen-Strong-Password-1237!"
        private const val EDGE_HOST = "dp.example.test"
        private const val SECONDS_PER_HOUR = 3600L

        private val JWT_SECRET: String get() = SharedApp.jwtSecret
        private val ENCRYPTION_KEY: String get() = SharedApp.encryptionKey
        private val MCP_KEY = E2eAuth.generateKey("mfa-e2e-mcp", ownerId = MCP_KEY_IDENTITY)
        private var seeded = false

        private val postgres get() = SharedE2e.postgres

        private fun ensureSeeded() {
            if (seeded) return
            seeded = true
            DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { c ->
                c.createStatement().use { s ->
                    s.execute(
                        "INSERT INTO public.workspaces (id, name, display_name) VALUES " +
                            "('$WORKSPACE_ID', '$WORKSPACE_NAME', 'MFA A'), ('$WORKSPACE_B_ID', '$WORKSPACE_B_NAME', 'MFA B') " +
                            "ON CONFLICT (id) DO NOTHING",
                    )
                    s.execute(
                        SharedE2e.withHumanDirectory(
                            "INSERT INTO public.users (id, email, display_name, provider, provider_subject, is_active, is_admin) VALUES " +
                                "('$SUPER_ADMIN_ID', 'mfa-super@e2e.test', 'Super', 'local', 'mfa-super', TRUE, TRUE), " +
                                "('$WS_ADMIN_ID', 'mfa-wsadmin@e2e.test', 'WsAdmin', 'local', 'mfa-wsadmin', TRUE, FALSE) " +
                                "ON CONFLICT (id) DO NOTHING",
                        ),
                    )
                    s.execute(
                        "INSERT INTO public.users " +
                            "(id, email, display_name, provider, provider_subject, is_active, is_admin, kind) VALUES " +
                            "('$MCP_KEY_IDENTITY', '${MCP_KEY.id.lowercase()}@keys.invalid', 'MCP Key', 'key', " +
                            "'${MCP_KEY.id}', TRUE, FALSE, 'service') ON CONFLICT (id) DO NOTHING",
                    )
                    s.execute(
                        "INSERT INTO public.workspace_members (workspace_id, user_id, role) VALUES " +
                            "('$WORKSPACE_ID', '$WS_ADMIN_ID', 'workspace_admin') ON CONFLICT (workspace_id, user_id) DO NOTHING",
                    )
                    s.execute(
                        "INSERT INTO public.api_keys (id, user_id, created_by, name, key_hash, workspace_id, kind, role) VALUES " +
                            "('${MCP_KEY.id}', '$MCP_KEY_IDENTITY', '$WS_ADMIN_ID', '${MCP_KEY.name}', " +
                            "'${MCP_KEY.hash}', '$WORKSPACE_ID', 'mcp', 'author') ON CONFLICT (id) DO NOTHING",
                    )
                }
            }
        }
    }
}
