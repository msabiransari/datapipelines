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
 */
internal object AuthOAuthRules {
    const val MIN_RATE_LIMIT = 1
    const val MAX_RATE_LIMIT = 10_000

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
