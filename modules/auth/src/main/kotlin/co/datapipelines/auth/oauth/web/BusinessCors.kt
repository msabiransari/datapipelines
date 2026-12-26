package co.datapipelines.auth.oauth.web

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpHeaders

/**
 * Which page of another origin may read a Business answer (#1239 Security). Only an exact registered origin is ever named.
 * Opening a session sets a cookie, so that route alone allows credentials; the provider list allows none.
 */
internal object BusinessCors {
    private const val PREFLIGHT_SECONDS = "600"
    private val OPEN_HEADERS = listOf(HttpHeaders.AUTHORIZATION, HttpHeaders.CONTENT_TYPE, HttpHeaders.ACCEPT)
    private val READABLE = listOf(HttpHeaders.WWW_AUTHENTICATE, HttpHeaders.RETRY_AFTER)

    /** The answer differs by origin, whatever it turns out to be. */
    fun vary(response: HttpServletResponse) = response.addHeader(HttpHeaders.VARY, HttpHeaders.ORIGIN)

    fun allow(
        response: HttpServletResponse,
        origin: String,
        credentials: Boolean,
    ) {
        response.setHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, origin)
        if (credentials) response.setHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS, "true")
        expose(response, READABLE)
    }

    /** Replaces what the page may read of this one answer. */
    fun expose(
        response: HttpServletResponse,
        names: List<String>,
    ) = response.setHeader(HttpHeaders.ACCESS_CONTROL_EXPOSE_HEADERS, names.joinToString(", "))

    /** Whether the preflight asks for exactly what [BusinessRoute.OPEN] takes. */
    fun asksToOpen(request: HttpServletRequest): Boolean {
        val asked =
            request
                .getHeaders(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS)
                .toList()
                .flatMap { it.split(',') }
                .map(String::trim)
                .filter(String::isNotEmpty)
        return request.getHeader(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD) == BusinessRoute.OPEN.method &&
            asked.all { name -> OPEN_HEADERS.any { it.equals(name, ignoreCase = true) } }
    }

    fun preflight(
        response: HttpServletResponse,
        origin: String,
    ) {
        response.setHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, origin)
        response.setHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS, "true")
        response.setHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_METHODS, BusinessRoute.OPEN.method)
        response.setHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_HEADERS, OPEN_HEADERS.joinToString(", "))
        response.setHeader(HttpHeaders.ACCESS_CONTROL_MAX_AGE, PREFLIGHT_SECONDS)
        response.status = HttpServletResponse.SC_NO_CONTENT
    }
}
