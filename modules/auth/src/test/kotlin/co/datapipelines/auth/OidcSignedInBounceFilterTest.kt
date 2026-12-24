package co.datapipelines.auth

import io.jsonwebtoken.Claims
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import jakarta.servlet.FilterChain
import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import java.time.Instant
import java.util.UUID

/**
 * 090 §C & #1237 — [OidcSignedInBounceFilter]: an MFA-assured live session bounces to `/dashboard`,
 * while expired, invalid, deactivated, unassured, reset-epoch, or upstream-rejected sessions let
 * OIDC sign-in proceed without trapping the user in a redirect loop.
 */
class OidcSignedInBounceFilterTest {
    private val jwtService = mockk<JwtService>()
    private val mfaRepository = mockk<MfaRepository>()
    private val filter = OidcSignedInBounceFilter(jwtService, mfaRepository, AuthProperties())
    private val chain = mockk<FilterChain>(relaxed = true)

    private val userId = UUID.randomUUID()

    @AfterEach
    fun clearContext() = SecurityContextHolder.clearContext()

    private fun request(
        uri: String = "/oauth2/authorization/google",
        cookie: String? = null,
    ) = MockHttpServletRequest("GET", uri).apply {
        requestURI = uri
        if (cookie != null) setCookies(Cookie(OidcSuccessHandler.SESSION_COOKIE, cookie))
    }

    private fun claimsFor(
        subject: String,
        mfaAt: Long? = Instant.now().epochSecond,
        mfaEpoch: Int? = 1,
    ): Claims =
        mockk<Claims>().also {
            every { it.subject } returns subject
            every { it[JwtService.MFA_AT_CLAIM] } returns mfaAt
            every { it[JwtService.MFA_EPOCH_CLAIM] } returns mfaEpoch
        }

    private fun authority(
        active: Boolean = true,
        factorStatus: MfaFactorStatus? = MfaFactorStatus.ACTIVE,
        epoch: Int? = 1,
        holdsDirectoryLogin: Boolean = true,
    ) = LiveSessionAuthority(userId, active, false, UserKind.HUMAN, factorStatus, epoch, holdsDirectoryLogin)

    @Test
    fun `a valid MFA-assured session on the authorization endpoint is bounced to the dashboard`() {
        every { jwtService.validate("live") } returns claimsFor(userId.toString())
        every { mfaRepository.readLiveSessionAuthority(userId) } returns authority()
        val response = MockHttpServletResponse()

        filter.doFilter(request(cookie = "live"), response, chain)

        response.status shouldBe 302
        response.getHeader("Location") shouldBe "/dashboard"
        verify(exactly = 0) { chain.doFilter(any(), any()) }
    }

    @Test
    fun `an already-authenticated SecurityContext bounces without touching the cookie`() {
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken(
                AuthenticatedPrincipal(
                    userId = userId,
                    email = "a@b.test",
                    displayName = "A",
                    authMethod = AuthMethod.OIDC,
                ),
                null,
                emptyList(),
            )
        val response = MockHttpServletResponse()

        filter.doFilter(request(), response, chain)

        response.status shouldBe 302
        verify(exactly = 0) { jwtService.validate(any()) }
    }

    @Test
    fun `an unassured or reset-epoch session proceeds to the provider rather than bouncing`() {
        every { jwtService.validate("legacy") } returns claimsFor(userId.toString(), mfaAt = null, mfaEpoch = null)
        val legacyResp = MockHttpServletResponse()
        filter.doFilter(request(cookie = "legacy"), legacyResp, chain)
        legacyResp.status shouldBe 200

        every { jwtService.validate("stale-epoch") } returns claimsFor(userId.toString(), mfaEpoch = 1)
        every { mfaRepository.readLiveSessionAuthority(userId) } returns authority(epoch = 2)
        val staleResp = MockHttpServletResponse()
        filter.doFilter(request(cookie = "stale-epoch"), staleResp, chain)
        staleResp.status shouldBe 200

        val rejectedReq = request(cookie = "live").apply { setAttribute(AuthAttributes.AUTH_ERROR, MfaRequiredException()) }
        val rejectedResp = MockHttpServletResponse()
        filter.doFilter(rejectedReq, rejectedResp, chain)
        rejectedResp.status shouldBe 200

        verify(exactly = 3) { chain.doFilter(any(), any()) }
    }

    @Test
    fun `no cookie means the login proceeds`() {
        val response = MockHttpServletResponse()

        filter.doFilter(request(), response, chain)

        response.status shouldBe 200
        response.getHeader("Location") shouldBe null
        verify(exactly = 1) { chain.doFilter(any(), any()) }
    }

    @Test
    fun `an expired session proceeds to the provider rather than bouncing`() {
        every { jwtService.validate("stale") } throws SessionExpiredException()
        val response = MockHttpServletResponse()

        filter.doFilter(request(cookie = "stale"), response, chain)

        response.status shouldBe 200
        verify(exactly = 1) { chain.doFilter(any(), any()) }
    }

    @Test
    fun `an invalid session proceeds to the provider rather than bouncing`() {
        every { jwtService.validate("forged") } throws SessionInvalidException("bad signature")
        val response = MockHttpServletResponse()

        filter.doFilter(request(cookie = "forged"), response, chain)

        response.status shouldBe 200
        verify(exactly = 1) { chain.doFilter(any(), any()) }
    }

    @Test
    fun `a deactivated owner proceeds to the provider rather than bouncing`() {
        every { jwtService.validate("live") } returns claimsFor(userId.toString())
        every { mfaRepository.readLiveSessionAuthority(userId) } returns authority(active = false)
        val response = MockHttpServletResponse()

        filter.doFilter(request(cookie = "live"), response, chain)

        response.status shouldBe 200
        verify(exactly = 1) { chain.doFilter(any(), any()) }
    }

    @Test
    fun `an owner whose directory login is no longer active proceeds to the provider rather than bouncing`() {
        every { jwtService.validate("live") } returns claimsFor(userId.toString())
        every { mfaRepository.readLiveSessionAuthority(userId) } returns authority(holdsDirectoryLogin = false)
        val response = MockHttpServletResponse()

        filter.doFilter(request(cookie = "live"), response, chain)

        response.status shouldBe 200
        verify(exactly = 1) { chain.doFilter(any(), any()) }
    }

    @Test
    fun `every route but the authorization endpoint passes straight through`() {
        every { jwtService.validate(any()) } returns claimsFor(userId.toString())
        every { mfaRepository.readLiveSessionAuthority(userId) } returns authority()

        for (uri in listOf("/login", "/dashboard", "/oauth2/authorization", "/login/oauth2/code/google", "/templates")) {
            val response = MockHttpServletResponse()
            filter.doFilter(request(uri, cookie = "live"), response, chain)
            response.status shouldBe 200
        }
        verify(exactly = 5) { chain.doFilter(any(), any()) }
    }
}
