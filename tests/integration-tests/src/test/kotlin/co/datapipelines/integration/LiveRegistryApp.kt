package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.support.GenericApplicationContext
import java.net.ServerSocket

/**
 * The real application over a contract database, started with the System providers it is configured with (#1293 r5 W5).
 * It listens on a port chosen before start-up and its base URL names that port, so the callback URL Spring Security builds
 * equals the redirect URI the sign-in started with.
 */
internal class LiveRegistryApp(
    private val database: SharedE2e.SharedPostgresRef,
    private val encryptionKey: String,
    private val providers: List<Provider>,
    /** The port, and so the base URL; a restart that must not change the configuration passes the same one. */
    val port: Int = ServerSocket(0).use { it.localPort },
    private val shape: Shape = Shape(),
) {
    /** What a suite adds to the shipped application: its public origin, further settings, and beans later lanes own (#1239). */
    class Shape(
        val baseUrl: String? = null,
        val settings: Map<String, String> = emptyMap(),
        val beans: (GenericApplicationContext) -> Unit = {},
    )

    /** One `datapipelines.auth.oidc.providers` entry. */
    data class Provider(
        val name: String,
        val issuer: String,
        val clientId: String,
        val displayName: String = name,
    )

    /** Starts the application; the caller closes it, which is the restart W5 b needs between two configurations. */
    fun started(): ConfigurableApplicationContext =
        SpringApplicationBuilder(DatapipelinesApplication::class.java)
            .registerShutdownHook(false)
            .initializers(ApplicationContextInitializer<GenericApplicationContext> { shape.beans(it) })
            .run(*settings().map { (k, v) -> "--$k=$v" }.toTypedArray())

    private fun settings(): Map<String, String> =
        mapOf(
            "server.port" to port.toString(),
            "management.server.port" to "0",
            "spring.datasource.url" to database.jdbcUrl,
            "spring.datasource.username" to MetadataLogins.RUNTIME,
            "spring.datasource.password" to database.password,
            "spring.flyway.enabled" to "false",
            "spring.flyway.url" to database.jdbcUrl,
            "spring.flyway.user" to MetadataLogins.MIGRATOR,
            "spring.flyway.password" to database.password,
            "datapipelines.metadata.migrator.username" to MetadataLogins.MIGRATOR,
            "datapipelines.metadata.migrator.password" to database.password,
            "datapipelines.metadata.runtime.username" to MetadataLogins.RUNTIME,
            "datapipelines.metadata.runtime.password" to database.password,
            "datapipelines.jwt.secret" to SharedApp.jwtSecret,
            "datapipelines.db.encryption-key" to encryptionKey,
            "datapipelines.auth.local.enabled" to "true",
            "datapipelines.auth.base-url" to (shape.baseUrl ?: "http://localhost:$port"),
            "datapipelines.scheduler.enabled" to "false",
        ) + redis() +
            providers
                .flatMapIndexed { i, p ->
                    val key = "datapipelines.auth.oidc.providers[$i]"
                    listOf(
                        "$key.name" to p.name,
                        "$key.client-id" to p.clientId,
                        "$key.client-secret" to "secret-${p.name}",
                        "$key.issuer-uri" to p.issuer,
                        "$key.display-name" to p.displayName,
                    )
                }.toMap() + shape.settings

    /** The shared Redis, which starts when it is first asked for: a suite that names one of its own never starts it. */
    private fun redis(): Map<String, String> =
        if (REDIS_HOST in shape.settings) {
            emptyMap()
        } else {
            mapOf(
                REDIS_HOST to SharedE2e.redisHost,
                REDIS_PORT to SharedE2e.redisPort.toString(),
                "datapipelines.redis.password" to "",
            )
        }

    companion object {
        const val REDIS_HOST = "datapipelines.redis.host"
        const val REDIS_PORT = "datapipelines.redis.port"

        /** Empties the provider registry so the next start-up imports its configuration once, as a first boot does. */
        fun uninitialize(harness: BusinessMetadataContractHarness) {
            harness.migrator.execute(
                "TRUNCATE public.auth_registry_audit, public.auth_registry_commands, " +
                    "public.auth_provider_versions, public.auth_providers CASCADE",
            )
            harness.migrator.execute(
                "UPDATE public.auth_registry_state SET initialized = FALSE, initialized_at = NULL, " +
                    "config_import_digest = NULL, config_drift_detected = FALSE, config_drift_summary = NULL " +
                    "WHERE singleton_key = 1",
            )
        }
    }
}
