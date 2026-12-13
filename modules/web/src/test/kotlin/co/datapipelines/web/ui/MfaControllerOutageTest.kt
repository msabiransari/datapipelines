package co.datapipelines.web.ui

import co.datapipelines.auth.AuthErrorCodes
import co.datapipelines.auth.AuthErrorWriter
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.ClientAddressResolver
import co.datapipelines.auth.LoginMethod
import co.datapipelines.auth.MfaService
import co.datapipelines.auth.SameOriginGuard
import co.datapipelines.auth.UserRepository
import co.datapipelines.web.authapi.MfaRecoveryController
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.Called
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.http.HttpHeaders
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.transaction.CannotCreateTransactionException
import java.util.UUID

/**
 * Controller-level proof that every MFA route maps both [CannotCreateTransactionException] and
 * [DataAccessResourceFailureException] to HTTP 503 `auth.authorization_unavailable` with
 * `Cache-Control: no-store` and without clearing `dp_mfa_tx` or `dp_session` (#1237 r9 C11).
 */
class MfaControllerOutageTest {
    private val authProperties = AuthProperties()
    private val clientAddressResolver = ClientAddressResolver(emptyList())
    private val sameOriginGuard = SameOriginGuard(authProperties, clientAddressResolver)
    private val uiProperties = UiProperties(theme = "light")
    private val themeResolver = mockk<ThemeResolver> { every { resolve(any()) } returns "light" }
    private val authErrorWriter = AuthErrorWriter(ObjectMapper())
    private val memberId = UUID.randomUUID()

    @AfterEach
    fun clearSecurityContext() {
        SecurityContextHolder.clearContext()
    }

    @Test
    fun `every MFA UI and recovery route returns 503 auth authorization_unavailable on transaction and data-access failures`() {
        listOf(
            "CannotCreateTransactionException" to CannotCreateTransactionException("pool exhausted"),
            "DataAccessResourceFailureException" to DataAccessResourceFailureException("primary unreachable"),
        ).forEach { (label, failure) ->
            val mfaService = failingMfaService(failure)
            val uiController =
                MfaUiController(
                    mfaService,
                    sameOriginGuard,
                    authProperties,
                    clientAddressResolver,
                    themeResolver,
                    uiProperties,
                    authErrorWriter,
                )
            val recoveryController = MfaRecoveryController(mfaService, sameOriginGuard, authErrorWriter)
            val mvc = MockMvcBuilders.standaloneSetup(uiController, recoveryController).build()

            authenticateSession()
            allMfaRequests().forEach { (routeName, builderFactory) ->
                assertUnavailableJson(mvc, "$label / $routeName (json)", builderFactory().header(HttpHeaders.ACCEPT, "application/json"))
                assertUnavailableJson(
                    mvc,
                    "$label / $routeName (htmx)",
                    builderFactory().header(HttpHeaders.ACCEPT, "text/html").header("HX-Request", "true"),
                )
            }

            // Browser HTML request on UI route renders the 503 status-error view without clearing cookies.
            val htmlResult =
                mvc
                    .perform(
                        get("/auth/mfa/enroll")
                            .header(HttpHeaders.ACCEPT, "text/html")
                            .cookie(Cookie("dp_mfa_tx", "tx-value"), Cookie("dp_session", "sess-value")),
                    ).andReturn()
            withClue("$label / browser HTML GET /auth/mfa/enroll") {
                htmlResult.response.status shouldBe 503
                htmlResult.modelAndView?.viewName shouldBe "mfa/status-error"
                htmlResult.response.getHeader(HttpHeaders.CACHE_CONTROL) shouldContain "no-store"
                htmlResult.response.getHeaders(HttpHeaders.SET_COOKIE).isEmpty() shouldBe true
            }
        }
    }

