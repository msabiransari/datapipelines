package co.datapipelines.config

import co.datapipelines.web.config.ReleaseDependencyProperties

/**
 * The §3.19 promotion plan bounds #523 added (promotion-tree-walk R11), in a rule file of their own for the
 * reason [PostureRules] has one: the validator's companion is at the size the build's complexity guard allows.
 * `ConfigValidatorCheckCountTest` counts `check*` declarations across every rule file, so the rule here is in
 * the number the boot line quotes.
 */
internal object PromotionPlanRules {
    /**
     * §7 / §3.19 (#523, promotion-tree-walk R11) — the three keys of one press, each an integer in `1..` a ceiling this
     * module's validation already has, referenced by name and never retyped: a plan is counted in the unit of
     * `datapipelines.release.dependencies.max-versions` (distinct releases), and its two waits are bounded by the
     * longest metadata wait that validation accepts. Raw strings, so a word is a NAMED violation.
     */
    internal fun checkPromotionPlanBounds(
        snapshot: ConfigSnapshot,
        violations: MutableList<String>,
    ) {
        val bounds =
            listOf(
                Triple(
                    "datapipelines.deployment.promotion.max-plan-versions",
                    snapshot.promotionMaxPlanVersions,
                    ReleaseDependencyProperties.MAX_VERSIONS_CEILING,
                ),
                Triple(
                    "datapipelines.deployment.promotion.plan-deadline-seconds",
                    snapshot.promotionPlanDeadlineSeconds,
                    ReleaseDependencyProperties.MAX_METADATA_TIMEOUT_SECONDS,
                ),
                Triple(
                    "datapipelines.deployment.promotion.run-budget-seconds",
                    snapshot.promotionRunBudgetSeconds,
                    ReleaseDependencyProperties.MAX_METADATA_TIMEOUT_SECONDS,
                ),
            )
        bounds.forEach { (key, raw, max) ->
            if (raw == null) return@forEach
            val parsed = raw.trim().toIntOrNull()
            if (parsed == null || parsed !in 1..max) {
                violations += "$key '$raw' is not an integer in 1..$max (§3.19)."
            }
        }
    }
}
