package co.datapipelines.auth

import jakarta.servlet.http.Cookie
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.security.core.Authentication
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken
import org.springframework.security.oauth2.core.oidc.user.OidcUser
import org.springframework.security.oauth2.core.user.OAuth2User
import org.springframework.security.web.authentication.SimpleUrlAuthenticationSuccessHandler

/**
 * Provider login callback (auth.md §5.5, §5B). Fully provider-agnostic — reads
 * `authorizedClientRegistrationId` (whatever the deployment named the provider) and
 * the login's identity claims — the ID token of an OIDC login, or the user-info attributes
 * [OAuth2IdentityUserService] shaped for an OAuth 2.0 login (#655) — provisions/links the
 * user, clears any stale `dp_session`, opens a 5-minute MFA pre-session (`dp_mfa_tx`,
 * HttpOnly, Secure, **SameSite=Lax**, path `/auth/mfa`), and redirects into the authenticator
 * step (`/auth/mfa/enroll` or `/auth/mfa/challenge`). It never issues `dp_session` directly:
 * workspace resolution, invitation materialisation, the first-login ops notice, `last_login_at`,
 * `auth.login.success`, and assured `dp_session` minting wait for verified TOTP completion in
 * [MfaLoginCompletion] (#1237).
 *
 * `SameSite=Lax`, not Strict, stays on both `dp_mfa_tx` and the post-MFA `dp_session` (T33,
 * observed live 2026-08-28): the callback arrives over the cross-site redirect chain from the IdP,
 * where Strict withholds the cookie — and a reload of that landing re-uses the cross-site
 * initiator, so the user stays logged out forever. The full reasoning is at [sessionCookie].
 *
 * ## Rejection paths (§4.2/§4.3) — each audited, each issuing NO session or pre-session cookie
 * | Condition | Audit event | Redirect |
 * |---|---|---|
 * | no `email` claim | `auth.login.oidc_error` | `/login?error=oidc_error` |
 * | `email_verified: false` | `auth.login.oidc_error` | `/login?error=oidc_error` |
 * | `email_verified` MISSING (unless the provider's trust knob, §5.1) | `auth.login.oidc_error` | `/login?error=oidc_error` |
 * | `emails-uri` entry: primary row missing or unverified (knob ignored) | `auth.login.oidc_error` | `/login?error=oidc_error` |
 * | stored identity differs from the incoming one (#187) | `auth.login.identity_mismatch` | `/login?error=identity_mismatch` |
 * | domain not allowlisted | `auth.login.domain_not_allowed` | `/login?error=domain_not_allowed` |
 * | `is_active = false` | `auth.login.user_inactive` | `/login?error=inactive` |
 *
 * The `email_verified` gate (§4.2) is the one that is easy to miss and expensive to
 * get wrong: provisioning is keyed on email, so an unverified self-registered account
 * at the provider would **take over** the existing row for that address. Since #187
 * a MISSING claim counts as UNVERIFIED (fail closed); an IdP that never emits the
 * claim must be trusted explicitly, per provider, with
 * `trust-email-without-verified-claim` (§5.1) — and each such acceptance is audited
 * (`auth.login.email_verified_assumed`). The link-once rule (#187) lives in
 * [UserService]: a login whose identity does not match the stored row refuses — an
 * identity is re-linked only by the super admin's explicit reset, never by a login.
 *
 * An `oauth2` entry (#655) reaches the same rows through [OAuth2IdentityUserService]: with
 * `emails-uri` the endpoint's primary row decides (`missing_email` / `email_not_verified`)
 * and the knob is not consulted; without it, the first three rows apply, knob included.
 */
