package co.datapipelines.web.ui

import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.ClientAddressResolver
import co.datapipelines.auth.LocalAuthService
import co.datapipelines.auth.LoginMethod
import co.datapipelines.auth.MfaChallengePurpose
import co.datapipelines.auth.MfaService
import co.datapipelines.auth.MfaTokens
import co.datapipelines.auth.OidcSuccessHandler
import co.datapipelines.auth.User
import co.datapipelines.auth.UserService
import co.datapipelines.auth.oauth.AttemptCookie
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.time.Instant
import java.util.UUID
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post as mvcPost

/**
 * [LocalLoginController] — the form half of the login ceremony (#1237: verified primary login
 * clears any stale `dp_session`, starts a bound MFA pre-session `dp_mfa_tx`, and redirects into
 * `/auth/mfa/{password,enroll,challenge}`).
 */
class LocalLoginControllerTest {
    private val localAuthService = mockk<LocalAuthService>()
    private val clientAddressResolver = mockk<ClientAddressResolver>()
    private val mfaService =
        mockk<MfaService> {
            every { primaryOnlyLogin(any(), any(), any(), any(), any(), any()) } returns null
        }
    private val controller =
        LocalLoginController(
            localAuthService,
            AuthProperties(local = AuthProperties.Local(enabled = true)),
            clientAddressResolver,
            mfaService,
        )

    private val userId = UUID.randomUUID()

    private fun user() =
        User(
            id = userId,
            email = "local@x.test",
            displayName = "Local",
            provider = UserService.LOCAL_PROVIDER,
            providerSubject = "local@x.test",
            isActive = true,
            isAdmin = false,
            createdAt = Instant.EPOCH,
            updatedAt = Instant.EPOCH,
        )

    private fun post(
        email: String,
        password: String,
    ): Pair<MockHttpServletRequest, MockHttpServletResponse> {
        val request = MockHttpServletRequest("POST", "/login")
        request.addParameter("email", email)
        request.addParameter("password", password)
        return request to MockHttpServletResponse()
    }

    private fun stubAuthenticate(result: LocalAuthService.LocalLoginResult) {
        every { clientAddressResolver.clientAddressOf(any()) } returns "127.0.0.1"
        every {
            localAuthService.authenticate(any(), any(), any(), any())
        } returns result
    }

    @Test
    fun `a correct password starts a bound MFA pre-session and clears stale dp_session`() {
        val user = user()
        stubAuthenticate(LocalAuthService.LocalLoginResult.Success(user))
        every {
            mfaService.beginPrimaryLogin(user, LoginMethod.PWD, UserService.LOCAL_PROVIDER)
        } returns MfaService.PreSessionStarted("mfa-tx-1", MfaChallengePurpose.LOGIN_CHALLENGE, MfaService.CHALLENGE_PATH)

        val (request, response) = post("local@x.test", "correct horse")
        val view = controller.login("local@x.test", "correct horse", request, response)

        view shouldBe "redirect:${MfaService.CHALLENGE_PATH}"
        response.getCookie(OidcSuccessHandler.SESSION_COOKIE).shouldNotBeNull().maxAge shouldBe 0
        val tx = response.getCookie(MfaTokens.TRANSACTION_COOKIE).shouldNotBeNull()
        tx.value shouldBe "mfa-tx-1"
        tx.path shouldBe MfaTokens.TRANSACTION_COOKIE_PATH
        tx.isHttpOnly shouldBe true
    }

    @Test
    fun `the browser's waiting application request is handed to the sign-in with and without a code (#1239 round 3)`() {
        val user = user()
        stubAuthenticate(LocalAuthService.LocalLoginResult.Success(user))
        every { mfaService.beginPrimaryLogin(any(), any(), any(), any(), any(), any()) } returns
            MfaService.PreSessionStarted("mfa-tx-1", MfaChallengePurpose.LOGIN_CHALLENGE, MfaService.CHALLENGE_PATH)
        val locator = "b".repeat(LOCATOR_LENGTH)
        val (request, response) = post("local@x.test", "correct horse")
        request.setCookies(Cookie(AttemptCookie.NAME, locator))

        controller.login("local@x.test", "correct horse", request, response)

        verify(exactly = 1) { mfaService.primaryOnlyLogin(user, LoginMethod.PWD, UserService.LOCAL_PROVIDER, null, null, locator) }
        verify(exactly = 1) { mfaService.beginPrimaryLogin(user, LoginMethod.PWD, UserService.LOCAL_PROVIDER, null, null, locator) }
    }

    @Test
    fun `unknown email, oidc-only and wrong password are one answer`() {
        stubAuthenticate(LocalAuthService.LocalLoginResult.BadCredentials)

        val (request, response) = post("who@x.test", "whatever")
        controller.login("who@x.test", "whatever", request, response) shouldBe "redirect:/login?error=credentials"

        response.cookies.size shouldBe 0
    }

