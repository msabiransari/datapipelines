package co.datapipelines.integration

import com.fasterxml.jackson.databind.JsonNode
import org.testcontainers.containers.GenericContainer
import org.testcontainers.utility.DockerImageName
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** One release that `configurationTestReleases` built, or the byte copy of this checkout's own JAR. */
internal enum class RolloutRelease {
    SHIPPED,
    OLDER,
    CURRENT,
    VALUE,
    HELP,
    DEFAULT,
    NARROWED,
    ADDITIVE,
    FLOOR,
    SUSPENDED,
    DISABLED,
    RESUMED,
    ;

    private val label = name.lowercase()
    private val directory: Path =
        Path.of(requireNotNull(System.getProperty("dp.rollout.releases")) { "the build names no rollout releases" }).resolve(label)

    /** Read again before every launch and after every rehearsal. */
    val jar: Path get() = directory.resolve("$label.jar").also { check(Files.isRegularFile(it)) { "the release $label was not built" } }

    /** The digest its build recorded. The control has none of its own and is compared with the JAR it copies. */
    val expectedDigest: String by lazy {
        if (this == SHIPPED) digest(Path.of(requireNotNull(System.getProperty("dp.bootJar.path")))) else record.getValue("sha256")
    }

    private val record: Map<String, String> by lazy {
        val read = Properties().apply { Files.newBufferedReader(directory.resolve("release.properties")).use(::load) }
        read.stringPropertyNames().associateWith(read::getProperty)
    }

    val reader: Int get() = if (this == SHIPPED) 1 else record.getValue("reader").toInt()

    fun shouldBeUnchanged() = check(digest(jar) == expectedDigest) { "the release $label changed after its build" }

    /** An offline export of the same build. */
    fun export(path: String): Path = directory.resolve(path)

    companion object {
        const val WINDOW = "test.window-days"
        const val BATCH = "test.batch-size"

        private fun digest(file: Path): String {
            val sum = MessageDigest.getInstance("SHA-256")
            Files.newInputStream(file).use { input ->
                val buffer = ByteArray(1 shl 16)
                generateSequence { input.read(buffer).takeIf { it >= 0 } }.forEach { sum.update(buffer, 0, it) }
            }
            return sum.digest().joinToString("") { "%02x".format(it) }
        }
    }
}

