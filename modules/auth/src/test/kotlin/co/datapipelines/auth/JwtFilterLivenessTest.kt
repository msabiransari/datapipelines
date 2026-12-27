package co.datapipelines.auth

import co.datapipelines.auth.oauth.SignOutEvidence
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.core.context.SecurityContextHolder
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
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
    private val auditLogger = mockk<AuditLogger>(relaxed = true)
    private val filter =
        JwtAuthenticationFilter(
            jwtService,
            mfaRepository,
            authProperties,
            ClientAddressResolver(emptyList()),
            auditLogger = auditLogger,
        )

    private val userId = UUID.randomUUID()
    private val signIn = UUID.randomUUID()
    private val now = Instant.now()
    private val token =
        jwtService.issue(
            User(userId, "u@c.com", "U", null, "kc", "s", true, false, now, now, null),
            mfaAtEpochSeconds = now.epochSecond,
            mfaEpoch = 1,
            primaryAtEpochSeconds = now.epochSecond,
            ceremonyId = signIn,
        )

    private fun authority(
        isActive: Boolean = true,
        factorStatus: MfaFactorStatus? = MfaFactorStatus.ACTIVE,
        factorEpoch: Int? = 1,
        holdsDirectoryLogin: Boolean = true,
        holdsSignIn: Boolean = true,
    ) = LiveSessionAuthority(
        userId = userId,
        isActive = isActive,
        isAdmin = false,
        kind = UserKind.HUMAN,
        factorStatus = factorStatus,
        factorEpoch = factorEpoch,
        holdsDirectoryLogin = holdsDirectoryLogin,
        holdsSignIn = holdsSignIn,
    )

    @AfterEach
    fun clear() = SecurityContextHolder.clearContext()

    private fun run(
        cookieValue: String?,
        through: JwtAuthenticationFilter = filter,
    ): Pair<MockHttpServletRequest, MockHttpServletResponse> {
        val request = MockHttpServletRequest("GET", "/api/v1/pipelines")
        if (cookieValue != null) request.setCookies(Cookie(OidcSuccessHandler.SESSION_COOKIE, cookieValue))
        val response = MockHttpServletResponse()
        through.doFilter(request, response, MockFilterChain())
        return request to response
    }

    /**
     * #834: every committed pre-upgrade session that carries MFA claims ([PreUpgradeSessions]: the old issuer's own
     * signatures, 32- and 64-byte keys, password and provider sessions) still verifies through the upgraded filter under
     * a clock pinned inside its window. Since #1239 a session must name a recorded sign-in and none of these does, so
     * the answer is a fresh proof (`auth.mfa_required`), never `auth.session.invalid`: the signature and the claims were
     * accepted. The SAME signed principal is refused as deactivated once its member is.
     */
    @Test
    fun `a pre-upgrade session is asked for a fresh proof, and the same token is refused as deactivated once its member is`() {
        val subject = UUID.fromString(PreUpgradeSessions.USER_ID)
        PreUpgradeSessions.all.filter { it.member(JwtService.MFA_EPOCH_CLAIM) != null }.forEach { fixture ->
            withClue(fixture.name) {
                val at = Instant.ofEpochSecond(fixture.issuedAtSeconds + 60)
                val secret = Base64.getEncoder().encodeToString(fixture.key)
                val pinnedService = JwtService(JwtProperties(secret), authProperties, Clock.fixed(at, ZoneOffset.UTC))
                val repository = mockk<MfaRepository>()
                val pinned = JwtAuthenticationFilter(pinnedService, repository, authProperties, ClientAddressResolver(emptyList()), { at })
                val live =
                    LiveSessionAuthority(
                        subject,
                        true,
                        false,
                        UserKind.HUMAN,
                        MfaFactorStatus.ACTIVE,
                        3,
                        holdsDirectoryLogin = true,
                        holdsSignIn = false,
                    )
                every { repository.readLiveSessionAuthority(subject, null, any(), any()) } returns live

                val (unbound, _) = run(fixture.token, pinned)

                SecurityContextHolder.getContext().authentication.shouldBeNull()
                (unbound.getAttribute(AuthAttributes.AUTH_ERROR) as AuthException).code shouldBe AuthErrorCodes.MFA_REQUIRED

                every { repository.readLiveSessionAuthority(subject, null, any(), any()) } returns live.copy(isActive = false)
                val (request, response) = run(fixture.token, pinned)

                SecurityContextHolder.getContext().authentication.shouldBeNull()
                response.getCookie(OidcSuccessHandler.SESSION_COOKIE)?.maxAge shouldBe 0
                (request.getAttribute(AuthAttributes.AUTH_ERROR) as AuthException).code shouldBe AuthErrorCodes.PRINCIPAL_DEACTIVATED
            }
        }
    }

    @Test
    fun `an active user's MFA-assured session authenticates, carrying NO scopes (D-R1)`() {
        every { mfaRepository.readLiveSessionAuthority(userId, signIn, any(), any()) } returns authority()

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
        every { mfaRepository.readLiveSessionAuthority(userId, signIn, any(), any()) } returns authority(isActive = false)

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
    fun `a password session whose directory login is no longer active is auth session_invalid and the cookie is cleared`() {
        every { mfaRepository.readLiveSessionAuthority(userId, signIn, any(), any()) } returns authority(holdsDirectoryLogin = false)

        val (request, response) = run(token)

        SecurityContextHolder.getContext().authentication.shouldBeNull()
        response.getCookie(OidcSuccessHandler.SESSION_COOKIE)?.maxAge shouldBe 0
        val stashed = request.getAttribute(AuthAttributes.AUTH_ERROR) as AuthException
        stashed.code shouldBe AuthErrorCodes.SESSION_INVALID
        // The answer is the ordinary session_invalid; only the audit row says why (#1337 r11 D5).
        verify(exactly = 1) {
            auditLogger.log(
                JwtAuthenticationFilter.SESSION_LOGIN_IDENTITY_INACTIVE,
                userId,
                null,
                any(),
                any(),
                mapOf("reason" to "login_identity_inactive"),
            )
        }
    }

    @Test
    fun `a live session with its directory login writes no session audit row`() {
        every { mfaRepository.readLiveSessionAuthority(userId, signIn, any(), any()) } returns authority()

        run(token)

        SecurityContextHolder.getContext().authentication.shouldNotBeNull()
        verify(exactly = 0) { auditLogger.log(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a session whose person no longer exists is auth principal_deactivated, as before MFA, and the cookie is cleared`() {
        every { mfaRepository.readLiveSessionAuthority(userId, signIn, any(), any()) } returns null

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
    fun `a session whose sign-in ended is session_invalid, and only a logout of it keeps the cookie for the sign-out filter`() {
        every { mfaRepository.readLiveSessionAuthority(userId, signIn, any(), any()) } returns authority(holdsSignIn = false)

        assertSessionInvalid(run(token))

        val logout =
            MockHttpServletRequest("POST", "/logout").apply { setCookies(Cookie(OidcSuccessHandler.SESSION_COOKIE, token)) }
        val response = MockHttpServletResponse()
        filter.doFilter(logout, response, MockFilterChain())

        SecurityContextHolder.getContext().authentication.shouldBeNull()
        response.getCookie(OidcSuccessHandler.SESSION_COOKIE).shouldBeNull()
        logout.getAttribute(SystemSignOutFilter.EVIDENCE_ATTR) shouldBe SignOutEvidence(signIn, userId)
    }

    @Test
    fun `a session whose factor epoch moved on is auth mfa_required and writes no session audit row`() {
        every { mfaRepository.readLiveSessionAuthority(userId, signIn, any(), any()) } returns authority(factorEpoch = 2)

        val (request, _) = run(token)

        SecurityContextHolder.getContext().authentication.shouldBeNull()
        val stashed = request.getAttribute(AuthAttributes.AUTH_ERROR) as AuthException
        stashed.code shouldBe AuthErrorCodes.MFA_REQUIRED
        // The #1337 r11 D5 audit row belongs to the directory refusal alone.
        verify(exactly = 0) { auditLogger.log(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `primary database unavailability fails closed with 503 without clearing dp_session`() {
        every { mfaRepository.readLiveSessionAuthority(userId, signIn, any(), any()) } throws DataAccessResourceFailureException("db down")

        val (request, response) = run(token)

        SecurityContextHolder.getContext().authentication.shouldBeNull()
        response.getCookie(OidcSuccessHandler.SESSION_COOKIE).shouldBeNull()
        val stashed = request.getAttribute(AuthAttributes.AUTH_ERROR) as AuthException
        stashed.code shouldBe AuthErrorCodes.AUTHORIZATION_UNAVAILABLE
        stashed.status shouldBe 503
    }

    /**
     * #1338 r6 S1: the filter asks [LiveBindingPin], the rule every later judgement of the session asks. Each row of its
     * answer table, through the filter: a live provider binding authenticates and carries its pin; a reset or moved binding
     * and a missing pin are `auth.session.invalid` with the cookie cleared; a failing read is 503 with the cookie kept; a
     * password session reads no binding.
     */
    @Test
    fun `the filter's binding answers follow the shared credential-pin rule`() {
        every { mfaRepository.readLiveSessionAuthority(userId, signIn, any(), any()) } returns authority()
        val directory = mockk<SharedLoginDirectoryPort>()
        val pinned =
            JwtAuthenticationFilter(
                jwtService,
                mfaRepository,
                authProperties,
                ClientAddressResolver(emptyList()),
                sharedLoginDirectory = directory,
            )
        val bindingId = UUID.randomUUID()
        val provider = providerToken(bindingId)

        every { directory.findBindingForSide(bindingId, LoginSide.SYSTEM) } returns binding(bindingId, DirectoryReservationState.ACTIVE, 3L)
        run(provider, pinned)
        (SecurityContextHolder.getContext().authentication?.principal as AuthenticatedPrincipal).bindingPin shouldBe
            LoginBindingPin(bindingId, 3L)
        SecurityContextHolder.clearContext()

        listOf(
            "reset" to binding(bindingId, DirectoryReservationState.REVOKED, 4L),
            "revision moved" to binding(bindingId, DirectoryReservationState.ACTIVE, 4L),
        ).forEach { (label, row) ->
            withClue(label) {
                every { directory.findBindingForSide(bindingId, LoginSide.SYSTEM) } returns row
                assertSessionInvalid(run(provider, pinned))
            }
        }
        withClue("no pin") { assertSessionInvalid(run(providerToken(null), pinned)) }

        every { directory.findBindingForSide(bindingId, LoginSide.SYSTEM) } throws DataAccessResourceFailureException("db down")
        val (failedRequest, failedResponse) = run(provider, pinned)
        failedResponse.getCookie(OidcSuccessHandler.SESSION_COOKIE).shouldBeNull()
        (failedRequest.getAttribute(AuthAttributes.AUTH_ERROR) as AuthException).code shouldBe AuthErrorCodes.AUTHORIZATION_UNAVAILABLE
        SecurityContextHolder.clearContext()

        run(token, pinned)
        SecurityContextHolder.getContext().authentication.shouldNotBeNull()
        verify(exactly = 4) { directory.findBindingForSide(any(), any()) }
    }

    private fun assertSessionInvalid(result: Pair<MockHttpServletRequest, MockHttpServletResponse>) {
        val (request, response) = result
        SecurityContextHolder.getContext().authentication.shouldBeNull()
        response.getCookie(OidcSuccessHandler.SESSION_COOKIE)?.maxAge shouldBe 0
        (request.getAttribute(AuthAttributes.AUTH_ERROR) as AuthException).code shouldBe AuthErrorCodes.SESSION_INVALID
    }

    private fun providerToken(bindingId: UUID?): String =
        jwtService.issue(
            User(userId, "u@c.com", "U", null, "kc", "s", true, false, now, now, null),
            loginMethod = LoginMethod.OIDC,
            mfaAtEpochSeconds = now.epochSecond,
            mfaEpoch = 1,
            primaryAtEpochSeconds = now.epochSecond,
            ceremonyId = signIn,
            bindingId = bindingId,
            bindingRevision = bindingId?.let { 3L },
        )

    private fun binding(
        id: UUID,
        state: DirectoryReservationState,
        revision: Long,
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
        revision = revision,
        intentId = null,
        createdAt = Instant.EPOCH,
        updatedAt = Instant.EPOCH,
        revokedAt = null,
    )

    @Test
    fun `a malformed token authenticates nobody and clears the cookie`() {
        val (_, response) = run("not-a-jwt")

        SecurityContextHolder.getContext().authentication.shouldBeNull()
        response.getCookie(OidcSuccessHandler.SESSION_COOKIE)?.maxAge shouldBe 0
    }
}
