package co.datapipelines.auth

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.core.context.SecurityContextHolder
import java.time.Instant
import java.util.Base64
import java.util.UUID

/**
 * Live liveness and MFA assurance re-check on the JWT path (auth.md §6.3, #1237):
 * even a cryptographically valid session is rejected when the owner is inactive, lacks MFA
 * assurance, or holds a stale epoch; a primary-DB outage fails closed with 503 without clearing
 * `dp_session`.
 */
class JwtFilterLivenessTest {
    private val secret = Base64.getEncoder().encodeToString(ByteArray(32) { (it + 7).toByte() })
    private val authProperties = AuthProperties()
    private val jwtService = JwtService(JwtProperties(secret), authProperties)
    private val mfaRepository = mockk<MfaRepository>()
    private val filter =
        JwtAuthenticationFilter(
            jwtService,
            mfaRepository,
            authProperties,
            ClientAddressResolver(emptyList()),
        )

    private val userId = UUID.randomUUID()
    private val now = Instant.now()
    private val token =
        jwtService.issue(
            User(userId, "u@c.com", "U", null, "kc", "s", true, false, now, now, null),
            mfaAtEpochSeconds = now.epochSecond,
            mfaEpoch = 1,
            primaryAtEpochSeconds = now.epochSecond,
        )

    private fun authority(
        isActive: Boolean = true,
        factorStatus: MfaFactorStatus? = MfaFactorStatus.ACTIVE,
        factorEpoch: Int? = 1,
    ) = LiveSessionAuthority(
        userId = userId,
        isActive = isActive,
        isAdmin = false,
        kind = UserKind.HUMAN,
        factorStatus = factorStatus,
        factorEpoch = factorEpoch,
    )

    @AfterEach
    fun clear() = SecurityContextHolder.clearContext()

    private fun run(cookieValue: String?): Pair<MockHttpServletRequest, MockHttpServletResponse> {
        val request = MockHttpServletRequest("GET", "/api/v1/pipelines")
        if (cookieValue != null) request.setCookies(Cookie(OidcSuccessHandler.SESSION_COOKIE, cookieValue))
        val response = MockHttpServletResponse()
        filter.doFilter(request, response, MockFilterChain())
        return request to response
    }

    @Test
    fun `an active user's MFA-assured session authenticates, carrying NO scopes (D-R1)`() {
        every { mfaRepository.readLiveSessionAuthority(userId) } returns authority()

        run(token)

        val auth = SecurityContextHolder.getContext().authentication
        auth.shouldNotBeNull()
        val principal = auth.principal as AuthenticatedPrincipal
        principal.userId shouldBe userId
        principal.mfaEpoch shouldBe 1
        auth.authorities.shouldBeEmpty()
    }

    @Test
    fun `a deactivated user's valid session is rejected with auth principal_deactivated and the cookie is cleared`() {
        every { mfaRepository.readLiveSessionAuthority(userId) } returns authority(isActive = false)

        val (request, response) = run(token)

        SecurityContextHolder.getContext().authentication.shouldBeNull()
        val cleared = response.getCookie(OidcSuccessHandler.SESSION_COOKIE)
        cleared.shouldNotBeNull()
        cleared.maxAge shouldBe 0
        val stashed = request.getAttribute(AuthAttributes.AUTH_ERROR) as AuthException
        stashed.code shouldBe AuthErrorCodes.PRINCIPAL_DEACTIVATED
        (stashed as PrincipalDeactivatedException).userId shouldBe userId
    }

    @Test
    fun `a session whose person no longer exists is auth principal_deactivated, as before MFA, and the cookie is cleared`() {
        every { mfaRepository.readLiveSessionAuthority(userId) } returns null

        val (request, response) = run(token)

        SecurityContextHolder.getContext().authentication.shouldBeNull()
        response.getCookie(OidcSuccessHandler.SESSION_COOKIE)?.maxAge shouldBe 0
        val stashed = request.getAttribute(AuthAttributes.AUTH_ERROR) as AuthException
        stashed.code shouldBe AuthErrorCodes.PRINCIPAL_DEACTIVATED
        (stashed as PrincipalDeactivatedException).userId shouldBe userId
    }

    @Test
    fun `a legacy session without MFA claims fails closed with auth mfa_required and clears the cookie`() {
        val legacy =
            jwtService.issue(
                User(userId, "u@c.com", "U", null, "kc", "s", true, false, now, now, null),
            )

        val (request, response) = run(legacy)

        SecurityContextHolder.getContext().authentication.shouldBeNull()
        response.getCookie(OidcSuccessHandler.SESSION_COOKIE)?.maxAge shouldBe 0
        val stashed = request.getAttribute(AuthAttributes.AUTH_ERROR) as AuthException
        stashed.code shouldBe AuthErrorCodes.MFA_REQUIRED
    }

    @Test
    fun `primary database unavailability fails closed with 503 without clearing dp_session`() {
        every { mfaRepository.readLiveSessionAuthority(userId) } throws DataAccessResourceFailureException("db down")

        val (request, response) = run(token)

        SecurityContextHolder.getContext().authentication.shouldBeNull()
        response.getCookie(OidcSuccessHandler.SESSION_COOKIE).shouldBeNull()
        val stashed = request.getAttribute(AuthAttributes.AUTH_ERROR) as AuthException
        stashed.code shouldBe AuthErrorCodes.AUTHORIZATION_UNAVAILABLE
        stashed.status shouldBe 503
    }

    @Test
    fun `a malformed token authenticates nobody and clears the cookie`() {
        val (_, response) = run("not-a-jwt")

        SecurityContextHolder.getContext().authentication.shouldBeNull()
        response.getCookie(OidcSuccessHandler.SESSION_COOKIE)?.maxAge shouldBe 0
    }
}
