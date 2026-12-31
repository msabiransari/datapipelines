package co.datapipelines.config

import co.datapipelines.web.configuration.ConfigurationRefreshProperties

/**
 * §7 / §3.38 (#1363) — the four configuration refresh timers. They stay deployment settings whatever PostgreSQL manages, so
 * they are always judged, on the raw text: a bad one is a violation naming the key, not a binding stack trace. An unset key
 * takes its documented default, also when another key is judged against it.
 */
internal object ConfigurationTimerRules {
    const val RECONCILE_KEY = "datapipelines.configuration.reconcile-seconds"
    const val EXPIRY_KEY = "datapipelines.configuration.expiry-seconds"
    const val POLL_KEY = "datapipelines.configuration.poll-seconds"
    const val RETENTION_KEY = "datapipelines.configuration.retention-seconds"

    /** A sample outlives two missed periodic reads before anyone calls it expired. */
    const val READS_PER_EXPIRY = 3

    fun checkConfigurationReconcileSeconds(
        snapshot: ConfigSnapshot,
        violations: MutableList<String>,
    ) = judge(RECONCILE_KEY, snapshot.configurationReconcileSeconds, violations)

    fun checkConfigurationExpirySeconds(
        snapshot: ConfigSnapshot,
        violations: MutableList<String>,
    ) {
        judge(EXPIRY_KEY, snapshot.configurationExpirySeconds, violations)
        val reconcile =
            secondsOf(snapshot.configurationReconcileSeconds, ConfigurationRefreshProperties.DEFAULT_RECONCILE_SECONDS) ?: return
        val expiry = secondsOf(snapshot.configurationExpirySeconds, ConfigurationRefreshProperties.DEFAULT_EXPIRY_SECONDS) ?: return
        // In Long: three times the largest accepted period does not fit an Int.
        if (expiry.toLong() < READS_PER_EXPIRY * reconcile.toLong()) {
            violations += "$EXPIRY_KEY ($expiry) must be at least $READS_PER_EXPIRY times $RECONCILE_KEY ($reconcile); §3.38."
        }
    }

    fun checkConfigurationPollSeconds(
        snapshot: ConfigSnapshot,
        violations: MutableList<String>,
    ) = judge(POLL_KEY, snapshot.configurationPollSeconds, violations)

    fun checkConfigurationRetentionSeconds(
        snapshot: ConfigSnapshot,
        violations: MutableList<String>,
    ) = judge(RETENTION_KEY, snapshot.configurationRetentionSeconds, violations)

    private fun judge(
        key: String,
        raw: String?,
        violations: MutableList<String>,
    ) {
        if (raw != null && wholeSeconds(raw) == null) {
            violations += "$key '$raw' must be a whole number of seconds from 1 to ${Int.MAX_VALUE}; §3.38."
        }
    }

    /** The value that would run, or null when the text is refused already. */
    private fun secondsOf(
        raw: String?,
        default: Int,
    ): Int? = if (raw == null) default else wholeSeconds(raw)

    private fun wholeSeconds(raw: String): Int? = raw.trim().toIntOrNull()?.takeIf { it >= 1 }
}
