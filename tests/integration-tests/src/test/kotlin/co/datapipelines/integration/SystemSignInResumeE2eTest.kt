package co.datapipelines.integration

import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.matchers.collections.shouldBeIn
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.maps.shouldNotContainKey
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.restassured.response.Response
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.web.util.HtmlUtils
import java.util.Base64
import java.util.UUID

/**
 * The browser authorization of the running application (#1239 §A.1): an authorization request without a session waits while
 * the person signs in with a password or a provider and with their second factor, and continues once, in the browser that
 * started it. Everything is the packaged application over HTTP; only the parts later lanes deliver are scripted.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SystemSignInResumeE2eTest {
    /** The two ways into the management login that an authorization request can wait for. */
    enum class SignIn { PASSWORD, PROVIDER }

    /** One browser: the cookies it holds. */
    private class Browser(
        val cookies: MutableMap<String, String> = mutableMapOf(),
    ) {
        fun absorb(response: Response): Response =
            response.also { answer ->
                answer.detailedCookies().asList().forEach {
                    if (it.value.isNullOrEmpty()) cookies.remove(it.name) else cookies[it.name] = it.value
                }
            }
    }

    private val database by lazy { SharedE2e.scratchDatabase("oauth_sign_in_resume_1239") }
    private val harness by lazy { BusinessMetadataContractHarness(database) }
    private val script = OauthLiveScript()
    private val idp = OidcSignInStubIdp()
    private lateinit var live: LiveRegistryApp
    private lateinit var context: ConfigurableApplicationContext
    private lateinit var installation: OauthLiveInstallation

    @BeforeAll
    fun start() {
        harness.provisionAndMigrate()
        LiveRegistryApp.uninitialize(harness)
        live =
            LiveRegistryApp(
                database,
                RegistryContractReplica.newKeyBase64(),
                listOf(LiveRegistryApp.Provider(PROVIDER, idp.issuer(PROVIDER), PROVIDER_CLIENT)),
                shape =
                    OauthLiveApp.shape(
                        script,
                        mapOf(
                            "datapipelines.auth.oauth.authorize-per-ip" to "1000",
                            "datapipelines.auth.rate-limit.login-per-minute" to "1000",
                        ),
                    ),
            )
        context = live.started()
        installation = OauthLiveInstallation(harness.migrator, script, PROVIDER)
    }

    @AfterAll
    fun stop() {
        if (::context.isInitialized) context.close()
        idp.close()
    }

    @ParameterizedTest
    @EnumSource(SignIn::class)
    fun `an authorization request waits for the sign-in and continues once in the browser that started it`(way: SignIn) {
        val app = client()
        val browser = Browser()
        val email = email()

        val asked = browser.absorb(app.authorize())
        asked.statusCode shouldBe FOUND
        asked.header("Location") shouldBe "/login"
        browser.cookies shouldContainKey ATTEMPT

        finish(browser, email, primary(way, browser, email)).location shouldBe OauthLiveClient.AUTHORIZE
        val returned = OauthLiveClient.returned(destination(browser.absorb(app.resume(browser.cookies))))
        returned["state"] shouldBe OauthLiveClient.STATE
        returned["iss"] shouldBe OauthLiveApp.BASE_URL
        browser.cookies shouldNotContainKey ATTEMPT

        val token = app.redeem(returned["code"].shouldNotBeNull())
        token.statusCode shouldBe OK
        val claims = claims(token.jsonPath().getString("access_token"))
        claims["aud"] shouldBe OauthLiveClient.RESOURCE
        claims["sub"] shouldBe installation.userId(email).toString()
        installation.count("oauth_attempts", "member_id = '${installation.userId(email)}' AND state = 'CONSUMED'") shouldBe 1

        // The attempt is spent: the same browser returning again gets its dashboard, not a second code.
        app.resume(browser.cookies).header("Location") shouldBe "/dashboard"
        codes(email) shouldBe 1
    }

    @Test
    fun `a forced password change keeps the waiting request, and the changed password is what it continues for`() {
        val app = client()
        val browser = Browser()
        val email = email()
        installation.admit(installation.person(email, PASSWORD, mustChange = true))
        browser.absorb(app.authorize())

        val primary = browser.absorb(login(browser, email, PASSWORD))
        primary.header("Location") shouldBe "/auth/mfa/password"
        finish(browser, email, primary, PASSWORD to NEW_PASSWORD).location shouldBe OauthLiveClient.AUTHORIZE

        val returned = OauthLiveClient.returned(destination(app.resume(browser.cookies)))
        app.redeem(returned["code"].shouldNotBeNull()).statusCode shouldBe OK
    }

    @ParameterizedTest
    @EnumSource(SignIn::class)
    fun `another browser that signs in cannot continue the request, even holding its locator`(way: SignIn) {
        val app = client()
        val starter = Browser()
        starter.absorb(app.authorize())
        val other = Browser()
        val email = email()

        // The other browser signs in on its own: nothing was waiting for its login.
        finish(other, email, primary(way, other, email)).location shouldBe "/dashboard"
        other.cookies[ATTEMPT] = starter.cookies.getValue(ATTEMPT)
        app.resume(other.cookies).header("Location") shouldBe "/dashboard"
        // The browser that started it has not signed in, so it cannot continue either.
        app.resume(starter.cookies).header("Location") shouldBe "/dashboard"
        codes(email) shouldBe 0
    }

    @ParameterizedTest
    @EnumSource(SignIn::class)
    fun `a request that ran out of time is not continued, before or after the second factor`(way: SignIn) {
        val app = client()
        val late = Browser()
        val email = email()
        late.absorb(app.authorize())
        val primary = primary(way, late, email)
        installation.expireAttempt(late.cookies.getValue(ATTEMPT)) shouldBe 1
        finish(late, email, primary).location shouldBe "/dashboard"
        app.resume(late.cookies).header("Location") shouldBe "/dashboard"

        val later = Browser()
        val second = email()
        later.absorb(app.authorize())
        finish(later, second, primary(way, later, second)).location shouldBe OauthLiveClient.AUTHORIZE
        installation.expireAttempt(later.cookies.getValue(ATTEMPT)) shouldBe 1
        app.resume(later.cookies).header("Location") shouldBe "/dashboard"
        codes(email) + codes(second) shouldBe 0
    }

    @Test
    fun `a signed-in browser is answered at once, and not after it signed out`() {
        val app = client()
        val browser = Browser()
        val email = email()
        finish(browser, email, primary(SignIn.PASSWORD, browser, email)).location shouldBe "/dashboard"

        val answered = app.authorize(browser.cookies)
        answered.statusCode shouldBe FOUND
        OauthLiveClient.returned(answered.header("Location")) shouldContainKey "code"

        val kept = browser.cookies.toMap()
        signOut(browser).statusCode shouldBe FOUND
        val refused = app.authorize(kept)
        refused.header("Location") shouldBe "/login"
        codes(email) shouldBe 1
    }

    // ------------------------------------------------------------------ the browser

    private fun client() = OauthLiveClient(installation.browser, live.port)

    private fun email() = "resume-${UUID.randomUUID().toString().take(EMAIL_CHARS)}@example.test"

    /** The first factor of [email] in [browser]; the person exists and is admitted before the second one. */
    private fun primary(
        way: SignIn,
        browser: Browser,
        email: String,
    ): Response =
        when (way) {
            SignIn.PASSWORD -> {
                installation.admit(installation.person(email, PASSWORD))
                browser.absorb(login(browser, email, PASSWORD))
            }

            SignIn.PROVIDER -> {
                val identity = OidcSignInStubIdp.Identity("sub-$email", email, PROVIDER_CLIENT)
                val started = idp.start(live.port, PROVIDER, PROVIDER, identity)
                browser.cookies.putAll(started.cookies)
                val returning = OidcSignInStubIdp.Started(started.port, started.registrationId, browser.cookies, started.state)
                browser.absorb(idp.callback(returning)).also { installation.admit(installation.userId(email)) }
            }
        }.also { it.header("Location") shouldBeIn listOf("/auth/mfa/enroll", "/auth/mfa/challenge") }

    private fun login(
        browser: Browser,
        email: String,
        password: String,
    ): Response {
        val page = browser.absorb(given().port(live.port).cookies(browser.cookies).get("/login"))
        val csrf = requireNotNull(CSRF.find(page.asString())) { "the sign-in page has no form token" }.groupValues[1]
        return given()
            .port(live.port)
            .cookies(browser.cookies)
            .contentType(ContentType.URLENC)
            .formParams(mapOf("_csrf" to csrf, "email" to email, "password" to password))
            .redirects()
            .follow(false)
            .post("/login")
    }

    /** The second factor (and a forced password change), ending where the application sends the browser. */
    private fun finish(
        browser: Browser,
        email: String,
        primary: Response,
        change: Pair<String, String>? = null,
    ): E2eMfa.MfaOutcome =
        E2eMfa
            .completePreSessionMfa(
                port = live.port,
                email = email,
                statusCode = primary.statusCode,
                location = primary.header("Location"),
                cookies = browser.cookies,
                jdbcUrl = database.jdbcUrl,
                dbUsername = MetadataLogins.MIGRATOR,
                dbPassword = database.password,
                forcedCurrentPassword = change?.first,
                forcedNewPassword = change?.second,
            ).also { outcome -> browser.cookies.putAll(outcome.cookies.filterValues(String::isNotEmpty)) }

    private fun signOut(browser: Browser): Response =
        given()
            .port(live.port)
            .cookies(browser.cookies)
            .header("Origin", "http://localhost:${live.port}")
            .contentType(ContentType.URLENC)
            .formParam("_csrf", browser.cookies.getValue(E2eSession.CSRF_COOKIE))
            .redirects()
            .follow(false)
            .post("/logout")

    /** Where the resumed answer sends the browser: a page of the application, because the sign-in form may not redirect away. */
    private fun destination(answer: Response): String {
        answer.statusCode shouldBe OK
        answer.header("Cache-Control") shouldContain "no-store"
        val refresh = requireNotNull(REFRESH.find(answer.asString())) { "the answer names no destination" }
        return HtmlUtils.htmlUnescape(refresh.groupValues[1])
    }

    private fun claims(token: String): Map<*, *> =
        ObjectMapper().readValue(Base64.getUrlDecoder().decode(token.split('.')[1]), Map::class.java)

    private fun codes(email: String): Int = installation.count("oauth_codes", "member_id = '${installation.userId(email)}'")

    private companion object {
        const val PROVIDER = "resume"
        const val PROVIDER_CLIENT = "resume-client"
        const val ATTEMPT = "__Host-dp_oauth_attempt"
        const val PASSWORD = "Resume-Test-Passphrase-1"
        const val NEW_PASSWORD = "Resume-Test-Passphrase-2"
        const val OK = 200
        const val FOUND = 302
        const val EMAIL_CHARS = 12
        val CSRF = Regex("""name="_csrf" value="([^"]+)"""")
        val REFRESH = Regex("""content="0;url=([^"]+)"""")
    }
}
