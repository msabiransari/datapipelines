package co.datapipelines.auth

import io.jsonwebtoken.Claims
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
class JwtAuthenticationFilter(
    private val jwtService: JwtService,
    private val mfaRepository: MfaRepository,
    private val authProperties: AuthProperties,
    private val clientAddressResolver: ClientAddressResolver,
    private val clock: () -> Instant = Instant::now,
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
        if (!jwt.isNullOrBlank() && !alreadyAuthenticated && !keyWasRejected(request)) {
            authenticate(jwt, request, response)
        }
        filterChain.doFilter(request, response)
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
            val assurance = requireAssuranceClaims(claims)
            val authority = requireLiveAuthority(userId, assurance.mfaEpoch)
            val principal = buildPrincipal(userId, claims, authority, assurance)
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

    private data class AssuranceClaims(
        val mfaAt: Long,
        val mfaEpoch: Int,
        val primaryAt: Long?,
    )

    private fun requireAssuranceClaims(claims: Claims): AssuranceClaims {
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
    ): LiveSessionAuthority {
        // A user the store no longer has is not live (PrincipalLiveness, auth.md §9): the same
        // `auth.principal_deactivated` a deactivated person's session answers, cookie cleared.
        val authority =
            mfaRepository.readLiveSessionAuthority(userId)
                ?: throw PrincipalDeactivatedException(userId)
        val problem: AuthException? =
            when {
                !authority.isHuman -> {
                    SessionInvalidException("Session subject is not a person")
                }

                !authority.isActive -> {
                    PrincipalDeactivatedException(userId)
                }

                !authority.hasActiveFactor || authority.factorEpoch != tokenEpoch -> {
                    MfaRequiredException("Session MFA assurance is no longer valid")
                }

                else -> {
                    null
                }
            }
        if (problem != null) throw problem
        return authority
    }

    private fun buildPrincipal(
        userId: UUID,
        claims: Claims,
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
        response.addCookie(MfaTokens.clearedSessionCookie(authProperties))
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
        private const val SECONDS_PER_HOUR = 3600L
    }
}
