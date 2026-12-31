package co.datapipelines.web.configuration

import co.datapipelines.application.configuration.ConfigurationBoot
import co.datapipelines.application.configuration.ConfigurationChangeNotifier
import co.datapipelines.application.configuration.ConfigurationCoordinator
import co.datapipelines.application.configuration.ConfigurationEngine
import co.datapipelines.application.configuration.ConfigurationObservations
import co.datapipelines.application.configuration.ConfigurationOutcome
import co.datapipelines.application.configuration.ConfigurationParticipant
import co.datapipelines.application.configuration.ConfigurationReporter
import co.datapipelines.application.configuration.ConfigurationSnapshotProvider
import co.datapipelines.application.configuration.ConfigurationStore
import co.datapipelines.application.configuration.FirstRunInputs
import co.datapipelines.application.configuration.SettingOwner
import co.datapipelines.application.configuration.SettingsAdapterRegistry
import co.datapipelines.application.configuration.SettingsCatalog
import co.datapipelines.application.configuration.SettingsCatalogLoader
import co.datapipelines.application.configuration.StartupInput
import co.datapipelines.application.configurationstore.BoundedConfigurationStore
import co.datapipelines.application.configurationstore.ConfigurationConnections
import co.datapipelines.application.configurationstore.ConfigurationProcess
import co.datapipelines.application.configurationstore.MetadataConfigurationObservations
import co.datapipelines.application.configurationstore.MetadataConfigurationStore
import co.datapipelines.application.configurationstore.metadataConfigurationTime
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.info.BuildProperties
import org.springframework.context.ApplicationEventPublisher
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.transaction.PlatformTransactionManager
import java.util.UUID
import javax.sql.DataSource

/** What a successful start made: the one provider of this server and the one coordinator that writes it. */
class InitializedConfiguration internal constructor(
    internal val provider: ConfigurationSnapshotProvider,
    internal val coordinator: ConfigurationCoordinator,
    private val reporter: ConfigurationReporter,
) {
    /** The registration this server reports under now. */
    internal val servingBoot: ConfigurationBoot? get() = reporter.boot
}

/** The release catalog and adapters of this build. Creating them reads neither the database nor a deployment setting. */
@Configuration(proxyBeanMethods = false)
class ConfigurationCatalogConfiguration {
    @Bean
    fun configurationSettingsCatalog(
        @Qualifier("configurationSettingsAdapters") adapters: SettingsAdapterRegistry,
    ): SettingsCatalog = SettingsCatalogLoader(adapters).loadPackaged()

    @Bean
    fun configurationSettingsAdapters(window: ObjectProvider<ActivityWindow>): SettingsAdapterRegistry =
        SettingsAdapterRegistry(listOf(ActivityWindowAdapter { window.ifAvailable }))

    @Bean
    fun activityOwnership(adapters: SettingsAdapterRegistry): ActivityOwnership = ActivityOwnership(adapters)
}

/** Gives the deployment values to the one start that imports a new installation. No other start may ask for them. */
fun interface ConfigurationImportInputs {
    fun supply(): FirstRunInputs
}

/** Web composition for the configuration engine. The app owns the order of database initialization. */
@Configuration(proxyBeanMethods = false)
@Import(ConfigurationCatalogConfiguration::class)
@EnableConfigurationProperties(ConfigurationRefreshProperties::class)
class ConfigurationStartupFactory {
    @Bean
    fun metadataConfigurationStore(
        dataSource: DataSource,
        @Qualifier("metadataTransactionManager") transactions: PlatformTransactionManager,
    ): ConfigurationStore = MetadataConfigurationStore(dataSource, transactions)

    @Bean
    fun configurationSnapshotProvider(initialized: InitializedConfiguration): ConfigurationSnapshotProvider = initialized.provider

    @Bean
    fun configurationCoordinator(initialized: InitializedConfiguration): ConfigurationCoordinator = initialized.coordinator

    @Bean
    fun configurationWake(): ConfigurationWake = ConfigurationWake()

    /** A context without a broker has no hint publisher. Its commits still wake its own read. */
    @Bean
    fun configurationChangeNotifier(
        wake: ConfigurationWake,
        hints: ObjectProvider<ConfigurationHintPublisher>,
    ): ConfigurationChangeNotifier = ServerConfigurationNotifier(wake) { hints.ifAvailable }

