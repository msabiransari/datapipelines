package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.integration.E2eSession.asSession
import co.datapipelines.logcapture.SnapshotListAppender
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.restassured.response.Response
import jakarta.mail.Folder
import jakarta.mail.Message
import jakarta.mail.MessagingException
import jakarta.mail.Multipart
import jakarta.mail.Session
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeMessage
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.slf4j.LoggerFactory
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.MountableFile
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.SecureRandom
import java.sql.DriverManager
import java.time.Duration
import java.util.Base64
import java.util.Properties
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The 137 owner rulings end to end (auth.md §5A.8), against the FULL application with mail
 * CONFIGURED — a GreenMail container is the SMTP server and its IMAP side is the box the
 * assertions read — and a real Keycloak realm for the social-login half:
 *
 *  1. an admin creates a local user over the admin route → TWO messages: the welcome to the
 *     user (the login URL, the login, the one-time password, the first-login sentence, the
 *     reply-to) and the "New user" notice to every ops-to address (who, by whom, where — and
 *     no password); the screen says "Emailed to" and never the password; the claim rows are
 *     SENT; `mail.sent` is audited without the password;
 *  2. a double create attempt over the admin route → one welcome, never two (the second POST
 *     is the `409` the row already earns; the claim ROW itself — a second send attempt for one
 *     message identity finding the row — is `MailNotifierIntegrationTest`'s arm against the real
 *     table, falsified by deleting `tryClaim`, and `auth` is not on this module's classpath);
 *  3. a FIRST social login (the real code flow through Keycloak) → one "New user" notice
 *     naming the provider; the SAME user's second login → no message. Recovery and challenge
 *     expiry both end the first sign-in, so the notice must survive until a later verification;
 *  4. the Postmark stream header rides every message when configured, and Reply-To is set
 *     (the header ABSENT when unconfigured is `MailNotifierIntegrationTest`'s arm — the
 *     property is fixed per context);
 *  5. the one-time password reaches the transport and nothing else — audit rows, the claim
 *     rows and the captured log are grepped for it (a positive control first).
 *
 * Mail OFF — no message, the INFO no-op line, the password on the screen — is the
 * `LocalAdminSeedE2eTest` arm (that suite boots with no mail configured, as every suite before
 * 137 did).
 *
 * DEFINED_PORT on a STABLE ORIGIN: `datapipelines.auth.base-url` must name the exact origin
 * before the context starts — it is the OIDC redirect's origin AND the login URL in the
 * welcome mail — and that origin is [StableOriginForwarder]'s listener, owned in the kernel
 * for the whole suite life and forwarded over real TCP to the app's own kernel-allocated
 * loopback port (#334, second round).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SpringBootTest(
    classes = [DatapipelinesApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT,
)
class MailNoticesE2eTest {
    /**
     * Every assertion names the STABLE origin (the forwarder's port, = base-url), never the
     * app's own kernel-allocated port — the mail links are built from base-url (§5.2), and
     * the OIDC callback the driver follows is the origin, carried to the app by the
     * forwarder.
     */
    private val port: Int get() = origin.originPort

    /** The app's own port; used only to aim the origin's forwarder before the first request. */
    @LocalServerPort
    private var appPort: Int = 0

    @BeforeEach
    fun aimOriginAtTheApp() {
        origin.forwardTo(appPort)
    }

    private val http: HttpClient =
        HttpClient
            .newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(CONNECT_TIMEOUT)
            .build()

    @Test
    fun `an admin creates a local user - the welcome carries the password to the user, the notice carries none to ops`() {
        seedAdmin()
        val admin = postLogin(ADMIN_EMAIL, ADMIN_PASSWORD)
        val logLines = capturingLogs { createUser(admin, CREATED_EMAIL, "Created User", workspace = "demo") }
        val createHtml = logLines.first

        // The screen: where it went and whether — never what it was.
        createHtml shouldContain "Emailed to"
        createHtml shouldContain CREATED_EMAIL
        ONE_TIME_PASSWORD.containsMatchIn(createHtml) shouldBe false

        // The user's box: the welcome, with everything the ruling names.
        val welcome = awaitMessages(CREATED_EMAIL, expected = 1).single()
        welcome.subject shouldBe "Your datapipelines account"
        val welcomeText = textPart(welcome)
        welcomeText shouldContain "http://localhost:$port/login"
        welcomeText shouldContain CREATED_EMAIL
        val oneTime = checkNotNull(ONE_TIME_PASSWORD.find(welcomeText)) { "no one-time password in the welcome mail" }.groupValues[1]
        welcomeText shouldContain "the first login asks you to choose a new password"
        welcomeText shouldContain REPLY_TO
        (welcome.replyTo.single() as InternetAddress).address shouldBe REPLY_TO
        (welcome.from.single() as InternetAddress).address shouldBe "noreply@datapipelines.test"
        welcome.getHeader("X-PM-Message-Stream").toList() shouldBe listOf(STREAM)
        htmlPart(welcome) shouldContain oneTime

        // Every ops-to address: the notice, and no password anywhere in it.
        listOf(OPS_EMAIL, SEC_EMAIL).forEach { box ->
            val notice = awaitMessages(box, expected = 1) { it.subject == "New user: $CREATED_EMAIL (local)" }.single()
            val text = textPart(notice)
            text shouldContain "Created User"
            text shouldContain "Provider:   local"
            text shouldContain "Created by: $ADMIN_EMAIL"
            text shouldContain "Workspace:  demo"
            text shouldContain "http://localhost:$port/admin/users"
            text.lowercase() shouldNotContain "password"
            text shouldNotContain oneTime
            htmlPart(notice) shouldNotContain oneTime
            notice.getHeader("X-PM-Message-Stream").toList() shouldBe listOf(STREAM)
        }

        // The mailed password is the credential: it logs the user in through forced password change + MFA (#1237).
        val userLogin = postLogin(CREATED_EMAIL, oneTime, forcedNewPassword = "a-brand-new-user-password")
        userLogin.statusCode shouldBe 302
        userLogin.location shouldBe "/dashboard"

        // The claim rows and the audit rows — and the password in none of them.
        awaitClaimStatuses(CREATED_EMAIL, mapOf("welcome" to "sent", "new_user" to "sent"))
        auditRows("mail.sent", CREATED_EMAIL) shouldBe 2
        auditRows("mail.failed", CREATED_EMAIL) shouldBe 0
        val userId = sql("SELECT id FROM users WHERE email = '$CREATED_EMAIL'")
        sql("SELECT string_agg(details_json::text, ' ') FROM audit_log WHERE user_id = '$userId'") shouldNotContain oneTime
        sql("SELECT string_agg(row_to_json(m)::text, ' ') FROM mail_sends m WHERE user_id = '$userId'") shouldNotContain oneTime
        logLines.second.forEach { it shouldNotContain oneTime }
        // Positive control for the log grep: the pool task DID log its two accepted sends.
        logLines.second.count { it.contains("event=mail.accepted") } shouldBe 2
    }

    @Test
    fun `a double create attempt - one welcome, never two`() {
        seedAdmin()
        val admin = postLogin(ADMIN_EMAIL, ADMIN_PASSWORD)
        createUser(admin, CLAIMED_EMAIL, "Claimed Twice")
        awaitMessages(CLAIMED_EMAIL, expected = 1)

        // The double submit: the row exists, so the route refuses (409) before any hook fires.
        createUserExpecting(admin, CLAIMED_EMAIL, "Claimed Twice", status = 409)

        settle()
        messages(CLAIMED_EMAIL) shouldHaveSize 1
        sql(
            "SELECT COUNT(*) FROM mail_sends m JOIN users u ON u.id = m.user_id WHERE u.email = '$CLAIMED_EMAIL' AND m.kind = 'welcome'",
        ) shouldBe "1"
    }

    @Test
    fun `a FIRST social login notifies ops once - the same user's second login not at all`() {
        val jar = mutableMapOf<String, String>()
        var checkedBeforeMfa = false
        runOidcFlow("carol", "carol-password", jar) {
            // #1237 r2 C9: the primary OIDC login has succeeded and MFA has not — nothing is sent
            // or claimed yet. Settled first, so a notice the primary login had queued would be here.
            settle()
            messages(OPS_EMAIL).count { it.subject.startsWith("New user:") && it.subject.contains(CAROL_EMAIL) } shouldBe 0
            sql("SELECT COUNT(*) FROM mail_sends m JOIN users u ON u.id = m.user_id WHERE u.email = '$CAROL_EMAIL'") shouldBe "0"
            checkedBeforeMfa = true
        }
        checkedBeforeMfa shouldBe true
        jar["dp_session"].shouldNotBeNull()

        val notice =
            awaitMessages(OPS_EMAIL, expected = 1) { it.subject == "New user: $CAROL_EMAIL (mail-keycloak)" }.single()
        val text = textPart(notice)
        text shouldContain "Carol Newcomer"
        text shouldContain "Created by: self-service via mail-keycloak"
        text.lowercase() shouldNotContain "password"
        awaitClaimStatuses(CAROL_EMAIL, mapOf("new_user" to "sent"))

        // Log out (drop the jar) and log in again: the row exists, the branch is "found", nothing goes.
        val again = mutableMapOf<String, String>()
        runOidcFlow("carol", "carol-password", again)
        again["dp_session"].shouldNotBeNull()
        settle()
        messages(OPS_EMAIL).count { it.subject == "New user: $CAROL_EMAIL (mail-keycloak)" } shouldBe 1
        sql("SELECT COUNT(*) FROM mail_sends m JOIN users u ON u.id = m.user_id WHERE u.email = '$CAROL_EMAIL'") shouldBe "1"
    }

    @Test
    fun `first social notice survives assisted recovery and is sent once after verified enrollment`() {
        val original = mutableMapOf<String, String>()
        startOidcFlow("robin", "robin-password", original).path shouldBe ENROLL_PATH
        openEnrollmentPage(original)
        assertNoSocialNotice(ROBIN_EMAIL)
        val pendingBeforeRecovery = noticePending(ROBIN_EMAIL)

        val authorization = issueEnrollmentAuthorization(memberId(ROBIN_EMAIL))
        val obsolete = postEnrollment(original, stage = "start", field = "enrollmentToken", value = authorization)
        obsolete.statusCode shouldBe 302
        obsolete.header("Location") shouldBe "/login?error=mfa_required"
        obsolete.asString().contains("id=\"mfa-manual-secret\"") shouldBe false
        assertNoSocialNotice(ROBIN_EMAIL)
        val pendingAfterRecovery = noticePending(ROBIN_EMAIL)

        val fresh = mutableMapOf<String, String>()
        startOidcFlow("robin", "robin-password", fresh).path shouldBe ENROLL_PATH
        completeAuthorizedEnrollment(ROBIN_EMAIL, fresh, authorization)
        assertFirstSocialNotice(ROBIN_EMAIL)

        // Check the snapshots after delivery so the missing-INSERT falsification fails on delivery itself.
        pendingBeforeRecovery shouldBe "true"
        pendingAfterRecovery shouldBe "true"
        noticePending(ROBIN_EMAIL) shouldBe "false"

        val again = mutableMapOf<String, String>()
        val challenge = startOidcFlow("robin", "robin-password", again)
        challenge.path shouldBe "/auth/mfa/challenge"
        finishFixtureMfa(ROBIN_EMAIL, again, challenge)
        again["dp_session"].shouldNotBeNull()
        settle()
        socialNoticeCount(ROBIN_EMAIL) shouldBe 1
        claimCount(ROBIN_EMAIL) shouldBe "1"
    }

    @Test
    fun `first social notice survives expiry and removal of the original sign-in row`() {
        val original = mutableMapOf<String, String>()
        startOidcFlow("dana", "dana-password", original).path shouldBe ENROLL_PATH
        assertNoSocialNotice(DANA_EMAIL)
        noticePending(DANA_EMAIL) shouldBe "true"
        val memberId = memberId(DANA_EMAIL)
        expireAndPurgeChallenge(memberId)

        val authorization = issueEnrollmentAuthorization(memberId)
        val fresh = mutableMapOf<String, String>()
        startOidcFlow("dana", "dana-password", fresh).path shouldBe ENROLL_PATH
        completeAuthorizedEnrollment(DANA_EMAIL, fresh, authorization)
        assertFirstSocialNotice(DANA_EMAIL)
        noticePending(DANA_EMAIL) shouldBe "false"
    }

    private fun assertNoSocialNotice(email: String) {
        settle()
        messages(OPS_EMAIL).count { it.subject.startsWith("New user:") && it.subject.contains(email) } shouldBe 0
        claimCount(email) shouldBe "0"
    }

    private fun assertFirstSocialNotice(email: String) {
        val notice = awaitMessages(OPS_EMAIL, expected = 1) { it.subject == socialSubject(email) }.single()
        textPart(notice) shouldContain "Created by: self-service via mail-keycloak"
        awaitClaimStatuses(email, mapOf("new_user" to "sent"))
        claimCount(email) shouldBe "1"
    }

    private fun socialSubject(email: String): String = "New user: $email (mail-keycloak)"

    private fun socialNoticeCount(email: String): Int = messages(OPS_EMAIL).count { it.subject == socialSubject(email) }

    private fun memberId(email: String): UUID = UUID.fromString(boundScalar("SELECT id FROM public.users WHERE email = ?", email))

    private fun noticePending(email: String): String =
        boundScalar("SELECT new_user_notice_pending::text FROM public.users WHERE email = ?", email)

    private fun claimCount(email: String): String =
        boundScalar("SELECT COUNT(*) FROM public.mail_sends m JOIN public.users u ON u.id = m.user_id WHERE u.email = ?", email)

    private fun boundScalar(
        query: String,
        argument: Any,
    ): String =
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            connection.prepareStatement(query).use { statement ->
                statement.setObject(1, argument)
                statement.executeQuery().use { rows ->
                    check(rows.next()) { "No scalar result for the test query" }
                    rows.getString(1)
                }
            }
        }

    private fun expireAndPurgeChallenge(memberId: UUID) {
        val expire =
            """
            UPDATE public.member_mfa_challenges
               SET created_at = NOW() - INTERVAL '5 minutes', expires_at = NOW() - INTERVAL '1 second'
             WHERE member_id = ? AND consumed_at IS NULL
            """.trimIndent()
        val purge = "DELETE FROM public.member_mfa_challenges WHERE member_id = ? AND expires_at <= NOW()"
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            for (sql in listOf(expire, purge)) {
                connection.prepareStatement(sql).use { statement ->
                    statement.setObject(1, memberId)
                    statement.executeUpdate() shouldBe 1
                }
            }
        }
        boundScalar("SELECT COUNT(*) FROM public.member_mfa_challenges WHERE member_id = ?", memberId) shouldBe "0"
    }

    private fun issueEnrollmentAuthorization(memberId: UUID): String {
        val adminId = ensureRecoveryAdmin()
        val adminSession = E2eSession.jwt(JWT_SECRET, adminId.toString(), RECOVERY_ADMIN_EMAIL, workspace = null, seedAuthenticator = false)
        val issued =
            given()
                .port(port)
                .asSession(adminSession)
                .header("Origin", "http://localhost:$port")
                .post("/api/v1/auth/mfa/members/$memberId/recovery")
        issued.statusCode shouldBe 200
        issued.header("Cache-Control") shouldContain "no-store"
        return checkNotNull(issued.jsonPath().getString("data.enrollment_token")) { "Recovery did not issue an enrollment token" }
    }

    private fun ensureRecoveryAdmin(): UUID {
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            connection
                .prepareStatement(
                    SharedE2e.withHumanDirectory(
                        """
                        INSERT INTO public.users (email, display_name, provider, provider_subject, is_admin)
                        VALUES (?, 'Mail Recovery Admin', 'local', ?, TRUE)
                        ON CONFLICT (email) DO NOTHING
                        """.trimIndent(),
                    ),
                ).use { statement ->
                    statement.setString(1, RECOVERY_ADMIN_EMAIL)
                    statement.setString(2, RECOVERY_ADMIN_EMAIL)
                    statement.executeUpdate()
                }
        }
        val id = memberId(RECOVERY_ADMIN_EMAIL)
        E2eSession.seedAuthenticator(postgres.jdbcUrl, postgres.username, postgres.password, id.toString())
        return id
    }

    private fun openEnrollmentPage(jar: MutableMap<String, String>) {
        val form = send("GET", "http://localhost:$port$ENROLL_PATH", jar)
        form.statusCode() shouldBe 200
        form.body().contains("id=\"mfa-manual-secret\"") shouldBe false
        (jar["dp_csrf"]?.isNotBlank() == true) shouldBe true
    }

    private fun completeAuthorizedEnrollment(
        email: String,
        jar: MutableMap<String, String>,
        authorization: String,
    ) {
        openEnrollmentPage(jar)
        val start = postEnrollment(jar, stage = "start", field = "enrollmentToken", value = authorization)
        start.statusCode shouldBe 200
        val secret = E2eMfa.extractManualSecret(start.asString())
        E2eMfa.rememberSecret(email, secret)
        val code = E2eMfa.totpCode(secret, E2eMfa.nextStep(email))
        val verify = postEnrollment(jar, stage = "verify", field = "code", value = code)
        verify.statusCode shouldBe 302
        verify.header("Location") shouldBe "/dashboard"
        verify.cookie("dp_session").shouldNotBeNull()
    }

    private fun postEnrollment(
        jar: Map<String, String>,
        stage: String,
        field: String,
        value: String,
    ): Response =
        given()
            .port(port)
            .cookies(jar)
            .header("Origin", "http://localhost:$port")
            .contentType(ContentType.URLENC)
            .formParam("_csrf", checkNotNull(jar["dp_csrf"]) { "No enrollment CSRF cookie" })
            .formParam("stage", stage)
            .formParam(field, value)
            .redirects()
            .follow(false)
            .post(ENROLL_PATH)

    // ------------------------------------------------------------------ the admin route

    private fun createUser(
        admin: LoginResponse,
        email: String,
        displayName: String,
        workspace: String = "",
    ): String = createUserExpecting(admin, email, displayName, status = 200, workspace = workspace)

    private fun createUserExpecting(
        admin: LoginResponse,
        email: String,
        displayName: String,
        status: Int,
        workspace: String = "",
    ): String {
        val response =
            given()
                .port(port)
                .cookie("dp_session", admin.sessionCookie())
                .cookie("dp_csrf", admin.csrfToken)
                .header("DP-CSRF-Token", admin.csrfToken)
                .contentType(ContentType.URLENC)
                .formParam("email", email)
                .formParam("displayName", displayName)
                .formParam("workspace", workspace)
                .`when`()
                .post("/partials/admin/users")
        response.statusCode shouldBe status
        return response.body().asString()
    }

    private data class LoginResponse(
        val statusCode: Int,
        val location: String?,
        private val cookies: Map<String, String>,
    ) {
        fun sessionCookie(): String = checkNotNull(cookies["dp_session"]) { "no dp_session cookie" }

        val csrfToken: String get() = checkNotNull(cookies["dp_csrf"]) { "no dp_csrf cookie" }
    }

    /** The real browser flow: GET /login -> POST /login -> complete pre-session MFA ceremony (#1237). */
    private fun postLogin(
        email: String,
        password: String,
        forcedNewPassword: String? = null,
    ): LoginResponse {
        val page =
            given()
                .port(port)
                .`when`()
                .get("/login")
                .then()
                .statusCode(200)
                .extract()
        val csrf = checkNotNull(CSRF_FIELD.find(page.asString())) { "no _csrf hidden input on the login page" }.groupValues[1]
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
        val completed =
            E2eMfa.completePreSessionMfa(
                port = port,
                email = email,
                statusCode = response.statusCode,
                location = response.headers.getValue("Location"),
                cookies = cookies,
                jdbcUrl = postgres.jdbcUrl,
                dbUsername = postgres.username,
                dbPassword = postgres.password,
                forcedCurrentPassword = if (forcedNewPassword != null) password else null,
                forcedNewPassword = forcedNewPassword,
            )
        return LoginResponse(completed.statusCode, completed.location, completed.cookies)
    }

    // ------------------------------------------------------------------ the OIDC code flow (the auth-module harness)

    private fun runOidcFlow(
        username: String,
        password: String,
        jar: MutableMap<String, String>,
        beforeMfaCompletion: () -> Unit = {},
    ) {
        val pending = startOidcFlow(username, password, jar)
        beforeMfaCompletion()
        finishFixtureMfa(CAROL_EMAIL, jar, pending)
        check(jar.containsKey("dp_session")) { "The OIDC MFA ceremony did not set dp_session" }
    }

    private data class MfaContinuation(
        val path: String,
        val statusCode: Int,
    )

    private fun startOidcFlow(
        username: String,
        password: String,
        jar: MutableMap<String, String>,
    ): MfaContinuation {
        val base = "http://localhost:$port"
        val start = send("GET", "$base/oauth2/authorization/mail-keycloak", jar)
        start.statusCode() shouldBe 302
        val loginPage = send("GET", location(start), jar)
        loginPage.statusCode() shouldBe 200
        val formAction = extractFormAction(loginPage.body())
        val afterLogin = send("POST", formAction, jar, body = "username=$username&password=$password&credentialId=")
        afterLogin.statusCode() shouldBe 302
        var next: String? = location(afterLogin)
        var hops = 0
        while (next != null && hops < MAX_HOPS) {
            val resp = send("GET", next, jar)
            check("dp_session" !in jar) { "Primary sign-in issued a session before MFA" }
            val target = if (resp.statusCode() in 300..399) location(resp) else null
            if (target != null) {
                val path = URI.create(target).path
                if (path == ENROLL_PATH || path == "/auth/mfa/challenge") {
                    return MfaContinuation(path, resp.statusCode())
                }
            }
            next = target
            hops++
        }
        throw AssertionError("The OIDC callback chain did not reach MFA after $hops hop(s)")
    }

    private fun finishFixtureMfa(
        email: String,
        jar: MutableMap<String, String>,
        pending: MfaContinuation,
    ) {
        val completed =
            E2eMfa.completePreSessionMfa(
                port = port,
                email = email,
                statusCode = pending.statusCode,
                location = pending.path,
                cookies = jar.toMap(),
                jdbcUrl = postgres.jdbcUrl,
                dbUsername = postgres.username,
                dbPassword = postgres.password,
            )
        jar.putAll(completed.cookies)
    }

    private fun send(
        method: String,
        url: String,
        jar: MutableMap<String, String>,
        body: String? = null,
    ): HttpResponse<String> {
        val builder = HttpRequest.newBuilder(URI.create(url)).timeout(REQUEST_TIMEOUT)
        if (jar.isNotEmpty()) builder.header("Cookie", jar.entries.joinToString("; ") { "${it.key}=${it.value}" })
        if (method == "POST") {
            builder.header("Content-Type", "application/x-www-form-urlencoded")
            builder.POST(HttpRequest.BodyPublishers.ofString(body ?: ""))
        } else {
            builder.GET()
        }
        val response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        response.headers().allValues("Set-Cookie").forEach { setCookie ->
            val pair = setCookie.substringBefore(';')
            val name = pair.substringBefore('=').trim()
            val value = pair.substringAfter('=', "")
            val expired = Regex("(?i)max-age=0|expires=Thu, 01 Jan 1970").containsMatchIn(setCookie)
            if (name.isNotEmpty()) {
                if (expired) jar.remove(name) else jar[name] = value
            }
        }
        return response
    }

    private fun location(response: HttpResponse<String>): String =
        response.headers().firstValue("Location").orElseThrow { AssertionError("no Location on ${response.statusCode()}") }

    private fun extractFormAction(html: String): String =
        checkNotNull(Regex("""<form[^>]*\baction="([^"]+)"""", RegexOption.IGNORE_CASE).find(html)) { "no login form action" }
            .groupValues[1]
            .replace("&amp;", "&")

    // ------------------------------------------------------------------ the box (GreenMail over IMAP)

    /** Every message in [address]'s box, read over IMAP (auth is disabled on the container: any password). */
    private fun messages(address: String): List<MimeMessage> {
        val props =
            Properties().apply {
                setProperty("mail.store.protocol", "imap")
                setProperty("mail.imap.host", greenmail.host)
                setProperty("mail.imap.port", greenmail.getMappedPort(IMAP_PORT).toString())
            }
        val store = Session.getInstance(props).getStore("imap")
        store.connect(greenmail.host, greenmail.getMappedPort(IMAP_PORT), address, "any-password")
        return try {
            val inbox = store.getFolder("INBOX")
            inbox.open(Folder.READ_ONLY)
            // Copy the parsed message out before the folder closes — a lazy MimeMessage
            // reads its parts from the connection.
            inbox.messages.map { MimeMessage(it as MimeMessage) }
        } finally {
            store.close()
        }
    }

    /**
     * The send is asynchronous: synchronise on the box, never on a clock (up to [AWAIT]).
     *
     * #247: the IMAP read itself counts as "not yet" when the container drops it. Under a
     * loaded gate GreenMail has answered a poll with `* BYE … Connection dropped by server`
     * (lane 141's finding: this helper opens a fresh connection per poll), and that
     * exception escaping the loop turned a slow delivery into a suite red. A dropped or
     * refused poll now costs one [POLL_MS] cycle exactly like an empty box, bounded by the
     * same [AWAIT]; if the wait exhausts, the LAST IMAP error rides the failure message so
     * a red names the transport instead of the assertion.
     */
    private fun awaitMessages(
        address: String,
        expected: Int,
        filter: (MimeMessage) -> Boolean = { true },
    ): List<MimeMessage> {
        val deadline = System.nanoTime() + AWAIT.toNanos()
        var found: List<MimeMessage> = emptyList()
        var lastReadError: Exception? = null
        while (System.nanoTime() < deadline) {
            try {
                found = messages(address).filter(filter)
            } catch (e: MessagingException) {
                lastReadError = e
            } catch (e: IOException) {
                lastReadError = e
            }
            if (found.size >= expected) return found
            Thread.sleep(POLL_MS)
        }
        throw AssertionError(
            "expected $expected message(s) in $address's box within $AWAIT, found ${found.size}" +
                (lastReadError?.let { "; last IMAP read error: $it" } ?: ""),
        )
    }

    /** A negative needs a settled box: wait a full poll interval past the last claim, then read. */
    private fun settle() = Thread.sleep(SETTLE_MS)

    private fun textPart(message: Message): String = part(message, "text/plain")

    private fun htmlPart(message: Message): String = part(message, "text/html")

    private fun part(
        message: Message,
        mime: String,
    ): String {
        val multipart = message.content as Multipart

        fun walk(mp: Multipart): String? {
            for (i in 0 until mp.count) {
                val body = mp.getBodyPart(i)
                if (body.isMimeType(mime)) return body.content.toString()
                (body.content as? Multipart)?.let { nested -> walk(nested)?.let { return it } }
            }
            return null
        }
        return checkNotNull(walk(multipart)) { "no $mime part in '${message.subject}'" }
    }

    // ------------------------------------------------------------------ the database

    private fun awaitClaimStatuses(
        email: String,
        expected: Map<String, String>,
    ) {
        val deadline = System.nanoTime() + AWAIT.toNanos()
        var observed: Map<String, String> = emptyMap()
        while (System.nanoTime() < deadline) {
            observed =
                sqlRows(
                    // A failed row reports its recorded transport error, not just "failed" —
                    // #121: the next under-load sighting names the SMTP error instead of
                    // leaving it in the row for someone to query by hand.
                    "SELECT m.kind, CASE WHEN m.sent_at IS NOT NULL THEN 'sent' " +
                        "WHEN m.error IS NOT NULL THEN 'failed: ' || m.error ELSE 'pending' END " +
                        "FROM mail_sends m JOIN users u ON u.id = m.user_id WHERE u.email = '$email'",
                )
            if (observed == expected) return
            Thread.sleep(POLL_MS)
        }
        observed shouldBe expected
    }

    private fun sqlRows(query: String): Map<String, String> =
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(query).use { rs ->
                    generateSequence { if (rs.next()) rs.getString(1) to rs.getString(2) else null }.toMap()
                }
            }
        }

    private fun sql(query: String): String =
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(query).use { rs ->
                    rs.next()
                    rs.getString(1).orEmpty()
                }
            }
        }

    private fun auditRows(
        event: String,
        email: String,
    ): Int =
        sql(
            "SELECT COUNT(*) FROM audit_log a JOIN users u ON u.id = a.user_id WHERE a.event = '$event' AND u.email = '$email'",
        ).toInt()

    private fun <T> capturingLogs(block: () -> T): Pair<T, List<String>> {
        val logger = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as ch.qos.logback.classic.Logger
        // A snapshot (#484): the booted application's threads log while the capture is attached.
        val appender = SnapshotListAppender()
        logger.addAppender(appender)
        return try {
            val result = block()
            // The pool task logs after the response; give it the same window the box gets.
            awaitClaimStatuses(CREATED_EMAIL, mapOf("welcome" to "sent", "new_user" to "sent"))
            result to appender.messages()
        } finally {
            logger.detachAppender(appender)
        }
    }

    companion object {
        private const val SECRET_BYTES = 32
        private const val SMTP_PORT = 3025
        private const val IMAP_PORT = 3143

        /** Falsification plant only — never committed. */
        private const val KEYCLOAK_PORT = 8080
        private const val MAX_HOPS = 10
        private const val POLL_MS = 250L
        private const val SETTLE_MS = 2_000L
        private val AWAIT: Duration = Duration.ofSeconds(30)
        private val REQUEST_TIMEOUT: Duration = Duration.ofMinutes(2)
        private val CONNECT_TIMEOUT: Duration = Duration.ofSeconds(20)
        private const val BASE32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

        private const val ADMIN_EMAIL = "mail-admin@datapipelines.test"
        private const val CREATED_EMAIL = "mail-created@datapipelines.test"
        private const val CLAIMED_EMAIL = "mail-claimed@datapipelines.test"
        private const val ENROLL_PATH = "/auth/mfa/enroll"
        private const val RECOVERY_ADMIN_EMAIL = "mail-recovery-admin@datapipelines.test"
        private const val ROBIN_EMAIL = "robin@datapipelines.test"
        private const val DANA_EMAIL = "dana@datapipelines.test"
        private const val CAROL_EMAIL = "carol@datapipelines.test"
        private const val OPS_EMAIL = "ops@datapipelines.test"
        private const val SEC_EMAIL = "sec@datapipelines.test"
        private const val REPLY_TO = "help@datapipelines.test"
        private const val STREAM = "outbound"

        private val CSRF_FIELD = Regex("""name="_csrf" value="([^"]+)"""")

        // A whole token only (#616): unanchored, a v4 UUID's digit-only segments ("-2345-4678-9234-")
        // matched it one id in 668, and the create page renders the new user's id.
        private val ONE_TIME_PASSWORD = Regex("""(?<![0-9A-Za-z-])([A-Z2-9]{4}-[A-Z2-9]{4}-[A-Z2-9]{4})(?![0-9A-Za-z-])""")

        /**
         * #317 — every identity the suite authenticates with or delivers to, provisioned at
         * container start instead of GreenMail's auth-disabled auto-create (see [greenmail]
         * for the race this removes). `greenmail.users.login=email` makes each mailbox's
         * LOGIN the full address, the exact string the IMAP reads present; the passwords are
         * placeholders — auth stays disabled, so any credential is accepted.
         */
        private const val GREENMAIL_ADDITIONAL_OPTS =
            "-Dgreenmail.users.login=email " +
                "-Dgreenmail.users=dp:dp-any" +
                ",mail-created:" + CREATED_EMAIL +
                ",mail-claimed:" + CLAIMED_EMAIL +
                ",carol:" + CAROL_EMAIL +
                ",ops:" + OPS_EMAIL +
                ",sec:" + SEC_EMAIL

        private val JWT_SECRET = E2eSession.newSecret()
        private val random = SecureRandom()

        /** Generated per run — no literal secret in any test fixture (HIGH-2). */
        private val ADMIN_PASSWORD = "e2e-mail-" + (1..24).map { BASE32[random.nextInt(BASE32.length)] }.joinToString("")

        /**
         * The suite's STABLE ORIGIN (#334, second round): [StableOriginForwarder] binds a
         * loopback port at class-load and owns it — in the kernel — until [tearDown] closes
         * it in @AfterAll. Nothing is ever released, so there is no window for a contender
         * to win: the first #334 delivery released inside the `server.port` supplier (the
         * last read before the bind) and an independent witness owned the port immediately
         * after that release — a smaller gap, not a closed one. The origin this listener
         * serves is the origin every assertion names: `datapipelines.auth.base-url` is
         * absolute and configured, so the redirect URI must exist before the context starts,
         * and the callback stays a real end-to-end round trip — the driver connects to the
         * origin listener, whose bytes are forwarded over real TCP to the application's own
         * kernel-allocated loopback port (`server.port=0`, aimed with [forwardTo] once
         * startup reports it).
         */
        private val origin = StableOriginForwarder.open()

        private val postgres get() = SharedE2e.postgres

        private val redis get() = SharedE2e.redis

        /**
         * GreenMail (2.1.13, verified on Docker Hub 2026-09-14): SMTP on 3025, IMAP on 3143,
         * `greenmail.auth.disabled` in the image's default GREENMAIL_OPTS — any credentials.
         * STARTTLS is OFF in this context (the development posture allows it; the hardened
         * refusal is `ConfigValidatorMailTest`'s).
         *
         * Every address the suite touches is PROVISIONED at container start
         * (`GREENMAIL_ADDITIONAL_OPTS` — the image appends it after its own defaults, so the
         * default opts are never duplicated or drifted): the app's SMTP credentials `dp` plus
         * each mailbox, with `greenmail.users.login=email` so the login IS the address the
         * IMAP reads present. #317: with auth disabled, GreenMail's `UserManager.test`
         * AUTO-CREATES an unknown login on first AUTH — a check-then-act with no lock, so two
         * concurrent FIRST-time AUTHs for the same login race, the loser dies on
         * "Mailbox already exists" (`HierarchicalFolder.createChild`) — and `SmtpHandler`
         * closes that connection with NO reply to AUTH. angus-mail then reports any AUTH that
         * did not end in 235 — including a connection closed mid-handshake — as
         * `AuthenticationFailedException`, which Spring wraps as the constant
         * `MailAuthenticationException: Authentication failed`: the CI red here (the SECOND
         * send of a test refused while the FIRST succeeded, fresh container every CI job)
         * was the container racing its own first-auth auto-creates, never a credentials
         * check. Provisioned, every AUTH/delivery/read finds its user and the auto-create
         * path — the whole defect class — is unreachable. (The same auto-create raced the
         * IMAP reads under the #247 family; that side already treats a dropped poll as
         * "not yet".)
         */
        @JvmStatic
        val greenmail: GenericContainer<*> =
            GenericContainer("greenmail/standalone:2.1.13")
                .withExposedPorts(SMTP_PORT, IMAP_PORT)
                .withEnv("GREENMAIL_ADDITIONAL_OPTS", GREENMAIL_ADDITIONAL_OPTS)
                .withReuse(true)
                .waitingFor(Wait.forListeningPorts(SMTP_PORT, IMAP_PORT).withStartupTimeout(Duration.ofMinutes(2)))

        /** The auth module's Keycloak harness, with a separate identity for each social sign-in case. */
        @JvmStatic
        val keycloak: GenericContainer<*> =
            GenericContainer("quay.io/keycloak/keycloak:26.0")
                .withExposedPorts(KEYCLOAK_PORT)
                .withCopyFileToContainer(
                    MountableFile.forClasspathResource("keycloak/realm-mail.json"),
                    "/opt/keycloak/data/import/realm-mail.json",
                ).withCommand("start-dev", "--import-realm")
                .withReuse(true)
                .waitingFor(
                    Wait
                        .forHttp("/realms/mail/.well-known/openid-configuration")
                        .forPort(KEYCLOAK_PORT)
                        .forStatusCode(200)
                        .withStartupTimeout(Duration.ofMinutes(20)),
                )

        init {
            greenmail.start()
            keycloak.start()
            // One instance per class puts @BeforeAll after the context, and creating people needs the shared-login
            // directory READY at boot: clear earlier suites' people here, before the context starts (#1337).
            E2eClean.beforeContext()
        }

        private val seeded = AtomicBoolean(false)

        /** The admin, seeded from inside a test (Flyway has migrated by then) with no forced change. */
        private fun seedAdmin() {
            if (!seeded.compareAndSet(false, true)) return
            DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
                connection.createStatement().use { statement ->
                    statement.execute(
                        SharedE2e.withHumanDirectory(
                            "INSERT INTO users (email, display_name, provider, provider_subject, is_active, is_admin, password_hash) " +
                                "VALUES ('$ADMIN_EMAIL', 'Mail Admin', 'local', '$ADMIN_EMAIL', TRUE, TRUE, " +
                                "'${E2eAuth.argon2Hash(ADMIN_PASSWORD)}')",
                        ),
                    )
                }
            }
        }

        private fun randomSecret(): String = Base64.getEncoder().encodeToString(ByteArray(SECRET_BYTES).also { random.nextBytes(it) })

        @DynamicPropertySource
        @JvmStatic
        fun properties(registry: DynamicPropertyRegistry) {
            // The app binds its OWN kernel-allocated loopback port — allocation is atomic,
            // there is nothing to race and nothing changes hands (#334, second round).
            registry.add("server.port") { 0 }
            registry.add("server.address") { "127.0.0.1" }
            registry.add("management.server.port") { "0" }
            registry.add("management.server.address") { "127.0.0.1" }

            registry.add("spring.datasource.url") { postgres.jdbcUrl }
            registry.add("spring.datasource.username") { postgres.username }
            registry.add("spring.datasource.password") { postgres.password }

            registry.add("datapipelines.redis.password") { "" }
            registry.add("datapipelines.redis.host") { redis.host }
            registry.add("datapipelines.redis.port") { SharedE2e.redisPort }

            registry.add("datapipelines.jwt.secret") { JWT_SECRET }
            registry.add("datapipelines.db.encryption-key") { randomSecret() }

            registry.add("datapipelines.auth.base-url") { "http://localhost:${origin.originPort}" }
            registry.add("datapipelines.auth.local.enabled") { true }
            registry.add("datapipelines.auth.rate-limit.login-per-minute") { 100 }
            registry.add("datapipelines.auth.oauth.mfa-per-account") { 1000 }
            registry.add("datapipelines.auth.oidc.providers[0].name") { "mail-keycloak" }
            registry.add("datapipelines.auth.oidc.providers[0].client-id") { "dp-client" }
            registry.add("datapipelines.auth.oidc.providers[0].client-secret") { "dp-secret" }
            registry.add("datapipelines.auth.oidc.providers[0].issuer-uri") {
                "http://${keycloak.host}:${keycloak.getMappedPort(KEYCLOAK_PORT)}/realms/mail"
            }
            registry.add("datapipelines.auth.oidc.providers[0].display-name") { "Company SSO" }

            // The feature under test (configuration.md §3.27): mail is ON because host + from are set.
            registry.add("datapipelines.mail.host") { greenmail.host }
            registry.add("datapipelines.mail.port") { greenmail.getMappedPort(SMTP_PORT) }
            registry.add("datapipelines.mail.username") { "dp" }
            registry.add("datapipelines.mail.password") { "dp-any" }
            registry.add("datapipelines.mail.starttls") { false }
            registry.add("datapipelines.mail.from") { "Data Pipelines <noreply@datapipelines.test>" }
            registry.add("datapipelines.mail.reply-to") { REPLY_TO }
            registry.add("datapipelines.mail.ops-to") { "$OPS_EMAIL, $SEC_EMAIL" }
            registry.add("datapipelines.mail.message-stream") { STREAM }
        }

        @JvmStatic
        @AfterAll
        fun tearDown() {
            // The origin's listener is closed on success and failure alike.
            origin.close()
        }
    }
}
