package co.datapipelines.integration

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.BindException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * The HTTP peer between two real deployments in [PromotionTransportContractTest] (#1291 A1, A6): it forwards every request
 * and injects ONE fault at a chosen push or receipt lookup. Faults are events the test observes, never sleeps.
 *
 * Every answer closes its connection, so a sender never finds a pooled one: a relay that stopped accepting is a
 * `ConnectException` at the sender — nothing was sent — and not a broken reuse of an old connection.
 */
internal class PromotionFaultRelay(
    @Volatile var targetPort: Int,
) : AutoCloseable {
    /** The push (1-based since [reset]) whose reply is dropped AFTER the target answered; 0 is none. */
    val dropReplyOnPushNumber = AtomicInteger(0)

    /** The push whose REQUEST is kept: the sender's exchange ends without an answer, [forwardHeld] sends it later. */
    val holdRequestOnPushNumber = AtomicInteger(0)

    /** Keeps the exchange of a kept request OPEN until [releaseReplies]: the sender waits, and gives up by its own clock. */
    val keepHeldExchangeOpen = AtomicBoolean(false)

    /** The push whose REPLY is kept back until [releaseReplies], after the target answered. */
    val holdReplyOnPushNumber = AtomicInteger(0)

    /** The pushes whose exchange the relay is holding open right now. */
    val openHolds = AtomicInteger(0)

    /** Sends the kept request to the target just BEFORE this push goes on: the original overtakes what follows it. */
    val forwardHeldBeforePushNumber = AtomicInteger(0)

    /** Edits the `data` of every inventory answer the sender reads: a capability the target does not declare any more. */
    @Volatile var rewriteInventory: ((ObjectNode) -> Unit)? = null

    /** Ends every receipt lookup without an answer. */
    val failReceiptLookups = AtomicBoolean(false)

    /** Stops accepting connections before the next receipt lookup's last byte reaches the sender ([acceptAgain] undoes it). */
    val stopAcceptingAfterLookup = AtomicBoolean(false)

    val pushCount = AtomicInteger(0)

    private val pushes = ConcurrentLinkedQueue<JsonNode>()
    private val held = ConcurrentLinkedQueue<HttpRequest>()

    @Volatile private var replies = CountDownLatch(1)
    private val mapper = ObjectMapper()
    private val executor: ExecutorService = Executors.newCachedThreadPool()
    private val client =
        HttpClient
            .newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build()

    @Volatile private var server = listen(0)
    val port: Int = server.address.port

    /** The data steps (not settlements) that reached the relay since [reset]. */
    val dataPushes: List<JsonNode> get() = pushes.filterNot { it.has("reconcile_only") }

    /** The `reconcile_only` bodies that reached the relay since [reset]. */
    val settlements: List<JsonNode> get() = pushes.filter { it.has("reconcile_only") }

    fun reset() {
        dropReplyOnPushNumber.set(0)
        holdRequestOnPushNumber.set(0)
        keepHeldExchangeOpen.set(false)
        holdReplyOnPushNumber.set(0)
        forwardHeldBeforePushNumber.set(0)
        rewriteInventory = null
        failReceiptLookups.set(false)
        stopAcceptingAfterLookup.set(false)
        pushCount.set(0)
        pushes.clear()
        held.clear()
        releaseReplies()
        replies = CountDownLatch(1)
    }

    /** Sends the kept request to the target now and returns the target's own answer. */
    fun forwardHeld(): Pair<Int, JsonNode> {
        val request = checkNotNull(held.poll()) { "the relay holds no request" }
        val answer = client.send(request, HttpResponse.BodyHandlers.ofByteArray())
        return answer.statusCode() to mapper.readTree(answer.body())
    }

    fun releaseReplies() = replies.countDown()

    /** Listens again on the SAME port, the sender's configured target. */
    fun acceptAgain() {
        val giveUp = System.nanoTime() + BIND_WAIT.toNanos()
        while (true) {
            try {
                server = listen(port)
                return
            } catch (e: BindException) {
                if (System.nanoTime() > giveUp) throw e
                Thread.sleep(POLL_MILLIS)
            }
        }
    }

    private fun listen(onPort: Int): HttpServer =
        HttpServer.create(InetSocketAddress(LOOPBACK, onPort), 0).apply {
            executor = this@PromotionFaultRelay.executor
            createContext("/") { exchange -> forward(exchange) }
            start()
        }

    private fun forward(exchange: HttpExchange) {
        val bytes = exchange.requestBody.readAllBytes()
        val request = upstreamRequest(exchange, bytes)
        val path = exchange.requestURI.rawPath
        if (exchange.requestMethod == "POST" && path == PUSH_PATH) return forwardPush(exchange, request, bytes)
        val lookup = path == INVENTORY_PATH && exchange.requestURI.rawQuery.contains("operation_id=")
        if (lookup && failReceiptLookups.get()) return exchange.close()
        val upstream = client.send(request, HttpResponse.BodyHandlers.ofByteArray())
        val edit = rewriteInventory.takeIf { path == INVENTORY_PATH }
        val body = if (edit == null) upstream.body() else edited(upstream.body(), edit)
        reply(exchange, upstream, body, stopBeforeLastByte = lookup && stopAcceptingAfterLookup.getAndSet(false))
    }

    private fun edited(
        answer: ByteArray,
        edit: (ObjectNode) -> Unit,
    ): ByteArray {
        val root = mapper.readTree(answer)
        edit(root["data"] as ObjectNode)
        return mapper.writeValueAsBytes(root)
    }

    private fun forwardPush(
        exchange: HttpExchange,
        request: HttpRequest,
        bytes: ByteArray,
    ) {
        val number = pushCount.incrementAndGet()
        pushes.add(mapper.readTree(bytes))
        if (number == holdRequestOnPushNumber.get()) {
            held.add(request)
            if (keepHeldExchangeOpen.get()) awaitRelease()
            return exchange.close()
        }
        if (number == forwardHeldBeforePushNumber.get()) forwardHeld()
        val upstream = client.send(request, HttpResponse.BodyHandlers.ofByteArray())
        if (number == dropReplyOnPushNumber.get()) return exchange.close()
        if (number == holdReplyOnPushNumber.get()) {
            awaitRelease()
            // The sender gave up on this exchange; writing to it may fail and proves nothing either way.
            runCatching { reply(exchange, upstream, upstream.body(), stopBeforeLastByte = false) }
            return
        }
        reply(exchange, upstream, upstream.body(), stopBeforeLastByte = false)
    }

    private fun awaitRelease() {
        val release = replies
        openHolds.incrementAndGet()
        try {
            release.await(HOLD_CEILING.toSeconds(), TimeUnit.SECONDS)
        } finally {
            openHolds.decrementAndGet()
        }
    }

    private fun upstreamRequest(
        exchange: HttpExchange,
        bytes: ByteArray,
    ): HttpRequest {
        val query =
            exchange.requestURI.rawQuery
                ?.let { "?$it" }
                .orEmpty()
        val builder = HttpRequest.newBuilder(URI.create("http://$LOOPBACK:$targetPort${exchange.requestURI.rawPath}$query"))
        exchange.requestHeaders.forEach { (name, values) ->
            if (name.lowercase() !in HOP_HEADERS) values.forEach { builder.header(name, it) }
        }
        val body =
            if (bytes.isEmpty()) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofByteArray(bytes)
        return builder.method(exchange.requestMethod, body).build()
    }

    private fun reply(
        exchange: HttpExchange,
        upstream: HttpResponse<ByteArray>,
        bytes: ByteArray,
        stopBeforeLastByte: Boolean,
    ) {
        upstream.headers().map().forEach { (name, values) ->
            if (name.lowercase() !in HOP_HEADERS && !name.startsWith(":")) values.forEach { exchange.responseHeaders.add(name, it) }
        }
        exchange.responseHeaders.set("Connection", "close")
        exchange.sendResponseHeaders(upstream.statusCode(), if (bytes.isEmpty()) -1L else bytes.size.toLong())
        if (bytes.isEmpty()) return exchange.close()
        exchange.responseBody.use { out ->
            if (!stopBeforeLastByte) return@use out.write(bytes)
            out.write(bytes, 0, bytes.size - 1)
            out.flush()
            stopAccepting()
            out.write(bytes, bytes.size - 1, 1)
        }
    }

    /** Closes the listening socket while this exchange stays open, and returns once a connect is really refused. */
    private fun stopAccepting() {
        val stopping = server
        thread(isDaemon = true, name = "relay-stop") { stopping.stop(STOP_SECONDS) }
        val giveUp = System.nanoTime() + BIND_WAIT.toNanos()
        while (!connectIsRefused()) {
            check(System.nanoTime() < giveUp) { "the relay still accepts connections on $port" }
            Thread.sleep(POLL_MILLIS)
        }
    }

    private fun connectIsRefused(): Boolean =
        try {
            Socket().use { it.connect(InetSocketAddress(LOOPBACK, port), CONNECT_MILLIS) }
            false
        } catch (_: ConnectException) {
            true
        } catch (_: IOException) {
            false
        }

    override fun close() {
        releaseReplies()
        server.stop(0)
        executor.shutdownNow()
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val PUSH_PATH = "/api/v1/promotion/push"
        const val INVENTORY_PATH = "/api/v1/promotion/inventory"
        const val STOP_SECONDS = 10
        const val POLL_MILLIS = 10L
        const val CONNECT_MILLIS = 1000
        val BIND_WAIT: Duration = Duration.ofSeconds(10)
        val HOLD_CEILING: Duration = Duration.ofSeconds(60)
        val HOP_HEADERS = setOf("host", "content-length", "connection", "upgrade", "http2-settings", "transfer-encoding")
    }
}
