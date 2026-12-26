package co.datapipelines.integration

import co.datapipelines.application.configuration.ConfigurationHead
import co.datapipelines.integration.ConfigurationApiClient.Companion.tag
import co.datapipelines.integration.ConfigurationApiClient.Companion.window
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

/** One authorized person and the one save of 7 days that this person sends, however often. */
internal class RolloutWriter(
    val person: UUID,
    val cookie: String,
    val operation: UUID = UUID.randomUUID(),
) {
    /** [origin] is the address of the page that sends it: the server's own, unless the person is somewhere in front of it. */
    fun repeat(
        api: ConfigurationApiClient,
        base: ConfigurationHead,
        origin: String = "self",
    ): ConfigurationAnswer {
        val call = api.change("PUT", "values", window(7), listOf(tag(base)), cookie)
        return api.send(call.copy(origin = origin, headers = call.headers + ("Idempotency-Key" to "$operation")))
    }
}

/** A relay that hands a server every request and its client no answer: the connection ends when the answer arrives. */
internal class LostHttpReply(
    private val origin: URI,
) : AutoCloseable {
    private val listener = ServerSocket(0, BACKLOG, InetAddress.getLoopbackAddress())
    private val sockets: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
    val uri: URI = URI.create("http://127.0.0.1:${listener.localPort}")

    init {
        thread(isDaemon = true, name = "lost-http-reply") {
            quietly { while (true) relay(listener.accept()) }
        }
    }

    private fun relay(client: Socket) {
        val server = Socket(origin.host, origin.port)
        sockets += listOf(client, server)
        thread(isDaemon = true, name = "lost-http-request") { quietly { client.getInputStream().copyTo(server.getOutputStream()) } }
        thread(isDaemon = true, name = "lost-http-answer") {
            quietly { server.getInputStream().read() }
            client.close()
            server.close()
        }
    }

    override fun close() {
        listener.close()
        sockets.forEach { it.close() }
    }

    private fun quietly(work: () -> Unit) {
        try {
            work()
        } catch (_: IOException) {
            // One side is gone, which ends this connection alone.
        }
    }

    private companion object {
        const val BACKLOG = 50
    }
}

/**
 * Lets both [writers] save at one tag, once both wait for the singleton. Neither hears an answer, so the database alone says who
 * won, and that writer is returned.
 */
internal fun FleetInstallation.raceUnanswered(
    server: FleetServer,
    relay: LostHttpReply,
    writers: List<RolloutWriter>,
): RolloutWriter {
    val base = head()
    val api = ConfigurationApiClient(server, relay.uri)
    val unanswered = CountDownLatch(writers.size)
    holdingTheSingleton { release ->
        for (writer in writers) {
            thread(isDaemon = true, name = "rollout-writer") {
                try {
                    writer.repeat(api, base, relay.uri.toString())
                } catch (_: IOException) {
                    unanswered.countDown()
                }
            }
        }
        FleetServer.awaitTrue("both saves at the singleton") { waitingSessions() == writers.size }
        release()
    }
    FleetServer.awaitTrue("two saves without an answer") { unanswered.count == 0L }
    val actor =
        requireNotNull(
            migrator.queryForObject(
                "SELECT actor FROM public.system_config_revisions WHERE generation = ? AND revision = ?",
                String::class.java,
                base.generation,
                base.revision + 1,
            ),
        )
    return writers.single { it.person.toString() == actor }
}

/** The sessions of this database that wait for a lock another one has. */
internal fun FleetInstallation.waitingSessions(): Int =
    count(
        "SELECT count(DISTINCT a.pid) FROM pg_locks l JOIN pg_stat_activity a ON a.pid = l.pid " +
            "WHERE NOT l.granted AND a.datname = current_database()",
    )
