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
     *
     * #1168 — a fourth key with its own smallest value: `max-target-response-bytes`, the bytes the sender reads of one
     * answer from its target, in `1048576..268435456` (1 MiB to 256 MiB; the largest keeps a read's arithmetic in an `Int`).
     */
    internal fun checkPromotionPlanBounds(
        snapshot: ConfigSnapshot,
        violations: MutableList<String>,
    ) {
        val bounds =
            listOf(
                Bound(
                    "datapipelines.deployment.promotion.max-plan-versions",
                    snapshot.promotionMaxPlanVersions,
                    1..ReleaseDependencyProperties.MAX_VERSIONS_CEILING,
                ),
                Bound(
                    "datapipelines.deployment.promotion.plan-deadline-seconds",
                    snapshot.promotionPlanDeadlineSeconds,
                    1..ReleaseDependencyProperties.MAX_METADATA_TIMEOUT_SECONDS,
                ),
                Bound(
                    "datapipelines.deployment.promotion.run-budget-seconds",
                    snapshot.promotionRunBudgetSeconds,
                    1..ReleaseDependencyProperties.MAX_METADATA_TIMEOUT_SECONDS,
                ),
                Bound(
                    "datapipelines.deployment.promotion.max-target-response-bytes",
                    snapshot.promotionMaxTargetResponseBytes,
                    MIN_TARGET_RESPONSE_BYTES..MAX_TARGET_RESPONSE_BYTES,
                ),
            )
        bounds.forEach { (key, raw, range) ->
            if (raw == null) return@forEach
            val parsed = raw.trim().toIntOrNull()
            if (parsed == null || parsed !in range) {
                violations += "$key '$raw' is not an integer in ${range.first}..${range.last} (§3.19)."
            }
        }
    }

    /** One key's raw value and the integers it admits. */
    private data class Bound(
        val key: String,
        val raw: String?,
        val range: IntRange,
    )

    /** #1168 — `max-target-response-bytes`: 1 MiB … 256 MiB. */
    private const val MIN_TARGET_RESPONSE_BYTES = 1_048_576
    private const val MAX_TARGET_RESPONSE_BYTES = 268_435_456
}
