package co.datapipelines.integration

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * A loopback relay between one server and a store it shares with the fleet. [cut] drops every connection and refuses new ones
 * until [restore] listens again on the same port, so a real client sees a real outage of its own and the other servers none.
 */
internal class FleetLink(
    private val upstreamHost: String,
    private val upstreamPort: Int,
) : AutoCloseable {
    private val sockets: MutableSet<Socket> = ConcurrentHashMap.newKeySet()

    @Volatile
    private var listener = listen(0)
    val port: Int = listener.localPort

    fun cut() {
        listener.close()
        sockets.toList().forEach { it.close() }
        sockets.clear()
    }

    fun restore() {
        listener = listen(port)
    }

    override fun close() = cut()

    private fun listen(port: Int): ServerSocket {
        val opened = ServerSocket()
        opened.reuseAddress = true
        opened.bind(InetSocketAddress(InetAddress.getLoopbackAddress(), port))
        thread(isDaemon = true, name = "fleet-link") { accept(opened) }
        return opened
    }

    private fun accept(opened: ServerSocket) {
        while (true) {
            val client =
                try {
                    opened.accept()
                } catch (_: IOException) {
                    return
                }
            thread(isDaemon = true, name = "fleet-link-session") { relay(opened, client) }
        }
    }

    private fun relay(
        opened: ServerSocket,
        client: Socket,
    ) {
        try {
            Socket(upstreamHost, upstreamPort).use { server ->
                sockets += client
                sockets += server
                if (opened.isClosed) return
                thread(isDaemon = true, name = "fleet-link-answers") { pump(server, client) }
                pump(client, server)
            }
        } catch (_: IOException) {
            // The store or the client is gone, which ends this session alone.
        } finally {
            client.close()
            sockets -= client
        }
    }

    private fun pump(
        from: Socket,
        to: Socket,
    ) {
        try {
            copy(from.getInputStream(), to.getOutputStream())
        } catch (_: IOException) {
            // One side ended.
        } finally {
            from.close()
            to.close()
        }
    }

    private fun copy(
        input: InputStream,
        output: OutputStream,
    ) {
        val buffer = ByteArray(BUFFER_BYTES)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) return
            output.write(buffer, 0, read)
            output.flush()
        }
    }

    private companion object {
        const val BUFFER_BYTES = 8192
    }
}