class OidcSuccessHandler(
    private val userService: UserService,
    private val auditLogger: AuditLogger,
    private val authProperties: AuthProperties,
    private val clientAddressResolver: ClientAddressResolver,
    private val mfaService: MfaService,
    private val providerRepository: AuthProviderRepository? = null,
    private val signInGate: ProviderSignInGate? = null,
    private val sharedLoginDirectory: SharedLoginDirectoryPort? = null,
) : SimpleUrlAuthenticationSuccessHandler() {
    init {
        require(providerRepository == null || signInGate != null) { "A provider registry needs the sign-in gate (R5-D2)" }
    }

    override fun onAuthenticationSuccess(
        request: HttpServletRequest,
        response: HttpServletResponse,
        authentication: Authentication,
    ) {
        val claims = identityClaims(authentication.principal)
        val registrationId = (authentication as OAuth2AuthenticationToken).authorizedClientRegistrationId
        val gate = signInGate
        if (gate == null) {
            signIn(claims, registrationId, pin = null, request, response)
            return
        }
        // The pin, provisioning and challenge creation share one transaction under the provider row's share lock.
        val pin =
            ProviderPin.parse(
                request.getAttribute(CookieOAuth2AuthorizationRequestRepository.REQUEST_ATTR_PROVIDER_ID) as? String,
                request.getAttribute(CookieOAuth2AuthorizationRequestRepository.REQUEST_ATTR_PROVIDER_REVISION) as? String,
            )
        val decision = gate.underPin(pin, registrationId) { signIn(claims, registrationId, pin, request, response) }
        if (decision is ProviderSignInGate.Decision.Refused) {
            rejectOidc(request, response, registrationId, reason = "provider_unavailable")
        }
    }

    private fun signIn(
        claims: Map<String, Any>,
        registrationId: String,
        pin: ProviderPin?,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        val providerSubject = (claims["sub"] as? String)?.takeIf { it.isNotBlank() }
        if (providerSubject == null) {
            rejectOidc(request, response, registrationId, reason = "missing_subject")
            return
        }
        val credential = resolveVerifiedCredential(registrationId, pin, providerSubject)
        if (sharedLoginDirectory != null && providerRepository != null) {
            if (credential == null) {
                rejectOidc(request, response, registrationId, reason = "provider_namespace_unverified")
                return
            }
            signInWithSharedDirectory(claims, registrationId, pin, credential, request, response)
            return
        }
        // Slice/unit-test path without a shared directory: enforce A13 verification rules on unknown OIDC claims.
        val email = validatedEmailOrReject(claims, registrationId, isOAuth2 = isOAuth2Provider(registrationId), request, response) ?: return
        val displayName = claims["name"] as String? ?: email
        val pictureUrl = claims["picture"] as String?
        val provisioned =
            provisionOrRedirect(email, displayName, pictureUrl, registrationId, providerSubject, null, request, response) ?: return
        completePrimaryLogin(provisioned, registrationId, pin, request, response)
    }

    private fun signInWithSharedDirectory(
        claims: Map<String, Any>,
        registrationId: String,
        pin: ProviderPin?,
        credential: VerifiedCredentialInput,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        val dir = requireNotNull(sharedLoginDirectory)
        // R6.1/A13: look up trusted namespace and exact subject FIRST.
        val existingBinding =
            dir.findSystemBindingByCredential(credential.namespaceKind, credential.namespaceValue, credential.subject)
        if (existingBinding != null) {
            handleReturningBoundCredential(existingBinding, claims, registrationId, pin, credential, request, response)
            return
        }
        val isOAuth2 = isOAuth2Provider(registrationId)
        val email = validatedEmailOrReject(claims, registrationId, isOAuth2 = isOAuth2, request, response) ?: return
        val displayName = claims["name"] as String? ?: email
        val pictureUrl = claims["picture"] as String?
        val provisioned =
            provisionOrRedirect(email, displayName, pictureUrl, registrationId, credential.subject, credential, request, response) ?: return
        completePrimaryLogin(provisioned, registrationId, pin, request, response)
    }

    private fun handleReturningBoundCredential(
        binding: AuthIdentityBindingRow,
        claims: Map<String, Any>,
        registrationId: String,
        pin: ProviderPin?,
        credential: VerifiedCredentialInput,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        if (binding.state != DirectoryReservationState.ACTIVE) {
            rejectOidc(request, response, registrationId, reason = "identity_binding_inactive")
            return
        }
        val identity = sharedLoginDirectory?.findSystemIdentityByAccount(binding.localAccountId)
        if (identity == null || identity.state != DirectoryReservationState.ACTIVE) {
            rejectOidc(request, response, registrationId, reason = "identity_inactive")
            return
        }
        // Known active credentials retain their UUID and canonical email on contact change, under current domain checks.
        if (domainRefused(identity.normalizedEmail, request, response)) return
        val displayName = claims["name"] as String? ?: identity.normalizedEmail
        val pictureUrl = claims["picture"] as String?
        val provisioned =
            try {
                userService.refreshReturningFederated(credential, displayName, pictureUrl)
            } catch (e: DirectoryReservationConflictException) {
                rejectOidc(request, response, registrationId, reason = e.reasonCode)
                return
            }
        completePrimaryLogin(provisioned, registrationId, pin, request, response)
    }

    private fun resolveVerifiedCredential(
        registrationId: String,
        pin: ProviderPin?,
        subject: String,
    ): VerifiedCredentialInput? {
        val repo = providerRepository ?: return null
        val row = pin?.let { repo.findProviderById(it.id) } ?: repo.findProviderByRegistrationId(registrationId) ?: return null
        val ns = repo.findProviderNamespace(row.id, row.revision) ?: return null
        if (!ns.isVerified) return null
        return VerifiedCredentialInput(
            providerId = row.id,
            providerRevision = row.revision,
            namespaceKind = ns.namespaceKind,
            namespaceValue = ns.namespaceValue,
            subject = subject,
        )
    }

    private fun isOAuth2Provider(registrationId: String): Boolean {
        val registryRow = providerRepository?.findProviderByRegistrationId(registrationId)
        if (registryRow != null) return registryRow.protocol == AuthProviderRow.PROTOCOL_OAUTH2
        return authProperties.oidcProvider(registrationId)?.protocol == AuthProperties.Provider.PROTOCOL_OAUTH2
    }

    private fun validatedEmailOrReject(
        claims: Map<String, Any>,
        registrationId: String,
        isOAuth2: Boolean,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): String? {
        val email = LoginEmailNormalizer.normalizeOrNull(claims["email"] as? String)
        val valid =
            when {
                email == null -> {
                    rejectOidc(request, response, registrationId, reason = "missing_email")
                    false
                }

                claimsUnverifiedOrRedirect(claims, registrationId, isOAuth2, request, response) -> {
                    false
                }

                domainRefused(email, request, response) -> {
                    false
                }

                else -> {
                    true
                }
            }
        return if (valid) email else null
    }

    /**
     * The identity the login presents (#655): an OIDC login's ID-token claims, or an OAuth 2.0
     * login's user-info attributes as [OAuth2IdentityUserService] shaped them (`sub`, `email`,
     * `email_verified`, `name`, `picture`). Everything after this point is one code path.
     */
    private fun identityClaims(principal: Any?): Map<String, Any> =
        when (principal) {
            is OidcUser -> principal.idToken.claims
            is OAuth2User -> principal.attributes
            else -> error("Provider login produced a ${principal?.javaClass?.name} principal, not an OAuth2User")
        }

    /** The §4.3 allowlist gate — false when the login may proceed; redirects on refusal. */
    private fun domainRefused(
        email: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): Boolean {
        if (authProperties.isDomainAllowed(email)) return false
        auditLogger.log(
            "auth.login.domain_not_allowed",
            sourceIp = clientAddressResolver.clientAddressOf(request),
            details = mapOf("email" to email),
        )
        redirectStrategy.sendRedirect(request, response, "/login?error=domain_not_allowed")
        return true
    }

    /**
     * #1337 R6.1/A13 `email_verified` gate for unknown credentials (including first claim of a
     * bootstrap/reset reservation):
     * - OIDC strictly requires boolean `email_verified == true` and ignores `trust_email_without_verified_claim`.
     * - OAuth 2.0 preserves independent verified email evidence (including the verified primary email
     *   from `emails_uri`, where [OAuth2IdentityUserService] produces boolean `true`).
     */
    private fun claimsUnverifiedOrRedirect(
        claims: Map<String, Any>,
        registrationId: String,
        isOAuth2: Boolean,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): Boolean {
        val claim = claims["email_verified"]
        val verified =
            if (isOAuth2) {
                claim == true
            } else {
                // OIDC unknown claim: strictly boolean true; trust_email_without_verified_claim is ignored (A13).
                claim == true
            }
        if (!verified) {
            rejectOidc(request, response, registrationId, reason = "email_not_verified")
            return true
        }
        return false
    }

    /**
     * Provision-or-refuse (#187, #1337): routes through the shared login directory when wired.
     * Refuses occupied local-only accounts, wrong-side claims, tombstoned bindings and inactive rows generically.
     */
    @Suppress("LongParameterList")
    private fun provisionOrRedirect(
        email: String,
        displayName: String,
        pictureUrl: String?,
        provider: String,
        providerSubject: String,
        credential: VerifiedCredentialInput?,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): UserService.Provisioned? =
        try {
            if (credential != null && sharedLoginDirectory != null) {
                userService.claimFederatedLogin(
                    email = email,
                    displayName = displayName,
                    pictureUrl = pictureUrl,
                    provider = provider,
                    providerSubject = providerSubject,
                    credential = credential,
                )
            } else {
                userService.findOrCreateByEmail(
                    email = email,
                    displayName = displayName,
                    pictureUrl = pictureUrl,
                    provider = provider,
                    providerSubject = providerSubject,
                )
            }
        } catch (e: IdentityMismatchException) {
            auditLogger.log(
                event = "auth.login.identity_mismatch",
                userId = e.userId,
                sourceIp = clientAddressResolver.clientAddressOf(request),
                details =
                    mapOf(
                        "stored_provider" to e.storedProvider,
                        "incoming_provider" to e.incomingProvider,
                    ),
            )
            redirectStrategy.sendRedirect(request, response, "/login?error=identity_mismatch")
            null
        } catch (e: DirectoryReservationConflictException) {
            rejectOidc(request, response, provider, reason = e.reasonCode)
            null
        }

    /**
     * Hands off a verified primary OIDC/OAuth2 login into the bound MFA pre-session (#1237, #1337).
     */
    private fun completePrimaryLogin(
        provisioned: UserService.Provisioned,
        registrationId: String,
        pin: ProviderPin?,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        val user = provisioned.user
        if (!user.isActive) {
            auditLogger.log("auth.login.user_inactive", userId = user.id, sourceIp = clientAddressResolver.clientAddressOf(request))
            redirectStrategy.sendRedirect(request, response, "/login?error=inactive")
            return
        }
        response.addCookie(MfaTokens.clearedSessionCookie(authProperties))
        val started =
            mfaService.beginPrimaryLogin(
                user = user,
                loginMethod = LoginMethod.OIDC,
                provider = registrationId,
                providerPin = pin,
                authBindingId = provisioned.bindingId,
                authBindingRevision = provisioned.bindingRevision,
            )
        response.addCookie(MfaTokens.transactionCookie(started.rawToken, authProperties))
        redirectStrategy.sendRedirect(request, response, started.redirectPath)
    }

    private fun rejectOidc(
        request: HttpServletRequest,
        response: HttpServletResponse,
        registrationId: String,
        reason: String,
    ) {
        auditLogger.log(
            event = "auth.login.oidc_error",
            sourceIp = clientAddressResolver.clientAddressOf(request),
            details = mapOf("reason" to reason, "provider" to registrationId),
        )
        redirectStrategy.sendRedirect(request, response, "/login?error=oidc_error")
    }

    companion object {
        const val SESSION_COOKIE = "dp_session"
    }
}

