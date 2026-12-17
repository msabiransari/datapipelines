package co.datapipelines.config

/**
 * §3.37 / §7 (#1292) — strict boolean validation for `datapipelines.business.enabled`.
 *
 * Key spelled as a literal (`auth` is not on `app`'s compile classpath).
 */
internal object BusinessRules {
    const val ENABLED_KEY = "datapipelines.business.enabled"
    const val ENABLED_ENV = "DATAPIPELINES_BUSINESS_ENABLED"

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

    fun isBusinessEnabled(raw: String?): Boolean = raw?.trim()?.equals("true", ignoreCase = true) == true
}