    @Test
    fun `a locked account says locked - even with the correct password`() {
        stubAuthenticate(LocalAuthService.LocalLoginResult.Locked)

        val (request, response) = post("local@x.test", "correct horse")
        controller.login("local@x.test", "correct horse", request, response) shouldBe "redirect:/login?error=locked"
    }

    @Test
    fun `a deactivated account says inactive`() {
        stubAuthenticate(LocalAuthService.LocalLoginResult.Inactive(user()))

        val (request, response) = post("local@x.test", "correct horse")
        controller.login("local@x.test", "correct horse", request, response) shouldBe "redirect:/login?error=inactive"
    }

    @Test
    fun `a deployment without local accounts is a 404, not a login error`() {
        val disabled =
            LocalLoginController(
                localAuthService,
                AuthProperties(),
                clientAddressResolver,
                mfaService,
            )
        val (request, response) = post("local@x.test", "pw")

        val error =
            io.kotest.assertions.throwables.shouldThrow<org.springframework.web.server.ResponseStatusException> {
                disabled.login("local@x.test", "pw", request, response)
            }
        error.statusCode shouldBe org.springframework.http.HttpStatus.NOT_FOUND
    }

    @Test
    fun `the controller passes the submission through - normalization is the service's boundary`() {
        val user = user()
        stubAuthenticate(LocalAuthService.LocalLoginResult.Success(user))
        every {
            mfaService.beginPrimaryLogin(user, LoginMethod.PWD, UserService.LOCAL_PROVIDER)
        } returns MfaService.PreSessionStarted("tx-norm", MfaChallengePurpose.LOGIN_ENROLL, MfaService.ENROLL_PATH)

        val (request, response) = post("  LOCAL@X.TEST ", "pw")
        controller.login("  LOCAL@X.TEST ", "pw", request, response) shouldBe "redirect:${MfaService.ENROLL_PATH}"

        verify { localAuthService.authenticate("  LOCAL@X.TEST ", "pw", any(), any()) }
        response.getCookie(MfaTokens.TRANSACTION_COOKIE).shouldNotBeNull().value shouldBe "tx-norm"
    }

    @Test
    fun `a login post with no email field is the same 302 a wrong password gets, and logs no ERROR`() {
        val mvc =
            MockMvcBuilders
                .standaloneSetup(controller)
                .setControllerAdvice(UiExceptionHandler())
                .build()

        val uiLog = org.slf4j.LoggerFactory.getLogger(UiExceptionHandler::class.java) as ch.qos.logback.classic.Logger
        val loginLog = org.slf4j.LoggerFactory.getLogger(LocalLoginController::class.java) as ch.qos.logback.classic.Logger
        // raw-list-appender: synchronous — standalone MockMvc dispatches on the test thread
        val appender = ListAppender<ILoggingEvent>()
        appender.start()
        uiLog.addAppender(appender)
        loginLog.addAppender(appender)
        try {
            mvc
                .perform(mvcPost("/login").param("username", "x").param("password", "y"))
                .andExpect(status().isFound)
                .andExpect(redirectedUrl("/login?error=credentials"))

            appender.list.map { it.level.toString() } shouldNotContain "ERROR"
            appender.list.none { it.throwableProxy != null } shouldBe true
        } finally {
            uiLog.detachAppender(appender)
            loginLog.detachAppender(appender)
        }
    }

    @Test
    fun `a native verification fault propagates and answers 503, never the credentials redirect`() {
        every { clientAddressResolver.clientAddressOf(any()) } returns "127.0.0.1"
        every { localAuthService.authenticate(any(), any(), any(), any()) } throws
            co.datapipelines.auth.SecretVerificationUnavailableException(-22, null)

        val (request, response) = post("local@x.test", "correct horse")
        io.kotest.assertions.throwables.shouldThrow<co.datapipelines.auth.SecretVerificationUnavailableException> {
            controller.login("local@x.test", "correct horse", request, response)
        }
        response.cookies.size shouldBe 0

        val mvc =
            MockMvcBuilders
                .standaloneSetup(controller)
                .setControllerAdvice(UiExceptionHandler())
                .build()
        val answer =
            mvc
                .perform(mvcPost("/login").param("email", "local@x.test").param("password", "correct horse"))
                .andExpect(status().isServiceUnavailable)
                .andReturn()
                .response
        answer.getHeader("Location") shouldBe null
        answer.redirectedUrl shouldBe null
    }

    @Test
    fun `a wrong password over the same wire is that identical 302`() {
        stubAuthenticate(LocalAuthService.LocalLoginResult.BadCredentials)
        val mvc =
            MockMvcBuilders
                .standaloneSetup(controller)
                .setControllerAdvice(UiExceptionHandler())
                .build()

        mvc
            .perform(mvcPost("/login").param("email", "who@x.test").param("password", "nope"))
            .andExpect(status().isFound)
            .andExpect(redirectedUrl("/login?error=credentials"))
    }

    private companion object {
        const val LOCATOR_LENGTH = 43
    }
}
