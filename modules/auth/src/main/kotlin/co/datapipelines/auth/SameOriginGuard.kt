package co.datapipelines.auth

import jakarta.servlet.http.HttpServletRequest
import org.slf4j.LoggerFactory
import java.net.URI

/**
 * Same-origin enforcement for cookie-backed MFA state changes (#1237, dp-auth-spec §4, Security).
 *
 * Layered on top of Spring Security's `dp_csrf` double-submit (`DP-CSRF-Token` / `_csrf`):
 * - If `Sec-Fetch-Site` is present, only `same-origin` is admitted.
 * - If `Origin` is present, it must parse as a valid origin matching the request's own effective
 *   origin, the deployment's configured `datapipelines.auth.base-url` origin, or — only when the
 *   direct peer (`remoteAddr`) is inside `datapipelines.auth.trusted-proxies` — the `https` origin
 *   of the request's own host and port (a TLS-terminating edge, deployment.md §6.2). No forwarded
 *   header is read: the peer comes from the connection, the host from the request line / `Host`.
 * - If `Origin` is absent and `Referer` is present, its origin must match the same rule.
 *
 * Every refusal is logged once, here, in the shape of [AuthAccessDeniedHandler]'s CSRF line; the
 * `Origin` / `Referer` values are never logged.
 */
@Suppress("ReturnCount")
class SameOriginGuard(
    private val authProperties: AuthProperties,
    private val clientAddressResolver: ClientAddressResolver,
) {
    private val log = LoggerFactory.getLogger(SameOriginGuard::class.java)

    /** Throws [CsrfInvalidException] if the request carries cross-origin or cross-site headers. */
    fun requireSameOrigin(request: HttpServletRequest) {
        val reason = violationReason(request) ?: return
        log.info(
            "CSRF rejected reason={} method={} path={} client={}",
            reason,
            request.method,
            request.requestURI,
            clientAddressResolver.clientAddressOf(request),
        )
        throw CsrfInvalidException(reason)
    }

    private fun violationReason(request: HttpServletRequest): String? {
        val fetchSite = request.getHeader(SEC_FETCH_SITE)?.trim()
        if (!fetchSite.isNullOrEmpty() && !fetchSite.equals(SAME_ORIGIN, ignoreCase = true)) {
            return "cross_site"
        }
        val allowed = allowedOrigins(request)
        val rawOrigin = request.getHeader(ORIGIN)
        if (rawOrigin != null) {
            val normalized = parseStrictOrigin(rawOrigin.trim()) ?: return "invalid_origin"
            return if (normalized !in allowed) "origin_mismatch" else null
        }
        val rawReferer = request.getHeader(REFERER)
        if (rawReferer != null) {
            val trimmed = rawReferer.trim()
            if (trimmed.isEmpty()) return "invalid_referer"
            val normalized = extractUrlOrigin(trimmed) ?: return "invalid_referer"
            return if (normalized !in allowed) "referer_mismatch" else null
        }
        return null
    }

    private fun allowedOrigins(request: HttpServletRequest): Set<String> =
        buildSet {
            add(canonicalOrigin(request.scheme, request.serverName, request.serverPort))
            if (clientAddressResolver.isTrustedPeer(request)) add(edgeOrigin(request))
            authProperties.baseUrl
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let(::extractUrlOrigin)
                ?.let(::add)
        }

    /**
     * The `https` origin a TLS-terminating edge presents for this request: the request's own host,
     * with its port only when the `Host` header carried a non-default one (the container reports the
     * scheme's default port for a portless `Host`).
     */
    private fun edgeOrigin(request: HttpServletRequest): String {
        val defaultPort = if (request.scheme.equals("https", ignoreCase = true)) HTTPS_PORT else HTTP_PORT
        val port = if (request.serverPort == defaultPort) NO_PORT else request.serverPort
        return canonicalOrigin("https", request.serverName, port)
    }

    /**
     * Strict serialized-origin parser (#1237 r9 D3): accepts only `scheme://host` or
     * `scheme://host:port` with scheme `http` or `https`. Rejects blank, `null`, any path (a lone
     * `/` included), query, fragment, userinfo, or unparseable syntax.
     */
    private fun parseStrictOrigin(raw: String): String? {
        if (raw.isEmpty() || raw.equals("null", ignoreCase = true)) return null
        val uri = runCatching { URI(raw) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        val host = uri.host?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        val hasForbiddenParts =
            uri.rawUserInfo != null ||
                uri.rawQuery != null ||
                uri.rawFragment != null ||
                !uri.rawPath.isNullOrEmpty()
        if (hasForbiddenParts) return null
        val expectedAuthority = if (uri.port >= 0) "${uri.host}:${uri.port}" else uri.host
        if (!raw.equals("${uri.scheme}://$expectedAuthority", ignoreCase = true)) return null
        return canonicalOrigin(scheme, host, uri.port)
    }

    /** Extracts the serialized origin of a full URL (`Referer` or configured `base-url`). */
    private fun extractUrlOrigin(raw: String): String? {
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
        const val NO_PORT = -1
    }
}
