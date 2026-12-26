package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.application.configuration.ConfigurationStore
import co.datapipelines.application.configuration.LockedConfiguration
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.support.GenericApplicationContext
import org.testcontainers.postgresql.PostgreSQLContainer
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.function.Supplier

/** A child process owned by one test and its combined stdout and stderr. */
internal class ConfigurationBootProcess(
    directory: Path,
    invocation: List<String>,
    environment: Map<String, String> = emptyMap(),
) : AutoCloseable {
    private val output = Files.createTempFile(directory, "configuration-boot-", ".log").toFile()
    private val process =
        ProcessBuilder(listOf(File(System.getProperty("java.home"), "bin/java").path, "-Djava.io.tmpdir=$directory") + invocation)
            .directory(directory.toFile())
            .redirectErrorStream(true)
            .redirectOutput(output)
            .apply {
                PackagedLaunch.clean(environment())
                environment().putAll(environment)
            }.start()

    fun logs(): String = output.readText()

    val alive: Boolean get() = process.isAlive
    val pid: Long get() = process.pid()

    /** Writes one line to the child's standard input. */
    fun send(line: String) =
        synchronized(process) {
            process.outputStream.write("$line\n".encodeToByteArray())
            process.outputStream.flush()
        }

    /** Asks the child to end, as a service manager does, and returns at once. It can still be spoken to while it shuts down. */
    fun terminate() {
        process.toHandle().destroy()
    }

    fun awaitReady() {
        val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build()
        await("ready") { log ->
            val port = PORT.find(log)?.groupValues?.get(1) ?: return@await false
            val request =
                HttpRequest
                    .newBuilder(URI.create("http://127.0.0.1:$port/ready"))
                    .timeout(Duration.ofSeconds(2))
                    .build()
            runCatching { http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode() == 200 }.getOrDefault(false)
        }
    }

    fun await(
        description: String,
        matches: (String) -> Boolean,
    ) {
        val deadline = System.nanoTime() + Duration.ofSeconds(90).toNanos()
        while (System.nanoTime() < deadline) {
            val captured = logs()
            if (matches(captured)) return
            check(process.isAlive) { "Configuration child exited before $description. Log tail:\n${captured.takeLast(4000)}" }
            Thread.sleep(100)
        }
        error("Configuration child timed out waiting for $description. Log tail:\n${logs().takeLast(4000)}")
    }

    fun awaitExit(): Int {
        check(process.waitFor(90, TimeUnit.SECONDS)) { "Configuration child did not exit" }
        return process.exitValue()
    }

    fun kill() {
        process.destroyForcibly()
        check(process.waitFor(15, TimeUnit.SECONDS)) { "Configuration child did not stop" }
    }

    override fun close() {
        if (process.isAlive) {
            process.destroy()
            if (!process.waitFor(15, TimeUnit.SECONDS)) kill()
        }
        Files.deleteIfExists(output.toPath())
    }

    companion object {
        val PORT = Regex("""Tomcat started on port (\d+)""")

        fun jar(
            directory: Path,
            properties: Map<String, String>,
            loginPassword: String,
            environment: Map<String, String> = emptyMap(),
            jar: Path = bootJar(),
            options: List<String> = emptyList(),
        ): ConfigurationBootProcess {
            val args = (properties - "spring.datasource.password").map { (key, value) -> "--$key=$value" }
            val console = "--datapipelines.observability.logging.format=console"
            return ConfigurationBootProcess(
                directory,
                PackagedLaunch.server(jar, directory, listOf(console) + args, environment, options),
                environment + ("SPRING_DATASOURCE_PASSWORD" to loginPassword),
            )
        }

        fun crashProbe(
            directory: Path,
            properties: Map<String, String>,
            boundary: String,
        ): ConfigurationBootProcess {
            val fixture =
                probeFixture(directory, ConfigurationCrashProbe::class.java, crashClasses, listOf("configuration/bootstrap-catalog.yml"))
            return probe(
                directory,
                fixture,
                ConfigurationCrashProbe::class.java,
                properties.map { (key, value) ->
                    "--$key=$value"
                },
                boundary,
            )
        }

        /** `dp-admin` with [args] in a JVM of its own that stops at one edge of its commit, over the login in [environment]. */
        fun commandProbe(
            directory: Path,
            environment: Map<String, String>,
            boundary: String,
            args: List<String>,
        ): ConfigurationBootProcess {
            val probe = ConfigurationCommandProbe::class.java
            return probe(directory, probeFixture(directory, probe, commandClasses, shippedCatalogs), probe, args, boundary, environment)
        }

        /** One server of a fleet. [options] name its build and what its start does. */
        fun fleetServer(
            directory: Path,
            properties: Map<String, String>,
            environment: Map<String, String>,
            options: List<String>,
        ): ConfigurationBootProcess {
            val probe = FleetServerProbe::class.java
            val args = properties.map { (key, value) -> "--$key=$value" }
            val fixture = probeFixture(directory, probe, fleetClasses, listOf(FleetCatalog.RESOURCE.removePrefix("/")))
            return probe(directory, fixture, probe, args, options.joinToString(","), environment)
        }

        private fun probe(
            directory: Path,
            fixture: Path,
            main: Class<*>,
            args: List<String>,
            boundary: String,
            environment: Map<String, String> = emptyMap(),
        ): ConfigurationBootProcess {
            val launch = listOf("-Dloader.main=${main.name}", "-Dloader.path=$fixture", "-jar", bootJar().toString(), boundary)
            return ConfigurationBootProcess(directory, launch + args, environment)
        }

        private val crashClasses =
            setOf(
                "ConfigurationCrashProbe",
                "ConfigurationBootInputs",
                "ConfigurationFirstRead",
                "ConfigurationProbeWiringKt",
                "ConfigurationTestSetting",
            )
        private val commandClasses =
            setOf(
                "ConfigurationCommandProbe",
                "ConfigurationProbeWiringKt",
                "ConfigurationTestSetting",
                "ConfigurationUpgradeFixtureKt",
                "ShippedAdapters",
                "ShippedSettings",
            )
        private val fleetClasses =
            setOf(
                "ConfigurationFirstRead",
                "ConfigurationUpgradeFixtureKt",
                "EntryDiscovery",
                "FleetCatalog",
                "FleetConnections",
                "FleetConnectionsKt",
                "FleetControls",
                "FleetGate",
                "FleetHelpControls",
                "FleetHelpRelease",
                "FleetServerProbe",
                "FleetView",
            )
        private val shippedCatalogs =
            listOf("window-history", "value-first-history", "promoted-window", "first-writer-catalog").map { "upgrade/$it.yml" }

        // Copies only [classNames]. The application must not discover other suites' Spring configuration.
        private fun probeFixture(
            directory: Path,
            probe: Class<*>,
            classNames: Set<String>,
            resources: List<String>,
        ): Path {
            val classes =
                Path.of(
                    probe.protectionDomain.codeSource.location
                        .toURI(),
                )
            val packagePath = probe.packageName.replace('.', '/')
            val fixture = Files.createTempDirectory(directory, "configuration-crash-fixture-")
            val target = Files.createDirectories(fixture.resolve(packagePath))
            Files.list(classes.resolve(packagePath)).use { paths ->
                paths
                    .filter { path ->
                        val name = path.fileName.toString()
                        name.endsWith(".class") && name.substringBefore('$').removeSuffix(".class") in classNames
                    }.forEach { Files.copy(it, target.resolve(it.fileName)) }
            }
            resources.forEach { resource ->
                Files.createDirectories(fixture.resolve(resource).parent)
                requireNotNull(probe.getResourceAsStream("/$resource")).use { Files.copy(it, fixture.resolve(resource)) }
            }
            return fixture
        }

        private fun bootJar(): Path = Path.of(requireNotNull(System.getProperty("dp.bootJar.path")))
    }
}

