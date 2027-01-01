package co.datapipelines.web.configuration

import co.datapipelines.application.configuration.ConfigurationAccess
import co.datapipelines.application.configuration.ConfigurationAdmission
import co.datapipelines.application.configuration.ConfigurationChangeNotifier
import co.datapipelines.application.configuration.ConfigurationCommands
import co.datapipelines.application.configuration.ConfigurationCoordinator
import co.datapipelines.application.configuration.ConfigurationSnapshotProvider
import co.datapipelines.application.configuration.ConfigurationStatus
import co.datapipelines.application.configuration.RunningValueRegistry
import co.datapipelines.application.configuration.SettingsAdapterRegistry
import co.datapipelines.application.configuration.SettingsCatalog
import co.datapipelines.application.configurationstore.ConfigurationConnections
import co.datapipelines.application.configurationstore.MetadataConfigurationStatus
import co.datapipelines.auth.AuthErrorWriter
import co.datapipelines.auth.ManagementMfaMode
import co.datapipelines.auth.MfaRepository
import co.datapipelines.executor.ExecutorConfig
import co.datapipelines.scheduler.LaunchPermission
import co.datapipelines.scheduler.SchedulerAdmission
import co.datapipelines.web.config.ExecutionDrainLifecycle
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.Environment
import org.springframework.data.redis.connection.RedisConnectionFactory
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.listener.ChannelTopic
import org.springframework.data.redis.listener.RedisMessageListenerContainer
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.scheduling.config.ScheduledTaskHolder
import org.springframework.transaction.PlatformTransactionManager
import javax.sql.DataSource

/** The command service of this server, for whoever can say which callers have live authority. Without that every call is denied. */
fun interface ServerConfigurationCommands {
    fun over(access: ConfigurationAccess?): ConfigurationCommands
}

/**
 * Keeps the managed settings of a running server at the committed target (record §4). Four triggers reach the one coordinator,
 * and each is enough alone: the start, a commit of this server, the broker (a hint, or a subscription after a gap) and the
 * periodic tick.
 */
@Configuration(proxyBeanMethods = false)
@Suppress("TooManyFunctions") // the wiring class: one function per bean
class ConfigurationRefreshConfiguration {
    @Bean
    fun configurationHintPublisher(redis: StringRedisTemplate): ConfigurationHintPublisher =
        ConfigurationHintPublisher { redis.convertAndSend(ConfigurationHint.CHANNEL, ConfigurationHint.encode(it)) }

    @Bean
    fun configurationHintListener(wake: ConfigurationWake): ConfigurationHintListener = ConfigurationHintListener(wake)

    @Bean
    fun configurationHintListenerContainer(
        factory: RedisConnectionFactory,
        listener: ConfigurationHintListener,
    ): RedisMessageListenerContainer =
        RedisMessageListenerContainer().apply {
            setConnectionFactory(factory)
            addMessageListener(listener, ChannelTopic(ConfigurationHint.CHANNEL))
        }

    @Bean
    fun configurationRefreshLifecycle(
        coordinator: ConfigurationCoordinator,
        wake: ConfigurationWake,
    ): ConfigurationRefreshLifecycle = ConfigurationRefreshLifecycle(coordinator, wake)

    @Bean
    fun configurationReconciliationJob(coordinator: ConfigurationCoordinator): ConfigurationReconciliationJob =
        ConfigurationReconciliationJob(coordinator)

    @Bean
    fun configurationFence(
        scheduler: ObjectProvider<SchedulerAdmission>,
        executions: ObjectProvider<ExecutionDrainLifecycle>,
    ): ConfigurationFence = ConfigurationFence({ scheduler.ifAvailable }, { executions.ifAvailable })

    @Bean
    fun configurationReadiness(coordinator: ConfigurationCoordinator): ConfigurationReadiness = ConfigurationReadiness(coordinator)

    @Bean
    fun configurationLaunchPermission(
        coordinator: ConfigurationCoordinator,
        launches: ObjectProvider<ManagedLaunch>,
    ): LaunchPermission = ManagedLaunches(coordinator, launches.orderedStream().toList())

    @Bean
    fun configurationRunningValues(
        environment: ConfigurableEnvironment,
        properties: ConfigurationRefreshProperties,
        scheduledHolders: ObjectProvider<ScheduledTaskHolder>,
        executorConfig: ObjectProvider<ExecutorConfig>,
    ): RunningValueRegistry {
        val provenance = DeploymentRunningValueProvenance.capture(environment)
        return DeploymentRunningValueReaders(properties, scheduledHolders, executorConfig, provenance).registry()
    }

    @Bean
    fun configurationStatus(
        connections: ConfigurationConnections,
        properties: ConfigurationRefreshProperties,
        initialized: InitializedConfiguration,
        runningValues: RunningValueRegistry,
    ): ConfigurationStatus =
        ConfigurationStatus(
            MetadataConfigurationStatus(connections.dataSource, connections.transactions),
            properties.pollSeconds,
            runningValues,
        ) {
            initialized.servingBoot?.id
        }

    @Bean
    fun serverConfigurationCommands(
        dataSource: DataSource,
        @Qualifier("metadataTransactionManager") transactions: PlatformTransactionManager,
        catalog: SettingsCatalog,
        adapters: SettingsAdapterRegistry,
        coordinator: ConfigurationCoordinator,
        provider: ConfigurationSnapshotProvider,
        notifier: ConfigurationChangeNotifier,
    ): ServerConfigurationCommands {
        val factory =
            ConfigurationCommandFactory(dataSource, transactions, catalog, adapters, ConfigurationStorageLog::commandFailed)
        return ServerConfigurationCommands { access -> factory.server(access, provider, notifier, coordinator) }
    }

    /** The live session check of the configuration routes, over the same primary pool the command service writes through. */
    @Bean
    fun configurationSessionAccess(
        dataSource: DataSource,
        mode: ManagementMfaMode,
    ): ConfigurationSessionAccess = ConfigurationSessionAccess(dataSource, MfaRepository(NamedParameterJdbcTemplate(dataSource), mode))

    /** The latch at the door, on every path of the application listener, between the correlation id and CORS (#1365 L6). */
    @Bean
    fun configurationAdmissionFilterRegistration(
        coordinator: ConfigurationCoordinator,
        errorWriter: AuthErrorWriter,
    ): FilterRegistrationBean<ConfigurationAdmissionFilter> =
        FilterRegistrationBean(
            ConfigurationAdmissionFilter({ coordinator.admission is ConfigurationAdmission.Latched }, errorWriter),
        ).apply {
            order = ConfigurationAdmissionFilter.ORDER
            isAsyncSupported = true
        }

    /** The deployment is read only when this build has no consumer registered for the setting, whatever the input holds. */
    @Bean
    fun activityWindow(
        ownership: ActivityOwnership,
        environment: Environment,
        coordinator: ConfigurationCoordinator,
        provider: ConfigurationSnapshotProvider,
    ): ActivityWindow =
        if (ownership.managed) {
            ManagedActivityWindow(coordinator, provider)
        } else {
            val days = Binder.get(environment).bind(ActivitySetting.KEY, Int::class.javaObjectType)
            DeployedActivityWindow(days.orElseGet { ActivitySetting.DEFAULT_DAYS })
        }
}
