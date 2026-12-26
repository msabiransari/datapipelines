package co.datapipelines.web.config

import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.AuthProviderConfigImporter
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.ProviderMetadataHttpClient
import co.datapipelines.auth.ProviderNamespaceAdapter
import co.datapipelines.auth.SecretSealer
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.beans.factory.ObjectProvider
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import javax.sql.DataSource

/**
 * The one-time provider configuration import, run by the metadata migration strategy after the public migration and
 * before the Business migration (#1293 round 5, R5-D9), so Business V2's issuer backfill finds the configured providers.
 *
 * It is handed the pool the strategy already holds: Spring makes the JDBC beans wait for Flyway, so asking the container
 * for the importer bean from inside the migration would be a cycle. The importer's own start-up hook later finds the
 * registry initialized and only compares the configuration for drift.
 */
fun interface BusinessPreMigrationImport {
    fun importProviders(pool: DataSource)
}

/**
 * Wires [BusinessPreMigrationImport] from beans that do not wait for Flyway. Every collaborator is optional, so a slice
 * context without the auth wiring still starts; without them nothing is imported here and Business V2's issuer
 * backfill refuses a link whose issuer has no provider, by name.
 */
@Configuration
class BusinessPreMigrationImportConfiguration {
    @Bean
    fun businessPreMigrationImport(
        authProperties: ObjectProvider<AuthProperties>,
        providerMetadataHttpClient: ObjectProvider<ProviderMetadataHttpClient>,
        secretSealer: ObjectProvider<SecretSealer>,
        objectMapper: ObjectProvider<ObjectMapper>,
        namespaceAdapter: ObjectProvider<ProviderNamespaceAdapter>,
    ): BusinessPreMigrationImport =
        BusinessPreMigrationImport { pool ->
            val properties = authProperties.getIfAvailable() ?: return@BusinessPreMigrationImport
            val client = providerMetadataHttpClient.getIfAvailable() ?: return@BusinessPreMigrationImport
            val sealer = secretSealer.getIfAvailable() ?: return@BusinessPreMigrationImport
            val mapper = objectMapper.getIfAvailable() ?: return@BusinessPreMigrationImport
            AuthProviderConfigImporter(
                repository = AuthProviderRepository(JdbcTemplate(pool), mapper),
                authProperties = properties,
                metadataHttpClient = client,
                secretSealer = sealer,
                objectMapper = mapper,
                transactionManager = DataSourceTransactionManager(pool),
                namespaceAdapter = namespaceAdapter.getIfAvailable() ?: ProviderNamespaceAdapter.DEFAULT,
            ).importOnceOrCheckDrift()
        }
}
