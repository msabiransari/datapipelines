package co.datapipelines.auth

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.security.core.AuthenticationException
import org.springframework.security.web.AuthenticationEntryPoint

/**
 * Emits the §13.7 error envelope when an unauthenticated request hits a protected
 * path. If a filter ([ApiKeyFilter] or [JwtAuthenticationFilter]) recorded a specific
 * rejection on the request ([AuthAttributes.AUTH_ERROR]), that exact code/status is
 * used — so an expired session surfaces as `auth.session.expired`, not as the generic
 * `auth.api_key.missing` (AU-TEST-3). With no recorded rejection the default is
 * `auth.api_key.missing` (401) — "no credentials provided" (auth.md §9).
 *
 * ## Browsers are redirected, API clients get JSON (T31, auth.md §8.3)
 *
 * A request whose `Accept` includes `text/html` — a human navigating `/`, `/ui` screens,
 * any full page — is a browser hitting a logged-out URL, and a 401 JSON body is a dead
 * end for it. Such requests get a `302` to `/login` instead. The split is by **shape,
 * then path**: `/api/**` and `/mcp` NEVER redirect — a browser-navigated API URL is a
 * misconfiguration to surface, not a login flow to paper over, and their 401 JSON is
 * byte-pinned by tests. Everything else redirects only when the client actually asks
 * for HTML; `curl` (`Accept: */*`) and JSON clients keep the exact current envelope.
 *
 * The `Location` is set as a RELATIVE header (`/login`), never via `sendRedirect`: the
 * servlet container builds `sendRedirect`'s absolute URL from the `Host` header, and a
 * poisoned `Host` would then aim the redirect at an attacker origin. RFC 7231 relative
 * `Location` resolves against the request's own origin.
 *
 * ## A server fault is never a login redirect (#847)
 * A recorded [SecretVerificationUnavailableException] answers its 503 envelope for EVERY
 * `Accept`: sending a browser to `/login` would tell the person to sign in again with a
 * credential the server could not check, and hide the outage behind an ordinary logout.
 *
 * ## An htmx request keeps the envelope and gains `HX-Redirect` (#1146)
 * A request carrying `HX-Request` is never answered `302`, whatever its `Accept`: htmx would
 * follow it inside the request and swap the login page into a panel. Its `401` is written
 * through [SessionEndedRedirect], which adds `HX-Redirect` to `/login?error=expired` (or
 * `?error=inactive`) outside the API and MCP, so htmx navigates the whole page.
 */
class AuthEntryPoint(
    private val errorWriter: AuthErrorWriter,
) : AuthenticationEntryPoint {
    private fun unavailable(recorded: AuthException?): Boolean =
        recorded is SecretVerificationUnavailableException ||
            recorded is AuthorizationUnavailableException ||
            (recorded is BusinessRequestAuthException && recorded.status >= HTTP_SERVER_ERROR)

    override fun commence(
        request: HttpServletRequest,
        response: HttpServletResponse,
        authException: AuthenticationException,
    ) {
        val recorded = request.getAttribute(AuthAttributes.AUTH_ERROR) as? AuthException
        if (SecurityHeaders.refuseSample(request, response, recorded?.status ?: HTTP_UNAUTHORIZED)) return
        val serverFault = unavailable(recorded)
        val explicitBusinessDenial = recorded is BusinessRequestAuthException && recorded.status != HTTP_UNAUTHORIZED
        if (!serverFault && !explicitBusinessDenial && redirectsToLogin(request)) {
            response.status = HttpServletResponse.SC_FOUND
            // 180 (D15) & #1237: preserve the specific login banner for deactivated or MFA-required sessions.
            val target =
                when (recorded) {
                    is PrincipalDeactivatedException -> SessionEndedRedirect.INACTIVE_PATH
                    is MfaRequiredException -> SessionEndedRedirect.MFA_REQUIRED_PATH
                    else -> LOGIN_PATH
                }
            response.setHeader("Location", target)
            return
        }
        val fallback =
            if (recorded == null && BusinessAuthRoutes.isBusinessApiRoute(request.appPath())) {
                BusinessRequestAuthException(
                    status = HTTP_UNAUTHORIZED,
                    code = BusinessRequestAuthorizer.CODE_INVALID_TOKEN,
                    message = "Business authentication required",
                    userMessage = "Please sign in to continue.",
                )
            } else {
                recorded ?: ApiKeyMissingException()
            }
        SessionEndedRedirect.writeRefusal(request, response, fallback, errorWriter)
    }

    /**
     * The T31 redirect predicate: an HTML-accepting request outside the API/MCP surfaces that
     * htmx did not send (#1146: an htmx request is answered by [SessionEndedRedirect] instead).
     * `/login` itself is `permitAll` and never reaches the entry point, so no loop exists.
     */
    private fun redirectsToLogin(request: HttpServletRequest): Boolean {
        if (SessionEndedRedirect.isApiOrMcp(request) || SessionEndedRedirect.isHtmx(request)) return false
        return request.getHeader("Accept")?.contains("text/html") == true
    }

    private companion object {
        const val LOGIN_PATH = "/login"
        const val HTTP_UNAUTHORIZED = 401
        const val HTTP_SERVER_ERROR = 500
    }
}
