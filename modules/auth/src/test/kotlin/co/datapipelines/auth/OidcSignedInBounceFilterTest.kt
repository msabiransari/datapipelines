package co.datapipelines.auth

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
    private val signIn = UUID.randomUUID()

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
    ): SessionClaims =
        SessionClaims(
            mapOf(
                "sub" to subject,
                JwtService.MFA_AT_CLAIM to mfaAt,
                JwtService.MFA_EPOCH_CLAIM to mfaEpoch,
                JwtService.SIGN_IN_CLAIM to signIn.toString(),
            ),
        )

    private fun authority(
        active: Boolean = true,
        factorStatus: MfaFactorStatus? = MfaFactorStatus.ACTIVE,
        epoch: Int? = 1,
        holdsDirectoryLogin: Boolean = true,
        holdsSignIn: Boolean = true,
    ) = LiveSessionAuthority(userId, active, false, UserKind.HUMAN, factorStatus, epoch, holdsDirectoryLogin, holdsSignIn)

    @Test
    fun `a valid MFA-assured session on the authorization endpoint is bounced to the dashboard`() {
        every { jwtService.validate("live") } returns claimsFor(userId.toString())
        every { mfaRepository.readLiveSessionAuthority(userId, signIn, any(), any()) } returns authority()
        val response = MockHttpServletResponse()

        filter.doFilter(request(cookie = "live"), response, chain)

        response.status shouldBe 302
        response.getHeader("Location") shouldBe "/dashboard"
        verify(exactly = 0) { chain.doFilter(any(), any()) }
    }

    @Test
    fun `a session whose sign-in ended starts a new provider sign-in`() {
        every { jwtService.validate("signed-out") } returns claimsFor(userId.toString())
        every { mfaRepository.readLiveSessionAuthority(userId, signIn, any(), any()) } returns authority(holdsSignIn = false)
        val request = request(cookie = "signed-out")
        val response = MockHttpServletResponse()

        filter.doFilter(request, response, chain)

        response.getHeader("Location") shouldBe null
        verify(exactly = 1) { chain.doFilter(request, response) }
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
        every { mfaRepository.readLiveSessionAuthority(userId, signIn, any(), any()) } returns authority(epoch = 2)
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
        every { mfaRepository.readLiveSessionAuthority(userId, signIn, any(), any()) } returns authority(active = false)
        val response = MockHttpServletResponse()

        filter.doFilter(request(cookie = "live"), response, chain)

        response.status shouldBe 200
        verify(exactly = 1) { chain.doFilter(any(), any()) }
    }

    @Test
    fun `an owner whose directory login is no longer active proceeds to the provider rather than bouncing`() {
        every { jwtService.validate("live") } returns claimsFor(userId.toString())
        every { mfaRepository.readLiveSessionAuthority(userId, signIn, any(), any()) } returns authority(holdsDirectoryLogin = false)
        val response = MockHttpServletResponse()

        filter.doFilter(request(cookie = "live"), response, chain)

        response.status shouldBe 200
        verify(exactly = 1) { chain.doFilter(any(), any()) }
    }

    /**
     * #1338 r6 S1, place 6: a provider cookie counts as signed in only while the directory binding it was signed in with is
     * live, the request filter's rule. A reset binding lets the provider sign-in start; a live one still bounces; a password
     * cookie reads no binding.
     */
    @Test
    fun `a provider cookie whose binding was reset proceeds to the provider and a live one still bounces`() {
        val directory = mockk<SharedLoginDirectoryPort>()
        val pinned = OidcSignedInBounceFilter(jwtService, mfaRepository, AuthProperties(), sharedLoginDirectory = directory)
        val bindingId = UUID.randomUUID()
        every { jwtService.validate("provider") } returns providerClaims(bindingId)
        every { mfaRepository.readLiveSessionAuthority(userId, signIn, any(), any()) } returns authority()

        every { directory.findBindingForSide(bindingId, LoginSide.SYSTEM) } returns binding(bindingId, DirectoryReservationState.ACTIVE)
        val live = MockHttpServletResponse()
        pinned.doFilter(request(cookie = "provider"), live, chain)
        live.status shouldBe 302
        live.getHeader("Location") shouldBe OidcSignedInBounceFilter.DASHBOARD_PATH

        every { directory.findBindingForSide(bindingId, LoginSide.SYSTEM) } returns binding(bindingId, DirectoryReservationState.REVOKED)
        val reset = MockHttpServletResponse()
        pinned.doFilter(request(cookie = "provider"), reset, chain)
        reset.status shouldBe 200
        verify(exactly = 1) { chain.doFilter(any(), any()) }

        every { jwtService.validate("password") } returns claimsFor(userId.toString())
        val password = MockHttpServletResponse()
        pinned.doFilter(request(cookie = "password"), password, chain)
        password.status shouldBe 302
        verify(exactly = 2) { directory.findBindingForSide(any(), any()) }
    }

    private fun providerClaims(bindingId: UUID): SessionClaims =
        SessionClaims(
            mapOf(
                "sub" to userId.toString(),
                JwtService.MFA_AT_CLAIM to Instant.now().epochSecond,
                JwtService.MFA_EPOCH_CLAIM to 1,
                JwtService.AMR_CLAIM to LoginMethod.OIDC.amr,
                JwtService.BINDING_ID_CLAIM to bindingId.toString(),
                JwtService.BINDING_REV_CLAIM to BINDING_REVISION,
                JwtService.SIGN_IN_CLAIM to signIn.toString(),
            ),
        )

    private fun binding(
        id: UUID,
        state: DirectoryReservationState,
    ) = AuthIdentityBindingRow(
        id = id,
        identityId = UUID.randomUUID(),
        side = LoginSide.SYSTEM,
        localAccountId = userId,
        providerId = UUID.randomUUID(),
        providerRevision = 1L,
        namespaceKind = NamespaceKind.OIDC_ISSUER,
        namespaceValue = "https://idp.example",
        subject = "subject",
        state = state,
        everActive = true,
        generation = 1L,
        revision = if (state == DirectoryReservationState.ACTIVE) BINDING_REVISION else BINDING_REVISION + 1,
        intentId = null,
        createdAt = Instant.EPOCH,
        updatedAt = Instant.EPOCH,
        revokedAt = null,
    )

    @Test
    fun `every route but the authorization endpoint passes straight through`() {
        every { jwtService.validate(any()) } returns claimsFor(userId.toString())
        every { mfaRepository.readLiveSessionAuthority(userId, signIn, any(), any()) } returns authority()

        for (uri in listOf("/login", "/dashboard", "/oauth2/authorization", "/login/oauth2/code/google", "/templates")) {
            val response = MockHttpServletResponse()
            filter.doFilter(request(uri, cookie = "live"), response, chain)
            response.status shouldBe 200
        }
        verify(exactly = 5) { chain.doFilter(any(), any()) }
    }

    private companion object {
        const val BINDING_REVISION = 3L
    }
}