/** The packaged servers and commands of one rehearsal. Each child is stopped through its own handle. */
internal class Rollout(
    private val directory: Path,
    private val case: String = "preparation",
) : AutoCloseable {
    private val owned = CopyOnWriteArrayList<AutoCloseable>()
    private val used = CopyOnWriteArrayList<RolloutRelease>()

    /** Starts [release] on [site] and returns at once. Its timers are out of the way unless [properties] says otherwise. */
    fun launch(
        release: RolloutRelease,
        site: FleetInstallation,
        properties: Map<String, String> = emptyMap(),
        environment: Map<String, String> = emptyMap(),
    ): FleetServer {
        val all = site.database.bootProperties() + SERVING + Fleet.QUIET_TIMERS + properties
        val login = all.getValue("spring.datasource.password")
        used += release
        val child = ConfigurationBootProcess.jar(directory, all, login, environment, release.jar, HEAP)
        println("event=rollout.launch release=${release.name.lowercase()} pid=${child.pid} sha256=${release.expectedDigest}")
        return FleetServer(child).also { owned += it }
    }

    /**
     * [launch], then its first readiness and its subscription to the hints. A server may bring its own schema up to date, so the
     * sign-in its session names is recorded once it is ready and before it is asked anything.
     */
    fun start(
        release: RolloutRelease,
        site: FleetInstallation,
        properties: Map<String, String> = emptyMap(),
        environment: Map<String, String> = emptyMap(),
    ): FleetServer =
        launch(release, site, properties, environment)
            .apply { awaitReady() }
            .also { site.recordSession() }
            .awaitServing(release)

    /** `scripts/dp-admin` over [release], run to its end. */
    fun command(
        release: RolloutRelease,
        site: FleetInstallation,
        vararg args: String,
        stdin: String = "",
        environment: Map<String, String> = emptyMap(),
    ): DpAdminCli.Result {
        used += release
        return PackagedDpAdmin.run(
            site.database.database,
            *args,
            directory = directory,
            stdin = stdin.encodeToByteArray(),
            release = release.jar,
            extra = environment,
        )
    }

    /** The same command as a child that the test ends itself, with its database traffic through [url]. */
    fun beginCommand(
        release: RolloutRelease,
        site: FleetInstallation,
        args: Array<String>,
        url: String = site.database.database.jdbcUrl,
    ): ConfigurationBootProcess {
        used += release
        val environment = PackagedDpAdmin.environment(site.database.database) + ("SPRING_DATASOURCE_URL" to url)
        val command = PackagedDpAdmin.command(release.jar, directory, environment) + args
        return ConfigurationBootProcess(directory, command, environment).also { owned += it }
    }

    fun <T : AutoCloseable> own(resource: T): T = resource.also { owned += it }

    /** Every child has ended and every JAR is still the one that was built. */
    override fun close() {
        val children = owned.reversed()
        children.forEach { it.close() }
        children.filterIsInstance<FleetServer>().forEach { check(!it.alive) { "a server outlived its rehearsal" } }
        children.filterIsInstance<ConfigurationBootProcess>().forEach { check(!it.alive) { "a command outlived its rehearsal" } }
        used.distinct().forEach { it.shouldBeUnchanged() }
        val boots = children.filterIsInstance<FleetServer>().mapNotNull { RolloutSightings.of(it) }
        val releases = used.distinct().sorted().joinToString(",") { it.name.lowercase() }
        println("event=rollout.case name=$case releases=$releases boots=${boots.size} seen=${boots.sumOf { it.others.size }}")
    }

    companion object {
        private val HEAP = listOf("-Xmx768m")
        private val SERVING =
            mapOf(
                "logging.level.co.datapipelines.web.configuration" to "DEBUG",
            )
        private const val REDIS_PORT = 6379

        /** A second broker. A server on it hears no hint of the others and has no reconnect to notice. */
        private val apart: GenericContainer<*> by lazy {
            GenericContainer(DockerImageName.parse("redis:7-alpine"))
                .withCommand("redis-server", "--maxmemory-policy", "noeviction")
                .withExposedPorts(REDIS_PORT)
                .also { it.start() }
        }

        fun withoutHints(): Map<String, String> =
            mapOf("datapipelines.redis.host" to apart.host, "datapipelines.redis.port" to "${apart.getMappedPort(REDIS_PORT)}")

        fun timers(
            reconcile: Int,
            expiry: Int,
        ) = mapOf(
            "datapipelines.configuration.reconcile-seconds" to "$reconcile",
            "datapipelines.configuration.expiry-seconds" to "$expiry",
        )
    }
}

/** Which boot each packaged server is, and which other boots it named in its own status answers. */
internal object RolloutSightings {
    class Boot(
        val id: String,
    ) {
        val others: MutableSet<String> = ConcurrentHashMap.newKeySet()
    }

    private val boots = ConcurrentHashMap<Long, Boot>()

    fun of(server: FleetServer): Boot? = boots[server.pid]

    fun note(
        server: FleetServer,
        status: JsonNode,
    ) {
        val own = boots.computeIfAbsent(server.pid) { Boot(status["serving_boot_id"].textValue()) }
        own.others += status["instances"].map { it["boot_id"].textValue() } - own.id
    }
}

/** Waits for readiness and the subscription, and records which build this boot belongs to. */
internal fun FleetServer.awaitServing(release: RolloutRelease): FleetServer {
    awaitReady()
    FleetServer.awaitTrue("the subscription of the server") { reads("SUBSCRIBED") > 0 }
    println("event=rollout.boot release=${release.name.lowercase()} pid=$pid boot=${statusNow()["serving_boot_id"].textValue()}")
    return this
}

/** The status answer of this server over its public route. */
internal fun FleetServer.statusNow(): JsonNode {
    val answer = ConfigurationApiClient(this).get("status")
    check(answer.statusCode() == 200) { "the status route answered ${answer.statusCode()}" }
    return answer.answerJson["data"].also { RolloutSightings.note(this, it) }
}

/** The boot of a server that no longer answers, as its last status answer named it. */
internal fun FleetServer.formerBoot(): String = requireNotNull(RolloutSightings.of(this)) { "the server never answered" }.id

internal fun FleetServer.bootId(): String = statusNow()["serving_boot_id"].textValue()

/** The row of this server in its own status answer. */
internal fun FleetServer.rowNow(): JsonNode = statusNow().let { all -> all["instances"].single { it["boot_id"] == all["serving_boot_id"] } }

/** What this server says it uses for [key] now. */
internal fun FleetServer.settingReading(key: String): JsonNode = rowNow()["settings"][key]

internal fun FleetServer.shouldUse(
    key: String,
    value: Int,
) {
    val reading = settingReading(key)
    check(reading["status"].textValue() == "applied" && reading["actual"].intValue() == value) { "$key is $reading instead of $value" }
}
