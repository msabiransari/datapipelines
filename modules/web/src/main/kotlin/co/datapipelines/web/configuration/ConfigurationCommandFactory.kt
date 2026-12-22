package co.datapipelines.web.configuration

import co.datapipelines.application.configuration.ConfigurationAccess
import co.datapipelines.application.configuration.ConfigurationChangeNotifier
import co.datapipelines.application.configuration.ConfigurationCommands
import co.datapipelines.application.configuration.ConfigurationEngine
import co.datapipelines.application.configuration.ConfigurationSnapshotProvider
import co.datapipelines.application.configuration.HostConfigurationAccess
import co.datapipelines.application.configuration.SettingsAdapterRegistry
import co.datapipelines.application.configuration.SettingsCatalog
import co.datapipelines.application.configurationstore.MetadataConfigurationCommandStore
import co.datapipelines.application.configurationstore.MetadataConfigurationStore
import co.datapipelines.application.configurationstore.metadataConfigurationTime
import org.springframework.transaction.PlatformTransactionManager
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

/**
 * Builds the configuration command service over the metadata login (#1362). Building one reads no table and no deployment
 * setting. The service never imports an installation and never installs a release, which only a server start does.
 */
class ConfigurationCommandFactory(
    private val dataSource: DataSource,
    private val transactions: PlatformTransactionManager,
    private val catalog: SettingsCatalog,
    private val adapters: SettingsAdapterRegistry,
    private val storageFailure: (RuntimeException) -> Unit = {},
    private val newGeneration: () -> UUID = UUID::randomUUID,
    private val now: () -> Instant = { metadataConfigurationTime(dataSource) },
) {
    /** For one `dp-admin` process: the host's own operations, no consumer to publish to and nobody to notify. */
    fun host(): ConfigurationCommands =
        create(HostConfigurationAccess, ConfigurationSnapshotProvider(), ConfigurationChangeNotifier.NONE)

    /** Over the [provider] and [notifier] a process already has. Without an [access] every call is denied. */
    fun create(
        access: ConfigurationAccess?,
        provider: ConfigurationSnapshotProvider,
        notifier: ConfigurationChangeNotifier,
    ): ConfigurationCommands {
        val engine =
            ConfigurationEngine(
                catalog = catalog,
                adapters = adapters,
                store = MetadataConfigurationStore(dataSource, transactions),
                provider = provider,
                firstRunInputs = { error("configuration_commands_never_import") },
                newGeneration = newGeneration,
                now = now,
                notifier = notifier,
            )
        return ConfigurationCommands(engine, MetadataConfigurationCommandStore(dataSource, transactions), access, storageFailure)
    }
}
