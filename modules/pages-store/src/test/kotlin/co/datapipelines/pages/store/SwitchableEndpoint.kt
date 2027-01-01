package co.datapipelines.pages.store

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * One address an operator profile names for good, in front of whichever primary answers there now. A restored cluster
 * takes over the address of the lost one, and every connection attempt is counted before anything is forwarded.
 */
internal class SwitchableEndpoint(
    host: String,
    port: Int,
) : AutoCloseable {
    private val listener = ServerSocket(0, BACKLOG, InetAddress.getByName(HOST))
    private val attempts = AtomicInteger()

    @Volatile
    private var target: InetSocketAddress = InetSocketAddress(host, port)

    val port: Int get() = listener.localPort
    val connections: Int get() = attempts.get()

    init {
        thread(isDaemon = true, name = "switchable-endpoint") {
            while (!listener.isClosed) runCatching { forward(listener.accept()) }
        }
    }

    fun switchTo(
        host: String,
        port: Int,
    ) {
        target = InetSocketAddress(host, port)
    }

    private fun forward(client: Socket) {
        attempts.incrementAndGet()
        val server = Socket()
        try {
            server.connect(target)
        } catch (failure: java.io.IOException) {
            client.close()
            throw failure
        }
        listOf(client, server).forEach { it.tcpNoDelay = true }
        pump(client, server)
        pump(server, client)
    }

    private fun pump(
        from: Socket,
        to: Socket,
    ) = thread(isDaemon = true, name = "switchable-endpoint-pump") {
        runCatching { from.getInputStream().transferTo(to.getOutputStream()) }
        runCatching { from.close() }
        runCatching { to.close() }
    }

    override fun close() = listener.close()

    companion object {
        const val HOST = "127.0.0.1"
        private const val BACKLOG = 50
    }
}
