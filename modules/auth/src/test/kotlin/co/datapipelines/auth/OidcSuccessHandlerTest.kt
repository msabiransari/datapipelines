package co.datapipelines.auth

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken
import org.springframework.security.oauth2.core.oidc.OidcIdToken
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser
import java.time.Instant
import java.util.UUID

/**
 * The OIDC callback (auth.md §5.5) — success cookie attributes and every rejection
 * path (AU-TEST-7), plus the amended §4.2 rules: `email_verified: false` is rejected
 * (AUTH-SEC-6) and the address is lowercase-normalized before it reaches provisioning.
 */
class OidcSuccessHandlerTest {
    private val userService = mockk<UserService>(relaxed = true)
    private val auditLogger = mockk<AuditLogger>(relaxed = true)
    private val mfaService =
        mockk<MfaService> {
            every { beginPrimaryLogin(any(), any(), any(), any()) } returns
                MfaService.PreSessionStarted("the.mfa.tx.token", MfaChallengePurpose.LOGIN_CHALLENGE, MfaService.CHALLENGE_PATH)
        }

    private val userId = UUID.randomUUID()

    private fun handler(props: AuthProperties = AuthProperties()) =
        OidcSuccessHandler(userService, auditLogger, props, ClientAddressResolver(emptyList()), mfaService)

    private fun user(
        email: String = "alice@company.com",
        active: Boolean = true,
    ) = User(userId, email, "Alice", null, "keycloak", "sub-1", active, false, Instant.now(), Instant.now(), null)

    private fun authentication(claims: Map<String, Any>): OAuth2AuthenticationToken {
        val idToken = OidcIdToken("id-token", Instant.now(), Instant.now().plusSeconds(300), claims)
        val authorities = listOf(SimpleGrantedAuthority("ROLE_USER"))
        return OAuth2AuthenticationToken(DefaultOidcUser(authorities, idToken), authorities, "keycloak")
    }

    private fun run(
        claims: Map<String, Any>,
        props: AuthProperties = AuthProperties(),
    ): MockHttpServletResponse {
        val request = MockHttpServletRequest("GET", "/login/oauth2/code/keycloak")
        val response = MockHttpServletResponse()
        handler(props).onAuthenticationSuccess(request, response, authentication(claims))
        return response
    }

    private fun baseClaims(
        email: String = "alice@company.com",
        extra: Map<String, Any> = emptyMap(),
    ): Map<String, Any> = mapOf("sub" to "sub-1", "email" to email, "name" to "Alice") + extra

    private fun authPropertiesWithProvider(provider: AuthProperties.Provider) =
        AuthProperties(oidc = AuthProperties.Oidc(providers = listOf(provider)))

    @Test
    fun `a verified primary OIDC login clears stale dp_session and issues dp_mfa_tx`() {
        every { userService.findOrCreateByEmail(any(), any(), any(), any(), any()) } returns
            UserService.Provisioned(user(), created = false)

        val response = run(baseClaims(extra = mapOf("email_verified" to true)))

        val clearedSession = response.getCookie(OidcSuccessHandler.SESSION_COOKIE)
        clearedSession.shouldNotBeNull()
        clearedSession.maxAge shouldBe 0
        val txCookie = response.getCookie(MfaTokens.TRANSACTION_COOKIE)
        txCookie.shouldNotBeNull()
        txCookie.value shouldBe "the.mfa.tx.token"
        txCookie.isHttpOnly shouldBe true
        txCookie.secure shouldBe true
        txCookie.getAttribute("SameSite") shouldBe "Lax"
        txCookie.path shouldBe MfaTokens.TRANSACTION_COOKIE_PATH
        txCookie.maxAge shouldBe MfaTokens.CHALLENGE_TTL_SECONDS.toInt()
        response.redirectedUrl shouldBe MfaService.CHALLENGE_PATH
    }

