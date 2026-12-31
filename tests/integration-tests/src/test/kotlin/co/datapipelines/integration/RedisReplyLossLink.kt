package co.datapipelines.integration

import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * A loopback forwarder between one peer and Redis that can lose the reply of one packaged script (`1354:336`).
 *
 * While [losing] runs, a connection falls silent as soon as the script digest crosses it: Redis still receives and runs the
 * script, and the peer never hears the answer. Every other connection of the peer keeps working, so the fault stays on
 * the preview handoff store and does not touch the platform's own use of the same Redis.
 */
internal class RedisReplyLossLink(
    private val scriptDigest: String,
    private val upstream: () -> Pair<String, Int>,
) : AutoCloseable {
    private val server = ServerSocket(0, BACKLOG, InetAddress.getLoopbackAddress())
    private val links = ConcurrentLinkedQueue<Link>()
    private val lostBytes = AtomicLong()
    private val lostCalls = AtomicInteger()

    @Volatile
    private var armed = false

    val host: String get() = server.inetAddress.hostAddress
    val port: Int get() = server.localPort

    /** Script calls whose reply was lost, and the reply bytes that were thrown away. */
    val lost: Pair<Int, Long> get() = lostCalls.get() to lostBytes.get()

    init {
        daemon("accept") { while (!server.isClosed) links += Link(server.accept(), upstream()) }
    }

    fun <T> losing(block: () -> T): T {
        armed = true
        return try {
            block()
        } finally {
            armed = false
        }
    }

    override fun close() {
        runCatching { server.close() }
        links.forEach(Link::close)
    }

    private fun daemon(
        role: String,
        body: () -> Unit,
    ) = Thread({ runCatching(body) }, "redis-link-$role").apply { isDaemon = true }.start()

    private inner class Link(
        private val client: Socket,
        address: Pair<String, Int>,
    ) {
        private val redis = runCatching { Socket(address.first, address.second) }.getOrNull()

        @Volatile
        private var silent = false
        private var tail = ""

        init {
            if (redis == null) {
                close()
            } else {
                daemon("request") { pump(client.getInputStream(), redis.getOutputStream(), ::watch) }
                daemon("reply") { pump(redis.getInputStream(), client.getOutputStream(), ::deliver) }
            }
        }

        /** The digest may be split over two reads, so the end of the previous one is kept. */
        private fun watch(bytes: ByteArray): Boolean {
            val seen = tail + String(bytes, Charsets.ISO_8859_1)
            if (armed && scriptDigest in seen) {
                silent = true
                lostCalls.incrementAndGet()
            }
            tail = if (scriptDigest in seen) "" else seen.takeLast(scriptDigest.length - 1)
            return true
        }

        private fun deliver(bytes: ByteArray): Boolean {
            if (silent) lostBytes.addAndGet(bytes.size.toLong())
            return !silent
        }

        private fun pump(
            from: InputStream,
            to: OutputStream,
            forwards: (ByteArray) -> Boolean,
        ) {
            val buffer = ByteArray(BUFFER)
            try {
                while (true) {
                    val read = from.read(buffer)
                    if (read < 0) return
                    if (forwards(buffer.copyOf(read))) {
                        to.write(buffer, 0, read)
                        to.flush()
                    }
                }
            } finally {
                close()
            }
        }

        fun close() {
            runCatching { client.close() }
            runCatching { redis?.close() }
        }
    }

    private companion object {
        const val BACKLOG = 16
        const val BUFFER = 16 * 1024
    }
}
