package co.datapipelines.auth.oauth.web

import co.datapipelines.auth.oauth.ClientBudget
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpHeaders

/**
 * Which browser origin may read the answer of token and revoke: exactly the one its registered client names (#1239 Security).
 * No credentials are ever allowed, and there is no preflight: both requests are plain form posts.
 */
internal object OauthBrowserOrigin {
    private const val READER = "co.datapipelines.auth.oauth.reader"

    /** The issuer's public documents name nobody, so any page may read them, always without credentials. */
    fun anyone(response: HttpServletResponse) = response.setHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, "*")

    fun remember(
        request: HttpServletRequest,
        payer: ClientBudget.Registered,
    ) {
        val origin = payer.origin ?: return
        if (OauthForms.originOf(request) == origin) request.setAttribute(READER, origin)
    }

    fun write(
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        if (response.isCommitted || OauthRoute.of(request)?.isForm != true) return
        response.addHeader(HttpHeaders.VARY, HttpHeaders.ORIGIN)
        (request.getAttribute(READER) as? String)?.let { response.setHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, it) }
    }
}