/**
 * The `dp_session` cookie, built once for every minter (login and the UI workspace
 * switcher re-stamp the same cookie): HttpOnly, path `/`, TTL the JWT's, SameSite=Lax
 * — and `Secure` keyed off [AuthProperties.secureCookies] (T33): `https` base-url (or
 * none) keeps the flag, an explicit `http://` base-url drops it so local login works.
 *
 * SameSite stays **Lax, not Strict**: the post-login landing arrives over the cross-site
 * redirect chain from the IdP, where Strict withholds the cookie — and a browser reload
 * of that landing re-uses the cross-site initiator, so the user stays logged out forever
 * (observed live 2026-08-28, T33). Lax still withholds the cookie on cross-site POSTs;
 * CSRF covers state changes (§8.4).
 */
private const val SECONDS_PER_HOUR = 3600L

fun sessionCookie(
    jwt: String,
    authProperties: AuthProperties,
    maxAgeSeconds: Int = (authProperties.jwt.ttlHours * SECONDS_PER_HOUR).toInt(),
): Cookie =
    Cookie(OidcSuccessHandler.SESSION_COOKIE, jwt).apply {
        isHttpOnly = true
        secure = authProperties.secureCookies()
        path = "/"
        maxAge = maxAgeSeconds.coerceAtLeast(1)
        setAttribute("SameSite", "Lax")
    }
