package com.example.dashboardrelay

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext

/** One request the stand-in upstream received, as it arrived on the wire. */
class Seen(
    val method: String,
    val path: String,
    /** Header names in lower case, in arrival order, each with its value. */
    val headers: List<Pair<String, String>>,
    val body: ByteArray,
    val chunked: Boolean,
) {
    fun header(name: String): String? = headers.firstOrNull { it.first == name }?.second

    val headerNames: List<String> get() = headers.map { it.first }
}

/**
 * Datapipelines' place in the example's own tests: a plain socket server on the loopback interface that records each
 * request and answers it as the test says, byte by byte, so a test can hold the headers, trickle a stream, go silent,
 * break off or watch for the relay closing the connection. Each connection carries one request, or, kept alive, one
 * after another.
 */
class StandIn(
    tls: SSLContext? = null,
    /** Keeps each connection open for the next request, so the relay's pool reuses it; every answer is then framed. */
    private val keepAlive: Boolean = false,
) : AutoCloseable {
    private val server: ServerSocket =
        (tls?.serverSocketFactory?.createServerSocket(0, BACKLOG, LOOPBACK) ?: ServerSocket(0, BACKLOG, LOOPBACK))
    private val sockets = CopyOnWriteArrayList<Socket>()
    val port: Int = server.localPort

    /** The connections the relay opened to the stand-in so far. */
    val connections: Int get() = sockets.size
    val seen = LinkedBlockingQueue<Seen>()

    /** What the stand-in does with each request. By default: 200 with a small JSON body. */
    @Volatile
    var behavior: (Seen, UpstreamExchange) -> Unit = { _, exchange -> exchange.respond(OK, JSON, "{\"ok\":true}") }

    init {
        Thread.ofVirtual().start {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                sockets += socket
                Thread.ofVirtual().start { serve(socket) }
            }
        }
    }

    private fun serve(socket: Socket) {
        socket.use {
            val input = BufferedInputStream(socket.getInputStream())
            do {
                val request = runCatching { readRequest(input) }.getOrNull() ?: return
                seen += request
                val answered = runCatching { behavior(request, UpstreamExchange(socket, input, keepAlive)) }.isSuccess
            } while (keepAlive && answered && !socket.isClosed)
        }
    }

    /** The next request, or null when none arrives in time. */
    fun next(timeoutMs: Long = WAIT_MS): Seen? = seen.poll(timeoutMs, TimeUnit.MILLISECONDS)

    /** Requests arriving within [waitMs]: none means the relay did not call the upstream. */
    fun drain(waitMs: Long = QUIET_MS): List<Seen> {
        Thread.sleep(waitMs)
        return generateSequence { seen.poll() }.toList()
    }

    override fun close() {
        server.close()
        sockets.forEach { runCatching { it.close() } }
    }

    companion object {
        val LOOPBACK: InetAddress = InetAddress.getLoopbackAddress()
        const val OK = 200
        const val BACKLOG = 50
        const val WAIT_MS = 5_000L
        const val QUIET_MS = 300L
        val JSON = listOf("content-type" to "application/json")
        val EVENT_STREAM = listOf("content-type" to "text/event-stream")

        fun readRequest(input: InputStream): Seen {
            val head = readHead(input) ?: throw SocketException("closed before a request")
            val lines = head.split("\r\n")
            val (method, path) = lines[0].split(" ").let { it[0] to it[1] }
            val headers = lines.drop(1).filter { it.isNotEmpty() }.map { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
            val length = headers.firstOrNull { it.first == "content-length" }?.second?.toInt()
            val chunked = headers.any { it.first == "transfer-encoding" && it.second.contains("chunked") }
            val body =
                when {
                    chunked -> readChunked(input).body
                    length != null -> input.readNBytes(length)
                    else -> ByteArray(0)
                }
            return Seen(method, path, headers, body, chunked)
        }

        /** The head up to the blank line, or null on a closed connection. */
        fun readHead(input: InputStream): String? {
            val out = ByteArrayOutputStream()
            var matched = 0
            while (matched < 4) {
                val b = input.read()
                if (b < 0) return null
                out.write(b)
                matched = if ((matched % 2 == 0 && b == '\r'.code) || (matched % 2 == 1 && b == '\n'.code)) matched + 1 else 0
            }
            return out.toString(Charsets.ISO_8859_1).removeSuffix("\r\n\r\n")
        }

        /** A chunked body, to its last chunk, or to the end of the connection (then it was cut). */
        fun readChunked(
            input: InputStream,
            onChunk: (ByteArray) -> Unit = {},
        ): Chunked {
            val body = ByteArrayOutputStream()
            while (true) {
                val sizeLine = readLine(input) ?: return Chunked(body.toByteArray(), ended = false)
                val size = sizeLine.substringBefore(';').trim().toIntOrNull(HEX) ?: return Chunked(body.toByteArray(), ended = false)
                if (size == 0) {
                    readLine(input)
                    return Chunked(body.toByteArray(), ended = true)
                }
                val piece = input.readNBytes(size)
                body.write(piece)
                onChunk(piece)
                if (piece.size < size || readLine(input) == null) return Chunked(body.toByteArray(), ended = false)
            }
        }

        fun readLine(input: InputStream): String? {
            val out = ByteArrayOutputStream()
            while (true) {
                val b =
                    try {
                        input.read()
                    } catch (e: SocketException) {
                        -1
                    }
                if (b < 0) return null
                if (b == '\n'.code) return out.toString(Charsets.ISO_8859_1).removeSuffix("\r")
                out.write(b)
            }
        }

        private const val HEX = 16
    }
}