/** A disposable PostgreSQL server where tests can observe statement order without bind values. */
internal class ConfigurationBootPostgres : PostgreSQLContainer("postgres:16-alpine") {
    init {
        withCommand("postgres", "-c", "log_statement=all", "-c", "log_parameter_max_length=0", "-c", "log_line_prefix=dp1360 [%p] %u@%d ")
    }

    fun database(): ConfigurationBootDatabase = ConfigurationBootDatabase(SharedE2e.SharedPostgresRef(jdbcUrl, username, password))

    fun restoreStockBackup(): ConfigurationBootDatabase {
        val backup = "/tmp/configuration-pre-module.dump"
        val restored = "configuration_restored"
        execOwned("pg_dump", "-U", username, "-Fc", "-f", backup, databaseName)
        execOwned("createdb", "-U", username, "-O", MetadataLogins.MIGRATOR, restored)
        execOwned("pg_restore", "-U", username, "-d", restored, "--exit-on-error", backup)
        val restoredUrl = jdbcUrl.substringBeforeLast('/') + "/" + restored
        return ConfigurationBootDatabase(SharedE2e.SharedPostgresRef(restoredUrl, username, password))
    }

    private fun execOwned(vararg args: String) {
        val result = execInContainer(*args)
        check(result.exitCode == 0) { "Disposable database command ${args.first()} failed: ${result.stderr}" }
    }
}

