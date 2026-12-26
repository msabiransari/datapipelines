package co.datapipelines.auth

import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.filter.OncePerRequestFilter
import java.time.Instant
import java.util.UUID

/**
 * 090 §C — a signed-in visitor never starts a NEW authorization ceremony.
 *
 * #1237: an unassured, reset-epoch, expired, tampered, or unavailable `dp_session` cookie must
 * NEVER bounce back to `/dashboard` (which would trap the visitor in a loop between `/dashboard`
 * and `/oauth2/authorization/{provider}`). Both the SecurityContext path and the cookie fallback
 * require full live MFA assurance, and a provider cookie its live directory binding (#1338 r6 S1).
 */
class OidcSignedInBounceFilter(
    private val jwtService: JwtService,
    private val mfaRepository: MfaRepository,
    private val authProperties: AuthProperties,
    /** #1338 r6 S1: a provider cookie whose directory binding was reset is not signed in. Null only in slice tests. */
    private val sharedLoginDirectory: SharedLoginDirectoryPort? = null,
    private val clock: () -> Instant = Instant::now,
) : OncePerRequestFilter() {
    private val log = LoggerFactory.getLogger(OidcSignedInBounceFilter::class.java)

    /** Inert everywhere but the authorization entry point. */
    override fun shouldNotFilter(request: HttpServletRequest): Boolean = !request.appPath().startsWith(AUTHORIZATION_PREFIX)

    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        filterChain: FilterChain,
    ) {
        if (signedIn(request)) {
            log.debug("Authorization request at {} refused: the session is already signed in", request.requestURI)
            // A RELATIVE Location, for [AuthEntryPoint]'s reason: the absolute form would be
            // built from request headers this deployment does not control.
            response.setHeader("Location", DASHBOARD_PATH)
            response.status = HttpServletResponse.SC_FOUND
            return
        }
        filterChain.doFilter(request, response)
    }

    @Suppress("ReturnCount")
    private fun signedIn(request: HttpServletRequest): Boolean {
        if (request.getAttribute(AuthAttributes.AUTH_ERROR) != null) return false
        if (SecurityContextHolder.getContext().authentication?.principal is AuthenticatedPrincipal) return true
        val jwt = request.cookies?.firstOrNull { it.name == OidcSuccessHandler.SESSION_COOKIE }?.value
        if (jwt.isNullOrBlank()) return false
        return isAssuredCookie(jwt)
    }

    @Suppress("ReturnCount")
    private fun isAssuredCookie(jwt: String): Boolean =
        try {
            val claims = jwtService.validate(jwt)
            val mfaAt = (claims[JwtService.MFA_AT_CLAIM] as? Number)?.toLong() ?: return false
            val mfaEpoch = (claims[JwtService.MFA_EPOCH_CLAIM] as? Number)?.toInt() ?: return false
            val nowEpoch = clock().epochSecond
            val maxAge = authProperties.jwt.ttlHours * SECONDS_PER_HOUR
            if (mfaEpoch < 1 || mfaAt > nowEpoch || (nowEpoch - mfaAt) > maxAge) return false
            val userId = UUID.fromString(claims.subject)
            val liveAccount = mfaRepository.readLiveSessionAuthority(userId, JwtService.signInOf(claims))?.admits(mfaEpoch) ?: false
            liveAccount && holdsLiveBinding(userId, claims)
        } catch (e: SessionExpiredException) {
            log.debug("Authorization request carries an expired session cookie; letting the login proceed", e)
            false
        } catch (e: SessionInvalidException) {
            log.debug("Authorization request carries an invalid session cookie; letting the login proceed", e)
            false
        } catch (e: DataAccessException) {
            log.debug("Authorization request could not verify session authority; letting the login proceed", e)
            false
        } catch (e: IllegalArgumentException) {
            log.debug("Authorization request carries a session cookie with a non-UUID subject", e)
            false
        }

    /** The request filter's credential-pin rule ([LiveBindingPin]): a reset provider sign-in starts a new one. */
    private fun holdsLiveBinding(
        userId: UUID,
        claims: SessionClaims,
    ): Boolean {
        val loginMethod = LoginMethod.fromAmr(claims[JwtService.AMR_CLAIM] as String?)
        return LiveBindingPin.judge(userId, loginMethod, LiveBindingPin.fromClaims(claims), sharedLoginDirectory).admits
    }

    /** A live person whose directory login still maps the account (#1337 D5), holding the factor and the sign-in this session names. */
    private fun LiveSessionAuthority.admits(mfaEpoch: Int): Boolean =
        isHuman && isActive && holdsDirectoryLogin && hasActiveFactor && factorEpoch == mfaEpoch && holdsSignIn

    companion object {
        const val AUTHORIZATION_PREFIX = "/oauth2/authorization/"
        const val DASHBOARD_PATH = "/dashboard"
        private const val SECONDS_PER_HOUR = 3600L
    }
}
