package co.datapipelines.web.config

import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.ProviderNamespaceAdapter
import co.datapipelines.auth.ProviderNamespaceBackfill
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.beans.factory.ObjectProvider
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import javax.sql.DataSource

/**
 * The start-up step that writes the namespace row of every provider that predates the shared login directory (#1337 r3
 * D2). The metadata migration strategy runs it on the MIGRATION login's data source, after the public migration and the
 * one-time import and before Business V2/V3 and the directory reconciliation.
 */
fun interface ProviderNamespaceBackfillStep {
    fun backfill(migrationDataSource: DataSource)
}

/** Wires [ProviderNamespaceBackfillStep] from beans that do not wait for Flyway, with the production adapter by default. */
@Configuration
class ProviderNamespaceBackfillConfiguration {
    @Bean
    fun providerNamespaceBackfillStep(
        objectMapper: ObjectProvider<ObjectMapper>,
        namespaceAdapter: ObjectProvider<ProviderNamespaceAdapter>,
    ): ProviderNamespaceBackfillStep =
        ProviderNamespaceBackfillStep { migrationDataSource ->
            ProviderNamespaceBackfill(
                repository = AuthProviderRepository(JdbcTemplate(migrationDataSource), objectMapper.getIfAvailable { ObjectMapper() }),
                transactionManager = DataSourceTransactionManager(migrationDataSource),
                adapter = namespaceAdapter.getIfAvailable() ?: ProviderNamespaceAdapter.DEFAULT,
            ).run()
        }
}