/** Uses the same real startup path and pauses inside the test's store decorator at a commit boundary. */
internal object ConfigurationCrashProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        val boundary = args.first()
        val input = ConfigurationBootInputs("21")
        SpringApplicationBuilder(DatapipelinesApplication::class.java)
            .initializers(
                ApplicationContextInitializer<GenericApplicationContext> { context ->
                    input.install(context)
                    installBootstrapFixture(context)
                    installPause(context, boundary)
                },
            ).run(*(args.drop(1) + input.properties.map { (key, value) -> "--$key=$value" }).toTypedArray())
    }

    private fun installPause(
        context: GenericApplicationContext,
        boundary: String,
    ) {
        context.registerBean(
            "configurationPauseStore",
            ConfigurationStore::class.java,
            Supplier {
                val real = context.getBean("metadataConfigurationStore", ConfigurationStore::class.java)
                object : ConfigurationStore {
                    override fun <T> withLockedState(block: (LockedConfiguration) -> T): T =
                        real
                            .withLockedState { locked ->
                                block(locked).also { if (boundary == "before") pause() }
                            }.also { if (boundary == "after") pause() }

                    private fun pause() {
                        println("configuration-crash-probe:$boundary")
                        System.out.flush()
                        CountDownLatch(1).await()
                    }
                }
            },
            { it.isPrimary = true },
        )
    }
}

internal fun assertOrderedConfigurationMigrations(
    logs: String,
    business: Boolean,
) {
    val lines = logs.split(Regex("(?m)(?=^dp1360 \\[)")).filter { it.startsWith("dp1360 [") }
    val firstLockedRead =
        lines.indexOfFirst {
            "${MetadataLogins.RUNTIME}@" in it && "FROM public.system_config_state" in it && "FOR UPDATE" in it
        }
    check(firstLockedRead >= 0) { "Runtime singleton FOR UPDATE was absent from the PostgreSQL log" }
    val schemas = if (business) listOf("public", "business_auth") else listOf("public")
    for (schema in schemas) {
        val history = """INSERT INTO "$schema"."flyway_schema_history""""
        val lastInsert = lines.indexOfLast { "${MetadataLogins.MIGRATOR}@" in it && history in it }
        check(lastInsert >= 0) { "No Flyway history insert in $schema" }
        val session = lines[lastInsert].substringBefore("LOG:").trimEnd()
        val commit = lines.indices.firstOrNull { it > lastInsert && lines[it].startsWith(session) && "COMMIT" in lines[it] }
        check(commit != null && commit < firstLockedRead) { "$schema migration did not commit before the singleton read" }
    }
}