    @Test
    fun `signed-in replacement pages render storage failures without reading the users table`() {
        val users =
            mockk<UserRepository> {
                every { findById(any()) } throws DataAccessResourceFailureException("theme lookup unavailable")
            }
        val resolver = ThemeResolver(users, uiProperties)
        authenticateSession()
        listOf(
            CannotCreateTransactionException("pool exhausted"),
            DataAccessResourceFailureException("primary unreachable"),
        ).forEach { failure ->
            val mfaService = failingMfaService(failure)
            val controller =
                MfaUiController(mfaService, sameOriginGuard, authProperties, clientAddressResolver, resolver, uiProperties, authErrorWriter)
            val mvc = MockMvcBuilders.standaloneSetup(controller).build()
            val requests = allMfaRequests().filter { (route, _) -> route.contains("/auth/mfa/replace") }
            requests.size shouldBe 4
            requests.forEach { (route, request) ->
                val result =
                    mvc
                        .perform(
                            request()
                                .header(HttpHeaders.ACCEPT, "text/html")
                                .cookie(Cookie("dp_mfa_tx", "tx-value"), Cookie("dp_session", "sess-value")),
                        ).andReturn()
                withClue("${failure.javaClass.simpleName} / $route") {
                    result.response.status shouldBe 503
                    result.modelAndView?.viewName shouldBe "mfa/status-error"
                    result.modelAndView?.model?.get("activeTheme") shouldBe "light"
                    result.response.getHeader(HttpHeaders.CACHE_CONTROL) shouldContain "no-store"
                    result.response.getHeaders(HttpHeaders.SET_COOKIE).isEmpty() shouldBe true
                }
            }
        }
        verify { users wasNot Called }
    }

    private fun assertUnavailableJson(
        mvc: MockMvc,
        clue: String,
        builder: MockHttpServletRequestBuilder,
    ) {
        val result =
            mvc
                .perform(
                    builder
                        .cookie(Cookie("dp_mfa_tx", "tx-value"), Cookie("dp_session", "sess-value")),
                ).andReturn()
        withClue(clue) {
            result.response.status shouldBe 503
            result.response.contentAsString shouldContain AuthErrorCodes.AUTHORIZATION_UNAVAILABLE
            result.response.getHeader(HttpHeaders.CACHE_CONTROL) shouldContain "no-store"
            result.response.getHeaders(HttpHeaders.SET_COOKIE).isEmpty() shouldBe true
        }
    }

    private fun allMfaRequests(): List<Pair<String, () -> MockHttpServletRequestBuilder>> =
        listOf(
            "GET /auth/mfa/password" to { get("/auth/mfa/password") },
            "POST /auth/mfa/password" to {
                post("/auth/mfa/password")
                    .param("currentPassword", "old")
                    .param("newPassword", "new-pass-12345")
                    .param("confirmPassword", "new-pass-12345")
            },
            "GET /auth/mfa/enroll" to { get("/auth/mfa/enroll") },
            "POST /auth/mfa/enroll start" to { post("/auth/mfa/enroll").param("stage", "start").param("enrollmentToken", "tok") },
            "POST /auth/mfa/enroll verify" to { post("/auth/mfa/enroll").param("stage", "verify").param("code", "123456") },
            "GET /auth/mfa/challenge" to { get("/auth/mfa/challenge") },
            "POST /auth/mfa/challenge" to { post("/auth/mfa/challenge").param("code", "123456") },
            "POST /auth/mfa/cancel" to { post("/auth/mfa/cancel") },
            "GET /auth/mfa/replace" to { get("/auth/mfa/replace") },
            "POST /auth/mfa/replace start" to {
                post("/auth/mfa/replace").param("stage", "start").param("currentCode", "123456").param("currentPassword", "pw")
            },
            "POST /auth/mfa/replace verify" to { post("/auth/mfa/replace").param("stage", "verify").param("code", "123456") },
            "POST /auth/mfa/replace cancel" to { post("/auth/mfa/replace").param("stage", "cancel") },
            "POST /api/v1/auth/mfa/members/{id}/recovery" to { post("/api/v1/auth/mfa/members/$memberId/recovery") },
        )

    private fun failingMfaService(failure: RuntimeException): MfaService =
        mockk {
            every { inspectPreSession(any(), any(), any()) } throws failure
            every { changePasswordPreSession(any(), any(), any(), any()) } throws failure
            every { startEnrollment(any(), any(), any()) } throws failure
            every { verifyEnrollment(any(), any(), any(), any(), any()) } throws failure
            every { verifyChallenge(any(), any(), any(), any(), any(), any()) } throws failure
            every { cancelPreSession(any()) } throws failure
            every { replacementRequiresPassword(any()) } throws failure
            every { startReplacement(any(), any(), any(), any()) } throws failure
            every { verifyReplacement(any(), any(), any(), any()) } throws failure
            every { cancelReplacement(any(), any()) } throws failure
            every { recoverMember(any(), any(), any()) } throws failure
        }

    private fun authenticateSession() {
        val principal =
            AuthenticatedPrincipal(
                userId = memberId,
                email = "member@example.test",
                displayName = "Member",
                authMethod = AuthMethod.OIDC,
                loginMethod = LoginMethod.PWD,
                superAdmin = true,
                mfaEpoch = 1,
            )
        SecurityContextHolder.getContext().authentication = UsernamePasswordAuthenticationToken(principal, null, emptyList())
    }
}
