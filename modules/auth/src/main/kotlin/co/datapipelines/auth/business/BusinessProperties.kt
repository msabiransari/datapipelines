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
    val auth: Auth = Auth(),
) {
    /**
     * Origins the operator approves for Business credentials (configuration.md §3.37, #1293 round 5, R5-D5): exact `https`
     * origins, canonicalized where used. Empty refuses every managed key set fetch and every native client.
     */
    data class Auth(
        val managedJwksOrigins: List<String> = emptyList(),
        val nativeRedirectOrigins: List<String> = emptyList(),
    )

    companion object {
        const val ENABLED_KEY: String = "datapipelines.business.enabled"
    }
}
