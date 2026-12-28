package co.datapipelines.web.configuration

import co.datapipelines.application.configuration.ConfigurationHead
import co.datapipelines.application.configuration.ConfigurationInstance
import co.datapipelines.application.configuration.ConfigurationInstances
import co.datapipelines.application.configuration.ConfigurationRevision
import co.datapipelines.application.configuration.ConfigurationState
import co.datapipelines.application.configuration.ConfigurationStatus
import co.datapipelines.application.configuration.ManagedValueProvenance
import co.datapipelines.application.configuration.ProductionRunningValues
import co.datapipelines.application.configuration.RunningValueOrigin
import co.datapipelines.application.configuration.RunningValueRegistry
import co.datapipelines.application.configuration.SettingAdapter
import co.datapipelines.application.configuration.SettingReading
import co.datapipelines.application.configuration.SettingsAdapterRegistry
import co.datapipelines.application.configuration.SettingsCatalogLoader
import co.datapipelines.executor.ExecutorConfig
import co.datapipelines.pipeline.OrgContext
import co.datapipelines.web.config.EngineConfiguration
import co.datapipelines.web.config.ExecutionsProperties
import co.datapipelines.web.config.ExecutorProperties
import co.datapipelines.web.config.PipelineProperties
import co.datapipelines.web.config.ResultProperties
import co.datapipelines.web.config.SseProperties
import co.datapipelines.web.config.StagingH2Properties
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.SpringApplication
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor
import org.springframework.boot.context.properties.source.ConfigurationPropertySources
import org.springframework.boot.origin.Origin
import org.springframework.boot.origin.OriginLookup
import org.springframework.boot.origin.TextResourceOrigin
import org.springframework.boot.support.SystemEnvironmentPropertySourceEnvironmentPostProcessor
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.SimpleCommandLinePropertySource
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.env.SystemEnvironmentPropertySource
import org.springframework.core.io.ClassPathResource
import org.springframework.scheduling.config.FixedDelayTask
import org.springframework.scheduling.config.ScheduledTask
import org.springframework.scheduling.config.ScheduledTaskHolder
import org.springframework.scheduling.support.ScheduledMethodRunnable
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.stream.Stream
import kotlin.io.path.writeText

class RunningValueWiringTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `production managed adapter admission passes for shipped adapters and fails when an extra adapter is planted`() {
        val catalog = SettingsCatalogLoader.loadPackagedReference()
        val shippedAdapters = ConfigurationCatalogConfiguration().configurationSettingsAdapters(emptyProvider())
        val registry = buildRegistry(StandardEnvironment(), ConfigurationRefreshProperties(), emptyProvider(), emptyProvider())
        ProductionRunningValues.verifyAdmission(catalog, shippedAdapters, registry).shouldBeEmpty()

        val extraAdapter =
            object : SettingAdapter<Int> {
                override val settingId: String = "datapipelines.unreviewed.planted-setting"

                override fun validate(candidate: JsonNode): List<String> = emptyList()

                override fun snapshot(candidate: JsonNode): Int = 1

                override fun activate(snapshot: Int) = Unit

