package co.datapipelines.auth

import co.datapipelines.auth.oauth.ManagementSession
import co.datapipelines.auth.oauth.PresentedSignIn
import co.datapipelines.auth.oauth.SignInPin
import co.datapipelines.auth.oauth.SignOutEvidence
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.filter.OncePerRequestFilter
import java.time.Instant
import java.util.UUID

/**
 * Cookie → JWT → principal (auth.md §6.3, dp-auth-spec §4). Runs after [ApiKeyFilter]; if a key
 * already authenticated the request (API key wins, §8.4) it does nothing.
 *
 * ## Live MFA session assurance (#1237)
 * Every management session must carry valid `mfa_at` (not in the future, within the session TTL)
 * and `mfa_epoch` (>= 1), and match an uncached primary-PostgreSQL read of `users` +
 * `member_authenticators`: active human user, ACTIVE factor, and `epoch == mfa_epoch`.
 *
 * - Missing/partial/future/stale MFA claims, inactive factor, or mismatched epoch fail closed with
 *   `401 auth.mfa_required` and clear `dp_session`.
 * - Primary PostgreSQL unavailability fails closed with `503 auth.authorization_unavailable`
 *   WITHOUT clearing `dp_session` so a transient DB outage does not log members out.
 */
@Suppress("LongParameterList")
class JwtAuthenticationFilter(
    private val jwtService: JwtService,
    private val mfaRepository: MfaRepository,
    private val authProperties: AuthProperties,
    private val clientAddressResolver: ClientAddressResolver,
    private val clock: () -> Instant = Instant::now,
    private val providerRepository: AuthProviderRepository? = null,
    private val businessAuthorizer: BusinessRequestAuthorizer = BusinessRequestAuthorizer.NONE,
    private val sharedLoginDirectory: SharedLoginDirectoryPort? = null,
    private val auditLogger: AuditLogger? = null,
) : OncePerRequestFilter() {
    private val log = LoggerFactory.getLogger(JwtAuthenticationFilter::class.java)

    /** `/mcp` is API-key-only — session cookies are never accepted there (§8.5). */
    override fun shouldNotFilter(request: HttpServletRequest): Boolean = request.appPath() == ApiKeyCredential.MCP_PATH

    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        filterChain: FilterChain,
    ) {
        val jwt = request.cookies?.firstOrNull { it.name == OidcSuccessHandler.SESSION_COOKIE }?.value
        val alreadyAuthenticated = SecurityContextHolder.getContext().authentication != null
        val hadSystemCredential = !jwt.isNullOrBlank() || alreadyAuthenticated || keyWasRejected(request)
        if (!jwt.isNullOrBlank() && !alreadyAuthenticated && !keyWasRejected(request)) {
            authenticate(jwt, request, response)
        }
        authenticateBusinessIfEligible(request, hadSystemCredential)
        filterChain.doFilter(request, response)
    }

    /**
     * The same judgement for a route whose chain does not run this filter, made when its handler asks (#1239 §A.1): the same
     * rules, the same clearing of a rejected cookie, and an unreadable authority keeps it.
     */
    fun judge(
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): ManagementSession {
        val jwt = request.cookies?.firstOrNull { it.name == OidcSuccessHandler.SESSION_COOKIE }?.value
        if (jwt.isNullOrBlank()) return ManagementSession.Absent
        authenticate(jwt, request, response)
        if (request.getAttribute(AuthAttributes.AUTH_ERROR) is AuthorizationUnavailableException) return ManagementSession.Unavailable
        val principal = SecurityContextHolder.getContext().authentication?.principal as? AuthenticatedPrincipal
        return principal?.signIn()?.let(ManagementSession::Present) ?: ManagementSession.Absent
    }

    private fun AuthenticatedPrincipal.signIn(): PresentedSignIn? {
        val ceremony = ceremonyId ?: return null
        val epoch = mfaEpoch ?: return null
        val method = loginMethod ?: return null
        return PresentedSignIn(SignInPin(userId, ceremony, epoch), method, providerPin, bindingPin)
    }

    private fun authenticateBusinessIfEligible(
        request: HttpServletRequest,
        hadSystemCredential: Boolean,
    ) {
        val path = request.decodedAppPath()
        if (!businessAuthorizer.isEnabled() || path == null || !BusinessAuthRoutes.isBusinessEligibleRoute(path)) return
        when (val result = businessAuthorizer.authenticate(request)) {
            BusinessRequestAuthResult.Absent -> Unit
            is BusinessRequestAuthResult.Verified -> applyVerifiedBusinessCaller(request, hadSystemCredential, result.principal)
            is BusinessRequestAuthResult.Denied -> applyDeniedBusinessCaller(request, hadSystemCredential, result)
        }
    }

    private fun applyVerifiedBusinessCaller(
        request: HttpServletRequest,
        hadSystemCredential: Boolean,
        principal: BusinessBrowserPrincipal,
    ) {
        if (hadSystemCredential || SecurityContextHolder.getContext().authentication != null) {
            rejectMixedCredentials(request)
        } else {
            request.setAttribute(BusinessRequestAuthorizer.BUSINESS_PRINCIPAL_ATTR, principal)
            SecurityContextHolder.getContext().authentication =
                UsernamePasswordAuthenticationToken(principal, null, emptyList())
        }
    }

    private fun applyDeniedBusinessCaller(
        request: HttpServletRequest,
        hadSystemCredential: Boolean,
        result: BusinessRequestAuthResult.Denied,
    ) {
        if (hadSystemCredential || SecurityContextHolder.getContext().authentication != null) {
            rejectMixedCredentials(request)
        } else {
            SecurityContextHolder.clearContext()
            request.setAttribute(
                AuthAttributes.AUTH_ERROR,
                BusinessRequestAuthException(
                    status = result.status,
                    code = result.code,
                    message = result.message,
                    userMessage = result.userMessage,
                    details = result.details,
                ),
            )
        }
    }

    private fun rejectMixedCredentials(request: HttpServletRequest) {
        SecurityContextHolder.clearContext()
        request.removeAttribute(BusinessRequestAuthorizer.BUSINESS_PRINCIPAL_ATTR)
        request.setAttribute(
            AuthAttributes.AUTH_ERROR,
            BusinessRequestAuthException(
                status = HTTP_FORBIDDEN,
                code = BusinessRequestAuthorizer.CODE_NOT_ALLOWED,
                message = "Mixed System and Business credentials are not permitted",
                userMessage = "Sign out of one authentication side before accessing this page.",
                details = mapOf("reason" to "mixed_side_credentials"),
            ),
        )
    }

    private fun keyWasRejected(request: HttpServletRequest): Boolean = request.getAttribute(AuthAttributes.AUTH_ERROR) != null

    @Suppress("CyclomaticComplexMethod")
    private fun authenticate(
        jwt: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        var userId: UUID? = null
        try {
            val claims = jwtService.validate(jwt)
            userId = UUID.fromString(claims.subject)
            val signIn = JwtService.signInOf(claims)
            recordSignOutEvidence(request, userId, signIn)
            val assurance = requireAssuranceClaims(claims)
            val authority = requireLiveAuthority(userId, assurance.mfaEpoch, signIn, request)
            val pin = requireLiveProviderPin(claims)
            val bindingPin = requireLiveBindingPin(userId, claims)
            val principal =
                buildPrincipal(userId, claims, authority, assurance)
                    .copy(providerPin = pin, bindingPin = bindingPin, ceremonyId = signIn)
            SecurityContextHolder.getContext().authentication =
                UsernamePasswordAuthenticationToken(principal, null, emptyList())
        } catch (e: SessionExpiredException) {
            reject("session_expired", request, response, e, userId = userId)
        } catch (e: SessionInvalidException) {
            reject("session_invalid", request, response, e, userId = userId)
        } catch (e: PrincipalDeactivatedException) {
            reject("user_inactive", request, response, e, userId = e.userId)
        } catch (e: MfaRequiredException) {
            reject("mfa_required", request, response, e, userId = userId)
        } catch (e: DataAccessException) {
            failUnavailable(request, userId, e)
        } catch (e: IllegalArgumentException) {
            reject("session_invalid", request, response, SessionInvalidException(cause = e), userId = userId)
        }
    }

    /**
     * #1239: on `POST /logout` the authentic cookie's sign-in is kept before any liveness rule can refuse it, so a repeated
     * logout of a closed sign-in still joins its receipt. No other route reads it, and it authenticates nothing.
     */
    private fun recordSignOutEvidence(
        request: HttpServletRequest,
        userId: UUID,
        signIn: UUID?,
    ) {
        if (signIn != null && SystemSignOutFilter.isLogout(request)) {
            request.setAttribute(SystemSignOutFilter.EVIDENCE_ATTR, SignOutEvidence(signIn, userId))
        }
    }

    private data class AssuranceClaims(
        val mfaAt: Long,
        val mfaEpoch: Int,
        val primaryAt: Long?,
    )

    private fun requireAssuranceClaims(claims: SessionClaims): AssuranceClaims {
        val mfaAt = (claims[JwtService.MFA_AT_CLAIM] as? Number)?.toLong()
        val mfaEpoch = (claims[JwtService.MFA_EPOCH_CLAIM] as? Number)?.toInt()
        val primaryAt = (claims[JwtService.PRIMARY_AT_CLAIM] as? Number)?.toLong()
        val nowEpoch = clock().epochSecond
        val maxAgeSeconds = authProperties.jwt.ttlHours * SECONDS_PER_HOUR
        val valid =
            mfaAt != null &&
                mfaEpoch != null &&
                mfaEpoch >= 1 &&
                mfaAt <= nowEpoch &&
                (nowEpoch - mfaAt) <= maxAgeSeconds
        if (!valid) {
            throw MfaRequiredException("Session lacks valid MFA assurance claims")
        }
        return AssuranceClaims(mfaAt = mfaAt, mfaEpoch = mfaEpoch, primaryAt = primaryAt)
    }

    private fun requireLiveAuthority(
        userId: UUID,
        tokenEpoch: Int,
        signIn: UUID?,
        request: HttpServletRequest,
    ): LiveSessionAuthority {
        // A user the store no longer has is not live (PrincipalLiveness, auth.md §9): the same
        // `auth.principal_deactivated` a deactivated person's session answers, cookie cleared.
        val outcome = LiveSessionAssurance.check(mfaRepository, userId, tokenEpoch, signIn)
        if (outcome is LiveSessionAuthorityOutcome.Valid) return outcome.authority
        val problem: AuthException =
            when (outcome) {
                LiveSessionAuthorityOutcome.UserMissing,
                LiveSessionAuthorityOutcome.UserInactive,
                -> {
                    PrincipalDeactivatedException(userId)
                }

                LiveSessionAuthorityOutcome.NotHuman -> {
                    SessionInvalidException("Session subject is not a person")
                }

                LiveSessionAuthorityOutcome.LoginIdentityInactive -> {
                    auditLoginIdentityInactive(userId, request)
                    SessionInvalidException("The login identity of this session is no longer active")
                }

                LiveSessionAuthorityOutcome.MfaInvalid -> {
                    MfaRequiredException("Session MFA assurance is no longer valid")
                }

                LiveSessionAuthorityOutcome.SignInMissing -> {
                    MfaRequiredException("The session names no recorded sign-in")
                }

                LiveSessionAuthorityOutcome.SignInEnded -> {
                    SessionInvalidException("The sign-in of this session has ended")
                }
            }
        throw problem
    }

    /**
     * #1293 round 5 (R5-D4): a provider session (`amr` `oidc`) is valid only with a complete pin whose provider row is usable
     * for System at exactly that revision, read on primary PostgreSQL on every request. A provider session without a pin
     * (one issued before the pin existed) is refused, so that person signs in once more; a password session carries no pin
     * and is not checked.
     */
    private fun requireLiveProviderPin(claims: SessionClaims): ProviderPin? {
        val repo = providerRepository ?: return null
        if (LoginMethod.fromAmr(claims[JwtService.AMR_CLAIM] as String?) != LoginMethod.OIDC) return null
        val pin =
            ProviderPin.of(
                (claims[JwtService.PROVIDER_ID_CLAIM] as? String)?.let { runCatching { UUID.fromString(it) }.getOrNull() },
                claims[JwtService.PROVIDER_REV_CLAIM] as? Number,
            ) ?: throw SessionInvalidException("Provider session carries no complete provider pin")
        val live = repo.findProviderById(pin.id)
        if (live == null || !live.isUsableForSystem(clock()) || live.revision != pin.revision) {
            throw SessionInvalidException("Identity provider bound to this session is no longer active")
        }
        return pin
    }

    /**
     * #1337: a provider session is valid only while the shared login directory credential it came from is still ACTIVE for
     * this person at the pinned revision, read on primary PostgreSQL. An identity reset or a disable therefore ends it on
     * every replica at once. A provider session without the pin (issued before it existed) signs in once more. The rule is
     * [LiveBindingPin]'s, the one every later judgement of the same session asks (#1338 r6 S1).
     */
    private fun requireLiveBindingPin(
        userId: UUID,
        claims: SessionClaims,
    ): LoginBindingPin? {
        val pin = LiveBindingPin.fromClaims(claims)
        val loginMethod = LoginMethod.fromAmr(claims[JwtService.AMR_CLAIM] as String?)
        return when (LiveBindingPin.judge(userId, loginMethod, pin, sharedLoginDirectory)) {
            BindingPinVerdict.NOT_CHECKED -> null
            BindingPinVerdict.LIVE -> pin
            BindingPinVerdict.PIN_MISSING -> throw SessionInvalidException("Provider session carries no complete identity binding pin")
            BindingPinVerdict.BINDING_INACTIVE -> throw SessionInvalidException("Identity binding for this session is no longer active")
        }
    }

    private fun buildPrincipal(
        userId: UUID,
        claims: SessionClaims,
        authority: LiveSessionAuthority,
        assurance: AssuranceClaims,
    ): AuthenticatedPrincipal =
        AuthenticatedPrincipal(
            userId = userId,
            email = claims["email"] as String,
            displayName = claims["name"] as String,
            authMethod = AuthMethod.OIDC,
            loginMethod = LoginMethod.fromAmr(claims[JwtService.AMR_CLAIM] as String?),
            keyId = null,
            workspaceName = claims["active_workspace"] as String?,
            superAdmin = authority.isAdmin,
            sessionExpiresAtMillis = claims.expiration?.time,
            mfaAtEpochSeconds = assurance.mfaAt,
            mfaEpoch = assurance.mfaEpoch,
            primaryAtEpochSeconds = assurance.primaryAt,
        )

    private fun reject(
        reason: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
        cause: AuthException,
        userId: UUID? = null,
    ) {
        SecurityContextHolder.clearContext()
        // A logout that carries a sign-in clears its cookie only once that sign-in's end is committed ([SystemSignOutFilter]).
        if (request.getAttribute(SystemSignOutFilter.EVIDENCE_ATTR) == null) {
            response.addCookie(MfaTokens.clearedSessionCookie(authProperties))
        }
        request.setAttribute(AuthAttributes.AUTH_ERROR, cause)
        log.info(
            "dp_session rejected reason={} code={} user_id={} path={} client={} cause={}",
            reason,
            cause.code,
            userId,
            request.requestURI,
            clientAddressResolver.clientAddressOf(request),
            cause.javaClass.simpleName,
        )
    }

    /**
     * #1337 r11 D5: a session the account still holds ends because its directory login no longer maps it (a disputed
     * upgraded address, a disabled identity, a moved address). The answer is the ordinary `auth.session.invalid`; only this
     * row says why. Written once per refused request, and the refusal clears the cookie.
     */
    private fun auditLoginIdentityInactive(
        userId: UUID,
        request: HttpServletRequest,
    ) {
        auditLogger?.log(
            event = SESSION_LOGIN_IDENTITY_INACTIVE,
            userId = userId,
            sourceIp = clientAddressResolver.clientAddressOf(request),
            userAgent = request.getHeader("User-Agent"),
            details = mapOf("reason" to "login_identity_inactive"),
        )
    }

    private fun failUnavailable(
        request: HttpServletRequest,
        userId: UUID?,
        cause: DataAccessException,
    ) {
        SecurityContextHolder.clearContext()
        // Deliberately DO NOT clear dp_session on a transient DB outage (#1237, dp-auth-spec §4).
        val error = AuthorizationUnavailableException(cause = cause)
        request.setAttribute(AuthAttributes.AUTH_ERROR, error)
        log.warn(
            "dp_session authority check unavailable user_id={} path={} client={} cause={}",
            userId,
            request.requestURI,
            clientAddressResolver.clientAddressOf(request),
            cause.javaClass.simpleName,
        )
    }

    companion object {
        /** The audit event of a session ended by its directory login (#1337 r11 D5, enums §15). */
        const val SESSION_LOGIN_IDENTITY_INACTIVE = "auth.session.login_identity_inactive"
        private const val SECONDS_PER_HOUR = 3600L
        private const val HTTP_FORBIDDEN = 403
    }
}
