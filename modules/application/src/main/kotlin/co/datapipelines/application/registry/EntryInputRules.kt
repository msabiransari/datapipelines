package co.datapipelines.application.registry

import co.datapipelines.authorization.EntryKind
import java.net.URI
import java.net.URISyntaxException
import java.util.Locale

/**
 * The exact-origin and exact-return rules of an entry approval (#1338): one HTTPS origin with no path, query, fragment,
 * userinfo or wildcard, and one exact HTTPS return with no fragment or wildcard. A browser return lives at its origin; a
 * native return has no browser origin at all. A host is a DNS name or an IPv4 address: the approval's origin
 * CHECK stores no other, so a bracketed IPv6 literal is refused here rather than by a database constraint. Nothing here
 * fetches or resolves a host.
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
        val uri = parse(raw) ?: return null
        val pathless = uri.rawPath.isNullOrEmpty() && uri.rawQuery == null && uri.rawFragment == null
        return if (pathless) originOf(uri) else null
    }

    /** Whether [raw] is one exact HTTPS return: an absolute URI with a host, no fragment, no wildcard, no surrounding space. */
    fun isExactReturn(raw: String?): Boolean {
        if (raw.isNullOrEmpty() || raw.length > MAX_REDIRECT || FORBIDDEN.containsMatchIn(raw)) return false
        val uri = parse(raw) ?: return false
        return uri.rawFragment == null
    }

    /** The origin a return lives at, or null when it is not an exact return. */
    fun originOfReturn(raw: String): String? = if (isExactReturn(raw)) parse(raw)?.let(::originOf) else null

    /** Null when the pair is a valid [kind] pair; otherwise the refusal reason. */
    fun pairRefusal(
        kind: EntryKind,
        origin: String?,
        redirect: String?,
    ): String? =
        when {
            !isExactReturn(redirect) -> "entry_redirect_invalid"
            kind == EntryKind.NATIVE && origin != null -> "native_origin_forbidden"
            kind == EntryKind.BROWSER && canonicalOrigin(origin) != origin -> "entry_origin_invalid"
            kind == EntryKind.BROWSER && originOfReturn(requireNotNull(redirect)) != origin -> "entry_redirect_origin_mismatch"
            else -> null
        }

    fun reasonRefusal(reason: String?): String? =
        when {
            reason == null || reason.isBlank() -> "reason_required"
            reason.length > MAX_REASON -> "reason_too_long"
            else -> null
        }

    private fun parse(raw: String): URI? {
        val uri =
            try {
                URI(raw)
            } catch (_: URISyntaxException) {
                return null
            }
        return uri.takeIf {
            it.isAbsolute && it.scheme.equals(HTTPS, ignoreCase = false) && it.rawUserInfo == null && it.port <= MAX_PORT &&
                isStorableHost(it.host)
        }
    }

    private fun isStorableHost(host: String?): Boolean = host != null && STORABLE_HOST.matches(host.lowercase(Locale.ROOT))

    private fun originOf(uri: URI): String {
        val host = uri.host.lowercase(Locale.ROOT)
        val port = uri.port
        return if (port == -1 || port == DEFAULT_HTTPS_PORT) "$HTTPS://$host" else "$HTTPS://$host:$port"
    }
}
