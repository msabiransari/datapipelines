package co.datapipelines.integration

import org.testcontainers.containers.GenericContainer
import org.testcontainers.utility.DockerImageName
import java.net.Socket
import java.net.URI
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/** The servers of one test and the broker they share. */
internal class Fleet(
    private val directory: Path,
) : AutoCloseable {
    private val owned = CopyOnWriteArrayList<AutoCloseable>()

    /** Starts a child and returns at once. Its timers are out of the way unless [properties] says otherwise. */
    fun launch(
        installation: FleetInstallation,
        options: List<String> = listOf(FleetCatalog.EDITABLE.option),
        environment: Map<String, String> = emptyMap(),
        properties: Map<String, String> = QUIET_TIMERS,
    ): FleetServer {
        val broker =
            mapOf(
                "datapipelines.redis.host" to redis.host,
                "datapipelines.redis.port" to redis.getMappedPort(REDIS_PORT).toString(),
                "logging.level.co.datapipelines.web.configuration" to "DEBUG",
                "datapipelines.observability.logging.format" to "console",
            )
        val all = installation.database.bootProperties() + broker + properties
        return FleetServer(ConfigurationBootProcess.fleetServer(directory, all, environment, options)).also { owned += it }
    }

    fun start(
        installation: FleetInstallation,
        options: List<String> = listOf(FleetCatalog.EDITABLE.option),
        environment: Map<String, String> = emptyMap(),
        properties: Map<String, String> = QUIET_TIMERS,
    ): FleetServer =
        launch(installation, options, environment, properties).awaitReady().also { server ->
            FleetServer.awaitTrue("the subscription of the server") { server.reads("SUBSCRIBED") > 0 }
            installation.recordSession()
        }

    /** An own connection of one server to the broker. Pass [brokerThrough] to that server. */
    fun brokerLink(): FleetLink = FleetLink(redis.host, redis.getMappedPort(REDIS_PORT)).also { owned += it }

    /** The same for the database of [site]. Pass [databaseThrough]. */
    fun databaseLink(site: FleetInstallation): FleetLink = address(site).let { FleetLink(it.host, it.port) }.also { owned += it }

    fun channel(): FleetChannel = FleetChannel(redis.host, redis.getMappedPort(REDIS_PORT)).also { owned += it }

    override fun close() = owned.reversed().forEach { it.close() }

    companion object {
        private const val REDIS_PORT = 6379

        /** Longer than any case runs, so only the trigger under test can act. */
        val QUIET_TIMERS =
            mapOf(
                "datapipelines.configuration.reconcile-seconds" to "3600",
                "datapipelines.configuration.expiry-seconds" to "10800",
            )

        /** A broker of this class alone. No other suite's server publishes on it. */
        private val redis: GenericContainer<*> by lazy {
            GenericContainer(DockerImageName.parse("redis:7-alpine"))
                .withCommand("redis-server", "--maxmemory-policy", "noeviction")
                .withExposedPorts(REDIS_PORT)
                .also { it.start() }
        }

        fun brokerThrough(link: FleetLink) = mapOf("datapipelines.redis.host" to "127.0.0.1", "datapipelines.redis.port" to "${link.port}")

        fun databaseThrough(
            link: FleetLink,
            site: FleetInstallation,
        ): Map<String, String> {
            val address = address(site)
            return mapOf("spring.datasource.url" to "jdbc:" + URI(address.scheme, null, "127.0.0.1", link.port, address.path, null, null))
        }

        private fun address(site: FleetInstallation): URI =
            URI.create(
                site.database.database.jdbcUrl
                    .removePrefix("jdbc:"),
            )

        /** Runs [work] at the same time and gives the results in their order. The first failure is thrown. */
        fun <T> together(
            work: List<() -> T>,
            width: Int = 4,
        ): List<T> {
            val pool = Executors.newFixedThreadPool(width)
            try {
                return work.map { pool.submit(it) }.map { it.get() }
            } finally {
                pool.shutdownNow()
            }
        }
    }
}

/** An independent subscriber of the hint channel, which can also publish any bytes on it. */
internal class FleetChannel(
    private val host: String,
    private val port: Int,
) : AutoCloseable {
    private val received = CopyOnWriteArrayList<String>()
    private val subscriber = Socket(host, port)

    init {
        subscriber.getOutputStream().write("SUBSCRIBE $CHANNEL\r\n".encodeToByteArray())
        subscriber.getOutputStream().flush()
        thread(isDaemon = true, name = "fleet-channel") {
            runCatching { subscriber.getInputStream().bufferedReader().forEachLine { received += it } }
        }
        FleetServer.awaitTrue("the subscription") { "subscribe" in received }
    }

    /** Every message seen, as it travelled. */
    val messages: List<String> get() = received.filter { it.startsWith("{") }

    /** Returns how many subscribers got [message]. */
    fun publish(message: ByteArray): Int =
        Socket(host, port).use { socket ->
            val head = "*3\r\n$7\r\nPUBLISH\r\n$${CHANNEL.length}\r\n$CHANNEL\r\n$${message.size}\r\n"
            socket.getOutputStream().write(head.encodeToByteArray() + message + "\r\n".encodeToByteArray())
            socket.getOutputStream().flush()
            val answer = socket.getInputStream().bufferedReader().readLine()
            check(answer.startsWith(":")) { "the broker refused the message" }
            answer.drop(1).toInt()
        }

    override fun close() = subscriber.close()

    companion object {
        const val CHANNEL = "datapipelines.configuration.changed"
    }
}
