package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.logcapture.SnapshotListAppender
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.restassured.response.Response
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

/**
 * The zero-setup deployment (auth.md §5A) end to end, against the FULL application
 * starting with **no OIDC configuration at all** — no providers, no base-url — only
 * local accounts and the config-seeded first admin:
 *
 *  1. startup succeeds with zero OIDC providers (the stock `google` entry binds
 *     empty and is ignored; `ConfigValidator` accepts local as the one auth method);
 *  2. the login page renders the form alone — no divider, no provider buttons;
 *  3. the seeded one-time credential logs in — and the §5A.4 gate redirects every
 *     route to the change screen until it is replaced;
 *  4. the self-service change (the §7.6 `CHANGE_OWN_PASSWORD` partial, CSRF
 *     double-submit) releases the gate;
 *  5. the admin creates a local user, whose one-time password walks the same
 *     forced-change path — the whole feature in one narrative, no email anywhere:
 *     this context configures NO mail (137), so the password is on the admin screen,
 *     the no-op sender logs its one INFO line, and nothing is claimed
 *     (`MailNoticesE2eTest` is the mail-ON twin).
 */
@SpringBootTest(
    classes = [DatapipelinesApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
)
class LocalAdminSeedE2eTest {
    @LocalServerPort
    private var port: Int = 0

    @Test
    fun `the zero-setup deployment end to end - seed, forced change, admin-created user`() {
        assertLoginPageIsLocalOnly()
        val adminPending = postPrimaryLogin(ADMIN_EMAIL, SEED_PASSWORD)
        assertGateEngaged(adminPending)
        val adminLogin = assertChangeReleasesGate(adminPending)
        adminCreatesUserWhoWalksTheSamePath(adminLogin)
        assertRowStates()
    }

    /** (1)+(2) — startup with zero OIDC, and the form-only login page. */
    private fun assertLoginPageIsLocalOnly() {
        val html =
            given()
                .port(port)
                .`when`()
                .get("/login")
                .then()
                .statusCode(200)
                .extract()
                .asString()
        html shouldContain "name=\"password\""
        html shouldNotContain "or with email"
        html shouldNotContain "/oauth2/authorization/"
    }

    /** (3) — the seeded credential lands on the pre-session forced-password gate before MFA (#1237). */
    private fun assertGateEngaged(adminPending: LoginResponse) {
        adminPending.statusCode shouldBe 302
        adminPending.location shouldBe "/auth/mfa/password"
        adminPending.sessionCookieOrNull() shouldBe null
        // The pre-session password screen itself answers 200 with dp_mfa_tx.
        given()
            .port(port)
            .cookies(adminPending.allCookies)
            .`when`()
            .get("/auth/mfa/password")
            .then()
            .statusCode(200)
        // Without MFA completion, protected API routes refuse 401 (no session minted yet).
        val apiResponse =
            given()
                .port(port)
                .cookies(adminPending.allCookies)
                .`when`()
                .get("/api/v1/auth/me")
        apiResponse.statusCode shouldBe 401
    }

    /** (4) — wrong current password: refused, still gated. Right one: advances to MFA and unlocks /dashboard. */
    private fun assertChangeReleasesGate(adminPending: LoginResponse): LoginResponse {
        postPreSessionPasswordChange(
            adminPending.allCookies,
            adminPending.csrfToken,
            "not-the-seed",
            NEW_ADMIN_PASSWORD,
            NEW_ADMIN_PASSWORD,
        ).statusCode shouldBe 400
        val changed =
            postPreSessionPasswordChange(
                adminPending.allCookies,
                adminPending.csrfToken,
                SEED_PASSWORD,
                NEW_ADMIN_PASSWORD,
                NEW_ADMIN_PASSWORD,
            )
        changed.statusCode shouldBe 302
        changed.header("Location") shouldBe "/auth/mfa/enroll"
        val merged = adminPending.allCookies + changed.detailedCookies().asList().associate { it.name to it.value }
        val completed =
            E2eMfa.completePreSessionMfa(
                port = port,
                email = ADMIN_EMAIL,
                statusCode = changed.statusCode,
                location = changed.header("Location"),
                cookies = merged,
                jdbcUrl = postgres.jdbcUrl,
                dbUsername = postgres.username,
                dbPassword = postgres.password,
            )
        completed.statusCode shouldBe 302
        completed.location shouldBe "/dashboard"
        val adminLogin = LoginResponse(completed.statusCode, completed.location, completed.cookies)
        given()
            .port(port)
            .cookie("dp_session", adminLogin.sessionCookie())
            .`when`()
            .get("/dashboard")
            .then()
            .statusCode(200)
        return adminLogin
    }

    /** (5) — the admin creates a local user, whose one-time password walks the same forced-change path. */
    private fun adminCreatesUserWhoWalksTheSamePath(adminLogin: LoginResponse) {
        val logger = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as ch.qos.logback.classic.Logger
        // A snapshot (#484): the booted application's threads log while the capture is attached.
        val appender = SnapshotListAppender()
        logger.addAppender(appender)
        val createResponse =
            try {
                given()
                    .port(port)
                    .cookie("dp_session", adminLogin.sessionCookie())
                    .cookie("dp_csrf", adminLogin.csrfToken)
                    .header("DP-CSRF-Token", adminLogin.csrfToken)
                    .contentType(ContentType.URLENC)
                    .formParam("email", CREATED_EMAIL)
                    .formParam("displayName", "Created User")
                    .`when`()
                    .post("/partials/admin/users")
            } finally {
                logger.detachAppender(appender)
            }
        createResponse.statusCode shouldBe 200
        // Mail OFF (137): the password is on the screen, the no-op sender said so ONCE at INFO with
        // the kind and the domain only, and no claim row exists.
        val html = createResponse.body().asString()
        html shouldNotContain "Emailed to"
        val skipped = appender.events().filter { it.formattedMessage.contains("event=mail.skipped") }
        skipped.size shouldBe 1
        skipped.single().level.toString() shouldBe "INFO"
        skipped.single().formattedMessage shouldContain "kind=welcome"
        skipped.single().formattedMessage shouldContain "domain=datapipelines.test"
        skipped.single().formattedMessage shouldNotContain CREATED_EMAIL
        val oneTime =
            checkNotNull(ONE_TIME_PASSWORD.find(html)) {
                "no one-time password in the create response"
            }.groupValues[1]
        appender.events().forEach { it.formattedMessage shouldNotContain oneTime }

        val userPending = postPrimaryLogin(CREATED_EMAIL, oneTime)
        userPending.statusCode shouldBe 302
        userPending.location shouldBe "/auth/mfa/password"
        userPending.sessionCookieOrNull() shouldBe null
        val userCompleted =
            E2eMfa.completePreSessionMfa(
                port = port,
                email = CREATED_EMAIL,
                statusCode = userPending.statusCode,
                location = userPending.location,
                cookies = userPending.allCookies,
                jdbcUrl = postgres.jdbcUrl,
                dbUsername = postgres.username,
                dbPassword = postgres.password,
                forcedCurrentPassword = oneTime,
                forcedNewPassword = NEW_USER_PASSWORD,
            )
        val userSession = checkNotNull(userCompleted.cookies["dp_session"]) { "no dp_session for created user" }
        given()
            .port(port)
            .cookie("dp_session", userSession)
            .`when`()
            .get("/dashboard")
            .then()
            .statusCode(200)
    }

    /** The row state matches the journey. */
    private fun assertRowStates() {
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            connection
                .prepareStatement("SELECT must_change_password, is_admin, provider FROM users WHERE email = ?")
                .use { ps ->
                    ps.setString(1, ADMIN_EMAIL)
                    ps.executeQuery().use { rs ->
                        rs.next() shouldBe true
                        rs.getBoolean("must_change_password") shouldBe false
                        rs.getBoolean("is_admin") shouldBe true
                        rs.getString("provider") shouldBe "bootstrap"
                    }
                }
            connection
                .prepareStatement("SELECT must_change_password, provider FROM users WHERE email = ?")
                .use { ps ->
                    ps.setString(1, CREATED_EMAIL)
                    ps.executeQuery().use { rs ->
                        rs.next() shouldBe true
                        rs.getBoolean("must_change_password") shouldBe false
                        rs.getString("provider") shouldBe "local"
                    }
                }
            // Mail off claims nothing (137): an unconfigured deployment leaves no trace of notices
            // it could not send.
            connection
                .prepareStatement("SELECT COUNT(*) FROM mail_sends m JOIN users u ON u.id = m.user_id WHERE u.email = ?")
                .use { ps ->
                    ps.setString(1, CREATED_EMAIL)
                    ps.executeQuery().use { rs ->
                        rs.next() shouldBe true
                        rs.getInt(1) shouldBe 0
                    }
                }
        }
    }

    // ------------------------------------------------------------------ helpers

    private data class LoginResponse(
        val statusCode: Int,
        val location: String?,
        private val cookies: Map<String, String>,
    ) {
        val allCookies: Map<String, String> get() = cookies

        fun sessionCookie(): String = checkNotNull(cookies["dp_session"]) { "no dp_session cookie in $cookies" }

        fun sessionCookieOrNull(): String? = cookies["dp_session"]?.takeIf { it.isNotBlank() }

        /** The `dp_csrf` cookie IS the token (plain double-submit, auth.md §8.4). */
        val csrfToken: String get() = checkNotNull(cookies["dp_csrf"]) { "no dp_csrf cookie in $cookies" }
    }

    /** The real browser flow: GET /login for the cookies + hidden token, then POST. */
    private fun postPrimaryLogin(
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
        val cookies =
            page.detailedCookies().asList().associate { it.name to it.value } +
                response.detailedCookies().asList().associate { it.name to it.value }
        return LoginResponse(
            statusCode = response.statusCode,
            location = response.headers.getValue("Location"),
            cookies = cookies,
        )
    }

    private fun postPreSessionPasswordChange(
        cookies: Map<String, String>,
        csrf: String,
        current: String,
        new: String,
        confirm: String,
    ): Response =
        given()
            .port(port)
            .cookies(cookies)
            .header("Origin", "http://localhost:$port")
            .contentType(ContentType.URLENC)
            .formParam("_csrf", csrf)
            .formParam("currentPassword", current)
            .formParam("newPassword", new)
            .formParam("confirmPassword", confirm)
            .redirects()
            .follow(false)
            .`when`()
            .post("/auth/mfa/password")

    companion object {
        /**
         * The seeder refuses to seed when ANOTHER bootstrap actor was seeded into this database earlier
         * (`auth.local.bootstrap_mismatch` — a changed variable never re-seeds, auth §5A.2), and the module's
         * suites share one Postgres per JVM: whichever local-seed suite boots second in a JVM found the first's
         * actor and seeded nothing (the 3a249c36 gate, reproduced with `LocalAdminSeedE2eTest` then this class
         * in one fork). The precondition is cleared here, before the context boots — Spring loads it at
         * instance preparation, after `@BeforeAll`; on a fresh JVM there is nothing to clear and the helper returns.
         */
        @JvmStatic
        @BeforeAll
        fun clearTheSharedDatabase() = E2eClean.beforeContext()

        private const val SECRET_BYTES = 32
        private const val ADMIN_EMAIL = "seed-admin@datapipelines.test"
        private const val CREATED_EMAIL = "created-user@datapipelines.test"
        private const val NEW_ADMIN_PASSWORD = "a-brand-new-admin-password"
        private const val NEW_USER_PASSWORD = "a-brand-new-user-password"
        private const val BASE32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

        private val CSRF_FIELD = Regex("""name="_csrf" value="([^"]+)"""")

        // A whole token only (#616): unanchored, a v4 UUID's digit-only segments ("-2345-4678-9234-")
        // matched it one id in 668, and the create page renders the new user's id.
        private val ONE_TIME_PASSWORD = Regex("""(?<![0-9A-Za-z-])([A-Z2-9]{4}-[A-Z2-9]{4}-[A-Z2-9]{4})(?![0-9A-Za-z-])""")

        private val random = SecureRandom()

        /** Generated per run — no literal secret in any test fixture (HIGH-2). */
        private val SEED_PASSWORD = "e2e-seed-" + (1..24).map { BASE32[random.nextInt(BASE32.length)] }.joinToString("")

        /** The module's shared containers — started on first touch, migrated by the first context's Flyway. */
        private val postgres get() = SharedE2e.postgres

        private val redis get() = SharedE2e.redis

        private fun randomSecret(): String =
            Base64
                .getEncoder()
                .encodeToString(ByteArray(SECRET_BYTES).also { random.nextBytes(it) })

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

            // NO OIDC AT ALL: zero providers, no base-url. The stock google entry binds
            // empty (GOOGLE_CLIENT_ID unset) and is ignored with a WARN — the whole
            // point of this context is that nothing OIDC is required to start.
            registry.add("datapipelines.auth.local.enabled") { true }
            registry.add("datapipelines.auth.bootstrap-admin-email") { ADMIN_EMAIL }
            registry.add("datapipelines.auth.local.bootstrap-password") { SEED_PASSWORD }
        }
    }
}
