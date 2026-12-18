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
            signIn(claims, registrationId, pin = null, request, response)?.let { sendMfaHandoff(it, request, response) }
            return
        }
        // The pin, provisioning and challenge creation share one transaction under the provider row's share lock.
        val pin =
            ProviderPin.parse(
                request.getAttribute(CookieOAuth2AuthorizationRequestRepository.REQUEST_ATTR_PROVIDER_ID) as? String,
                request.getAttribute(CookieOAuth2AuthorizationRequestRepository.REQUEST_ATTR_PROVIDER_REVISION) as? String,
            )
        val decision = gate.underPin(pin, registrationId) { signIn(claims, registrationId, pin, request, response) }
        when (decision) {
            is ProviderSignInGate.Decision.Refused -> rejectOidc(request, response, registrationId, reason = "provider_unavailable")
            is ProviderSignInGate.Decision.Held -> decision.value?.let { sendMfaHandoff(it, request, response) }
        }
    }

    private fun signIn(
        claims: Map<String, Any>,
        registrationId: String,
        pin: ProviderPin?,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): MfaService.PreSessionStarted? {
        // §4.2: lowercase at the boundary, so allowlist, audit and provisioning all
        // see the one canonical form of the address.
        val email = validatedEmailOrReject(claims, registrationId, request, response) ?: return null
        val displayName = claims["name"] as String? ?: email
        val pictureUrl = claims["picture"] as String?
        val providerSubject = claims["sub"] as String

        val user =
            provisionOrRedirect(email, displayName, pictureUrl, registrationId, providerSubject, request, response)?.user ?: return null
        return startPrimaryLogin(user, registrationId, pin, request, response)
    }

    private fun validatedEmailOrReject(
        claims: Map<String, Any>,
        registrationId: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): String? {
        val email = (claims["email"] as String?)?.trim()?.lowercase()
        val valid =
            when {
                email.isNullOrEmpty() -> {
                    rejectOidc(request, response, registrationId, reason = "missing_email")
                    false
                }

                claimsUnverifiedOrRedirect(claims, registrationId, email, request, response) -> {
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
     * The §4.2 `email_verified` gate (#187) — false when the login may proceed. Default is
     * to treat a MISSING claim as unverified; a claim PRESENT and false is refused whatever
     * the provider's trust knob says. An acceptance UNDER THE KNOB is audited here, once per
     * login, so an audit can tell "vouched" from "assumed".
     */
    private fun claimsUnverifiedOrRedirect(
        claims: Map<String, Any>,
        registrationId: String,
        email: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): Boolean {
        // #655 & #1293: check registry row first (when backed by DB), falling back to config for slice tests.
        val registryRow = providerRepository?.findProviderByRegistrationId(registrationId)
        val trustWithoutClaim =
            if (registryRow != null) {
                registryRow.emailsUri.isNullOrBlank() && registryRow.trustEmailWithoutVerifiedClaim
            } else {
                val provider = authProperties.oidcProvider(registrationId)
                provider != null && provider.emailsUri.isNullOrBlank() && provider.trustEmailWithoutVerifiedClaim
            }
        if (isEmailUnverified(claims["email_verified"], trustWithoutClaim)) {
            rejectOidc(request, response, registrationId, reason = "email_not_verified", email = email)
            return true
        }
        if (trustWithoutClaim && !isVerifiedClaim(claims["email_verified"])) {
            // The knob carried the decision — absent claim OR a shape this code does not
            // recognise. Both are "the provider did not vouch", and both are audited.
            auditLogger.log(
                event = "auth.login.email_verified_assumed",
                sourceIp = clientAddressResolver.clientAddressOf(request),
                details =
                    mapOf(
                        "provider" to registrationId,
                        "email" to email,
                        "claim" to if (claims["email_verified"] == null) "absent" else "unrecognized",
                    ),
            )
        }
        return false
    }

    /**
     * Provision-or-refuse (#187): the stored identity must be the bootstrap placeholder or
     * the SAME `(provider, provider_subject)`. Anything else is the mismatch refusal —
     * nothing was changed; the audit names the two PROVIDERS and never the subject values.
     * Null means the redirect has been sent.
     */
    private fun provisionOrRedirect(
        email: String,
        displayName: String,
        pictureUrl: String?,
        provider: String,
        providerSubject: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): UserService.Provisioned? =
        try {
            userService.findOrCreateByEmail(
                email = email,
                displayName = displayName,
                pictureUrl = pictureUrl,
                provider = provider,
                providerSubject = providerSubject,
            )
        } catch (e: IdentityMismatchException) {
            auditLogger.log(
                event = "auth.login.identity_mismatch",
                userId = e.userId,
                sourceIp = clientAddressResolver.clientAddressOf(request),
                details =
                    mapOf(
                        "stored_provider" to e.storedProvider,
                        "incoming_provider" to e.incomingProvider,
                        "email" to email,
                    ),
            )
            redirectStrategy.sendRedirect(request, response, "/login?error=identity_mismatch")
            null
        }

    /**
     * Creates the bound MFA pre-session (#1237) while the provider pin still holds. Workspace resolution,
     * new-user notices, last login, the success audit and session minting wait for verified TOTP.
     */
    private fun startPrimaryLogin(
        user: User,
        registrationId: String,
        pin: ProviderPin?,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): MfaService.PreSessionStarted? {
        if (!user.isActive) {
            auditLogger.log("auth.login.user_inactive", userId = user.id, sourceIp = clientAddressResolver.clientAddressOf(request))
            redirectStrategy.sendRedirect(request, response, "/login?error=inactive")
            return null
        }
        return mfaService.beginPrimaryLogin(
            user = user,
            loginMethod = LoginMethod.OIDC,
            provider = registrationId,
            providerPin = pin,
        )
    }

    /** The browser can follow the redirect as soon as it is sent. Publish the cookies after the challenge commits. */
    private fun sendMfaHandoff(
        started: MfaService.PreSessionStarted,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        response.addCookie(MfaTokens.clearedSessionCookie(authProperties))
        response.addCookie(MfaTokens.transactionCookie(started.rawToken, authProperties))
        redirectStrategy.sendRedirect(request, response, started.redirectPath)
    }

    /**
     * True when the login must NOT proceed on the strength of this claim (#187).
     * Absent → UNVERIFIED by default — the fail-closed reading of §4.2: provisioning is
     * keyed on email, and a provider that stays silent has not vouched for the address.
     * An IdP that never emits the claim is trusted only through its explicit
     * `trust-email-without-verified-claim` knob (§5.1), which this function takes as
     * [trustWithoutVerifiedClaim]. A claim that is PRESENT and false is refused whatever
     * the knob says. The claim arrives as a JSON boolean from most providers and as the
     * string `"true"`/`"false"` from a few, so both are honored; any other shape — a
     * number, an object, a string such as `"yes"` — is treated as absent (knob-aware),
     * never as verified.
     */
    private fun isEmailUnverified(
        claim: Any?,
        trustWithoutVerifiedClaim: Boolean,
    ): Boolean =
        when (claim) {
            null -> !trustWithoutVerifiedClaim
            is Boolean -> !claim
            is String -> stringClaimUnverified(claim, trustWithoutVerifiedClaim)
            else -> !trustWithoutVerifiedClaim
        }

    /**
     * `"true"` verifies, `"false"` refuses; any other string (`"yes"`, `"0"`, `""`) is not a
     * verification — knob-aware like an absent claim, never read as verified (#187 review).
     */
    private fun stringClaimUnverified(
        claim: String,
        trustWithoutVerifiedClaim: Boolean,
    ): Boolean =
        if (claim.equals("true", ignoreCase = true)) {
            false
        } else if (claim.equals("false", ignoreCase = true)) {
            true
        } else {
            !trustWithoutVerifiedClaim
        }

    /** The two shapes that mean "verified": JSON `true` or the string `"true"`. */
    private fun isVerifiedClaim(claim: Any?): Boolean = claim == true || (claim is String && claim.equals("true", ignoreCase = true))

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
