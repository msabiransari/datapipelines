package co.datapipelines.auth

import jakarta.servlet.http.HttpServletRequest
import java.net.URI

/**
 * Same-origin enforcement for cookie-backed MFA state changes (#1237, dp-auth-spec §4, Security).
 *
 * Layered on top of Spring Security's `dp_csrf` double-submit (`DP-CSRF-Token` / `_csrf`):
 * - If `Sec-Fetch-Site` is present, only `same-origin` is admitted.
 * - If `Origin` is present, it must parse as a valid origin matching either the request's own
 *   effective origin or the deployment's configured `datapipelines.auth.base-url` origin.
 * - If `Origin` is absent and `Referer` is present, its origin must match the same rule.
 */
@Suppress("ReturnCount")
class SameOriginGuard(
    private val authProperties: AuthProperties,
) {
    /** Throws [CsrfInvalidException] if the request carries cross-origin or cross-site headers. */
    fun requireSameOrigin(request: HttpServletRequest) {
        violationReason(request)?.let { throw CsrfInvalidException(it) }
    }

    private fun violationReason(request: HttpServletRequest): String? {
        val fetchSite = request.getHeader(SEC_FETCH_SITE)?.trim()
        if (!fetchSite.isNullOrEmpty() && !fetchSite.equals(SAME_ORIGIN, ignoreCase = true)) {
            return "cross_site"
        }
        val allowed = allowedOrigins(request)
        val origin = request.getHeader(ORIGIN)?.trim()
        if (!origin.isNullOrEmpty()) {
            val normalized = normalizeOrigin(origin) ?: return "invalid_origin"
            return if (normalized !in allowed) "origin_mismatch" else null
        }
        val referer = request.getHeader(REFERER)?.trim()
        if (!referer.isNullOrEmpty()) {
            val normalized = normalizeOrigin(referer) ?: return "invalid_referer"
            return if (normalized !in allowed) "referer_mismatch" else null
        }
        return null
    }

    private fun allowedOrigins(request: HttpServletRequest): Set<String> =
        buildSet {
            add(canonicalOrigin(request.scheme, request.serverName, request.serverPort))
            authProperties.baseUrl
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let(::normalizeOrigin)
                ?.let(::add)
        }

    private fun normalizeOrigin(raw: String): String? {
        if (raw.equals("null", ignoreCase = true)) return null
        val uri = runCatching { URI(raw) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        val host = uri.host?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        return canonicalOrigin(scheme, host, uri.port)
    }

    private fun canonicalOrigin(
        scheme: String,
        host: String,
        port: Int,
    ): String {
        val s = scheme.lowercase()
        val h = host.lowercase()
        val effectivePort =
            when {
                port <= 0 -> if (s == "https") HTTPS_PORT else HTTP_PORT
                else -> port
            }
        val isDefault = (s == "https" && effectivePort == HTTPS_PORT) || (s == "http" && effectivePort == HTTP_PORT)
        return if (isDefault) "$s://$h" else "$s://$h:$effectivePort"
    }

    private companion object {
        const val SEC_FETCH_SITE = "Sec-Fetch-Site"
        const val SAME_ORIGIN = "same-origin"
        const val ORIGIN = "Origin"
        const val REFERER = "Referer"
        const val HTTP_PORT = 80
        const val HTTPS_PORT = 443
    }
}
