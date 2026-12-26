package co.datapipelines.web.configuration

import co.datapipelines.application.configurationstore.ConfigurationTimings
import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

/**
 * The `datapipelines.configuration.*` keys, in whole seconds (configuration.md §3.38). A sample counts for `expiry`, which is
 * at least three `reconcile` periods, and its row is shown for `retention` after that. `poll` is the pace the status answer
 * asks a page to keep. The validator refuses every value outside the documented range before a context binds them.
 */
@ConfigurationProperties(prefix = "datapipelines.configuration")
data class ConfigurationRefreshProperties(
    val reconcileSeconds: Int = DEFAULT_RECONCILE_SECONDS,
    val expirySeconds: Int = DEFAULT_EXPIRY_SECONDS,
    val pollSeconds: Int = DEFAULT_POLL_SECONDS,
    val retentionSeconds: Int = DEFAULT_RETENTION_SECONDS,
) {
    val timings: ConfigurationTimings
        get() = ConfigurationTimings(Duration.ofSeconds(expirySeconds.toLong()), Duration.ofSeconds(retentionSeconds.toLong()))

    companion object {
        const val DEFAULT_RECONCILE_SECONDS = 10
        const val DEFAULT_EXPIRY_SECONDS = 30
        const val DEFAULT_POLL_SECONDS = 5
        const val DEFAULT_RETENTION_SECONDS = 86_400
    }
}
