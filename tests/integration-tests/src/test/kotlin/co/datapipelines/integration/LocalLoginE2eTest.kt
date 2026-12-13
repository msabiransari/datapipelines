package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.logcapture.capturingLogEvents
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.containers.GenericContainer
import java.security.SecureRandom
import java.sql.DriverManager
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The local password login (auth.md §5A) over HTTP against the FULL application, with
 * OIDC also configured — the both-methods deployment. Proves at the wire:
 *
 *  - the login page renders the form, then the divider, then the provider buttons;
 *  - a correct password mints the SAME `dp_session` the OIDC path mints and the
 *    session authenticates; the audit row is the same `auth.login.success` event;
 *  - unknown email and wrong password get IDENTICAL responses (status + redirect);
 *  - the login POST is CSRF-protected like every cookie-context state change;
 *  - the per-account lockout engages and refuses even the correct password;
 *  - the password never reaches a log line (the 021 captured-log pattern: expected
 *    event lines asserted PRESENT so the grep cannot pass vacuously).
 */
@SpringBootTest(
    classes = [DatapipelinesApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
)
class LocalLoginE2eTest {
    @LocalServerPort
    private var port: Int = 0

    @Test
    fun `the login page renders the form, then the divider, then the provider buttons`() {
        val html = loginPageHtml()

        html shouldContain "name=\"email\""
        html shouldContain "name=\"password\""
        html shouldContain "/oauth2/authorization/google"
        // Provider before divider before form — the 2026-09-08 sign-in redesign the owner
        // approved (the identity provider is the primary action; the local form sits under
        // "or with email"); still one panel, never tabs.
        val buttonAt = html.indexOf("/oauth2/authorization/google")
        val dividerAt = html.indexOf("or with email")
        val formAt = html.indexOf("name=\"password\"")
        (dividerAt > buttonAt) shouldBe true
        (formAt > dividerAt) shouldBe true
    }

    @Test
    fun `a correct password mints the same dp_session the OIDC path mints`() {
        seedLocalUsers()
        val successesBefore = auditRows("auth.login.success", LOCAL_EMAIL)

        val response = postLogin(LOCAL_EMAIL, LOCAL_PASSWORD)

        response.statusCode shouldBe 302
        response.location shouldBe "/dashboard"
        val session = response.sessionCookie()
        // The session a local login mints authenticates exactly like an OIDC one.
        given()
            .port(port)
            .cookie("dp_session", session)
            .`when`()
            .get("/dashboard")
            .then()
            .statusCode(200)

        auditRows("auth.login.success", LOCAL_EMAIL) shouldBe successesBefore + 1
        columnOf("failed_login_count", LOCAL_EMAIL) shouldBe "0"
    }

    @Test
    fun `unknown email and wrong password get identical responses at the wire`() {
        seedLocalUsers()
        val wrongPassword = postLogin(LOCAL_EMAIL, "definitely-wrong")
        val unknownEmail = postLogin("ghost@datapipelines.test", "definitely-wrong")
        val oidcOnly = postLogin(OIDC_ONLY_EMAIL, LOCAL_PASSWORD)

        wrongPassword.statusCode shouldBe 302
        unknownEmail.statusCode shouldBe wrongPassword.statusCode
        unknownEmail.location shouldBe wrongPassword.location
        oidcOnly.statusCode shouldBe wrongPassword.statusCode
        oidcOnly.location shouldBe wrongPassword.location
        wrongPassword.location shouldBe "/login?error=credentials"
        // Neither minted a session.
        wrongPassword.sessionCookieOrNull() shouldBe null
        unknownEmail.sessionCookieOrNull() shouldBe null
    }

    @Test
    fun `the login POST without the CSRF double-submit token is 403`() {
        val response =
            given()
                .port(port)
                .contentType(ContentType.URLENC)
                .formParam("email", LOCAL_EMAIL)
                .formParam("password", LOCAL_PASSWORD)
                .redirects()
                .follow(false)
                .`when`()
                .post("/login")

        response.statusCode shouldBe 403
    }

    @Test
    fun `the per-account lockout engages after N failures and refuses even the correct password`() {
        seedLocalUsers()
        repeat(LOCKOUT_MAX_FAILURES) {
            postLogin(LOCKOUT_EMAIL, "wrong-$it").statusCode shouldBe 302
        }
        auditRows("auth.login.locked", LOCKOUT_EMAIL) shouldBe 1

        val locked = postLogin(LOCKOUT_EMAIL, LOCKOUT_PASSWORD)

        locked.statusCode shouldBe 302
        locked.location shouldBe "/login?error=locked"
        locked.sessionCookieOrNull() shouldBe null
    }

    @Test
    fun `a deactivated local account with the correct password sees the inactive banner, never a session`() {
        seedLocalUsers()
        val response = postLogin(INACTIVE_EMAIL, LOCAL_PASSWORD)

        response.statusCode shouldBe 302
        response.location shouldBe "/login?error=inactive"
        response.sessionCookieOrNull() shouldBe null
    }

    @Test
    fun `no line the login path logs contains the password`() {
        seedLocalUsers()
        val logger = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as ch.qos.logback.classic.Logger
        // A snapshot (#484): the booted application's threads log while the capture is attached.
        val lines =
            capturingLogEvents(logger) {
                postLogin(LOCAL_EMAIL, "a-wrong-password-attempt")
                postLogin(LOCAL_EMAIL, LOCAL_PASSWORD)
            }.map { it.formattedMessage }

        // Positive control first (the 021 pattern): the capture must contain the
        // expected event lines, or the negative below proves nothing.
        lines.any { it.contains("event=auth.login.local_outcome") } shouldBe true
        lines.forEach { it shouldNotContain LOCAL_PASSWORD }
    }

    // ---------------------------------------------------- logout CSRF (#782)

    /**
     * The owner's option (a): a logout POSTED FROM THE APP'S OWN PAGE (the browser's
     * `Sec-Fetch-Site: same-origin`) succeeds on ANY token state — a stale tab whose
     * `dp_csrf` was re-minted logs out and lands on /login instead of a raw JSON 403.
     * The exemption is [co.datapipelines.auth.LogoutSameOriginMatcher]; the falsification
     * leg is removing it from the SecurityConfig call (the same-origin case then 403s).
     */
    @Test
    fun `a stale-token logout posted from the app's own page still clears the session`() {
        seedLocalUsers()
        val login = postLogin(LOCAL_EMAIL, LOCAL_PASSWORD)
        val dashboard = renderDashboard(login.sessionCookie())
        val csrf = dashboard.csrf

        // Rewrite the cookie half; the page's hidden token stays what it rendered. The
        // posted pair no longer matches — the exact stale-tab shape the bug names.
        val staleCookies = dashboard.cookies + ("dp_csrf" to "stale-${java.util.UUID.randomUUID()}")
        val logout = postLogout(csrf, staleCookies, fetchSite = "same-origin")

        logout.statusCode shouldBe 302
        logout.headers.getValue("Location") shouldBe "/login"
        clearsSession(logout) shouldBe true
    }

    /**
     * A logout whose attestation says the page was NOT the app's own (same-site subdomain,
     * cross-site) keeps the refusal — and the refusal must clear NOTHING. This guard pins
     * the HTTP outcome independently of filter dispatch registration: a refusal of a logout
     * must never expire dp_session.
     */
    @Test
    fun `a logout that is not from the app's own page is refused and clears nothing`() {
        seedLocalUsers()
        val login = postLogin(LOCAL_EMAIL, LOCAL_PASSWORD)
        val dashboard = renderDashboard(login.sessionCookie())
        val csrf = dashboard.csrf
        val staleCookies = dashboard.cookies + ("dp_csrf" to "stale-${java.util.UUID.randomUUID()}")

        for (fetchSite in listOf("same-site", "cross-site")) {
            val refused = postLogout(csrf, staleCookies, fetchSite = fetchSite)

            refused.statusCode shouldBe 403
            refused.getHeader("Location") shouldBe null
            // The page, not the §13.7 envelope: a browser form navigation gets HTML.
            refused.contentType().contains("text/html") shouldBe true
            refused.asString() shouldContain "Your page is out of date. Reload it and try again."
            refused.asString() shouldNotContain "\"auth.csrf.invalid\""
            clearsSession(refused) shouldBe false
        }
    }

    @Test
    fun `GET logout clears nothing`() {
        seedLocalUsers()
        val login = postLogin(LOCAL_EMAIL, LOCAL_PASSWORD)

        val response =
            given()
                .port(port)
                .cookies(mapOf("dp_session" to login.sessionCookie()))
                .redirects()
                .follow(false)
                .`when`()
                .get("/logout")

        // GET is navigation only; it must not expire the session cookie.
        clearsSession(response) shouldBe false
    }

    @Test
    fun `a stale workspace switch renders the refusal with the response correlation id`() {
        seedLocalUsers()
        val dashboard = renderDashboard(postLogin(LOCAL_EMAIL, LOCAL_PASSWORD).sessionCookie())
        val response =
            given()
                .port(port)
                .cookies(dashboard.cookies + ("dp_csrf" to "stale-${java.util.UUID.randomUUID()}"))
                .contentType(ContentType.URLENC)
                .formParam("_csrf", dashboard.csrf)
                .header("Accept", "text/html")
                .redirects()
                .follow(false)
                .`when`()
                .post("/workspace/switch")

        response.statusCode shouldBe 403
        response.contentType() shouldContain "text/html"
        response.asString() shouldContain "Your page is out of date. Reload it and try again."
        val correlation = checkNotNull(response.getHeader("DP-Correlation-Id"))
        java.util.UUID.fromString(correlation)
        response.asString() shouldContain correlation
        response.getHeader("Location") shouldBe null
        clearsSession(response) shouldBe false
    }

    // ---------------------------------------------------- logout audit identity (#802)

    /**
     * A person's own logout carries that person's `user_id` in the `auth.logout` row
     * (auth.md §6.5, §10.1). Pre-#802 the `LogoutFilter` ended the chain before any
     * credential filter had run, so the row was the anonymous marker — measured by
     * lane 782's A.0; this case pins the fix at the wire.
     */
    @Test
    fun `a person's own logout audits auth-logout with their user id`() {
        seedLocalUsers()
        val userId = userIdOf(LOCAL_EMAIL)

        val login = postLogin(LOCAL_EMAIL, LOCAL_PASSWORD)
        val dashboard = renderDashboard(login.sessionCookie())
        val logout = postLogout(dashboard.csrf, dashboard.cookies, fetchSite = "same-origin")

        logout.statusCode shouldBe 302
        logout.headers.getValue("Location") shouldBe "/login"
        val (rowUserId, rowKeyId) = freshestLogoutAuditRow()
        rowUserId shouldBe userId
        rowKeyId shouldBe null
    }

    /**
     * What the #802 reorder adds: a logout whose `dp_session` is already invalid passes
     * the session filter's rejection (`dp_session rejected … path=/logout`, cookie
     * cleared) before `LogoutFilter` ends it anonymously — the row stays the anonymous
     * marker and the log names why (auth.md §6.5).
     */
    @Test
    fun `a logout with an invalid session is rejected by the session filter and audited anonymously`() {
        seedLocalUsers()
        val logger = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as ch.qos.logback.classic.Logger
        val page =
            given()
                .port(port)
                .`when`()
                .get("/login")
                .then()
                .statusCode(200)
                .extract()
        val csrf =
            checkNotNull(CSRF_FIELD.find(page.asString())) { "no _csrf hidden input on the login page" }.groupValues[1]
        val cookies =
            page.detailedCookies().asList().associate { it.name to it.value } +
                mapOf("dp_session" to "not-a-token-${java.util.UUID.randomUUID()}")

        val responses = mutableListOf<io.restassured.response.Response>()
        val lines =
            capturingLogEvents(logger) {
                responses += postLogout(csrf, cookies, fetchSite = "same-origin")
            }
        val logout = responses.single()

        logout.statusCode shouldBe 302
        logout.headers.getValue("Location") shouldBe "/login"
        clearsSession(logout) shouldBe true
        freshestLogoutAuditRow().first shouldBe null
        lines
            .map { it.formattedMessage }
            .any { it.contains("dp_session rejected") && it.contains("path=/logout") } shouldBe true
    }

    /** True only when the response explicitly EXPIRES dp_session (Max-Age=0), never for a mint. */
    private fun clearsSession(response: io.restassured.response.Response): Boolean =
        response.detailedCookies().asList().any { it.name == "dp_session" && it.maxAge == 0L }

    private class DashboardRender(
        val csrf: String,
        val cookies: Map<String, String>,
    )

    private fun renderDashboard(session: String): DashboardRender {
        val dashboard =
            given()
                .port(port)
                .cookies(mapOf("dp_session" to session))
                .`when`()
                .get("/dashboard")
                .then()
                .statusCode(200)
                .extract()
        val csrf =
            checkNotNull(CSRF_FIELD.find(dashboard.asString())) { "no _csrf hidden input on the dashboard" }
                .groupValues[1]
        return DashboardRender(
            csrf = csrf,
            cookies = mapOf("dp_session" to session) + dashboard.detailedCookies().asList().associate { it.name to it.value },
        )
    }

    private fun postLogout(
        csrf: String,
        cookies: Map<String, String>,
        fetchSite: String?,
    ): io.restassured.response.Response =
        given()
            .port(port)
            .cookies(cookies)
            .contentType(ContentType.URLENC)
            .formParam("_csrf", csrf)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("User-Agent", "Mozilla/5.0 (lane-782 integration)")
            .let { request -> fetchSite?.let { request.header("Sec-Fetch-Site", it) } ?: request }
            .redirects()
            .follow(false)
            .`when`()
            .post("/logout")

    // ------------------------------------------------------------------ helpers

    private fun loginPageHtml(): String =
        given()
            .port(port)
            .`when`()
            .get("/login")
            .then()
            .statusCode(200)
            .extract()
            .asString()

    private data class LoginResponse(
        val statusCode: Int,
        val location: String?,
        private val cookies: Map<String, String>,
    ) {
        fun sessionCookie(): String = checkNotNull(cookies["dp_session"]) { "no dp_session cookie in $cookies" }

        fun sessionCookieOrNull(): String? = cookies["dp_session"]
    }

    /**
     * The real browser flow: GET /login for the `dp_csrf` cookie and the form's hidden
     * token, then POST the form with both (the double-submit, auth.md §8.4).
     */
    @Test
    fun `logout and workspace switch redirect with a RELATIVE Location - the scheme is the browser's, never the container's (#207)`() {
        seedLocalUsers()
        val login = postLogin(LOCAL_EMAIL, LOCAL_PASSWORD)
        login.statusCode shouldBe 302
        // A signed-in page carries the CSRF field every th:action form posts; read it from
        // the rendered dashboard exactly as a browser would.
        val dashboard =
            given()
                .port(port)
                .cookies(mapOf("dp_session" to login.sessionCookie()))
                .`when`()
                .get("/dashboard")
                .then()
                .statusCode(200)
                .extract()
        val csrf = checkNotNull(CSRF_FIELD.find(dashboard.asString())) { "no _csrf hidden input on the dashboard" }.groupValues[1]
        // The rail names the active workspace (`<b th:text="${activeWorkspace}">` inside the
        // switcher's `.app-ws-text`; #605 removed the `app-workspace-label` caption this read
        // anchored on, and the rendered layout comment between the two needs the wide window);
        // switching to it is a membership the user certainly holds, so the answer is the
        // /dashboard bounce.
        val active =
            checkNotNull(Regex("""class="app-ws-text[^"]*"[\s\S]{0,1200}?<b>([a-z0-9_-]+)</b>""").find(dashboard.asString())) {
                "no active workspace in the rail"
            }.groupValues[1]
        val cookies =
            mapOf("dp_session" to login.sessionCookie()) +
                dashboard.detailedCookies().asList().associate { it.name to it.value }

        // Behind a TLS-terminating edge the container sees plain http; an absolute Location
        // would carry that scheme and the browser would refuse the redirect (CSP form-action
        // for plain forms, mixed content for htmx). Relative resolves against the origin used.
        val switch =
            given()
                .port(port)
                .cookies(cookies)
                .contentType(ContentType.URLENC)
                .formParam("_csrf", csrf)
                .formParam("name", active)
                .redirects()
                .follow(false)
                .`when`()
                .post("/workspace/switch")
        switch.statusCode shouldBe 302
        switch.headers.getValue("Location") shouldBe "/dashboard"

        val logout =
            given()
                .port(port)
                .cookies(cookies)
                .contentType(ContentType.URLENC)
                .formParam("_csrf", csrf)
                .redirects()
                .follow(false)
                .`when`()
                .post("/logout")
        logout.statusCode shouldBe 302
        logout.headers.getValue("Location") shouldBe "/login"
    }

    private fun postLogin(
        email: String,
        password: String,
    ): LoginResponse {
        val page =
            given()
                .port(port)
                .`when`()
                .get("/login")
                .then()
                .statusCode(200)
                .extract()
        val csrf =
            checkNotNull(CSRF_FIELD.find(page.asString())) { "no _csrf hidden input on the login page" }
                .groupValues[1]
        val response =
            given()
                .port(port)
                .cookies(page.detailedCookies().asList().associate { it.name to it.value })
                .contentType(ContentType.URLENC)
                .formParam("_csrf", csrf)
                .formParam("email", email)
                .formParam("password", password)
                .redirects()
                .follow(false)
                .`when`()
                .post("/login")
        val mergedCookies =
            page.detailedCookies().asList().associate { it.name to it.value } +
                response.detailedCookies().asList().associate { it.name to it.value }
        val completed =
            E2eMfa.completePreSessionMfa(
                port = port,
                email = email,
                statusCode = response.statusCode,
                location = response.headers.getValue("Location"),
                cookies = mergedCookies,
                jdbcUrl = postgres.jdbcUrl,
                dbUsername = postgres.username,
                dbPassword = postgres.password,
            )
        return LoginResponse(
            statusCode = completed.statusCode,
            location = completed.location,
            cookies = completed.cookies,
        )
    }

    private fun auditRows(
        event: String,
        email: String,
    ): Int =
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            connection
                .prepareStatement("SELECT COUNT(*) FROM audit_log WHERE event = ? AND details_json ->> 'email' = ?")
                .use { ps ->
                    ps.setString(1, event)
                    ps.setString(2, email)
                    ps.executeQuery().use { rs ->
                        rs.next()
                        rs.getInt(1)
                    }
                }
        }

    private fun userIdOf(email: String): String =
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            connection
                .prepareStatement("SELECT id::TEXT FROM users WHERE email = ?")
                .use { ps ->
                    ps.setString(1, email)
                    ps.executeQuery().use { rs ->
                        rs.next()
                        rs.getString(1)
                    }
                }
        }

    /** The freshest `auth.logout` row as (user_id, key_id) TEXTs — nulls preserved (§6.5, #802). */
    private fun freshestLogoutAuditRow(): Pair<String?, String?> =
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            connection
                .prepareStatement(
                    "SELECT user_id::TEXT, key_id::TEXT FROM audit_log WHERE event = 'auth.logout' ORDER BY id DESC LIMIT 1",
                ).use { ps ->
                    ps.executeQuery().use { rs ->
                        check(rs.next()) { "no auth.logout row in audit_log" }
                        rs.getString(1) to rs.getString(2)
                    }
                }
        }

    private fun columnOf(
        column: String,
        email: String,
    ): String =
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            connection
                .prepareStatement("SELECT $column::TEXT FROM users WHERE email = ?")
                .use { ps ->
                    ps.setString(1, email)
                    ps.executeQuery().use { rs ->
                        rs.next()
                        rs.getString(1)
                    }
                }
        }

    companion object {
        private const val SECRET_BYTES = 32
        private const val LOCKOUT_MAX_FAILURES = 3
        private const val BASE32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

        private val CSRF_FIELD = Regex("""name="_csrf" value="([^"]+)"""")

        private val random = SecureRandom()

        /** Generated per run — no literal secret in any test fixture (HIGH-2). */
        private val LOCAL_PASSWORD = "e2e-local-" + (1..24).map { BASE32[random.nextInt(BASE32.length)] }.joinToString("")
        private const val LOCAL_EMAIL = "local-user@datapipelines.test"
        private const val INACTIVE_EMAIL = "inactive-local@datapipelines.test"
        private const val OIDC_ONLY_EMAIL = "oidc-only@datapipelines.test"
        private const val LOCKOUT_EMAIL = "lockout-user@datapipelines.test"
        private val LOCKOUT_PASSWORD = "e2e-lockout-" + (1..24).map { BASE32[random.nextInt(BASE32.length)] }.joinToString("")

        /** The module's shared containers — started on first touch, migrated by the first context's Flyway. */
        private val postgres get() = SharedE2e.postgres

        private val redis get() = SharedE2e.redis

        private fun randomSecret(): String =
            Base64
                .getEncoder()
                .encodeToString(ByteArray(SECRET_BYTES).also { random.nextBytes(it) })

        private val oidc = OidcDiscoveryStub()

        private val seeded = AtomicBoolean(false)

        /**
         * Seeds the local/OIDC-only accounts exactly once, from inside a test — Flyway
         * has migrated by then. A static @BeforeAll runs BEFORE the context (and with
         * it Flyway) starts, and the table does not exist yet (the failure that shaped
         * TracerBullet's seed-in-first-test pattern).
         */
        private fun seedLocalUsers() {
            if (!seeded.compareAndSet(false, true)) return
            DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
                connection.createStatement().use { statement ->
                    statement.execute(
                        """
                        INSERT INTO users (email, display_name, provider, provider_subject, is_active, password_hash)
                        VALUES
                          ('$LOCAL_EMAIL', 'Local User', 'local', '$LOCAL_EMAIL', TRUE, '${E2eAuth.argon2Hash(LOCAL_PASSWORD)}'),
                          ('$INACTIVE_EMAIL', 'Inactive Local', 'local', '$INACTIVE_EMAIL', FALSE, '${E2eAuth.argon2Hash(LOCAL_PASSWORD)}'),
                          ('$LOCKOUT_EMAIL', 'Lockout User', 'local', '$LOCKOUT_EMAIL', TRUE, '${E2eAuth.argon2Hash(LOCKOUT_PASSWORD)}'),
                          ('$OIDC_ONLY_EMAIL', 'Oidc Only', 'google', 'sub-oidc-only', TRUE, NULL)
                        """.trimIndent(),
                    )
                }
            }
        }

        @DynamicPropertySource
        @JvmStatic
        fun properties(registry: DynamicPropertyRegistry) {
            registry.add("management.server.port") { "0" }

            registry.add("spring.datasource.url") { postgres.jdbcUrl }
            registry.add("spring.datasource.username") { postgres.username }
            registry.add("spring.datasource.password") { postgres.password }

            registry.add("datapipelines.redis.password") { "" }
            registry.add("datapipelines.redis.host") { redis.host }
            registry.add("datapipelines.redis.port") { SharedE2e.redisPort }

            // Generated per run — no literal secret in any test fixture (HIGH-2).
            registry.add("datapipelines.jwt.secret") { randomSecret() }
            registry.add("datapipelines.db.encryption-key") { randomSecret() }

            listOf("google", "microsoft").forEachIndexed { index, name ->
                registry.add("datapipelines.auth.oidc.providers[$index].name") { name }
                registry.add("datapipelines.auth.oidc.providers[$index].client-id") { "test-$name-client-id" }
                registry.add("datapipelines.auth.oidc.providers[$index].client-secret") { "test-$name-client-secret" }
                registry.add("datapipelines.auth.oidc.providers[$index].issuer-uri") { oidc.issuer }
                registry.add("datapipelines.auth.oidc.providers[$index].display-name") { "Test $name" }
            }
            registry.add("datapipelines.auth.base-url") { "http://localhost:8080" }

            // The feature under test. The rate limit is raised so the FLOW tests are not
            // fighting the per-IP limiter; POST /login metering is pinned by
            // AuthHttpBoundaryTest and LoginRateLimitFilterTest instead.
            registry.add("datapipelines.auth.local.enabled") { true }
            registry.add("datapipelines.auth.local.lockout.max-failures") { LOCKOUT_MAX_FAILURES }
            registry.add("datapipelines.auth.rate-limit.login-per-minute") { 100 }
            registry.add("datapipelines.auth.oauth.mfa-per-account") { 1000 }
        }

        @JvmStatic
        @AfterAll
        fun tearDown() {
            oidc.close()
        }
    }
}