    @Bean
    fun configurationImportInputs(
        environment: ConfigurableEnvironment,
        catalog: SettingsCatalog,
    ): ConfigurationImportInputs = ConfigurationImportInputs { DeploymentConfigurationInputs(environment, catalog).read() }

    /** For the reads, the reports and the status of a running server. The import and the commands use the metadata pool. */
    @Bean
    fun configurationConnections(dataSource: DataSource): ConfigurationConnections = ConfigurationConnections.over(dataSource)

    /** The label of the process is generated, because a host name or a path would say where it runs. */
    @Bean
    fun configurationObservations(
        connections: ConfigurationConnections,
        properties: ConfigurationRefreshProperties,
        build: ObjectProvider<BuildProperties>,
    ): ConfigurationObservations {
        val process = ConfigurationProcess.of("i-" + UUID.randomUUID().toString().take(LABEL_CHARS), build.ifAvailable?.version)
        return MetadataConfigurationObservations(connections.dataSource, connections.transactions, process, properties.timings)
    }

    @Bean
    @Suppress("LongParameterList") // the parts of the engine and of the one coordinator over it
    fun configurationInitializer(
        catalog: SettingsCatalog,
        adapters: SettingsAdapterRegistry,
        store: ConfigurationStore,
        environment: ConfigurableEnvironment,
        dataSource: DataSource,
        connections: ConfigurationConnections,
        notifier: ConfigurationChangeNotifier,
        inputs: ConfigurationImportInputs,
        observations: ConfigurationObservations,
        participants: ObjectProvider<ConfigurationParticipant>,
        events: ApplicationEventPublisher,
    ): ConfigurationInitializer {
        val provider = ConfigurationSnapshotProvider()
        val engine =
            ConfigurationEngine(
                catalog = catalog,
                adapters = adapters,
                store = store,
                provider = provider,
                firstRunInputs = inputs::supply,
                newGeneration = UUID::randomUUID,
                now = { metadataConfigurationTime(dataSource) },
                notifier = notifier,
                reads = BoundedConfigurationStore(connections.dataSource, connections.transactions),
                publishes = false,
            )
        return ConfigurationInitializer(provider, engine, adapters, observations, participants.orderedStream().toList(), events) {
            startupInputs(DeploymentConfigurationInputs(environment, catalog), catalog)
        }
    }

    /** One safe reading of each managed setting for the reports of this start. No target is ever taken from it. */
    private fun startupInputs(
        inputs: DeploymentConfigurationInputs,
        catalog: SettingsCatalog,
    ): Map<String, StartupInput> =
        catalog.settings
            .map { it.definition }
            .filter { it.change.owner == SettingOwner.DATABASE && !it.secret }
            .associate { it.key to StartupInput.of(it, inputs.read(it)) }

    private companion object {
        const val LABEL_CHARS = 8
    }
}

/** Validates and publishes the committed target before any managed consumer can capture it. */
class ConfigurationInitializer internal constructor(
    private val provider: ConfigurationSnapshotProvider,
    private val engine: ConfigurationEngine,
    private val adapters: SettingsAdapterRegistry,
    private val observations: ConfigurationObservations,
    private val participants: List<ConfigurationParticipant>,
    private val events: ApplicationEventPublisher,
    private val startupInputs: () -> Map<String, StartupInput>,
) {
    fun initialize(): InitializedConfiguration {
        val reporter =
            ConfigurationReporter(observations, adapters, startupInputs, UUID::randomUUID, ConfigurationStorageLog::reportFailed)
        val coordinator =
            ConfigurationCoordinator(engine, provider, adapters, participants, reporter) {
                events.publishEvent(ConfigurationAdmissionChanged(it))
            }
        val outcome = coordinator.initialize()
        check(outcome is ConfigurationOutcome.Applied) {
            val refused = outcome as? ConfigurationOutcome.Refused
            val reason = refused?.reason?.wire ?: "unexpected_outcome"
            val step = listOfNotNull(refused?.key?.let { "setting $it" }, refused?.version?.let { "version $it" }).joinToString(" ")
            val where = if (step.isEmpty()) "" else " Refused at $step."
            "Configuration startup refused ($reason).$where Check the metadata connection and installed configuration before restarting."
        }
        return InitializedConfiguration(provider, coordinator, reporter)
    }
}
