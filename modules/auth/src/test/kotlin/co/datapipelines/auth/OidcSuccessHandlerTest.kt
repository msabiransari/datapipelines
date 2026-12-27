package co.datapipelines.auth

import co.datapipelines.auth.oauth.AttemptCookie
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import jakarta.servlet.http.Cookie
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
            every { beginPrimaryLogin(any(), any(), any()) } returns
                MfaService.PreSessionStarted("the.mfa.tx.token", MfaChallengePurpose.LOGIN_CHALLENGE, MfaService.CHALLENGE_PATH)
            every { primaryOnlyLogin(any(), any(), any(), any(), any(), any()) } returns null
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
    fun `the browser's waiting application request is handed to the sign-in with and without a code (#1239 round 3)`() {
        every { userService.findOrCreateByEmail(any(), any(), any(), any(), any()) } returns
            UserService.Provisioned(user(), created = false)
        every { mfaService.beginPrimaryLogin(any(), any(), any(), any(), any(), any()) } returns
            MfaService.PreSessionStarted("the.mfa.tx.token", MfaChallengePurpose.LOGIN_CHALLENGE, MfaService.CHALLENGE_PATH)
        val locator = "a".repeat(LOCATOR_LENGTH)
        val request =
            MockHttpServletRequest("GET", "/login/oauth2/code/keycloak").apply { setCookies(Cookie(AttemptCookie.NAME, locator)) }

        val claims = baseClaims(extra = mapOf("email_verified" to true))
        handler().onAuthenticationSuccess(request, MockHttpServletResponse(), authentication(claims))

        verify(exactly = 1) { mfaService.primaryOnlyLogin(any(), LoginMethod.OIDC, "keycloak", any(), any(), locator) }
        verify(exactly = 1) { mfaService.beginPrimaryLogin(any(), LoginMethod.OIDC, "keycloak", any(), any(), locator) }
    }

    @Test
    fun `an absent email_verified claim is refused by default - the provider has not vouched (#187)`() {
        val response = run(baseClaims())

        response.getCookie(MfaTokens.TRANSACTION_COOKIE).shouldBeNull()
        response.redirectedUrl shouldBe "/login?error=oidc_error"
        verify(exactly = 0) { userService.findOrCreateByEmail(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `an absent email_verified claim is refused even when trustEmailWithoutVerifiedClaim is true (#1337 A13)`() {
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

        response.getCookie(MfaTokens.TRANSACTION_COOKIE).shouldBeNull()
        response.redirectedUrl shouldBe "/login?error=oidc_error"
        verify(exactly = 0) { userService.findOrCreateByEmail(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a string claim that is not boolean true is refused on new OIDC claims (#1337 A13)`() {
        for (shape in listOf("yes", "0", "", "verified", "TRUE")) {
            val response = run(baseClaims(extra = mapOf("email_verified" to shape)))

            response.getCookie(MfaTokens.TRANSACTION_COOKIE).shouldBeNull()
            response.redirectedUrl shouldBe "/login?error=oidc_error"
        }
        verify(exactly = 0) { userService.findOrCreateByEmail(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `an unrecognized claim shape is refused even under trustEmailWithoutVerifiedClaim (#1337 A13)`() {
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

        response.getCookie(MfaTokens.TRANSACTION_COOKIE).shouldBeNull()
        response.redirectedUrl shouldBe "/login?error=oidc_error"
        verify(exactly = 0) { userService.findOrCreateByEmail(any(), any(), any(), any(), any()) }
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
                    it["reason"] == OidcSuccessHandler.LINKED_TO_ANOTHER_CREDENTIAL &&
                        it["stored_provider"] == "google" &&
                        it["incoming_provider"] == "keycloak" &&
                        it.keys.none { key -> key.contains("subject") }
                },
            )
        }
        verify(exactly = 0) { mfaService.beginPrimaryLogin(any(), any(), any()) }
    }

    /**
     * #1337 r11 D7: every ownership refusal is one public answer. The redirect and the response are the same for each class;
     * only the audit row's `reason` tells them apart, and no class is answered with `oidc_error`.
     */
    @Test
    fun `every ownership refusal redirects to the same identity_mismatch answer and audits its class`() {
        val directory = mockk<SharedLoginDirectoryPort>(relaxed = true)
        every { directory.findSystemBindingByCredential(any(), any(), any()) } returns null
        // #1337 r17 X3 rule 6: `local_only_account` names a stored placeholder (subject = own address), not the name alone.
        every { userService.isLocalPlaceholderAccount(userId) } returns true
        val classes =
            linkedMapOf<String, () -> Throwable>(
                OidcSuccessHandler.LOCAL_ONLY_ACCOUNT to {
                    IdentityMismatchException(userId, storedProvider = UserService.LOCAL_PROVIDER, incomingProvider = "keycloak")
                },
                OidcSuccessHandler.LINKED_TO_ANOTHER_CREDENTIAL to {
                    IdentityMismatchException(userId, storedProvider = "keycloak", incomingProvider = "keycloak")
                },
                "login_email_unavailable" to { DirectoryReservationConflictException("login_email_unavailable", UUID.randomUUID()) },
                "credential_unavailable" to { DirectoryReservationConflictException("credential_unavailable", UUID.randomUUID()) },
                "identity_side_mismatch" to { DirectoryReservationConflictException("identity_side_mismatch", UUID.randomUUID()) },
                "identity_owner_mismatch" to { DirectoryReservationConflictException("identity_owner_mismatch", UUID.randomUUID()) },
            )
        val answers =
            classes.map { (reason, refusal) ->
                every { userService.claimFederatedLogin(any(), any(), any(), any(), any(), any(), any()) } throws refusal()
                val response = runWithDirectory(directory, baseClaims(extra = mapOf("email_verified" to true)))
                response.getCookie(MfaTokens.TRANSACTION_COOKIE).shouldBeNull()
                verify { auditLogger.log("auth.login.identity_mismatch", any(), any(), any(), any(), match { it["reason"] == reason }) }
                listOf(response.status, response.redirectedUrl, response.headerNames.sorted(), response.cookies.map { it.name })
            }
        answers.distinct() shouldBe listOf(answers.first())
        answers.first()[1] shouldBe "/login?error=identity_mismatch"
        verify(exactly = 0) { auditLogger.log("auth.login.oidc_error", any(), any(), any(), any(), any()) }
        verify(exactly = 0) { mfaService.beginPrimaryLogin(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a local account whose subject is not its own address is linked to another credential, not local only (#1337 r17 X3)`() {
        val directory = mockk<SharedLoginDirectoryPort>(relaxed = true)
        every { directory.findSystemBindingByCredential(any(), any(), any()) } returns null
        every { userService.isLocalPlaceholderAccount(userId) } returns false
        every { userService.claimFederatedLogin(any(), any(), any(), any(), any(), any(), any()) } throws
            IdentityMismatchException(userId, storedProvider = UserService.LOCAL_PROVIDER, incomingProvider = "keycloak")

        runWithDirectory(directory, baseClaims(extra = mapOf("email_verified" to true))).redirectedUrl shouldBe
            "/login?error=identity_mismatch"

        verify {
            auditLogger.log(
                "auth.login.identity_mismatch",
                any(),
                any(),
                any(),
                any(),
                match { it["reason"] == OidcSuccessHandler.LINKED_TO_ANOTHER_CREDENTIAL },
            )
        }
    }

    /**
     * #1337 r17 X3 rule 5 (U6): a provider registered under one of the four reserved names signs nobody in. The callback
     * refuses with `provider_unavailable` before the gate, the directory or the user writer is asked anything.
     */
    @Test
    fun `a sign-in through a provider registered under a reserved name is refused before any lookup`() {
        UserService.RESERVED_PROVIDER_NAMES shouldBe setOf("bootstrap", "local", "system", "key")
        UserService.RESERVED_PROVIDER_NAMES.forEach { reserved ->
            val directory = mockk<SharedLoginDirectoryPort>()
            val providers = mockk<AuthProviderRepository>()
            val gate = mockk<ProviderSignInGate>()
            val strictUsers = mockk<UserService>()
            val handler =
                OidcSuccessHandler(
                    strictUsers,
                    auditLogger,
                    AuthProperties(),
                    ClientAddressResolver(emptyList()),
                    mfaService,
                    providers,
                    gate,
                    sharedLoginDirectory = directory,
                )
            val idToken = OidcIdToken("id-token", Instant.now(), Instant.now().plusSeconds(300), baseClaims(extra = verified()))
            val authorities = listOf(SimpleGrantedAuthority("ROLE_USER"))
            val token = OAuth2AuthenticationToken(DefaultOidcUser(authorities, idToken), authorities, reserved)
            val request = MockHttpServletRequest("GET", "/login/oauth2/code/$reserved")
            request.setAttribute(CookieOAuth2AuthorizationRequestRepository.REQUEST_ATTR_PROVIDER_ID, UUID.randomUUID().toString())
            request.setAttribute(CookieOAuth2AuthorizationRequestRepository.REQUEST_ATTR_PROVIDER_REVISION, "1")
            val response = MockHttpServletResponse()

            handler.onAuthenticationSuccess(request, response, token)

            response.redirectedUrl shouldBe "/login?error=oidc_error"
            response.getCookie(MfaTokens.TRANSACTION_COOKIE).shouldBeNull()
            verify {
                auditLogger.log(
                    "auth.login.oidc_error",
                    any(),
                    any(),
                    any(),
                    any(),
                    match { it["reason"] == "provider_unavailable" && it["provider"] == reserved && it.values.none { v -> v == "sub-1" } },
                )
            }
            verify(exactly = 0) { gate.underPin<Unit>(any(), any(), any()) }
        }
        verify(exactly = 0) { mfaService.beginPrimaryLogin(any(), any(), any(), any(), any()) }
    }

    private fun verified(): Map<String, Any> = mapOf("email_verified" to true)

    @Test
    fun `a subject bound through another registration of the same service is refused with the same answer (#1337 r11 D1)`() {
        val directory = mockk<SharedLoginDirectoryPort>(relaxed = true)
        val otherRegistration = mockk<AuthIdentityBindingRow>(relaxed = true)
        every { otherRegistration.providerId } returns UUID.randomUUID()
        every { otherRegistration.localAccountId } returns userId
        every { directory.findSystemBindingByCredential(any(), any(), any()) } returns otherRegistration

        val response =
            runWithDirectory(directory, baseClaims(extra = mapOf("email_verified" to true)), NamespaceKind.OAUTH2_PROVIDER)

        response.redirectedUrl shouldBe "/login?error=identity_mismatch"
        verify {
            auditLogger.log(
                "auth.login.identity_mismatch",
                userId,
                any(),
                any(),
                any(),
                match { it["reason"] == OidcSuccessHandler.CROSS_REGISTRATION && it.values.none { v -> v == "sub-1" } },
            )
        }
        verify(exactly = 0) { userService.refreshReturningFederated(any(), any(), any(), any()) }
        verify(exactly = 0) { userService.claimFederatedLogin(any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a subject bound through the issuer a reviewed OIDC alias shares is that person's returning sign-in`() {
        val directory = mockk<SharedLoginDirectoryPort>(relaxed = true)
        val issuerRegistration = mockk<AuthIdentityBindingRow>(relaxed = true)
        every { issuerRegistration.providerId } returns UUID.randomUUID()
        every { issuerRegistration.localAccountId } returns userId
        every { issuerRegistration.state } returns DirectoryReservationState.ACTIVE
        every { directory.findSystemBindingByCredential(any(), any(), any()) } returns issuerRegistration
        val identity = mockk<AuthIdentityRow>(relaxed = true)
        every { identity.state } returns DirectoryReservationState.ACTIVE
        every { identity.normalizedEmail } returns "alice@company.com"
        every { directory.findSystemIdentityByAccount(userId) } returns identity
        // The returning write is reached; its own answer is not what this case is about.
        every { userService.refreshReturningFederated(any(), any(), any(), any()) } throws
            DirectoryReservationConflictException("binding_inactive", UUID.randomUUID())

        runWithDirectory(directory, baseClaims(extra = mapOf("email_verified" to true)), NamespaceKind.OIDC_ISSUER)

        verify(exactly = 0) { auditLogger.log("auth.login.identity_mismatch", any(), any(), any(), any(), any()) }
        verify(exactly = 1) { userService.refreshReturningFederated(any(), any(), any(), any()) }
    }

    @Test
    fun `a directory refusal that is not about ownership stays an oidc_error`() {
        val directory = mockk<SharedLoginDirectoryPort>(relaxed = true)
        every { directory.findSystemBindingByCredential(any(), any(), any()) } returns null
        every { userService.claimFederatedLogin(any(), any(), any(), any(), any(), any(), any()) } throws
            DirectoryReservationConflictException("binding_inactive", UUID.randomUUID())

        runWithDirectory(directory, baseClaims(extra = mapOf("email_verified" to true))).redirectedUrl shouldBe
            "/login?error=oidc_error"
        verify(exactly = 0) { auditLogger.log("auth.login.identity_mismatch", any(), any(), any(), any(), any()) }
    }

    /** The callback with a registry, the gate and a shared directory wired: the pinned provider has a verified namespace. */
    private fun runWithDirectory(
        directory: SharedLoginDirectoryPort,
        claims: Map<String, Any>,
        kind: NamespaceKind = NamespaceKind.OIDC_ISSUER,
    ): MockHttpServletResponse {
        val providerId = UUID.randomUUID()
        val row = mockk<AuthProviderRow>(relaxed = true)
        every { row.id } returns providerId
        every { row.revision } returns 1L
        val namespace = mockk<AuthProviderNamespaceRow>(relaxed = true)
        every { namespace.isVerified } returns true
        every { namespace.namespaceKind } returns kind
        every { namespace.namespaceValue } returns "https://sso.test"
        val providers = mockk<AuthProviderRepository>(relaxed = true)
        every { providers.findProviderById(providerId) } returns row
        every { providers.findProviderNamespace(providerId, 1L) } returns namespace
        val gate = mockk<ProviderSignInGate>()
        every { gate.underPin<Unit>(any(), any(), any()) } answers { ProviderSignInGate.Decision.Held(thirdArg<() -> Unit>()()) }
        val handler =
            OidcSuccessHandler(
                userService,
                auditLogger,
                AuthProperties(),
                ClientAddressResolver(emptyList()),
                mfaService,
                providers,
                gate,
                sharedLoginDirectory = directory,
            )
        val request = MockHttpServletRequest("GET", "/login/oauth2/code/keycloak")
        request.setAttribute(CookieOAuth2AuthorizationRequestRepository.REQUEST_ATTR_PROVIDER_ID, providerId.toString())
        request.setAttribute(CookieOAuth2AuthorizationRequestRepository.REQUEST_ATTR_PROVIDER_REVISION, "1")
        val response = MockHttpServletResponse()
        handler.onAuthenticationSuccess(request, response, authentication(claims))
        return response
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
        verify(exactly = 0) { mfaService.beginPrimaryLogin(any(), any(), any()) }
    }

    @Test
    fun `a first social login starts a bound MFA transaction for the newly created member`() {
        val createdUser = user()
        every { userService.findOrCreateByEmail(any(), any(), any(), any(), any()) } returns
            UserService.Provisioned(createdUser, created = true)

        run(baseClaims(extra = mapOf("email_verified" to true)))

        verify(exactly = 1) { mfaService.beginPrimaryLogin(createdUser, LoginMethod.OIDC, "keycloak") }
    }

    @Test
    fun `a returning social login starts a bound MFA transaction for the existing member`() {
        val existingUser = user()
        every { userService.findOrCreateByEmail(any(), any(), any(), any(), any()) } returns
            UserService.Provisioned(existingUser, created = false)

        run(baseClaims(extra = mapOf("email_verified" to true)))

        verify(exactly = 1) { mfaService.beginPrimaryLogin(existingUser, LoginMethod.OIDC, "keycloak") }
    }

    private companion object {
        const val LOCATOR_LENGTH = 43
    }
}
