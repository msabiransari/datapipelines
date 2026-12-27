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
import java.util.concurrent.atomic.AtomicInteger

/**
 * #523 §H's recording relay. A sender is booted against it, or pointed at it, as its promotion target. The relay
 * records every request (method, path, body), FORWARDS it to the real receiver at [upstream], records the receiver's
 * answer (status and body) and returns it. The answer is recorded even when the sender has stopped waiting by then.
 *
 * For one press it can also DROP the answer after the receiver gave it ([dropNextPushAnswer]: the sender's
 * connection is closed with no reply). Or it can HOLD each push answer until the test releases [hold]: a latch the
 * test counts down in a `finally`, awaited at most [HOLD_LIMIT_SECONDS]. Or (#523 stage E, A7's run stopped after each
 * step in turn) it can answer the k-th push from now ITSELF, with a refusal of its own, without forwarding it
 * ([refusePush]): the receiver never sees that step.
 *
 * "No push was made" is always two counts: exactly one more inventory read for the press ([inventoryReads]) and no
 * push after it ([pushes]). [mark] and the `since` arguments cut the record to one press.
 */
class PromotionRecordingRelay(
    upstream: String,
) : AutoCloseable {
    /**
     * The real receiver every request is forwarded to. Settable (#523 stage E, A23): a sender's one target is this relay,
     * fixed at its boot, so a case that boots the receiver again over the same database points the relay at the new one.
     */
    @Volatile var upstream: String = upstream

    /** One forwarded request and what the receiver answered to it (`null` until it answered, or if it never did). */
    class Exchange(
        val method: String,
        val path: String,
        val body: String,
    ) {
        @Volatile var status: Int? = null

        @Volatile var answer: String? = null

        /** False for a push the relay answered itself ([refusePush]): the receiver never saw it. */
        @Volatile var forwarded: Boolean = true

        val isInventoryRead: Boolean get() = method == "GET" && path == INVENTORY_PATH

        val isPush: Boolean get() = method == "POST" && path == PUSH_PATH
    }

    private val record = CopyOnWriteArrayList<Exchange>()

    /** Pushes left until the one the relay answers itself; 0 = none armed. */
    private val refuseCountdown = AtomicInteger(0)
    private val client: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
    private val workers: ExecutorService = Executors.newCachedThreadPool()

    /** When true, the NEXT push is forwarded and its answer recorded, then the sender's connection is closed unanswered. */
    @Volatile var dropNextPushAnswer: Boolean = false

    /**
     * While set, every inventory read is recorded, not forwarded, and its connection closed unanswered: the target
     * unreachable (the JDK client retries a GET whose connection closed, so ONE dropped read is not enough).
     */
    @Volatile var dropInventoryReads: Boolean = false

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

    /**
     * Arms the relay to answer the [k]-th push from now (1 = the next) ITSELF: `409` with [OWN_REFUSAL_CODE], the push
     * recorded and NOT forwarded. The pushes before it are forwarded as usual; the arming ends with that one push.
     */
    fun refusePush(k: Int) {
        require(k >= 1) { "the refused push is counted from 1: $k" }
        refuseCountdown.set(k)
    }

    /** The position to read one press from: the number of exchanges recorded so far. */
    fun mark(): Int = record.size

    /** The exchanges recorded at or after [since]. */
    fun since(since: Int): List<Exchange> = record.toList().drop(since)

    /** The inventory reads recorded at or after [since]. */
    fun inventoryReads(since: Int = 0): Int = since(since).count { it.isInventoryRead }

    /** The pushes recorded at or after [since], in order. */
    fun pushes(since: Int = 0): List<Exchange> = since(since).filter { it.isPush }

    /** Optional fixture edits apply only after reading the real target response. */
    @Volatile var mapInventory: ((String) -> String)? = null

    private fun relay(exchange: HttpExchange) {
        exchange.use {
            val body = exchange.requestBody.use { it.readAllBytes() }
            val recorded = Exchange(exchange.requestMethod, exchange.requestURI.path, String(body, Charsets.UTF_8))
            record += recorded
            if (answeredHere(exchange, recorded)) return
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
            val bytes =
                if (recorded.isInventoryRead) {
                    mapInventory?.invoke(checkNotNull(recorded.answer))?.toByteArray() ?: answer.body()
                } else {
                    answer.body()
                }
            exchange.sendResponseHeaders(answer.statusCode(), if (bytes.isEmpty()) -1 else bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
    }

    /**
     * The two answers the relay gives itself, never forwarded: the k-th push refused ([refusePush]), and an inventory read
     * closed unanswered while [dropInventoryReads] is set. True when [recorded] was answered (or dropped) here.
     */
    private fun answeredHere(
        exchange: HttpExchange,
        recorded: Exchange,
    ): Boolean {
        if (recorded.isPush && refuseCountdown.get() > 0 && refuseCountdown.decrementAndGet() == 0) {
            refuseItself(exchange, recorded)
            return true
        }
        if (recorded.isInventoryRead && dropInventoryReads) {
            recorded.forwarded = false
            return true
        }
        return false
    }

    /** The relay's own refusal of a push it did not forward: a §13 envelope with [OWN_REFUSAL_CODE], recorded. */
    private fun refuseItself(
        exchange: HttpExchange,
        recorded: Exchange,
    ) {
        val bytes =
            (
                """{"schema_version":1,"correlation_id":"relay","error":{"code":"$OWN_REFUSAL_CODE",""" +
                    """"message":"The test relay answered this step itself; it was not forwarded.","details":{}}}"""
            ).toByteArray(Charsets.UTF_8)
        recorded.forwarded = false
        recorded.status = OWN_REFUSAL_STATUS
        recorded.answer = String(bytes, Charsets.UTF_8)
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(OWN_REFUSAL_STATUS, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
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

        /** The code and status of the relay's own refusal ([refusePush]): no receiver code, so never mistaken for one. */
        const val OWN_REFUSAL_CODE = "test.relay.step_refused"
        const val OWN_REFUSAL_STATUS = 409

        /** Headers the JDK client refuses to set; every other request header is forwarded as it came. */
        private val HOP_BY_HOP = setOf("connection", "content-length", "expect", "host", "upgrade")
    }
}
