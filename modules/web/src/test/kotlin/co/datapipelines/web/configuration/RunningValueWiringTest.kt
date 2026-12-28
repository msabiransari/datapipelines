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
import io.kotest.assertions.assertSoftly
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
import org.springframework.boot.context.properties.source.ConfigurationPropertyName
import org.springframework.boot.context.properties.source.ConfigurationPropertySources
import org.springframework.boot.origin.Origin
import org.springframework.boot.origin.OriginLookup
import org.springframework.boot.origin.PropertySourceOrigin
import org.springframework.boot.origin.TextResourceOrigin
import org.springframework.boot.support.SystemEnvironmentPropertySourceEnvironmentPostProcessor
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.SimpleCommandLinePropertySource
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.env.SystemEnvironmentPropertySource
import org.springframework.core.io.ClassPathResource
import org.springframework.core.io.DefaultResourceLoader
import org.springframework.scheduling.config.FixedDelayTask
import org.springframework.scheduling.config.ScheduledTask
import org.springframework.scheduling.config.ScheduledTaskHolder
import org.springframework.scheduling.support.ScheduledMethodRunnable
import java.net.URL
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.stream.Stream
import kotlin.io.path.writeBytes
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
    fun `startup provenance distinguishes consumer defaults, equal explicit inputs, external files and unknown sources`() {
        // 1. Consumer default (unbound): matches proven default -> default; manually altered value -> unknown.
        val emptyEnv = StandardEnvironment().also { ConfigurationPropertySources.attach(it) }
        val consumerProv = DeploymentRunningValueProvenance.capture(emptyEnv)
        consumerProv.originFor(MAX_PARALLEL, 4) shouldBe RunningValueOrigin.DEFAULT
        consumerProv.originFor(MAX_PARALLEL, 99) shouldBe RunningValueOrigin.UNKNOWN

        // 2. Command-line flag equal to fallback -> explicit.
        val cliOverride = environmentWith(cli = listOf("--$MAX_PARALLEL=4"))
        DeploymentRunningValueProvenance.capture(cliOverride).originFor(MAX_PARALLEL, 4) shouldBe RunningValueOrigin.EXPLICIT

        // 3. External file named application-development.yml (a profile filename alone proves nothing) equal to fallback -> explicit.
        val dir = Files.createTempDirectory(tempDir, "ext-config-")
        dir.resolve("application-development.yml").writeText(EXPLICIT_OVERRIDE)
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
            DeploymentRunningValueProvenance.capture(extEnv).originFor(MAX_PARALLEL, 4) shouldBe RunningValueOrigin.EXPLICIT
        }

        // 4. Deprecated global alias equal to fallback (100) proves explicit on canonical per-instance key.
        val aliasEnv = environmentWith(envVars = mapOf("DATAPIPELINES_EXECUTOR_MAX_CONCURRENT_EXECUTIONS_GLOBAL" to "100"))
        DeploymentRunningValueProvenance.capture(aliasEnv).originFor(ProductionRunningValues.MAX_CONCURRENT_PER_INSTANCE, 100) shouldBe
            RunningValueOrigin.EXPLICIT

        // 5. Custom unproven MapPropertySource yields unknown origin.
        val customEnv = StandardEnvironment()
        customEnv.propertySources.addFirst(MapPropertySource("custom-unproven", mapOf(MAX_PARALLEL to "4")))
        ConfigurationPropertySources.attach(customEnv)
        DeploymentRunningValueProvenance.capture(customEnv).originFor(MAX_PARALLEL, 4) shouldBe RunningValueOrigin.UNKNOWN
    }

    @Test
    fun `the application's own artifact root alone supplies the packaged fallback`() {
        val appJar = Root.jar(tempDir.resolve("app.jar"), packagedApplication())

        // Packaged placeholder fallbacks with the environment variables unset -> default.
        val packaged = captureOver(appJar)
        packaged.origin shouldBe "jar:" + appJar.url.toExternalForm() + "!/application.yml"
        packaged.provenance.originFor(MAX_PARALLEL, 4) shouldBe RunningValueOrigin.DEFAULT
        packaged.provenance.originFor(NODE_QUERY_TIMEOUT, 60) shouldBe RunningValueOrigin.DEFAULT

        // Active packaged profile file application-hardened.yml -> default.
        val profiled = captureOver(appJar, profiles = listOf("hardened"))
        profiled.origin shouldBe "jar:" + appJar.url.toExternalForm() + "!/application-hardened.yml"
        profiled.provenance.originFor(MAX_PARALLEL, 4) shouldBe RunningValueOrigin.DEFAULT

        // An environment variable of the property's own name binds directly, ahead of the packaged file: explicit.
        val direct = captureOver(appJar, envVars = mapOf(MAX_PARALLEL_ALIAS to "4"))
        direct.origin shouldContain "from property source \"systemEnvironment\""
        direct.provenance.originFor(MAX_PARALLEL, 4) shouldBe RunningValueOrigin.EXPLICIT

        // A placeholder in the packaged file resolved from the environment, equal to the fallback -> explicit.
        val hop = captureOver(appJar, envVars = mapOf("DP_NODE_QUERY_TIMEOUT_OVERRIDE" to "60"))
        hop.origin shouldBe "jar:" + appJar.url.toExternalForm() + "!/application.yml"
        hop.provenance.originFor(NODE_QUERY_TIMEOUT, 60) shouldBe RunningValueOrigin.EXPLICIT
    }

    @Test
    fun `the same filename on another classpath root or inside a dependency jar is never a packaged default`() {
        assertSoftly {
            sameFilenameOutsideTheApplicationRoot()
        }
    }

    private fun sameFilenameOutsideTheApplicationRoot() {
        val appJar = Root.jar(tempDir.resolve("app.jar"), packagedApplication())
        val secondRoot =
            Root.directory(
                tempDir.resolve("second-root"),
                PACKAGED_RESOURCES.associateWith { EXPLICIT_OVERRIDE },
            )
        // A second classpath directory root ahead of the packaged jar is an operator file, whichever packaged name it uses.
        val names =
            listOf(
                emptyList<String>() to "application.yml",
                listOf("development") to "application-development.yml",
                listOf("hardened") to "application-hardened.yml",
            )
        for ((profiles, name) in names) {
            val loaded = captureOver(secondRoot, appJar, profiles = profiles)
            withClue("$name on a second classpath root must be explicit, never default") {
                loaded.origin shouldBe secondRoot.url.toExternalForm() + name
                loaded.provenance.originFor(MAX_PARALLEL, 4) shouldBe RunningValueOrigin.EXPLICIT
            }
        }

        // The same filename inside a dependency jar ahead of the packaged jar proves nothing.
        val dependencyJar = Root.jar(tempDir.resolve("dependency.jar"), mapOf("application.yml" to EXPLICIT_OVERRIDE))
        val foreign = captureOver(dependencyJar, appJar)
        withClue("application.yml inside a dependency jar must be unknown, never default") {
            foreign.origin shouldBe "jar:" + dependencyJar.url.toExternalForm() + "!/application.yml"
            foreign.provenance.originFor(MAX_PARALLEL, 4) shouldBe RunningValueOrigin.UNKNOWN
        }

        // Two application anchors on one class loader establish no application root.
        val twin =
            Root.jar(
                tempDir.resolve("twin.jar"),
                mapOf<String, Any>(APPLICATION_CLASS to ANCHOR_BYTES, "application.yml" to EXPLICIT_OVERRIDE),
            )
        withClue("two application anchors establish no application root") {
            captureOver(appJar, twin).provenance.originFor(MAX_PARALLEL, 4) shouldBe RunningValueOrigin.UNKNOWN
        }
    }

    @Test
    fun `a ClassPathResource without an application root, a bare path or a resolvable url is never a packaged default`() {
        assertSoftly {
            bareClassPathResourcesProveNothing()
        }
    }

    private fun bareClassPathResourcesProveNothing() {
        val appJar = Root.jar(tempDir.resolve("app.jar"), packagedApplication())
        val secondRoot = Root.directory(tempDir.resolve("second-root"), mapOf("application.yml" to EXPLICIT_OVERRIDE))

        // A class loader without the application class establishes no application root, whatever it carries.
        withClue("application.yml without an application root must be unknown, never default") {
            captureOver(secondRoot).provenance.originFor(MAX_PARALLEL, 4) shouldBe RunningValueOrigin.UNKNOWN
        }

        // A bare ClassPathResource path proves nothing: with no application root, and beside an established one.
        val bare = textOriginEnvironment(ClassPathResource("application.yml"))
        loader(appJar).use { anchored ->
            DeploymentRunningValueProvenance.capture(bare).originFor(MAX_PARALLEL, 4) shouldBe RunningValueOrigin.UNKNOWN
            DeploymentRunningValueProvenance.capture(bare, anchored).originFor(MAX_PARALLEL, 4) shouldBe RunningValueOrigin.UNKNOWN
        }

        // A ClassPathResource whose url cannot be resolved is unknown, and never falls back to its filename.
        loader(emptyRoot()).use { empty ->
            val unresolvable = textOriginEnvironment(ClassPathResource("application.yml", empty))
            withClue("an unresolvable ClassPathResource must be unknown, never default") {
                DeploymentRunningValueProvenance.capture(unresolvable, empty).originFor(MAX_PARALLEL, 4) shouldBe RunningValueOrigin.UNKNOWN
            }
        }

        // The packaged file itself proves nothing once it is captured without the loader that holds the application.
        loader(appJar).use { classLoader ->
            val packaged = configDataEnvironment(classLoader, emptyMap(), emptyList())
            withClue("a null class loader establishes no application root") {
                DeploymentRunningValueProvenance.capture(packaged, null).originFor(MAX_PARALLEL, 4) shouldBe RunningValueOrigin.UNKNOWN
            }
        }
    }

    @Test
    fun `an exploded application layout admits only its own classes directory and its paired resources directory`() {
        // Gradle: build/classes/kotlin/main holds the application class and build/resources/main the resources.
        val gradleClasses = Root.directory(tempDir.resolve("build/classes/kotlin/main"), mapOf(APPLICATION_CLASS to ANCHOR_BYTES))
        val gradleResources = Root.directory(tempDir.resolve("build/resources/main"), mapOf("application.yml" to PACKAGED_FALLBACK))
        withClue("Gradle paired resources directory is the application's own") {
            captureOver(gradleResources, gradleClasses).provenance.originFor(MAX_PARALLEL, 4) shouldBe RunningValueOrigin.DEFAULT
        }

        // IntelliJ: out/production/classes pairs with out/production/resources.
        val ideaClasses = Root.directory(tempDir.resolve("out/production/classes"), mapOf(APPLICATION_CLASS to ANCHOR_BYTES))
        val ideaResources = Root.directory(tempDir.resolve("out/production/resources"), mapOf("application.yml" to PACKAGED_FALLBACK))
        withClue("IntelliJ paired resources directory is the application's own") {
            captureOver(ideaResources, ideaClasses).provenance.originFor(MAX_PARALLEL, 4) shouldBe RunningValueOrigin.DEFAULT
        }

        // An unpacked fat jar keeps its classes and resources together under BOOT-INF/classes.
        val unpacked = Root.directory(tempDir.resolve("BOOT-INF/classes"), packagedApplication())
        withClue("the classes directory itself holds the unpacked application's resources") {
            captureOver(unpacked).provenance.originFor(MAX_PARALLEL, 4) shouldBe RunningValueOrigin.DEFAULT
        }

        // A second exploded classpath directory ahead of the application's own is an operator file.
        val operatorRoot = Root.directory(tempDir.resolve("operator-root"), mapOf("application.yml" to EXPLICIT_OVERRIDE))
        for ((classes, resources) in listOf(gradleClasses to gradleResources, ideaClasses to ideaResources)) {
            val loaded = captureOver(operatorRoot, resources, classes)
            withClue("a classpath directory ahead of ${classes.url} must be explicit, never default") {
                loaded.origin shouldBe operatorRoot.url.toExternalForm() + "application.yml"
                loaded.provenance.originFor(MAX_PARALLEL, 4) shouldBe RunningValueOrigin.EXPLICIT
            }
        }
    }

    /** What one isolated class loader configuration yielded: the captured provenance and where the key's value came from. */
    private class Loaded(
        val provenance: DeploymentRunningValueProvenance,
        val origin: String,
    )

    /** One real classpath root on disk: a directory tree, or a jar holding the same entry names. */
    private class Root private constructor(
        val url: URL,
    ) {
        companion object {
            fun directory(
                dir: Path,
                entries: Map<String, Any>,
            ): Root {
                Files.createDirectories(dir)
                entries.forEach { (name, content) ->
                    Files.createDirectories(dir.resolve(name).parent)
                    dir.resolve(name).writeBytes(bytesOf(content))
                }
                return Root(dir.toUri().toURL())
            }

            fun jar(
                file: Path,
                entries: Map<String, Any>,
            ): Root {
                JarOutputStream(Files.newOutputStream(file)).use { out ->
                    entries.forEach { (name, content) ->
                        out.putNextEntry(JarEntry(name))
                        out.write(bytesOf(content))
                        out.closeEntry()
                    }
                }
                return Root(file.toUri().toURL())
            }

            private fun bytesOf(content: Any): ByteArray = content as? ByteArray ?: content.toString().toByteArray()
        }
    }

    /** An isolated class loader over [roots] in classpath order; Spring itself stays visible through the test's own loader. */
    private fun loader(vararg roots: Root): URLClassLoader = URLClassLoader(roots.map { it.url }.toTypedArray(), javaClass.classLoader)

    private fun emptyRoot(): Root = Root.directory(tempDir.resolve("empty-root"), emptyMap())

    private fun packagedApplication(): Map<String, Any> =
        mapOf(
            APPLICATION_CLASS to ANCHOR_BYTES,
            "application.yml" to PACKAGED_FALLBACK,
            "application-hardened.yml" to EXPLICIT_OVERRIDE,
        )

    /** Loads [roots] through the real Spring Boot config-data loader and captures provenance over what it found. */
    private fun captureOver(
        vararg roots: Root,
        envVars: Map<String, String> = emptyMap(),
        profiles: List<String> = emptyList(),
    ): Loaded =
        loader(*roots).use { classLoader ->
            val env = configDataEnvironment(classLoader, envVars, profiles)
            Loaded(DeploymentRunningValueProvenance.capture(env, classLoader), winningOrigin(env, MAX_PARALLEL))
        }

    private fun configDataEnvironment(
        classLoader: ClassLoader,
        envVars: Map<String, String>,
        profiles: List<String>,
    ): StandardEnvironment {
        val env = StandardEnvironment()
        env.propertySources.replace(
            StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
            SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, envVars),
        )
        // Only the given classpath roots are read, never the working directory of the test JVM.
        env.propertySources.addFirst(MapPropertySource("test-locations", mapOf("spring.config.location" to "optional:classpath:/")))
        ConfigDataEnvironmentPostProcessor.applyTo(env, DefaultResourceLoader(classLoader), null, *profiles.toTypedArray())
        ConfigurationPropertySources.attach(env)
        return env
    }

    /** Where Spring Boot says [key] is set: the URL of the resource behind a text origin, else the origin it printed. */
    private fun winningOrigin(
        environment: ConfigurableEnvironment,
        key: String,
    ): String {
        val name = ConfigurationPropertyName.of(key)
        val entry = ConfigurationPropertySources.get(environment).firstNotNullOfOrNull { it.getConfigurationProperty(name) }
        val origin = requireNotNull(entry?.origin) { "no origin for $key" }
        val text = (origin as? PropertySourceOrigin)?.origin as? TextResourceOrigin
        val resource = text?.resource
        return if (resource != null) resource.url.toExternalForm() else origin.toString()
    }

    /** A property source whose every entry claims [resource] as its origin, as a bare [TextResourceOrigin] would. */
    private fun textOriginEnvironment(resource: ClassPathResource): StandardEnvironment {
        val env = StandardEnvironment()
        env.propertySources.addLast(
            object : MapPropertySource("text-origin", mapOf(MAX_PARALLEL to "4")), OriginLookup<String> {
                override fun getOrigin(key: String): Origin = TextResourceOrigin(resource, null)
            },
        )
        ConfigurationPropertySources.attach(env)
        return env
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

    private companion object {
        /** The application entry class that anchors the application's own artifact root. */
        const val APPLICATION_CLASS = "co/datapipelines/DatapipelinesApplication.class"
        const val MAX_PARALLEL = ProductionRunningValues.MAX_PARALLEL_NODES
        const val MAX_PARALLEL_ALIAS = "DATAPIPELINES_EXECUTOR_MAX_PARALLEL_NODES"
        const val NODE_QUERY_TIMEOUT = ProductionRunningValues.NODE_QUERY_TIMEOUT_SECONDS
        const val PACKAGED_FALLBACK =
            "datapipelines:\n" +
                "  executor:\n" +
                "    max-parallel-nodes: \${$MAX_PARALLEL_ALIAS:4}\n" +
                "    node-query-timeout-seconds: \${DP_NODE_QUERY_TIMEOUT_OVERRIDE:60}\n"
        const val EXPLICIT_OVERRIDE = "datapipelines:\n  executor:\n    max-parallel-nodes: 4\n"

        /** The header of a class file. The anchor is located by name and never loaded. */
        val ANCHOR_BYTES = byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 0xBA.toByte(), 0xBE.toByte(), 0, 0, 0, 52)

        /** The packaged resource names, stated here independently of the production list that classifies by them. */
        val PACKAGED_RESOURCES = setOf("application.yml", "application-development.yml", "application-hardened.yml")
    }
}
