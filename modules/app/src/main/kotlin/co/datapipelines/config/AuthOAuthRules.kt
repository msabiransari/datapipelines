package co.datapipelines.config

import java.net.URI

/**
 * §3.4 / §7 (#1237, dp-auth-spec §4) — OAuth toggle and shared MFA rate-limit startup rules.
 *
 * - `datapipelines.auth.oauth.mfa-per-account` is always validated in [MIN_RATE_LIMIT]..[MAX_RATE_LIMIT]
 *   (default 5/min), whether OAuth is enabled or disabled.
 * - `datapipelines.auth.oauth.enabled=true` requires `datapipelines.auth.base-url` to be an explicit
 *   `https://` origin with no path, query, userinfo or fragment. Management MFA enforces independently
 *   when `enabled=false` and imposes no HTTPS requirement on `base-url`.
 * - the attempt and code lifetimes and the two protocol budgets (#1239, [PROTOCOL_BOUNDS]) are always validated, so a
 *   bad value is found before the day somebody enables OAuth.
 */
internal object AuthOAuthRules {
    const val MIN_RATE_LIMIT = 1
    const val MAX_RATE_LIMIT = 10_000
    private const val PREFIX = "datapipelines.auth.oauth."

    /** One protocol key: its inclusive range and its shipped default. */
    internal data class Bound(
        val range: IntRange,
        val default: Int,
    )

    /** §3.4 (#1239) — the four protocol keys by suffix. */
    internal val PROTOCOL_BOUNDS: Map<String, Bound> =
        mapOf(
            "transaction-ttl-seconds" to Bound(60..900, 600),
            "code-ttl-seconds" to Bound(30..600, 300),
            "authorize-per-ip" to Bound(MIN_RATE_LIMIT..MAX_RATE_LIMIT, 10),
            "token-per-client" to Bound(MIN_RATE_LIMIT..MAX_RATE_LIMIT, 60),
        )

    /** The raw values that bind, by suffix; an absent key keeps its default and is not judged. */
    fun readProtocolBounds(property: (String) -> String?): Map<String, String> =
        PROTOCOL_BOUNDS.keys.mapNotNull { suffix -> property(PREFIX + suffix)?.let { suffix to it } }.toMap()

    fun checkOAuthProtocolBounds(
        snapshot: ConfigSnapshot,
        violations: MutableList<String>,
    ) {
        for ((suffix, bound) in PROTOCOL_BOUNDS) {
            val raw = snapshot.oauthProtocolBounds[suffix]?.trim()
            if (raw.isNullOrEmpty()) continue
            val parsed = raw.toIntOrNull()
            if (parsed == null || parsed !in bound.range) {
                violations +=
                    "$PREFIX$suffix is '$raw'; §7 requires an integer in " +
                    "${bound.range.first}..${bound.range.last} (default ${bound.default})."
            }
        }
    }

    fun checkOAuthMfaLimit(
        snapshot: ConfigSnapshot,
        violations: MutableList<String>,
    ) {
        val raw = snapshot.oauthMfaPerAccount?.trim()
        if (raw.isNullOrEmpty()) return
        val parsed = raw.toIntOrNull()
        if (parsed == null || parsed !in MIN_RATE_LIMIT..MAX_RATE_LIMIT) {
            violations +=
                "datapipelines.auth.oauth.mfa-per-account is '$raw'; §7 requires an integer in " +
                "$MIN_RATE_LIMIT..$MAX_RATE_LIMIT (default 5)."
        }
    }

    fun checkOAuthOrigin(
        snapshot: ConfigSnapshot,
        violations: MutableList<String>,
    ) {
        if (!snapshot.oauthEnabled) return
        val baseUrl = snapshot.authBaseUrl?.trim().orEmpty()
        if (baseUrl.isEmpty()) {
            violations +=
                "datapipelines.auth.oauth.enabled=true requires datapipelines.auth.base-url to be an " +
                "explicit https:// origin with no path, query, userinfo or fragment."
            return
        }
        val uri =
            try {
                URI(baseUrl)
            } catch (_: IllegalArgumentException) {
                violations += "datapipelines.auth.base-url '$baseUrl' is not a valid URI for datapipelines.auth.oauth.enabled=true."
                return
            }
        val invalid =
            !uri.scheme.equals("https", ignoreCase = true) ||
                uri.host.isNullOrBlank() ||
                !uri.rawUserInfo.isNullOrEmpty() ||
                !uri.rawPath.isNullOrEmpty() ||
                uri.rawQuery != null ||
                uri.rawFragment != null
        if (invalid) {
            violations +=
                "datapipelines.auth.oauth.enabled=true requires datapipelines.auth.base-url to be an " +
                "https:// origin with no path, query, userinfo or fragment (got '$baseUrl')."
        }
    }
}
