package co.datapipelines.integration

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * #523 §H's recording relay. A sender is booted against it, or pointed at it, as its promotion target. The relay
 * records every request (method, path, body), FORWARDS it to the real receiver at [upstream], records the receiver's
 * answer (status and body) and returns it. The answer is recorded even when the sender has stopped waiting by then.
 *
 * For one press it can also DROP the answer after the receiver gave it ([dropNextPushAnswer]: the sender's
 * connection is closed with no reply). Or it can HOLD each push answer until the test releases [hold]: a latch the
 * test counts down in a `finally`, awaited at most [HOLD_LIMIT_SECONDS].
 *
 * "No push was made" is always two counts: exactly one more inventory read for the press ([inventoryReads]) and no
 * push after it ([pushes]). [mark] and the `since` arguments cut the record to one press.
 */
class PromotionRecordingRelay(
    private val upstream: String,
) : AutoCloseable {
    /** One forwarded request and what the receiver answered to it (`null` until it answered, or if it never did). */
    class Exchange(
        val method: String,
        val path: String,
        val body: String,
    ) {
        @Volatile var status: Int? = null

        @Volatile var answer: String? = null

        val isInventoryRead: Boolean get() = method == "GET" && path == INVENTORY_PATH

        val isPush: Boolean get() = method == "POST" && path == PUSH_PATH
    }

    private val record = CopyOnWriteArrayList<Exchange>()
    private val client: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
    private val workers: ExecutorService = Executors.newCachedThreadPool()

    /** When true, the NEXT push is forwarded and its answer recorded, then the sender's connection is closed unanswered. */
    @Volatile var dropNextPushAnswer: Boolean = false

    /** When set, every push answer waits on this latch before it is returned (the receiver has already answered). */
    @Volatile var hold: CountDownLatch? = null

    /** Counted down once a push has been forwarded and its answer is waiting on [hold]. */
    @Volatile var held: CountDownLatch? = null

    private val server: HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).also { created ->
            created.executor = workers
            created.createContext("/") { exchange -> relay(exchange) }
            created.start()
        }

    /** The URL a sender is pointed at. */
    val url: String get() = "http://127.0.0.1:${server.address.port}"

    /** Every exchange so far, in arrival order. */
    val exchanges: List<Exchange> get() = record.toList()

    /** The position to read one press from: the number of exchanges recorded so far. */
    fun mark(): Int = record.size

    /** The exchanges recorded at or after [since]. */
    fun since(since: Int): List<Exchange> = record.toList().drop(since)

    /** The inventory reads recorded at or after [since]. */
    fun inventoryReads(since: Int = 0): Int = since(since).count { it.isInventoryRead }

    /** The pushes recorded at or after [since], in order. */
    fun pushes(since: Int = 0): List<Exchange> = since(since).filter { it.isPush }

    private fun relay(exchange: HttpExchange) {
        exchange.use {
            val body = exchange.requestBody.use { it.readAllBytes() }
            val recorded = Exchange(exchange.requestMethod, exchange.requestURI.path, String(body, Charsets.UTF_8))
            record += recorded
            val publisher = if (body.isEmpty()) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofByteArray(body)
            val request =
                HttpRequest
                    .newBuilder(
                        URI.create(upstream.trimEnd('/') + exchange.requestURI),
                    ).method(exchange.requestMethod, publisher)
            exchange.requestHeaders
                .filterKeys { it.lowercase() !in HOP_BY_HOP }
                .forEach { (name, values) -> values.forEach { request.header(name, it) } }
            val answer = client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray())
            recorded.status = answer.statusCode()
            recorded.answer = String(answer.body(), Charsets.UTF_8)
            if (recorded.isPush) {
                if (dropNextPushAnswer) {
                    dropNextPushAnswer = false
                    return
                }
                hold?.let { latch ->
                    held?.countDown()
                    latch.await(HOLD_LIMIT_SECONDS, TimeUnit.SECONDS)
                }
            }
            answer.headers().firstValue("Content-Type").ifPresent { exchange.responseHeaders.add("Content-Type", it) }
            val bytes = answer.body()
            exchange.sendResponseHeaders(answer.statusCode(), if (bytes.isEmpty()) -1 else bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
    }

    override fun close() {
        hold?.countDown()
        server.stop(0)
        workers.shutdownNow()
    }

    companion object {
        const val INVENTORY_PATH = "/api/v1/promotion/inventory"
        const val PUSH_PATH = "/api/v1/promotion/push"

        /** The longest a held answer waits for the test: no case relies on the code under test to end a wait. */
        const val HOLD_LIMIT_SECONDS = 30L

        /** Headers the JDK client refuses to set; every other request header is forwarded as it came. */
        private val HOP_BY_HOP = setOf("connection", "content-length", "expect", "host", "upgrade")
    }
}