    @Test
    fun `an absent email_verified claim is refused by default - the provider has not vouched (#187)`() {
        val response = run(baseClaims())

        response.getCookie(MfaTokens.TRANSACTION_COOKIE).shouldBeNull()
        response.redirectedUrl shouldBe "/login?error=oidc_error"
        verify(exactly = 0) { userService.findOrCreateByEmail(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `an absent claim is accepted under the provider's trust knob, and the assumption is audited (#187)`() {
        every { userService.findOrCreateByEmail(any(), any(), any(), any(), any()) } returns
            UserService.Provisioned(user(), created = false)
        val props =
            authPropertiesWithProvider(
                AuthProperties.Provider(
                    name = "keycloak",
                    clientId = "dp-client",
                    clientSecret = "dp-secret",
                    issuerUri = "https://sso.test",
                    trustEmailWithoutVerifiedClaim = true,
                ),
            )

        val response = run(baseClaims(), props)

        response.getCookie(MfaTokens.TRANSACTION_COOKIE).shouldNotBeNull()
        verify(exactly = 1) { auditLogger.log("auth.login.email_verified_assumed", any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a string claim that is not true or false is refused by default - it is not a verification (#187 review)`() {
        for (shape in listOf("yes", "0", "", "verified")) {
            val response = run(baseClaims(extra = mapOf("email_verified" to shape)))

            response.getCookie(MfaTokens.TRANSACTION_COOKIE).shouldBeNull()
            response.redirectedUrl shouldBe "/login?error=oidc_error"
        }
        verify(exactly = 0) { userService.findOrCreateByEmail(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `an unrecognized claim shape is accepted only under the knob, and the assumption is audited (#187 review)`() {
        every { userService.findOrCreateByEmail(any(), any(), any(), any(), any()) } returns
            UserService.Provisioned(user(), created = false)
        val props =
            authPropertiesWithProvider(
                AuthProperties.Provider(
                    name = "keycloak",
                    clientId = "dp-client",
                    clientSecret = "dp-secret",
                    issuerUri = "https://sso.test",
                    trustEmailWithoutVerifiedClaim = true,
                ),
            )

        val response = run(baseClaims(extra = mapOf("email_verified" to 1)), props)

        response.getCookie(MfaTokens.TRANSACTION_COOKIE).shouldNotBeNull()
        verify(exactly = 1) { auditLogger.log("auth.login.email_verified_assumed", any(), any(), any(), any(), any()) }
    }

    @Test
    fun `the string true is a verification - no knob needed, nothing assumed (#187 review)`() {
        every { userService.findOrCreateByEmail(any(), any(), any(), any(), any()) } returns
            UserService.Provisioned(user(), created = false)

        val response = run(baseClaims(extra = mapOf("email_verified" to "TRUE")))

        response.getCookie(MfaTokens.TRANSACTION_COOKIE).shouldNotBeNull()
        verify(exactly = 0) { auditLogger.log("auth.login.email_verified_assumed", any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a claim that is PRESENT and false is refused whatever the knob says (#187)`() {
        val props =
            authPropertiesWithProvider(
                AuthProperties.Provider(
                    name = "keycloak",
                    clientId = "dp-client",
                    clientSecret = "dp-secret",
                    issuerUri = "https://sso.test",
                    trustEmailWithoutVerifiedClaim = true,
                ),
            )

        val response = run(baseClaims(extra = mapOf("email_verified" to false)), props)

        response.getCookie(MfaTokens.TRANSACTION_COOKIE).shouldBeNull()
        response.redirectedUrl shouldBe "/login?error=oidc_error"
    }

    @Test
    fun `an email linked to a different sign-in identity is refused - nothing is re-linked (#187)`() {
        every {
            userService.findOrCreateByEmail(any(), any(), any(), any(), any())
        } throws IdentityMismatchException(userId, storedProvider = "google", incomingProvider = "keycloak")

        val response = run(baseClaims(extra = mapOf("email_verified" to true)))

        response.getCookie(MfaTokens.TRANSACTION_COOKIE).shouldBeNull()
        response.redirectedUrl shouldBe "/login?error=identity_mismatch"
        verify {
            auditLogger.log(
                "auth.login.identity_mismatch",
                any(),
                any(),
                any(),
                any(),
                match {
                    it["stored_provider"] == "google" &&
                        it["incoming_provider"] == "keycloak" &&
                        it.keys.none { key -> key.contains("subject") }
                },
            )
        }
        verify(exactly = 0) { mfaService.beginPrimaryLogin(any(), any(), any(), any()) }
    }

    @Test
    fun `email_verified false is rejected as an oidc_error with no pre-session cookie`() {
        val response = run(baseClaims(extra = mapOf("email_verified" to false)))

        response.getCookie(MfaTokens.TRANSACTION_COOKIE).shouldBeNull()
        response.redirectedUrl shouldBe "/login?error=oidc_error"
        verify { auditLogger.log("auth.login.oidc_error", any(), any(), any(), any(), any()) }
        verify(exactly = 0) { userService.findOrCreateByEmail(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `email_verified false as a string is rejected too`() {
        run(baseClaims(extra = mapOf("email_verified" to "false")))
            .getCookie(MfaTokens.TRANSACTION_COOKIE)
            .shouldBeNull()
    }

    @Test
    fun `the email is lowercased before provisioning so provider case cannot fork a row`() {
        every { userService.findOrCreateByEmail(any(), any(), any(), any(), any()) } returns
            UserService.Provisioned(user(), created = false)

        run(baseClaims(email = "Alice@Company.COM", extra = mapOf("email_verified" to true)))

        verify { userService.findOrCreateByEmail("alice@company.com", "Alice", null, "keycloak", "sub-1") }
    }

    @Test
    fun `a missing email claim is an oidc_error, not a crash`() {
        val response = run(mapOf("sub" to "sub-1", "name" to "Alice"))

        response.redirectedUrl shouldBe "/login?error=oidc_error"
        response.getCookie(MfaTokens.TRANSACTION_COOKIE).shouldBeNull()
    }

    @Test
    fun `a domain outside the allowlist is rejected and audited, with no pre-session cookie`() {
        val props = AuthProperties(allowlist = AuthProperties.Allowlist(domains = listOf("company.com")))

        val response = run(baseClaims(email = "eve@evil.com", extra = mapOf("email_verified" to true)), props)

        response.redirectedUrl shouldBe "/login?error=domain_not_allowed"
        response.getCookie(MfaTokens.TRANSACTION_COOKIE).shouldBeNull()
        verify { auditLogger.log("auth.login.domain_not_allowed", any(), any(), any(), any(), any()) }
        verify(exactly = 0) { userService.findOrCreateByEmail(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `an inactive user is rejected and audited, with no pre-session cookie`() {
        every { userService.findOrCreateByEmail(any(), any(), any(), any(), any()) } returns
            UserService.Provisioned(user(active = false), created = false)

        val response = run(baseClaims(extra = mapOf("email_verified" to true)))

        response.redirectedUrl shouldBe "/login?error=inactive"
        response.getCookie(MfaTokens.TRANSACTION_COOKIE).shouldBeNull()
        verify { auditLogger.log("auth.login.user_inactive", any(), any(), any(), any(), any()) }
        verify(exactly = 0) { mfaService.beginPrimaryLogin(any(), any(), any(), any()) }
    }

    @Test
    fun `a FIRST social login passes userCreated=true to MfaService so the notice defers until MFA succeeds`() {
        val createdUser = user()
        every { userService.findOrCreateByEmail(any(), any(), any(), any(), any()) } returns
            UserService.Provisioned(createdUser, created = true)

        run(baseClaims(extra = mapOf("email_verified" to true)))

        verify(exactly = 1) { mfaService.beginPrimaryLogin(createdUser, LoginMethod.OIDC, "keycloak", userCreated = true) }
    }

    @Test
    fun `a returning user's login passes userCreated=false to MfaService`() {
        val existingUser = user()
        every { userService.findOrCreateByEmail(any(), any(), any(), any(), any()) } returns
            UserService.Provisioned(existingUser, created = false)

        run(baseClaims(extra = mapOf("email_verified" to true)))

        verify(exactly = 1) { mfaService.beginPrimaryLogin(existingUser, LoginMethod.OIDC, "keycloak", userCreated = false) }
    }
}