                override fun readBack(): Int = 1
            }
        val withExtra = SettingsAdapterRegistry(listOf(ActivityWindowAdapter { null }, extraAdapter))
        val problems = ProductionRunningValues.verifyAdmission(catalog, withExtra, registry)
        problems.shouldNotBeEmpty()
        problems.single() shouldContain "datapipelines.unreviewed.planted-setting"
    }

    @Test
    @Suppress("DEPRECATION")
    fun `deployment readers map all 18 production settings from active consumers and handle partial contexts`() {
        val refresh = ConfigurationRefreshProperties(reconcileSeconds = 12, expirySeconds = 40, pollSeconds = 7, retentionSeconds = 3600)
        val execProps =
            ExecutorProperties(
                maxParallelNodes = 6,
                maxConcurrentExecutionsPerUser = 11,
                maxConcurrentExecutionsPerInstance = 100,
                maxConcurrentExecutionsGlobal = 77,
                nodeQueryTimeoutSeconds = 45,
                executionTimeoutSeconds = 500,
                nodeTimeoutSeconds = 250,
                nodeTimeoutMaxSeconds = 800,
                nodeQueryTimeoutMaxSeconds = 700,
                cancelGraceSeconds = 8,
                sourceFetchSize = 500,
                progressWriteIntervalSeconds = 9,
                progressSampleIntervalSeconds = 2,
                heartbeatSeconds = 20,
                lifecycleWriteTimeoutSeconds = 13,
            )
        val executorConfig =
            EngineConfiguration().executorConfig(
                execProps,
                StagingH2Properties(),
                SseProperties(),
                PipelineProperties(),
                ExecutionsProperties(),
                ResultProperties().toResultConfig(),
                OrgContext.DEFAULTS,
            )
        val job = ConfigurationReconciliationJob(ServedSettings().coordinator)
        val holder = holderFor(job, Duration.ofSeconds(12))
        val env = environmentWith(cli = listOf("--datapipelines.configuration.reconcile-seconds=12"))
        val registry = buildRegistry(env, refresh, providerOf(holder), providerOf(executorConfig))

        val payload = statusOverPackaged(registry, refresh.pollSeconds).read()
        assertConsumerMappings(payload, refresh, executorConfig)

        // Mismatched scheduler period fails closed to unknown for reconcile-seconds.
        val mismatched = buildRegistry(env, refresh, providerOf(holderFor(job, Duration.ofSeconds(99))), providerOf(executorConfig))
        statusOverPackaged(mismatched, refresh.pollSeconds)
            .read()["running_values"][ProductionRunningValues.RECONCILE_SECONDS]["state"]
            .textValue() shouldBe "unknown"

        // Partial web context without ExecutorConfig or ScheduledTaskHolder starts cleanly and returns unknown for executor rows.
        val partial = buildRegistry(StandardEnvironment(), ConfigurationRefreshProperties(), emptyProvider(), emptyProvider())
        val partialRunning = statusOverPackaged(partial, 5).read()["running_values"]
        partialRunning[ProductionRunningValues.MAX_PARALLEL_NODES]["state"].textValue() shouldBe "unknown"
        partialRunning[ProductionRunningValues.RECONCILE_SECONDS]["state"].textValue() shouldBe "value"
        partialRunning[ProductionRunningValues.RECONCILE_SECONDS]["origin"].textValue() shouldBe "default"
    }

    private fun assertConsumerMappings(
        payload: JsonNode,
        refresh: ConfigurationRefreshProperties,
        executorConfig: ExecutorConfig,
    ) {
        val running = payload["running_values"]
        running[ProductionRunningValues.POLL_SECONDS]["value"].intValue() shouldBe payload["poll_seconds"].intValue()
        running[ProductionRunningValues.RECONCILE_SECONDS]["value"].intValue() shouldBe 12
        running[ProductionRunningValues.RECONCILE_SECONDS]["origin"].textValue() shouldBe "explicit"
        running[ProductionRunningValues.EXPIRY_SECONDS]["value"].longValue() shouldBe refresh.timings.expiry.seconds
        running[ProductionRunningValues.RETENTION_SECONDS]["value"].longValue() shouldBe refresh.timings.retention.seconds
        running[ProductionRunningValues.MAX_PARALLEL_NODES]["value"].intValue() shouldBe executorConfig.maxParallelNodes
        running[ProductionRunningValues.MAX_CONCURRENT_PER_USER]["value"].intValue() shouldBe executorConfig.maxConcurrentExecutionsPerUser
        running[ProductionRunningValues.MAX_CONCURRENT_PER_INSTANCE]["value"].intValue() shouldBe 77
        running[ProductionRunningValues.NODE_QUERY_TIMEOUT_SECONDS]["value"].intValue() shouldBe executorConfig.nodeQueryTimeoutSeconds
        running[ProductionRunningValues.EXECUTION_TIMEOUT_SECONDS]["value"].longValue() shouldBe executorConfig.executionTimeoutSeconds
        running[ProductionRunningValues.NODE_TIMEOUT_SECONDS]["value"].longValue() shouldBe executorConfig.nodeTimeoutSeconds
        running[ProductionRunningValues.NODE_TIMEOUT_MAX_SECONDS]["value"].intValue() shouldBe executorConfig.nodeTimeoutMaxSeconds
        running[ProductionRunningValues.NODE_QUERY_TIMEOUT_MAX_SECONDS]["value"].intValue() shouldBe
            executorConfig.nodeQueryTimeoutMaxSeconds
        running[ProductionRunningValues.CANCEL_GRACE_SECONDS]["value"].longValue() shouldBe executorConfig.cancelGraceSeconds
        running[ProductionRunningValues.SOURCE_FETCH_SIZE]["value"].intValue() shouldBe executorConfig.sourceFetchSize
        running[ProductionRunningValues.PROGRESS_WRITE_INTERVAL_SECONDS]["value"].longValue() shouldBe
            executorConfig.progressWriteIntervalSeconds
        running[ProductionRunningValues.PROGRESS_SAMPLE_INTERVAL_SECONDS]["value"].longValue() shouldBe
            executorConfig.progressSampleIntervalSeconds
        running[ProductionRunningValues.HEARTBEAT_SECONDS]["value"].longValue() shouldBe executorConfig.heartbeatSeconds
        running[ProductionRunningValues.LIFECYCLE_WRITE_TIMEOUT_SECONDS]["value"].intValue() shouldBe
            executorConfig.lifecycleWriteTimeoutSeconds
        running["datapipelines.executor.max-concurrent-executions-global"]["state"].textValue() shouldBe "masked"
        running["datapipelines.executor.node-query-timeout-seconds-by-dialect.<dialect>"]["state"].textValue() shouldBe "masked"
    }

    @Test
    fun `startup provenance distinguishes packaged defaults, consumer defaults, explicit equal overrides, alias and unknown sources`() {
        // 1. Consumer default (unbound): matches proven default -> default; manually altered value -> unknown.
        val emptyEnv = StandardEnvironment().also { ConfigurationPropertySources.attach(it) }
        val consumerProv = DeploymentRunningValueProvenance.capture(emptyEnv)
        consumerProv.originFor(ProductionRunningValues.MAX_PARALLEL_NODES, 4) shouldBe RunningValueOrigin.DEFAULT
        consumerProv.originFor(ProductionRunningValues.MAX_PARALLEL_NODES, 99) shouldBe RunningValueOrigin.UNKNOWN

        // 2. Packaged application.yml placeholder fallback (unset env var) -> default.
        val packaged =
            packagedEnvironment(
                mapOf("datapipelines.executor.max-parallel-nodes" to "\${DATAPIPELINES_EXECUTOR_MAX_PARALLEL_NODES:4}"),
            )
        DeploymentRunningValueProvenance.capture(packaged).originFor(ProductionRunningValues.MAX_PARALLEL_NODES, 4) shouldBe
            RunningValueOrigin.DEFAULT

        // 3. Packaged profile resource -> default.
        val packagedProfile =
            packagedEnvironment(
                mapOf("datapipelines.executor.max-parallel-nodes" to "4"),
                resourcePath = "application-hardened.yml",
            )
        DeploymentRunningValueProvenance.capture(packagedProfile).originFor(ProductionRunningValues.MAX_PARALLEL_NODES, 4) shouldBe
            RunningValueOrigin.DEFAULT

        // 4. Environment substitution equal to fallback -> explicit.
        val envOverride =
            packagedEnvironment(
                mapOf("datapipelines.executor.max-parallel-nodes" to "\${DATAPIPELINES_EXECUTOR_MAX_PARALLEL_NODES:4}"),
                envVars = mapOf("DATAPIPELINES_EXECUTOR_MAX_PARALLEL_NODES" to "4"),
            )
        DeploymentRunningValueProvenance.capture(envOverride).originFor(ProductionRunningValues.MAX_PARALLEL_NODES, 4) shouldBe
            RunningValueOrigin.EXPLICIT

        // 5. Command-line flag equal to fallback -> explicit.
        val cliOverride = environmentWith(cli = listOf("--datapipelines.executor.max-parallel-nodes=4"))
        DeploymentRunningValueProvenance.capture(cliOverride).originFor(ProductionRunningValues.MAX_PARALLEL_NODES, 4) shouldBe
            RunningValueOrigin.EXPLICIT

        // 6. External file named application-development.yml (profile filename alone proves nothing!) equal to fallback -> explicit.
        val dir = Files.createTempDirectory(tempDir, "ext-config-")
        dir.resolve("application-development.yml").writeText("datapipelines:\n  executor:\n    max-parallel-nodes: 4\n")
        val extEnv = StandardEnvironment()
        extEnv.propertySources.replace(
            StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
            SystemEnvironmentPropertySource(
                StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                mapOf("SPRING_CONFIG_LOCATION" to dir.toUri().toString(), "SPRING_PROFILES_ACTIVE" to "development"),
            ),
        )
        SystemEnvironmentPropertySourceEnvironmentPostProcessor().postProcessEnvironment(extEnv, SpringApplication())
        ConfigDataEnvironmentPostProcessor.applyTo(extEnv)
        ConfigurationPropertySources.attach(extEnv)
        withClue("external file named application-development.yml must be classified explicit, never default") {
            DeploymentRunningValueProvenance.capture(extEnv).originFor(ProductionRunningValues.MAX_PARALLEL_NODES, 4) shouldBe
                RunningValueOrigin.EXPLICIT
        }

        // 7. Deprecated global alias equal to fallback (100) proves explicit on canonical per-instance key.
        val aliasEnv = environmentWith(envVars = mapOf("DATAPIPELINES_EXECUTOR_MAX_CONCURRENT_EXECUTIONS_GLOBAL" to "100"))
        DeploymentRunningValueProvenance.capture(aliasEnv).originFor(ProductionRunningValues.MAX_CONCURRENT_PER_INSTANCE, 100) shouldBe
            RunningValueOrigin.EXPLICIT

        // 8. Custom unproven MapPropertySource yields unknown origin.
        val customEnv = StandardEnvironment()
        customEnv.propertySources.addFirst(MapPropertySource("custom-unproven", mapOf("datapipelines.executor.max-parallel-nodes" to "4")))
        ConfigurationPropertySources.attach(customEnv)
        DeploymentRunningValueProvenance.capture(customEnv).originFor(ProductionRunningValues.MAX_PARALLEL_NODES, 4) shouldBe
            RunningValueOrigin.UNKNOWN
    }

    private fun buildRegistry(
        env: StandardEnvironment,
        properties: ConfigurationRefreshProperties,
        holders: ObjectProvider<ScheduledTaskHolder>,
        executor: ObjectProvider<ExecutorConfig>,
    ): RunningValueRegistry {
        val provenance = DeploymentRunningValueProvenance.capture(env)
        return DeploymentRunningValueReaders(properties, holders, executor, provenance).registry()
    }

    private fun statusOverPackaged(
        registry: RunningValueRegistry,
        pollSeconds: Int,
    ): ConfigurationStatus {
        val catalog = SettingsCatalogLoader.loadPackagedReference()
        val gen = UUID.fromString("00000000-0000-4000-8000-000000000001")
        val boot = UUID.fromString("00000000-0000-4000-9000-000000000001")
        val now = Instant.parse("2026-01-01T00:00:00Z")
        val head =
            ConfigurationRevision(
                ConfigurationHead(gen, 1),
                now,
                catalog,
                mapOf(ActivitySetting.KEY to JsonNodeFactory.instance.numberNode(14)),
                emptyMap(),
                1,
            )
        val state = ConfigurationState(false, gen, 1, now, true, head)
        val row =
            ConfigurationInstance(
                gen,
                boot,
                "instance-a",
                now,
                1,
                1,
                null,
                false,
                emptyMap(),
                mapOf(ActivitySetting.KEY to SettingReading(SettingReading.Result.READ, JsonNodeFactory.instance.numberNode(14))),
            )
        val provenance = mapOf(ActivitySetting.KEY to ManagedValueProvenance("import", "both", null, true))
        return ConfigurationStatus({ ConfigurationInstances.Reading(state, listOf(row), provenance) }, pollSeconds, registry) { boot }
    }

    private fun packagedEnvironment(
        entries: Map<String, Any>,
        resourcePath: String = "application.yml",
        envVars: Map<String, Any> = emptyMap(),
    ): StandardEnvironment {
        val env = StandardEnvironment()
        env.propertySources.replace(
            StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
            SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, envVars),
        )
        env.propertySources.addLast(PackagedResourcePropertySource(resourcePath, entries))
        ConfigurationPropertySources.attach(env)
        return env
    }

    private fun environmentWith(
        cli: List<String> = emptyList(),
        envVars: Map<String, Any> = emptyMap(),
    ): StandardEnvironment {
        val env = StandardEnvironment()
        env.propertySources.replace(
            StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
            SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, envVars),
        )
        if (cli.isNotEmpty()) env.propertySources.addFirst(SimpleCommandLinePropertySource(*cli.toTypedArray()))
        ConfigurationPropertySources.attach(env)
        return env
    }

    private fun holderFor(
        job: ConfigurationReconciliationJob,
        period: Duration,
    ): ScheduledTaskHolder {
        val method = ConfigurationReconciliationJob::class.java.getMethod("reconcile")
        val task = FixedDelayTask(ScheduledMethodRunnable(job, method), period, period)
        val ctor = ScheduledTask::class.java.getDeclaredConstructor(org.springframework.scheduling.config.Task::class.java)
        ctor.isAccessible = true
        val scheduled = ctor.newInstance(task)
        return ScheduledTaskHolder { setOf(scheduled) }
    }

    private fun <T : Any> emptyProvider(): ObjectProvider<T> = providerOf(null)

    private fun <T : Any> providerOf(value: T?): ObjectProvider<T> =
        object : ObjectProvider<T> {
            override fun getObject(): T = requireNotNull(value)

            override fun getObject(vararg args: Any?): T = requireNotNull(value)

            override fun getIfAvailable(): T? = value

            override fun getIfUnique(): T? = value

            override fun orderedStream(): Stream<T> = if (value == null) Stream.empty() else Stream.of(value)
        }

    private class PackagedResourcePropertySource(
        private val resourcePath: String,
        source: Map<String, Any>,
    ) : MapPropertySource("packaged:$resourcePath", source),
        OriginLookup<String> {
        override fun getOrigin(key: String): Origin? =
            if (containsProperty(key)) TextResourceOrigin(ClassPathResource(resourcePath), null) else null
    }
}
