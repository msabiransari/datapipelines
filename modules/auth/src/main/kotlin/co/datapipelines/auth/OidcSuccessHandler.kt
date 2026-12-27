package co.datapipelines.auth

import co.datapipelines.auth.oauth.AttemptCookie
import jakarta.servlet.http.Cookie
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.security.core.Authentication
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken
import org.springframework.security.oauth2.core.oidc.user.OidcUser
import org.springframework.security.oauth2.core.user.OAuth2User
import org.springframework.security.web.authentication.SimpleUrlAuthenticationSuccessHandler
import java.util.UUID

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
 * [MfaLoginCompletion] (#1237). Where MFA is not required (#1417) that same completion runs right after the callback's
 * own transaction and issues the session.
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
 * | `email_verified` missing or not a boolean `true` (#1337) | `auth.login.oidc_error` | `/login?error=oidc_error` |
 * | `emails-uri` entry: primary row missing or unverified | `auth.login.oidc_error` | `/login?error=oidc_error` |
 * | someone else owns the address or credential (#187, #1337) | `auth.login.identity_mismatch` | `/login?error=identity_mismatch` |
 * | domain not allowlisted | `auth.login.domain_not_allowed` | `/login?error=domain_not_allowed` |
 * | `is_active = false` | `auth.login.user_inactive` | `/login?error=inactive` |
 *
 * The `email_verified` gate (§4.2) is the one that is easy to miss and expensive to
 * get wrong: provisioning is keyed on email, so an unverified self-registered account
 * at the provider would **take over** the existing row for that address. Since #187
 * a MISSING claim counts as UNVERIFIED (fail closed), and since #1337 (A13) no configuration
 * stands in for it: `trust-email-without-verified-claim` (§5.1) no longer opens a first
 * sign-in. The link-once rule (#187) lives in
 * [UserService]: a login whose identity does not match the stored row refuses — an
 * identity is re-linked only by the super admin's explicit reset, never by a login.
 *
 * Ownership (#1337 r11) covers a local-only or differently linked System account, another owner's or side's reservation
 * of the address or credential, and a subject bound through another registration of the same OAuth2 service: one
 * public answer for all, the class only in the audit row.
 *
 * An `oauth2` entry (#655) reaches the same rows through [OAuth2IdentityUserService]: with
 * `emails-uri` the endpoint's primary row decides (`missing_email` / `email_not_verified`)
 * and otherwise the user-info claim does, under the same rule.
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
        if (registrationId in UserService.RESERVED_PROVIDER_NAMES) {
            // #1337 r17 X3 rule 5: a provider registered under a name the system writes itself (a database written by a build
            // before V78) signs nobody in, before any lookup or creation. The answer does not say why.
            rejectOidc(request, response, registrationId, reason = "provider_unavailable")
            return
        }
        val gate = signInGate
        if (gate == null) {
            signIn(claims, registrationId, pin = null, request, response)?.let { finish(it, registrationId, request, response) }
            return
        }
        // The pin, provisioning and challenge creation share one transaction under the provider row's share lock.
        val pin =
            ProviderPin.parse(
                request.getAttribute(CookieOAuth2AuthorizationRequestRepository.REQUEST_ATTR_PROVIDER_ID) as? String,
                request.getAttribute(CookieOAuth2AuthorizationRequestRepository.REQUEST_ATTR_PROVIDER_REVISION) as? String,
            )
        var completed: MfaService.PrimaryOnlyLogin? = null
        val decision = gate.underPin(pin, registrationId) { completed = signIn(claims, registrationId, pin, request, response) }
        if (decision is ProviderSignInGate.Decision.Refused) {
            rejectOidc(request, response, registrationId, reason = "provider_unavailable")
            return
        }
        // After the gate's transaction: the completion resolves the workspace with no lock and no connection held (#1293).
        completed?.let { finish(it, registrationId, request, response) }
    }

    /**
     * #1417: finishes a sign-in that owes no authenticator step. The completion checks the account, its directory identity,
     * the provider and the binding again, so a change since the callback began refuses it here.
     */
    private fun finish(
        login: MfaService.PrimaryOnlyLogin,
        registrationId: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        val session =
            try {
                mfaService.completePrimaryOnly(login, clientAddressResolver.clientAddressOf(request), request.getHeader("User-Agent"))
            } catch (e: SessionInvalidException) {
                logger.info("Provider sign-in refused at completion: ${e.message}")
                response.addCookie(MfaTokens.clearedSessionCookie(authProperties))
                rejectOidc(request, response, registrationId, reason = "sign_in_no_longer_valid")
                return
            }
        response.addCookie(sessionCookie(session.jwt, authProperties))
        redirectStrategy.sendRedirect(request, response, session.returnTo)
    }

    @Suppress("ReturnCount") // each refusal answers the browser itself and ends the sign-in
    private fun signIn(
        claims: Map<String, Any>,
        registrationId: String,
        pin: ProviderPin?,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): MfaService.PrimaryOnlyLogin? {
        val providerSubject = (claims["sub"] as? String)?.takeIf { it.isNotBlank() }
        if (providerSubject == null) {
            rejectOidc(request, response, registrationId, reason = "missing_subject")
            return null
        }
        val credential = resolveVerifiedCredential(registrationId, pin, providerSubject)
        if (sharedLoginDirectory != null && providerRepository != null) {
            if (credential == null) {
                rejectOidc(request, response, registrationId, reason = "provider_namespace_unverified")
                return null
            }
            return signInWithSharedDirectory(claims, registrationId, pin, credential, request, response)
        }
        // Slice/unit-test path without a shared directory: enforce A13 verification rules on unknown OIDC claims.
        val email = validatedEmailOrReject(claims, registrationId, request, response) ?: return null
        val displayName = claims["name"] as String? ?: email
        val pictureUrl = claims["picture"] as String?
        val provisioned =
            provisionOrRedirect(email, displayName, pictureUrl, registrationId, providerSubject, null, request, response) ?: return null
        return completePrimaryLogin(provisioned, registrationId, pin, request, response)
    }

    @Suppress("ReturnCount") // each refusal answers the browser itself and ends the sign-in
    private fun signInWithSharedDirectory(
        claims: Map<String, Any>,
        registrationId: String,
        pin: ProviderPin?,
        credential: VerifiedCredentialInput,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): MfaService.PrimaryOnlyLogin? {
        val dir = requireNotNull(sharedLoginDirectory)
        // R6.1/A13: look up trusted namespace and exact subject FIRST.
        val existingBinding =
            dir.findSystemBindingByCredential(credential.namespaceKind, credential.namespaceValue, credential.subject)
        if (existingBinding != null && !credential.mayUseBindingOf(existingBinding.providerId)) {
            // #1337 r11 D1: the person's subject is bound through another registration of the same OAuth2 service. A second
            // sign-in method needs an explicit same-account link, so the credential is neither re-bound nor accepted here.
            refuseIdentityMismatch(request, response, registrationId, CROSS_REGISTRATION, existingBinding.localAccountId)
            return null
        }
        if (existingBinding != null) {
            return handleReturningBoundCredential(existingBinding, claims, registrationId, pin, credential, request, response)
        }
        val email = validatedEmailOrReject(claims, registrationId, request, response) ?: return null
        val displayName = claims["name"] as String? ?: email
        val pictureUrl = claims["picture"] as String?
        val provisioned =
            provisionOrRedirect(email, displayName, pictureUrl, registrationId, credential.subject, credential, request, response)
                ?: return null
        return completePrimaryLogin(provisioned, registrationId, pin, request, response)
    }

    @Suppress("ReturnCount") // each refusal answers the browser itself and ends the sign-in
    private fun handleReturningBoundCredential(
        binding: AuthIdentityBindingRow,
        claims: Map<String, Any>,
        registrationId: String,
        pin: ProviderPin?,
        credential: VerifiedCredentialInput,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): MfaService.PrimaryOnlyLogin? {
        val identity = sharedLoginDirectory?.findSystemIdentityByAccount(binding.localAccountId)
        if (DirectoryReservationState.DISABLED in listOf(binding.state, identity?.state)) {
            refuseInactive(binding.localAccountId, request, response)
            return null
        }
        if (binding.state != DirectoryReservationState.ACTIVE) {
            rejectOidc(request, response, registrationId, reason = "identity_binding_inactive")
            return null
        }
        if (identity == null || identity.state != DirectoryReservationState.ACTIVE) {
            rejectOidc(request, response, registrationId, reason = "identity_inactive")
            return null
        }
        // Known active credentials retain their UUID and canonical email on contact change, under current domain checks.
        if (domainRefused(identity.normalizedEmail, request, response)) return null
        val displayName = claims["name"] as String? ?: identity.normalizedEmail
        val pictureUrl = claims["picture"] as String?
        val provisioned =
            try {
                userService.refreshReturningFederated(credential, displayName, pictureUrl)
            } catch (e: DirectoryReservationConflictException) {
                rejectDirectoryRefusal(request, response, registrationId, e, binding.localAccountId)
                return null
            }
        return completePrimaryLogin(provisioned, registrationId, pin, request, response)
    }

    private fun resolveVerifiedCredential(
        registrationId: String,
        pin: ProviderPin?,
        subject: String,
    ): VerifiedCredentialInput? {
        val repo = providerRepository ?: return null
        val row = pin?.let { repo.findProviderById(it.id) } ?: repo.findProviderByRegistrationId(registrationId) ?: return null
        val ns = repo.findProviderNamespace(row.id, row.revision)?.takeIf { it.isVerified } ?: return null
        return VerifiedCredentialInput(
            providerId = row.id,
            providerRevision = row.revision,
            namespaceKind = ns.namespaceKind,
            namespaceValue = ns.namespaceValue,
            subject = subject,
        )
    }

    private fun validatedEmailOrReject(
        claims: Map<String, Any>,
        registrationId: String,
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

                claimsUnverifiedOrRedirect(claims, registrationId, request, response) -> {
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
     * #1337 R6.1/A13 `email_verified` gate for unknown credentials (including the first claim of a bootstrap/reset
     * reservation): only a JSON boolean `true` counts, and `trust_email_without_verified_claim` is ignored. An OAuth 2.0
     * provider passes through its own evidence, for which [OAuth2IdentityUserService] produces that same boolean.
     */
    private fun claimsUnverifiedOrRedirect(
        claims: Map<String, Any>,
        registrationId: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): Boolean {
        if (claims["email_verified"] != true) {
            val email = LoginEmailNormalizer.normalizeOrNull(claims["email"] as? String)
            rejectOidc(request, response, registrationId, reason = "email_not_verified", email = email)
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
            // #1337 r17 X3 rule 6: `local` is a local-only account only as a placeholder (its subject is its own address).
            val localOnly = e.storedProvider == UserService.LOCAL_PROVIDER && userService.isLocalPlaceholderAccount(e.userId)
            val reason = if (localOnly) LOCAL_ONLY_ACCOUNT else LINKED_TO_ANOTHER_CREDENTIAL
            refuseIdentityMismatch(request, response, provider, reason, e.userId, storedProvider = e.storedProvider)
            null
        } catch (e: DirectoryReservationConflictException) {
            rejectDirectoryRefusal(request, response, provider, e, userId = null)
            null
        }

    /** A directory refusal: an ownership collision gets the one public answer (D7); anything else stays an `oidc_error`. */
    private fun rejectDirectoryRefusal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        registrationId: String,
        refusal: DirectoryReservationConflictException,
        userId: UUID?,
    ) {
        if (refusal.reasonCode in OWNERSHIP_REFUSALS) {
            refuseIdentityMismatch(request, response, registrationId, refusal.reasonCode, userId)
        } else {
            rejectOidc(request, response, registrationId, reason = refusal.reasonCode)
        }
    }

    /**
     * The one public answer to every ownership collision at sign-in (#1337 r11 D7): a System account that is local-only or
     * linked to another credential, an address or credential another owner or side reserved, and a subject bound through
     * another registration all redirect to the same `identity_mismatch` banner, which names no side, owner or account state.
     * The audit row keeps the class as `reason`, the registration the person used and, for a System account, its id and
     * stored provider; never the subject and never anything of another side.
     */
    @Suppress("LongParameterList")
    private fun refuseIdentityMismatch(
        request: HttpServletRequest,
        response: HttpServletResponse,
        registrationId: String,
        reason: String,
        userId: UUID?,
        storedProvider: String? = null,
    ) {
        auditLogger.log(
            event = "auth.login.identity_mismatch",
            userId = userId,
            sourceIp = clientAddressResolver.clientAddressOf(request),
            details =
                mapOf(
                    "reason" to reason,
                    "stored_provider" to storedProvider,
                    "incoming_provider" to registrationId,
                ),
        )
        redirectStrategy.sendRedirect(request, response, "/login?error=identity_mismatch")
    }

    /**
     * Hands off a verified primary OIDC/OAuth2 login into the bound MFA pre-session (#1237, #1337), or returns the login for
     * [finish] when no authenticator step follows (#1417).
     */
    private fun completePrimaryLogin(
        provisioned: UserService.Provisioned,
        registrationId: String,
        pin: ProviderPin?,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): MfaService.PrimaryOnlyLogin? {
        val user = provisioned.user
        if (!user.isActive) {
            refuseInactive(user.id, request, response)
            return null
        }
        mfaService
            .primaryOnlyLogin(user, LoginMethod.OIDC, registrationId, pin, provisioned.bindingPin, AttemptCookie.read(request))
            ?.let { return it }
        response.addCookie(MfaTokens.clearedSessionCookie(authProperties))
        val started =
            mfaService.beginPrimaryLogin(
                user = user,
                loginMethod = LoginMethod.OIDC,
                provider = registrationId,
                providerPin = pin,
                bindingPin = provisioned.bindingPin,
                attemptLocator = AttemptCookie.read(request),
            )
        response.addCookie(MfaTokens.transactionCookie(started.rawToken, authProperties))
        redirectStrategy.sendRedirect(request, response, started.redirectPath)
        return null
    }

    /** The person proved the credential of a deactivated account: they are told so, as before the directory (§4.2). */
    private fun refuseInactive(
        userId: UUID,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        auditLogger.log("auth.login.user_inactive", userId = userId, sourceIp = clientAddressResolver.clientAddressOf(request))
        redirectStrategy.sendRedirect(request, response, "/login?error=inactive")
    }

    private fun rejectOidc(
        request: HttpServletRequest,
        response: HttpServletResponse,
        registrationId: String,
        reason: String,
        email: String? = null,
    ) {
        auditLogger.log(
            event = "auth.login.oidc_error",
            sourceIp = clientAddressResolver.clientAddressOf(request),
            details = mapOf("reason" to reason, "provider" to registrationId, "email" to email),
        )
        redirectStrategy.sendRedirect(request, response, "/login?error=oidc_error")
    }

    companion object {
        const val SESSION_COOKIE = "dp_session"

        /** Audit `reason` of a subject bound through another registration of the same OAuth2 service (D1). */
        const val CROSS_REGISTRATION = "cross_registration"

        /** Audit `reason` of an address whose System account signs in with a password only. */
        const val LOCAL_ONLY_ACCOUNT = "local_only_account"

        /** Audit `reason` of an address whose System account is linked to another provider credential. */
        const val LINKED_TO_ANOTHER_CREDENTIAL = "linked_to_another_credential"

        /**
         * Directory reason codes that mean another owner holds the address or the credential (`SharedLoginDirectoryReasons`
         * in modules/authorization, which this module does not depend on): each gets the one ownership answer.
         */
        private val OWNERSHIP_REFUSALS =
            setOf("login_email_unavailable", "credential_unavailable", "identity_owner_mismatch", "identity_side_mismatch")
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