/** A chunked body as read: its bytes, and whether it ended with the last chunk (false: the connection was cut). */
class Chunked(
    val body: ByteArray,
    val ended: Boolean,
)

/** The stand-in's side of one exchange: what it sends back, and when. */
class UpstreamExchange(
    private val socket: Socket,
    private val input: InputStream,
    keepAlive: Boolean = false,
) {
    private val connection = if (keepAlive) emptyList() else listOf("connection" to "close")

    private val out: OutputStream = socket.getOutputStream()

    fun respond(
        status: Int,
        headers: List<Pair<String, String>>,
        body: String,
    ) = respond(status, headers, body.toByteArray())

    /** A whole answer with its length. */
    fun respond(
        status: Int,
        headers: List<Pair<String, String>>,
        body: ByteArray,
    ) {
        val all = headers + ("content-length" to body.size.toString()) + connection
        out.write(head(status, all) + body)
        out.flush()
    }

    /** The status and headers of a chunked answer, sent now; the body follows by [chunk]. */
    fun startChunked(
        status: Int,
        headers: List<Pair<String, String>>,
    ) {
        out.write(head(status, headers + ("transfer-encoding" to "chunked") + connection))
        out.flush()
    }

    fun chunk(bytes: ByteArray) {
        out.write("${Integer.toHexString(bytes.size)}\r\n".toByteArray() + bytes + "\r\n".toByteArray())
        out.flush()
    }

    fun chunk(text: String) = chunk(text.toByteArray())

    /** The normal end of a chunked answer. */
    fun end() {
        out.write("0\r\n\r\n".toByteArray())
        out.flush()
    }

    /** Ends the connection without a normal end. */
    fun breakOff() {
        socket.setSoLinger(true, 0)
        socket.close()
    }

    /** Waits until the relay closes this connection; the milliseconds it took, or null when it stayed open. */
    fun awaitClosedByRelay(timeoutMs: Long): Long? {
        val start = System.nanoTime()
        socket.soTimeout = timeoutMs.toInt()
        return try {
            while (input.read() >= 0) {
                // The relay sends nothing more after its request; anything read is ignored.
            }
            (System.nanoTime() - start) / NANOS_PER_MILLI
        } catch (e: SocketTimeoutException) {
            null
        } catch (e: SocketException) {
            (System.nanoTime() - start) / NANOS_PER_MILLI
        }
    }

    private fun head(
        status: Int,
        headers: List<Pair<String, String>>,
    ): ByteArray {
        val text = StringBuilder("HTTP/1.1 $status X\r\n")
        headers.forEach { (name, value) -> text.append(name).append(": ").append(value).append("\r\n") }
        return text.append("\r\n").toString().toByteArray(Charsets.ISO_8859_1)
    }

    private companion object {
        const val NANOS_PER_MILLI = 1_000_000L
    }
}
