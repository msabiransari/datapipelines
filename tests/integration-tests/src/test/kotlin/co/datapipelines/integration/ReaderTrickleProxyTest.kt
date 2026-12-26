package co.datapipelines.integration

import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import org.junit.jupiter.api.Test
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.PutObjectRequest
import software.amazon.awssdk.services.s3.model.PutObjectResponse
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Unit tests for [ReaderTrickleProxy]: pass-through `Connection: close`, footer pass-through, request-head
 * recording, and RFC-9110 `206`/`200` framing.
 */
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
        val avroReq = "GET /manifest.avro HTTP/1.1\r\nHost: localhost\r\nConnection: keep-alive\r\n\r\n"
        withKeepAliveUpstream(ignoreRequestClose = false) { proxy, requestsServedByUpstream, served ->
            proxy.arm()
            val first = sendExpectingEof(proxy, avroReq)
            first.head shouldStartWith "HTTP/1.1 200 OK"
            first.head.lowercase() shouldContain "connection: close"
            served.get(WAIT_SECONDS, TimeUnit.SECONDS)
            requestsServedByUpstream.get() shouldBe 1
        }
        // Even if upstream ignores request Connection: close and emits Connection: keep-alive on a live socket,
        // the proxy rewrites the downstream response header to Connection: close and closes downstream at body EOF.
        withKeepAliveUpstream(ignoreRequestClose = true) { proxy, requestsServedByUpstream, served ->
            proxy.arm()
            val first = sendExpectingEof(proxy, avroReq)
            first.head shouldStartWith "HTTP/1.1 200 OK"
            first.head.lowercase() shouldContain "connection: close"
            String(first.body, StandardCharsets.US_ASCII) shouldBe UPSTREAM_BODY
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

    @Test
    fun `every request head is recorded with lower-cased header names and without header values`() {
        withKeepAliveUpstream { proxy, requestsServedByUpstream, served ->
            proxy.requests shouldBe emptyList()
            val req =
                "GET /data/part.parquet HTTP/1.1\r\n" +
                    "Host: localhost\r\n" +
                    "X-Request-Id: abc\r\n" +
                    "Authorization: secret-value\r\n\r\n"
            val resp = sendExpectingEof(proxy, req)
            resp.head shouldStartWith "HTTP/1.1 200 OK"
            served.get(WAIT_SECONDS, TimeUnit.SECONDS)
            requestsServedByUpstream.get() shouldBe 1
            proxy.requests shouldBe
                listOf(
                    ReaderTrickleProxy.SeenRequest(
                        method = "GET",
                        target = "/data/part.parquet",
                        headerNames = setOf("host", "x-request-id", "authorization"),
                    ),
                )
            proxy.requests.toString() shouldNotContain "secret-value"
        }
    }

    private fun withKeepAliveUpstream(
        ignoreRequestClose: Boolean = false,
        block: (ReaderTrickleProxy, AtomicInteger, Future<*>) -> Unit,
    ) {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { upstream ->
            val requestsServedByUpstream = AtomicInteger()
            val worker = Executors.newSingleThreadExecutor()
            try {
                val served =
                    worker.submit {
                        answerHonoringKeepAlive(upstream, requestsServedByUpstream, ignoreRequestClose)
                    }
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

    @Test
    fun `a connection accepted just before close is closed and never served`() {
        val accepted = CountDownLatch(1)
        val releaseAccept = CountDownLatch(1)
        val holdAfterAccept = {
            accepted.countDown()
            releaseAccept.await()
        }
        ReaderTrickleProxy("127.0.0.1", 1, chunkDelayMillis = 0L, afterAccept = holdAfterAccept).use { proxy ->
            proxy.arm()
            Socket("127.0.0.1", URI(proxy.endpoint).port).use { client ->
                client.soTimeout = READ_TIMEOUT_MILLIS
                client.getOutputStream().write(ARMED_RANGE_REQUEST.toByteArray(StandardCharsets.US_ASCII))
                client.getOutputStream().flush()
                accepted.await(WAIT_SECONDS, TimeUnit.SECONDS) shouldBe true
                proxy.close()
                releaseAccept.countDown()
                val outcome = readBeforeTimeout(client)
                proxy.openSockets shouldBe 0
                (outcome != null) shouldBe true
                outcome?.size shouldBe 0
                proxy.bytes.get() shouldBe 0L
                proxy.requests shouldBe emptyList()
            }
        }
    }

    @Test
    fun `a connection that joins tracking while arm runs is closed by arm`() {
        val accepted = CountDownLatch(1)
        val releaseAccept = CountDownLatch(1)
        val inArm = CountDownLatch(1)
        val releaseArm = CountDownLatch(1)
        val holdAfterAccept = {
            accepted.countDown()
            releaseAccept.await()
        }
        val holdInsideArm = {
            inArm.countDown()
            releaseArm.await()
        }
        ReaderTrickleProxy("127.0.0.1", 1, chunkDelayMillis = 0L, afterAccept = holdAfterAccept, insideArm = holdInsideArm).use { proxy ->
            Socket("127.0.0.1", URI(proxy.endpoint).port).use { client ->
                client.soTimeout = READ_TIMEOUT_MILLIS
                accepted.await(WAIT_SECONDS, TimeUnit.SECONDS) shouldBe true
                val arming =
                    Thread { proxy.arm() }.apply {
                        isDaemon = true
                        start()
                    }
                inArm.await(WAIT_SECONDS, TimeUnit.SECONDS) shouldBe true
                releaseAccept.countDown()
                awaitOpenSockets(proxy, 1)
                releaseArm.countDown()
                arming.join(WAIT_SECONDS * 1_000L)
                arming.isAlive shouldBe false
                proxy.openSockets shouldBe 0
                readUntilEnd(client.getInputStream()).size shouldBe 0
            }
            // A socket that joins tracking after arm is neither dropped nor closed by it; close still reaches it.
            Socket("127.0.0.1", URI(proxy.endpoint).port).use { lateClient ->
                lateClient.soTimeout = READ_TIMEOUT_MILLIS
                awaitOpenSockets(proxy, 1)
                proxy.close()
                proxy.openSockets shouldBe 0
                readUntilEnd(lateClient.getInputStream()).size shouldBe 0
            }
        }
    }

    @Test
    fun `close closes an idle socket already being served`() {
        ReaderTrickleProxy("127.0.0.1", 1).use { proxy ->
            Socket("127.0.0.1", URI(proxy.endpoint).port).use { client ->
                client.soTimeout = READ_TIMEOUT_MILLIS
                awaitOpenSockets(proxy, 1)
                proxy.close()
                proxy.openSockets shouldBe 0
                readUntilEnd(client.getInputStream()).size shouldBe 0
            }
        }
    }

    private fun readBeforeTimeout(client: Socket): ByteArray? =
        try {
            readUntilEnd(client.getInputStream())
        } catch (_: SocketTimeoutException) {
            null
        }

    /** Bytes read before the proxy ended the connection: end-of-stream and a reset both count as an end. */
    private fun readUntilEnd(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(4_096)
        try {
            while (true) {
                val read = input.read(buffer)
                if (read < 0) return out.toByteArray()
                out.write(buffer, 0, read)
            }
        } catch (_: SocketException) {
            return out.toByteArray()
        }
    }

    private fun awaitOpenSockets(
        proxy: ReaderTrickleProxy,
        expected: Int,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        while (proxy.openSockets != expected && System.nanoTime() < deadline) {
            Thread.sleep(10L)
        }
        proxy.openSockets shouldBe expected
    }

    @Test
    fun `TrickleTripsSnapshot seeds multi-MB Iceberg snapshot idempotently without Docker and cleans temp dir`() {
        val uploaded = linkedMapOf<String, ByteArray>()
        val stubS3 = inMemoryS3Client(uploaded)
        val tmpRoot = Path.of(System.getProperty("java.io.tmpdir"))
        val beforeTmp = listTrickleTempDirs(tmpRoot)

        val firstUri = TrickleTripsSnapshot.seed(stubS3, TEST_BUCKET)
        assertSeededArtifacts(uploaded)
        uploaded.clear()

        val secondUri = TrickleTripsSnapshot.seed(stubS3, TEST_BUCKET)
        assertSeededArtifacts(uploaded)
        secondUri shouldBe firstUri
        listTrickleTempDirs(tmpRoot) shouldBe beforeTmp
    }

    private fun inMemoryS3Client(uploaded: MutableMap<String, ByteArray>): S3Client =
        Proxy.newProxyInstance(S3Client::class.java.classLoader, arrayOf(S3Client::class.java)) { proxy, method, args ->
            when {
                method.name == "putObject" && args != null && args.size == 2 && args[0] is PutObjectRequest -> {
                    val req = args[0] as PutObjectRequest
                    val body = args[1] as RequestBody
                    val bytes = body.contentStreamProvider().newStream().use { it.readAllBytes() }
                    uploaded["${req.bucket()}/${req.key()}"] = bytes
                    PutObjectResponse.builder().build()
                }

                method.isDefault -> {
                    InvocationHandler.invokeDefault(proxy, method, *(args ?: emptyArray()))
                }

                else -> {
                    error("Unexpected S3Client call: ${method.name}")
                }
            }
        } as S3Client

    private fun assertSeededArtifacts(uploaded: Map<String, ByteArray>) {
        val parquet = uploaded.entries.filter { it.key.endsWith(".parquet") }
        parquet shouldHaveSize 1
        parquet.single().value.size shouldBeGreaterThanOrEqual MIN_PARQUET_BYTES
        val metadata = uploaded.entries.filter { it.key.endsWith(".metadata.json") }
        metadata shouldHaveSize 1
        val manifestLists = uploaded.keys.filter { it.contains("/snap-") && it.endsWith(".avro") }
        manifestLists shouldHaveSize 1
        val manifests = uploaded.keys.filter { !it.contains("/snap-") && it.endsWith(".avro") }
        manifests shouldHaveSize 1
    }

    private fun listTrickleTempDirs(tmpRoot: Path): Set<Path> =
        Files.list(tmpRoot).use { stream ->
            stream.filter { it.fileName.toString().startsWith("dp1228-trickle-trips") }.toList().toSet()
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
     * Mimics an HTTP/1.1 keep-alive server: when [ignoreRequestClose] is false (like MinIO), closes after the
     * response only when the forwarded request carries `Connection: close`; when true, always answers with
     * `Connection: keep-alive` and stays open until the proxy closes upstream after forwarding the body.
     */
    private fun answerHonoringKeepAlive(
        upstream: ServerSocket,
        counter: AtomicInteger,
        ignoreRequestClose: Boolean,
    ) {
        upstream.accept().use { socket ->
            socket.soTimeout = READ_TIMEOUT_MILLIS
            val input = socket.getInputStream()
            while (true) {
                val head = readHeadOrNull(input) ?: return
                counter.incrementAndGet()
                val wantsClose = !ignoreRequestClose && head.lineSequence().any { it.equals("Connection: close", ignoreCase = true) }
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
        private const val TEST_BUCKET = "dp-lake-it"
        private const val MIN_PARQUET_BYTES = 4_000_000
        private const val READ_TIMEOUT_MILLIS = 5_000
        private const val WAIT_SECONDS = 5L
        private const val ARMED_RANGE_REQUEST = "GET /data/part.parquet HTTP/1.1\r\nHost: localhost\r\nRange: bytes=0-65536\r\n\r\n"
    }
}
