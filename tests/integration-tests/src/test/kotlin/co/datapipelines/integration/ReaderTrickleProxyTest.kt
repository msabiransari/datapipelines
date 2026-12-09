package co.datapipelines.integration

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Unit tests for [ReaderTrickleProxy]: pass-through `Connection: close`, footer pass-through, and RFC-9110 `206`/`200` framing. */
class ReaderTrickleProxyTest {
    @Test
    fun `an upstream closing its response closes the downstream response too`() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { upstream ->
            val worker = Executors.newSingleThreadExecutor()
            try {
                val served = worker.submit { answerAndClose(upstream) }
                ReaderTrickleProxy(upstream.inetAddress.hostAddress, upstream.localPort).use { proxy ->
                    assertClosedResponse(proxy, served)
                }
            } finally {
                worker.shutdownNow()
                worker.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS) shouldBe true
            }
        }
    }

    @Test
    fun `pass-through Connection close prevents a second parquet GET on the same socket from bypassing trickle`() {
        withKeepAliveUpstream { proxy, requestsServedByUpstream, served ->
            proxy.arm()
            val avroReq = "GET /manifest.avro HTTP/1.1\r\nHost: localhost\r\nConnection: keep-alive\r\n\r\n"
            val first = sendExpectingEof(proxy, avroReq)
            first.head shouldStartWith "HTTP/1.1 200 OK"
            first.head.lowercase() shouldContain "connection: close"
            served.get(WAIT_SECONDS, TimeUnit.SECONDS)
            requestsServedByUpstream.get() shouldBe 1
        }
    }

    @Test
    fun `small parquet footer Range reads under 64 KiB pass through to upstream without arming trickle`() {
        withKeepAliveUpstream { proxy, requestsServedByUpstream, served ->
            proxy.arm()
            val footerReq = "GET /data/part.parquet HTTP/1.1\r\nHost: localhost\r\nRange: bytes=0-4884\r\n\r\n"
            val resp = sendExpectingEof(proxy, footerReq)
            resp.head shouldStartWith "HTTP/1.1 200 OK"
            String(resp.body, StandardCharsets.US_ASCII) shouldBe UPSTREAM_BODY
            served.get(WAIT_SECONDS, TimeUnit.SECONDS)
            requestsServedByUpstream.get() shouldBe 1
            proxy.arrived.count shouldBe 1L
        }
    }

    private fun withKeepAliveUpstream(block: (ReaderTrickleProxy, AtomicInteger, Future<*>) -> Unit) {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { upstream ->
            val requestsServedByUpstream = AtomicInteger()
            val worker = Executors.newSingleThreadExecutor()
            try {
                val served = worker.submit { answerHonoringKeepAlive(upstream, requestsServedByUpstream) }
                ReaderTrickleProxy(upstream.inetAddress.hostAddress, upstream.localPort, chunkDelayMillis = 0L).use { proxy ->
                    block(proxy, requestsServedByUpstream, served)
                }
            } finally {
                worker.shutdownNow()
                worker.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS) shouldBe true
            }
        }
    }

    private fun sendExpectingEof(
        proxy: ReaderTrickleProxy,
        request: String,
    ): HttpResponse =
        Socket("127.0.0.1", URI(proxy.endpoint).port).use { client ->
            client.soTimeout = READ_TIMEOUT_MILLIS
            client.getOutputStream().write(request.toByteArray(StandardCharsets.US_ASCII))
            client.getOutputStream().flush()
            val resp = readHttpResponse(client.getInputStream())
            client.getInputStream().read() shouldBe -1
            resp
        }

    @Test
    fun `armed parquet GET with 65537-byte closed Range serves RFC-9110 206 Partial Content and closes at exact EOF`() {
        ReaderTrickleProxy("127.0.0.1", 1, chunkDelayMillis = 0L).use { proxy ->
            proxy.arm()
            Socket("127.0.0.1", URI(proxy.endpoint).port).use { client ->
                client.soTimeout = READ_TIMEOUT_MILLIS
                val rangeReq = "GET /data/part.parquet HTTP/1.1\r\nHost: localhost\r\nRange: bytes=0-65536\r\n\r\n"
                client.getOutputStream().write(rangeReq.toByteArray(StandardCharsets.US_ASCII))
                client.getOutputStream().flush()
                val resp = readHttpResponseToEof(client.getInputStream())
                resp.head shouldStartWith "HTTP/1.1 206 Partial Content"
                resp.head shouldContain "Content-Range: bytes 0-65536/${ReaderTrickleProxy.FULL_RESPONSE_BYTES}"
                resp.head shouldContain "Content-Length: 65537"
                resp.head shouldContain "Connection: close"
                resp.body.size shouldBe 65_537
                proxy.bytes.get() shouldBe 65_537L
                proxy.arrived.await(WAIT_SECONDS, TimeUnit.SECONDS) shouldBe true
            }
        }
    }

    @Test
    fun `armed parquet GET without Range serves 200 OK declaring 10000000 bytes`() {
        ReaderTrickleProxy("127.0.0.1", 1, chunkDelayMillis = 0L).use { proxy ->
            proxy.arm()
            Socket("127.0.0.1", URI(proxy.endpoint).port).use { client ->
                client.soTimeout = READ_TIMEOUT_MILLIS
                val fullReq = "GET /data/part.parquet HTTP/1.1\r\nHost: localhost\r\n\r\n"
                client.getOutputStream().write(fullReq.toByteArray(StandardCharsets.US_ASCII))
                client.getOutputStream().flush()
                val resp = readHttpResponseToEof(client.getInputStream())
                resp.head shouldStartWith "HTTP/1.1 200 OK"
                resp.head shouldContain "Content-Length: ${ReaderTrickleProxy.FULL_RESPONSE_BYTES}"
                resp.head shouldContain "Connection: close"
                resp.body.size.toLong() shouldBe ReaderTrickleProxy.FULL_RESPONSE_BYTES
                proxy.arrived.await(WAIT_SECONDS, TimeUnit.SECONDS) shouldBe true
            }
        }
    }

    private fun assertClosedResponse(
        proxy: ReaderTrickleProxy,
        served: Future<*>,
    ) {
        Socket("127.0.0.1", URI(proxy.endpoint).port).use { client ->
            client.soTimeout = READ_TIMEOUT_MILLIS
            client.getOutputStream().write("HEAD /metadata.json HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
            val response = client.getInputStream()
            String(response.readNBytes(RESPONSE.length), StandardCharsets.US_ASCII) shouldBe RESPONSE
            served.get(WAIT_SECONDS, TimeUnit.SECONDS)
            response.read() shouldBe -1
        }
    }

    private fun answerAndClose(upstream: ServerSocket) {
        upstream.accept().use { socket ->
            val input = socket.getInputStream().bufferedReader(StandardCharsets.US_ASCII)
            while (!input.readLine().isNullOrEmpty()) {
                // Consume the request head before answering.
            }
            socket.getOutputStream().write(RESPONSE.toByteArray(StandardCharsets.US_ASCII))
        }
    }

    /**
     * Mimics an HTTP/1.1 keep-alive server (like MinIO): closes after the response only when the forwarded request
     * carries `Connection: close`; otherwise stays open for a second pipelined/reused request on the same socket.
     */
    private fun answerHonoringKeepAlive(
        upstream: ServerSocket,
        counter: AtomicInteger,
    ) {
        upstream.accept().use { socket ->
            socket.soTimeout = READ_TIMEOUT_MILLIS
            val input = socket.getInputStream()
            while (true) {
                val head = readHeadOrNull(input) ?: return
                counter.incrementAndGet()
                val wantsClose = head.lineSequence().any { it.equals("Connection: close", ignoreCase = true) }
                val connHeader = if (wantsClose) "Connection: close" else "Connection: keep-alive"
                val reply =
                    "HTTP/1.1 200 OK\r\nContent-Length: ${UPSTREAM_BODY.length}\r\n$connHeader\r\n\r\n$UPSTREAM_BODY"
                socket.getOutputStream().write(reply.toByteArray(StandardCharsets.US_ASCII))
                socket.getOutputStream().flush()
                if (wantsClose) return
            }
        }
    }

    private data class HttpResponse(
        val head: String,
        val body: ByteArray,
    )

    private fun readHttpResponse(input: InputStream): HttpResponse {
        val head = checkNotNull(readHeadOrNull(input)) { "expected HTTP response head" }
        val contentLength =
            head
                .lineSequence()
                .firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
                ?.substringAfter(':')
                ?.trim()
                ?.toInt() ?: 0
        val body = input.readNBytes(contentLength)
        return HttpResponse(head, body)
    }

    private fun readHttpResponseToEof(input: InputStream): HttpResponse {
        val head = checkNotNull(readHeadOrNull(input)) { "expected HTTP response head" }
        val body = input.readAllBytes()
        return HttpResponse(head, body)
    }

    private fun readHeadOrNull(input: InputStream): String? {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return null
            out.write(b)
            val text = out.toString(StandardCharsets.ISO_8859_1)
            if (text.endsWith("\r\n\r\n")) return text
        }
    }

    companion object {
        private const val RESPONSE = "HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        private const val UPSTREAM_BODY = "upstream-ok"
        private const val READ_TIMEOUT_MILLIS = 5_000
        private const val WAIT_SECONDS = 5L
    }
}
