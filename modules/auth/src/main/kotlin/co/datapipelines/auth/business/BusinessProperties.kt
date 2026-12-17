package co.datapipelines.auth.business

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * Optional Business authorization installation switch (configuration.md §3.37, #1292).
 *
 * Defaults to `false` on standalone installations: when disabled, no Business schema migration,
 * repository, service, or operator command activates.
 */
@ConfigurationProperties(prefix = "datapipelines.business")
data class BusinessProperties(
    val enabled: Boolean = false,
) {
    companion object {
        const val ENABLED_KEY: String = "datapipelines.business.enabled"
    }
}
