package co.datapipelines.application.registry

import co.datapipelines.authorization.EntryKind
import java.net.URI
import java.net.URISyntaxException
import java.util.Locale

/**
 * The exact-origin and exact-return rules of an entry approval (#1338): one HTTPS origin with no path, query, fragment,
 * userinfo or wildcard, and one exact HTTPS return with no fragment or wildcard. A browser return lives at its origin; a
 * native return has no browser origin at all. Only browser hosts must fit the approval's origin CHECK. A native return
 * keeps its exact URI, including a bracketed IPv6 literal or trailing dot. Nothing here fetches or resolves a host.
 */
internal object EntryInputRules {
    const val MAX_ORIGIN = 512
    const val MAX_REDIRECT = 1024
    const val MAX_REASON = 256
    private const val HTTPS = "https"
    private const val DEFAULT_HTTPS_PORT = 443
    private const val MAX_PORT = 65535
    private val FORBIDDEN = Regex("""[\s*#]""")

    /** The host form the origin CHECK of `auth_entry_approvals` admits; no client or entry table constrains one. */
    private val STORABLE_HOST = Regex("[a-z0-9]([a-z0-9.-]*[a-z0-9])?")

    /** The canonical origin (lowercase host, no default port), or null when [raw] is not one exact HTTPS origin. */
    fun canonicalOrigin(raw: String?): String? {
        if (raw == null || raw.length > MAX_ORIGIN || FORBIDDEN.containsMatchIn(raw)) return null
        val uri = parse(EntryKind.BROWSER, raw) ?: return null
        val pathless = uri.rawPath.isNullOrEmpty() && uri.rawQuery == null && uri.rawFragment == null
        return if (pathless) originOf(EntryKind.BROWSER, uri) else null
    }

    /** Whether [raw] is one exact HTTPS return: an absolute URI with a host, no fragment, no wildcard, no surrounding space. */
    fun isExactReturn(
        kind: EntryKind,
        raw: String?,
    ): Boolean = originOfReturn(kind, raw) != null

    /** Canonical origin for comparison only. The registered return is always matched verbatim. */
    fun originOfReturn(
        kind: EntryKind,
        raw: String?,
    ): String? {
        if (raw.isNullOrEmpty() || raw.length > MAX_REDIRECT || FORBIDDEN.containsMatchIn(raw)) return null
        return parse(kind, raw)?.let { originOf(kind, it) }
    }

    /** Null when the pair is a valid [kind] pair; otherwise the refusal reason. */
    fun pairRefusal(
        kind: EntryKind,
        origin: String?,
        redirect: String?,
    ): String? {
        val returnOrigin = originOfReturn(kind, redirect)
        return when {
            returnOrigin == null -> "entry_redirect_invalid"
            kind == EntryKind.NATIVE && origin != null -> "native_origin_forbidden"
            kind == EntryKind.BROWSER && canonicalOrigin(origin) != origin -> "entry_origin_invalid"
            kind == EntryKind.BROWSER && returnOrigin != origin -> "entry_redirect_origin_mismatch"
            else -> null
        }
    }

    fun reasonRefusal(reason: String?): String? =
        when {
            reason == null || reason.isBlank() -> "reason_required"
            reason.length > MAX_REASON -> "reason_too_long"
            else -> null
        }

    private fun parse(
        kind: EntryKind,
        raw: String,
    ): URI? {
        val uri =
            try {
                URI(raw)
            } catch (_: URISyntaxException) {
                return null
            }
        val host = uri.host ?: return null
        return uri.takeIf {
            it.isAbsolute && it.scheme.equals(HTTPS, ignoreCase = false) && it.rawUserInfo == null && it.port <= MAX_PORT &&
                isAllowedHost(kind, host)
        }
    }

    private fun isAllowedHost(
        kind: EntryKind,
        host: String,
    ): Boolean = kind == EntryKind.NATIVE || STORABLE_HOST.matches(host.lowercase(Locale.ROOT))

    /**
     * A native return is compared with the configured native origins, so port 0 reads as the default port here as it does
     * in `ProviderMetadataHttpClient.canonicalizeOrigin`, which writes that list. A browser origin keeps the port it names.
     */
    private fun originOf(
        kind: EntryKind,
        uri: URI,
    ): String {
        val host = uri.host.lowercase(Locale.ROOT)
        val port = uri.port
        val defaultPort = port == -1 || port == DEFAULT_HTTPS_PORT || (kind == EntryKind.NATIVE && port == 0)
        return if (defaultPort) "$HTTPS://$host" else "$HTTPS://$host:$port"
    }
}
