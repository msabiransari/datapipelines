package co.datapipelines.web.configuration

import co.datapipelines.application.configuration.ConfigurationChangeNotifier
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
import org.springframework.context.annotation.Import
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.transaction.PlatformTransactionManager
import java.util.UUID
import javax.sql.DataSource

/** Scope for the provider made available only after successful startup. */
class InitializedConfiguration internal constructor(
    internal val provider: ConfigurationSnapshotProvider,
)

/** The release catalog and adapters of this build. Creating them reads neither the database nor a deployment setting. */
@Configuration(proxyBeanMethods = false)
class ConfigurationCatalogConfiguration {
    @Bean
    fun configurationSettingsCatalog(
        @Qualifier("configurationSettingsAdapters") adapters: SettingsAdapterRegistry,
    ): SettingsCatalog = SettingsCatalogLoader(adapters).loadPackaged()

    @Bean
    fun configurationSettingsAdapters(): SettingsAdapterRegistry = SettingsAdapterRegistry.PRODUCTION
}

/** Web composition for the configuration engine. The app owns the order of database initialization. */
@Configuration(proxyBeanMethods = false)
@Import(ConfigurationCatalogConfiguration::class)
class ConfigurationStartupFactory {
    @Bean
    fun metadataConfigurationStore(
        dataSource: DataSource,
        @Qualifier("metadataTransactionManager") transactions: PlatformTransactionManager,
    ): ConfigurationStore = MetadataConfigurationStore(dataSource, transactions)

    @Bean
    fun configurationSnapshotProvider(initialized: InitializedConfiguration): ConfigurationSnapshotProvider = initialized.provider

    /** No transport connects the instances yet. */
    @Bean
    fun configurationChangeNotifier(): ConfigurationChangeNotifier = ConfigurationChangeNotifier.NONE

    @Bean
    fun configurationInitializer(
        catalog: SettingsCatalog,
        adapters: SettingsAdapterRegistry,
        store: ConfigurationStore,
        environment: ConfigurableEnvironment,
        dataSource: DataSource,
        notifier: ConfigurationChangeNotifier,
    ): ConfigurationInitializer = ConfigurationInitializer(catalog, adapters, store, environment, dataSource, notifier)
}

/** Validates and publishes the committed target before any managed consumer can capture it. */
class ConfigurationInitializer internal constructor(
    private val catalog: SettingsCatalog,
    private val adapters: SettingsAdapterRegistry,
    private val store: ConfigurationStore,
    private val environment: ConfigurableEnvironment,
    private val dataSource: DataSource,
    private val notifier: ConfigurationChangeNotifier,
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
                notifier,
            )
        val outcome = engine.initialize()
        check(outcome is ConfigurationOutcome.Applied) {
            val refused = outcome as? ConfigurationOutcome.Refused
            val reason = refused?.reason?.wire ?: "unexpected_outcome"
            val step = listOfNotNull(refused?.key?.let { "setting $it" }, refused?.version?.let { "version $it" }).joinToString(" ")
            val where = if (step.isEmpty()) "" else " Refused at $step."
            "Configuration startup refused ($reason).$where Check the metadata connection and installed configuration before restarting."
        }
        return InitializedConfiguration(provider)
    }
}
