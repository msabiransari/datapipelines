package co.datapipelines.integration

import io.kotest.assertions.withClue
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
        val browser = OauthLiveBrowser(live.port, database)
        val email = email()

        val asked = browser.absorb(app.authorize())
        asked.statusCode shouldBe FOUND
        asked.header("Location") shouldBe "/login"
        browser.cookies shouldContainKey ATTEMPT

        browser.finish(email, primary(way, browser, email)).location shouldBe OauthLiveClient.AUTHORIZE
        val returned = OauthLiveClient.returned(destination(browser.absorb(app.resume(browser.cookies))))
        returned["state"] shouldBe OauthLiveClient.STATE
        returned["iss"] shouldBe OauthLiveApp.BASE_URL
        browser.cookies shouldNotContainKey ATTEMPT

        val token = app.redeem(returned["code"].shouldNotBeNull())
        token.statusCode shouldBe OK
        val claims = OauthLiveClient.claims(token.jsonPath().getString("access_token"))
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
        val browser = OauthLiveBrowser(live.port, database)
        val email = email()
        installation.admit(installation.person(email, PASSWORD, mustChange = true))
        browser.absorb(app.authorize())

        val primary = browser.login(email, PASSWORD)
        primary.header("Location") shouldBe "/auth/mfa/password"
        browser.finish(email, primary, PASSWORD to NEW_PASSWORD).location shouldBe OauthLiveClient.AUTHORIZE

        val returned = OauthLiveClient.returned(destination(app.resume(browser.cookies)))
        app.redeem(returned["code"].shouldNotBeNull()).statusCode shouldBe OK
    }

    @ParameterizedTest
    @EnumSource(SignIn::class)
    fun `another browser that signs in cannot continue the request, even holding its locator`(way: SignIn) {
        val app = client()
        val starter = OauthLiveBrowser(live.port, database)
        starter.absorb(app.authorize())
        val other = OauthLiveBrowser(live.port, database)
        val email = email()

        // The other browser signs in on its own: nothing was waiting for its login.
        other.finish(email, primary(way, other, email)).location shouldBe "/dashboard"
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
        val late = OauthLiveBrowser(live.port, database)
        val email = email()
        late.absorb(app.authorize())
        val primary = primary(way, late, email)
        installation.expireAttempt(late.cookies.getValue(ATTEMPT)) shouldBe 1
        late.finish(email, primary).location shouldBe "/dashboard"
        app.resume(late.cookies).header("Location") shouldBe "/dashboard"

        val later = OauthLiveBrowser(live.port, database)
        val second = email()
        later.absorb(app.authorize())
        later.finish(second, primary(way, later, second)).location shouldBe OauthLiveClient.AUTHORIZE
        installation.expireAttempt(later.cookies.getValue(ATTEMPT)) shouldBe 1
        app.resume(later.cookies).header("Location") shouldBe "/dashboard"
        codes(email) + codes(second) shouldBe 0
    }

    @Test
    fun `a signed-in browser is answered at once, and not after it signed out`() {
        val app = client()
        val browser = OauthLiveBrowser(live.port, database)
        val email = email()
        browser.finish(email, primary(SignIn.PASSWORD, browser, email)).location shouldBe "/dashboard"

        val answered = app.authorize(browser.cookies)
        answered.statusCode shouldBe FOUND
        OauthLiveClient.returned(answered.header("Location")) shouldContainKey "code"

        val kept = browser.cookies.toMap()
        browser.signOut().statusCode shouldBe FOUND
        val refused = app.authorize(kept)
        refused.header("Location") shouldBe "/login"
        codes(email) shouldBe 1
    }

    /** Only the exact protocol forms are free of the page's token, and they gain nothing from the session that comes along. */
    @Test
    fun `beside the protocol forms a posted form needs the page's token, and a session cookie opens no protocol form`() {
        val browser = OauthLiveBrowser(live.port, database)
        val email = email()
        browser.finish(email, primary(SignIn.PASSWORD, browser, email)).location shouldBe "/dashboard"

        listOf(TOKEN, REVOKE).forEach { form ->
            withClue(form) {
                val answer = post(form, browser.cookies)
                answer.statusCode shouldBe BAD_REQUEST
                answer.jsonPath().getString("error") shouldBe "invalid_request"
            }
        }
        listOf("$TOKEN/", "$REVOKE/", "/logout").forEach { neighbour ->
            withClue(neighbour) { post(neighbour, browser.cookies).statusCode shouldBe FORBIDDEN }
        }
        // The refused sign-out ended nothing; the same browser's own form ends the session.
        OauthLiveClient.returned(client().authorize(browser.cookies).header("Location")) shouldContainKey "code"
        browser.signOut().statusCode shouldBe FOUND
        client().authorize(browser.cookies).header("Location") shouldBe "/login"
    }

    // ------------------------------------------------------------------ the browser

    /** A form posted with the browser's cookies and without the page's token, from no page this application served. */
    private fun post(
        path: String,
        cookies: Map<String, String>,
    ): Response =
        given()
            .port(live.port)
            .cookies(cookies)
            .contentType(ContentType.URLENC)
            .formParam("grant_type", "authorization_code")
            .redirects()
            .follow(false)
            .post(path)

    private fun client() = OauthLiveClient(installation.browser, live.port)

    private fun email() = "resume-${UUID.randomUUID().toString().take(EMAIL_CHARS)}@example.test"

    /** The first factor of [email] in [browser]; the person exists and is admitted before the second one. */
    private fun primary(
        way: SignIn,
        browser: OauthLiveBrowser,
        email: String,
    ): Response =
        when (way) {
            SignIn.PASSWORD -> {
                installation.admit(installation.person(email, PASSWORD))
                browser.login(email, PASSWORD)
            }

            SignIn.PROVIDER -> {
                val identity = OidcSignInStubIdp.Identity("sub-$email", email, PROVIDER_CLIENT)
                val started = idp.start(live.port, PROVIDER, PROVIDER, identity)
                browser.cookies.putAll(started.cookies)
                val returning = OidcSignInStubIdp.Started(started.port, started.registrationId, browser.cookies, started.state)
                browser.absorb(idp.callback(returning)).also { installation.admit(installation.userId(email)) }
            }
        }.also { it.header("Location") shouldBeIn listOf("/auth/mfa/enroll", "/auth/mfa/challenge") }

    /** Where the resumed answer sends the browser: a page of the application, because the sign-in form may not redirect away. */
    private fun destination(answer: Response): String {
        answer.statusCode shouldBe OK
        answer.header("Cache-Control") shouldContain "no-store"
        val refresh = requireNotNull(REFRESH.find(answer.asString())) { "the answer names no destination" }
        return HtmlUtils.htmlUnescape(refresh.groupValues[1])
    }

    private fun codes(email: String): Int = installation.count("oauth_codes", "member_id = '${installation.userId(email)}'")

    private companion object {
        const val PROVIDER = "resume"
        const val PROVIDER_CLIENT = "resume-client"
        const val ATTEMPT = "__Host-dp_oauth_attempt"
        const val PASSWORD = "Resume-Test-Passphrase-1"
        const val NEW_PASSWORD = "Resume-Test-Passphrase-2"
        const val OK = 200
        const val FOUND = 302
        const val BAD_REQUEST = 400
        const val FORBIDDEN = 403
        const val TOKEN = "/oauth2/token"
        const val REVOKE = "/oauth2/revoke"
        const val EMAIL_CHARS = 12
        val REFRESH = Regex("""content="0;url=([^"]+)"""")
    }
}
