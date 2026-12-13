package co.datapipelines.auth

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse

/**
 * #1146 (ui-screens §5.1, auth.md §8.2) — the ONE rule for "does this refusal tell htmx to leave
 * for the sign-in page, and where". [AuthEntryPoint] and [ScopeInterceptor]'s no-principal branch
 * both write their `401` through [writeRefusal], so the two writers of the same answer cannot
 * disagree.
 *
 * htmx does not swap a `401`, and a page whose session ended was left exactly where it stood: a
 * click did nothing. A request that carries `HX-Request` (present, any value) on a path outside
 * the API and MCP, refused `401`, therefore keeps its envelope byte for byte (status, content type
 * and body: anything else that sent the header still reads a normal refusal) and gains
 * `HX-Redirect` — htmx reads that header before its status table and navigates the whole page.
 *
 * - The address is one of two CONSTANTS, relative paths: [INACTIVE_PATH] for a recorded
 *   [PrincipalDeactivatedException], [EXPIRED_PATH] for every other `401`. Nothing from the
 *   request (`Host`, a parameter, the path) ever reaches it.
 * - A refusal whose status is not `401` — the `503` of #847 first of all — never carries it: a
 *   server fault is not a sign-out.
 * - The API (the `/api/` prefix) and `/mcp` never carry it: a credential-less API or MCP client
 *   must never be told to go to a login page, and their bytes are contract. A page's own script
 *   that calls the API moves the browser itself (`static/js/session.js`).
 */
object SessionEndedRedirect {
    /** The htmx response header that navigates the whole page. */
    const val HEADER = "HX-Redirect"

    /** The session-ended landing: the login page's "Your login session has expired" notice. */
    const val EXPIRED_PATH = "/login?error=expired"

    /** The deactivated-account landing (`LocalLoginController`, `OidcSuccessHandler`, [AuthEntryPoint]'s `302`). */
    const val INACTIVE_PATH = "/login?error=inactive"

    /** The MFA-required landing (#1237, dp-auth-spec §4). */
    const val MFA_REQUIRED_PATH = "/login?error=mfa_required"

    private const val HX_REQUEST = "HX-Request"

    /** The surfaces that answer machines and are never redirected toward a login page. */
    fun isApiOrMcp(request: HttpServletRequest): Boolean {
        val path = request.appPath()
        return path.startsWith("/api/") || path.startsWith("/mcp")
    }

    /** True when [request] was sent by htmx (the header present, whatever its value). */
    fun isHtmx(request: HttpServletRequest): Boolean = request.getHeader(HX_REQUEST) != null

    /** The `HX-Redirect` address [refusal] earns on [request], or null when it earns none. */
    fun target(
        request: HttpServletRequest,
        refusal: AuthException,
    ): String? =
        when {
            refusal.status != HttpServletResponse.SC_UNAUTHORIZED -> null
            !isHtmx(request) || isApiOrMcp(request) -> null
            refusal is PrincipalDeactivatedException -> INACTIVE_PATH
            refusal is MfaRequiredException -> MFA_REQUIRED_PATH
            else -> EXPIRED_PATH
        }

    /** Writes [refusal]'s envelope exactly as [errorWriter] always has, plus the header when [target] names one. */
    fun writeRefusal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        refusal: AuthException,
        errorWriter: AuthErrorWriter,
    ) {
        target(request, refusal)?.let { if (!response.isCommitted) response.setHeader(HEADER, it) }
        errorWriter.write(request, response, refusal)
    }
}
