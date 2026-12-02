package com.example.dashboardrelay

import java.io.BufferedInputStream
import java.io.InputStream
import java.net.Socket
import java.net.SocketTimeoutException

/** One answer as a browser's socket received it. */
class Answer(
    val status: Int,
    /** Header names in lower case, in arrival order. */
    val headers: List<Pair<String, String>>,
    val body: ByteArray,
    /** True when a chunked body ended with its last chunk, or a sized body arrived whole. False: the relay cut it. */
    val ended: Boolean,
) {
    fun header(name: String): String? = headers.firstOrNull { it.first == name }?.second

    val headerNames: List<String> get() = headers.map { it.first }
    val text: String get() = body.toString(Charsets.UTF_8)

    /** The relay's own envelope code, read from the smallest envelope form, or null. */
    val code: String? get() = Regex("^\\{\"error\":\\{\"code\":\"([a-z._]+)\"").find(text)?.groupValues?.get(1)
}

/**
 * The browser's place in the example's own tests: a plain socket that sends one request exactly as written (so a test
 * can send `..`, `%2F` or a forged header that an HTTP client library would clean up) and reads the answer byte by byte.
 */
class Browser(
    port: Int,
    timeoutMs: Int = TIMEOUT_MS,
) : AutoCloseable {
    private val socket = Socket(StandIn.LOOPBACK, port).apply { soTimeout = timeoutMs }
    private val input: InputStream = BufferedInputStream(socket.getInputStream())
    private var chunked = false
    private var length: Int? = null
    private var noBody = false

    /** Sends the request; [body] is sent with its length, or chunked when [chunkedBody] is set. */
    fun send(
        method: String,
        target: String,
        headers: List<Pair<String, String>> = emptyList(),
        body: ByteArray? = null,
        chunkedBody: Boolean = false,
    ): Browser {
        val text = StringBuilder("$method $target HTTP/1.1\r\nhost: 127.0.0.1\r\n")
        headers.forEach { (name, value) -> text.append(name).append(": ").append(value).append("\r\n") }
        if (body != null && !chunkedBody) text.append("content-length: ${body.size}\r\n")
        if (body != null && chunkedBody) text.append("transfer-encoding: chunked\r\n")
        text.append("\r\n")
        val out = socket.getOutputStream()
        out.write(text.toString().toByteArray(Charsets.ISO_8859_1))
        if (body != null && !chunkedBody) out.write(body)
        if (body != null && chunkedBody) {
            body.toList().chunked(CHUNK).forEach { piece ->
                out.write("${Integer.toHexString(piece.size)}\r\n".toByteArray() + piece.toByteArray() + "\r\n".toByteArray())
            }
            out.write("0\r\n\r\n".toByteArray())
        }
        out.flush()
        noBody = method == "HEAD"
        return this
    }

    /** The status line and headers. */
    fun head(): Pair<Int, List<Pair<String, String>>> {
        val head = StandIn.readHead(input) ?: error("the relay closed the connection before any answer")
        val lines = head.split("\r\n")
        val status = lines[0].split(" ")[1].toInt()
        val headers = lines.drop(1).filter { it.isNotEmpty() }.map { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
        chunked = headers.any { it.first == "transfer-encoding" && it.second.contains("chunked") }
        length = headers.firstOrNull { it.first == "content-length" }?.second?.toInt()
        if (status == NO_CONTENT || status == NOT_MODIFIED) noBody = true
        return status to headers
    }

    /** The next chunk of a chunked body; null at its normal end; throws [Cut] when the connection ended without it. */
    fun nextChunk(): ByteArray? {
        val sizeLine = StandIn.readLine(input) ?: throw Cut()
        val size = sizeLine.trim().toInt(HEX)
        if (size == 0) {
            StandIn.readLine(input)
            return null
        }
        val piece = input.readNBytes(size)
        if (piece.size < size || StandIn.readLine(input) == null) throw Cut()
        return piece
    }

    /** The whole answer: the head, then the body to its end or to the cut. */
    fun answer(): Answer {
        val (status, headers) = head()
        if (noBody) return Answer(status, headers, ByteArray(0), ended = true)
        if (chunked) {
            val read = StandIn.readChunked(input)
            return Answer(status, headers, read.body, read.ended)
        }
        val size = length
        if (size != null) {
            val body = input.readNBytes(size)
            return Answer(status, headers, body, ended = body.size == size)
        }
        return Answer(status, headers, input.readAllBytes(), ended = false)
    }

    /** Whether the relay closed this connection within [timeoutMs]. */
    fun closedWithin(timeoutMs: Int): Boolean {
        socket.soTimeout = timeoutMs
        return try {
            input.read() < 0
        } catch (e: SocketTimeoutException) {
            false
        } catch (e: java.net.SocketException) {
            true
        }
    }

    /** Leaves at once, as a closed tab does. */
    override fun close() {
        socket.setSoLinger(true, 0)
        socket.close()
    }

    class Cut : RuntimeException("the relay cut the connection before the last chunk")

    companion object {
        const val TIMEOUT_MS = 10_000
        const val NO_CONTENT = 204
        const val NOT_MODIFIED = 304
        private const val HEX = 16
        private const val CHUNK = 8_192

        fun get(
            port: Int,
            target: String,
            headers: List<Pair<String, String>> = SIGNED_IN,
        ): Answer = Browser(port).use { it.send("GET", target, headers).answer() }

        fun post(
            port: Int,
            target: String,
            body: String = "{}",
            headers: List<Pair<String, String>> = SIGNED_IN + ("content-type" to "application/json"),
        ): Answer = Browser(port).use { it.send("POST", target, headers, body.toByteArray()).answer() }

        val SIGNED_IN = listOf("x-example-user" to "person-1")
    }
}
