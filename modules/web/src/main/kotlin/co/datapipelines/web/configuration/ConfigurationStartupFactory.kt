package co.datapipelines.web.configuration

import co.datapipelines.application.configuration.ConfigurationEngine
import co.datapipelines.application.configuration.ConfigurationOutcome
import co.datapipelines.application.configuration.ConfigurationSnapshotProvider
import co.datapipelines.application.configuration.ConfigurationStore
import co.datapipelines.application.configuration.SettingsAdapterRegistry
import co.datapipelines.application.configuration.SettingsCatalog
import co.datapipelines.application.configuration.SettingsCatalogLoader
import co.datapipelines.application.configurationstore.MetadataConfigurationStore
import co.datapipelines.application.configurationstore.metadataConfigurationTime
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.transaction.PlatformTransactionManager
import java.util.UUID
import javax.sql.DataSource

/** Scope for the provider made available only after successful startup. */
class InitializedConfiguration internal constructor(
    internal val provider: ConfigurationSnapshotProvider,
)

/** Web composition for the configuration engine. The app owns the order of database initialization. */
@Configuration(proxyBeanMethods = false)
class ConfigurationStartupFactory {
    @Bean
    fun configurationSettingsCatalog(
        @Qualifier("configurationSettingsAdapters") adapters: SettingsAdapterRegistry,
    ): SettingsCatalog = SettingsCatalogLoader(adapters).loadPackaged()

    @Bean
    fun configurationSettingsAdapters(): SettingsAdapterRegistry = SettingsAdapterRegistry.PRODUCTION

    @Bean
    fun metadataConfigurationStore(
        dataSource: DataSource,
        @Qualifier("metadataTransactionManager") transactions: PlatformTransactionManager,
    ): ConfigurationStore = MetadataConfigurationStore(dataSource, transactions)

    @Bean
    fun configurationSnapshotProvider(initialized: InitializedConfiguration): ConfigurationSnapshotProvider = initialized.provider

    @Bean
    fun configurationInitializer(
        catalog: SettingsCatalog,
        adapters: SettingsAdapterRegistry,
        store: ConfigurationStore,
        environment: ConfigurableEnvironment,
        dataSource: DataSource,
    ): ConfigurationInitializer = ConfigurationInitializer(catalog, adapters, store, environment, dataSource)
}

/** Validates and publishes the committed target before any managed consumer can capture it. */
class ConfigurationInitializer internal constructor(
    private val catalog: SettingsCatalog,
    private val adapters: SettingsAdapterRegistry,
    private val store: ConfigurationStore,
    private val environment: ConfigurableEnvironment,
    private val dataSource: DataSource,
) {
    fun initialize(): InitializedConfiguration {
        val provider = ConfigurationSnapshotProvider()
        val engine =
            ConfigurationEngine(
                catalog,
                adapters,
                store,
                provider,
                DeploymentConfigurationInputs(environment, catalog)::read,
                UUID::randomUUID,
                { metadataConfigurationTime(dataSource) },
            )
        val outcome = engine.initialize()
        check(outcome is ConfigurationOutcome.Applied) {
            val reason = (outcome as? ConfigurationOutcome.Refused)?.reason?.wire ?: "unexpected_outcome"
            "Configuration startup refused ($reason). Check the metadata connection and installed configuration before restarting."
        }
        val installed =
            outcome.snapshot.target.catalog.releases
                .mapTo(mutableSetOf()) { it.key to it.version }
        check(catalog.releases.all { (it.key to it.version) in installed }) {
            "Configuration startup refused (pending_local_release). Use a build that matches the installed configuration."
        }
        return InitializedConfiguration(provider)
    }
}
