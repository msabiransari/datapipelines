package co.datapipelines.auth

import co.datapipelines.auth.oauth.SignOutEvidence
import co.datapipelines.auth.oauth.SystemSignOut
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.security.authentication.InsufficientAuthenticationException
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.web.AuthenticationEntryPoint
import org.springframework.transaction.TransactionException
import org.springframework.web.filter.OncePerRequestFilter

/**
 * Ends the server-side sign-in of a `POST /logout` before the logout chain clears the cookie (#1239 §A.1).
 *
 * It runs after the CSRF check and after [JwtAuthenticationFilter], which records the [SignOutEvidence] of an authentic
 * cookie on this one route even when the sign-in is already closed: a repeated logout joins the first one. When the primary
 * cannot be read or written the answer is 503 and the cookie stays, because a cleared cookie would report a sign-out that
 * did not happen. A session without a sign-in, a key and an anonymous request pass through unchanged.
 */
class SystemSignOutFilter(
    private val signOut: SystemSignOut,
    private val clientAddressResolver: ClientAddressResolver,
    private val entryPoint: AuthenticationEntryPoint,
) : OncePerRequestFilter() {
    override fun shouldNotFilter(request: HttpServletRequest): Boolean = !isLogout(request)

    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        filterChain: FilterChain,
    ) {
        val evidence = request.getAttribute(EVIDENCE_ATTR) as? SignOutEvidence
        if (evidence == null) {
            filterChain.doFilter(request, response)
            return
        }
        val outcome =
            try {
                signOut.end(evidence, clientAddressResolver.clientAddressOf(request), request.getHeader("User-Agent"))
            } catch (e: DataAccessException) {
                refuse(request, response, e)
                return
            } catch (e: TransactionException) {
                refuse(request, response, e)
                return
            }
        if (outcome != SystemSignOut.Outcome.Unknown) request.setAttribute(RECORDED_ATTR, true)
        filterChain.doFilter(request, response)
    }

    private fun refuse(
        request: HttpServletRequest,
        response: HttpServletResponse,
        cause: RuntimeException,
    ) {
        LOG.warn("event=auth.sign_out_unavailable cause={}", cause.javaClass.simpleName)
        SecurityContextHolder.clearContext()
        request.setAttribute(AuthAttributes.AUTH_ERROR, AuthorizationUnavailableException(cause = cause))
        entryPoint.commence(request, response, InsufficientAuthenticationException("sign-out unavailable"))
    }

    companion object {
        /** The authentic sign-in of this logout request, set by [JwtAuthenticationFilter] only. */
        const val EVIDENCE_ATTR = "dp.auth.sign_out_evidence"

        /** Set once the sign-out transaction wrote or joined its audit row, so the logout chain writes no second one. */
        const val RECORDED_ATTR = "dp.auth.sign_out_recorded"
        private const val LOGOUT_PATH = "/logout"
        private val LOG = LoggerFactory.getLogger(SystemSignOutFilter::class.java)

        fun isLogout(request: HttpServletRequest): Boolean = request.method == "POST" && request.appPath() == LOGOUT_PATH
    }
}
