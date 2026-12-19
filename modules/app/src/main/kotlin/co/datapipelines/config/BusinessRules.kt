package co.datapipelines.config

/**
 * §3.37 / §7 (#1292) — strict boolean validation for `datapipelines.business.enabled`.
 *
 * Key spelled as a literal (`auth` is not on `app`'s compile classpath).
 */
internal object BusinessRules {
    const val ENABLED_KEY = "datapipelines.business.enabled"
    const val ENABLED_ENV = "DATAPIPELINES_BUSINESS_ENABLED"
    const val MANAGED_JWKS_ORIGINS_KEY = "datapipelines.business.auth.managed-jwks-origins"
    const val NATIVE_REDIRECT_ORIGINS_KEY = "datapipelines.business.auth.native-redirect-origins"

    fun checkBusinessEnabled(
        snapshot: ConfigSnapshot,
        violations: MutableList<String>,
    ) {
        val raw = snapshot.businessEnabledRaw ?: return
        val normalized = raw.trim().lowercase()
        if (normalized != "true" && normalized != "false") {
            violations +=
                "$ENABLED_KEY is '$raw' (env $ENABLED_ENV); §3.37 requires 'true' or 'false' when set."
        }
    }

    /**
     * §3.37 / §7 (#1293 round 5, R5-D5) — every entry of `datapipelines.business.auth.managed-jwks-origins` and
     * `datapipelines.business.auth.native-redirect-origins` is one exact `https` origin: a host, no user info, path,
     * query or fragment. A bad entry refuses startup; an empty list is valid and refuses every managed key set or
     * native client.
     */
    fun checkBusinessTrustedOrigins(
        snapshot: ConfigSnapshot,
        violations: MutableList<String>,
    ) {
        snapshot.businessTrustedOrigins.forEach { (key, entries) ->
            entries.filterNot(::isExactHttpsOrigin).forEach { entry ->
                violations += "$key entry '$entry' is not an exact https origin (scheme://host[:port]); §3.37 requires one."
            }
        }
    }

    private fun isExactHttpsOrigin(raw: String): Boolean {
        val uri = runCatching { java.net.URI(raw.trim()) }.getOrNull() ?: return false
        return uri.scheme.equals("https", ignoreCase = true) &&
            !uri.host.isNullOrBlank() &&
            uri.rawUserInfo == null &&
            uri.rawPath.isNullOrEmpty() &&
            uri.rawQuery == null &&
            uri.rawFragment == null
    }

    fun isBusinessEnabled(raw: String?): Boolean = raw?.trim()?.equals("true", ignoreCase = true) == true
}
