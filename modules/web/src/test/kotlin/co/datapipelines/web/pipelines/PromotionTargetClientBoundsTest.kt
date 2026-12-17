package co.datapipelines.web.pipelines

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import co.datapipelines.auth.PromotionProperties
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineJson
import co.datapipelines.web.api.ApiException
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.longs.shouldBeGreaterThanOrEqual
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.io.InputStream
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * #1167, #1168, #1169 (layer U) — every answer of [PromotionTargetClient] is bounded in bytes ([PromotionTargetClient]'s
 * `maxResponseBytes`) and in time (ONE instant per exchange, the body included), and an inventory is for the workspace
 * asked. A REAL client over a loopback JDK `HttpServer` whose handlers run on their own threads; the client is built with
 * `requestTimeout` 400 ms and a 4 096-byte ceiling unless a row says otherwise.
 *
 * No sleep decides a verdict: a row asserts an outcome and an elapsed-time window measured around the call. Every stall
 * and every dribble ends by itself after [STALL_MAX_MS] at the latest, so a broken client still returns and the row fails
 * on its window, not on the harness; `@AfterEach` releases every stall, closes every client built (after a failed
 * assertion too), then stops the server. UNDECLARED = no `Content-Length` (chunked); DECLARED = the length is sent.
 * Padded = a VALID answer for the exchange and the workspace asked, followed by JSON whitespace up to the size named.
 */
@Suppress("LargeClass") // one method per row of the brief's table, as its plant table selects them
class PromotionTargetClientBoundsTest {
    private val requests = AtomicInteger()
    private val registry = SimpleMeterRegistry()

    /** Released in `@AfterEach`: every stall waits on it for [STALL_MAX_MS] at most. */
    private val stallRelease = CountDownLatch(1)

    /** Counted down by a handler once it has flushed the first half of its body. */
    private val halfFlushed = CountDownLatch(1)

    /** True while a stalling handler is still inside its stall. */
    private val stalling = AtomicBoolean(false)

    private val clients = mutableListOf<PromotionTargetClient>()
    private val handlerThreads = Executors.newCachedThreadPool()
    private val callers = Executors.newCachedThreadPool()

    /** What the stub does with the next exchange of each path (read on the handler's thread). */
    @Volatile
    private var handle: (HttpExchange) -> Unit = { ok(it, inventoryEnvelope(WS)) }

    private val server: HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = handlerThreads
            listOf(INVENTORY_PATH, PUSH_PATH, LAKE_PATH).forEach { path ->
                createContext(path) { exchange ->
                    requests.incrementAndGet()
                    runCatching { exchange.requestBody.readAllBytes() }
                    try {
                        handle(exchange)
                    } catch (e: java.io.IOException) {
                        // the client let the connection go — expected for every refused answer
                        println("event=1167.handler_write_failed detail=${e.javaClass.simpleName}")
                    } finally {
                        runCatching { exchange.close() }
                    }
                }
            }
            start()
        }
    private val baseUrl = "http://127.0.0.1:${server.address.port}"

    // raw-list-appender: synchronous — every row that reads it makes its call on the test thread
    private val logged = ListAppender<ILoggingEvent>().also { it.start() }
    private val logger = LoggerFactory.getLogger(PromotionTargetClient::class.java) as Logger

    init {
        if (warmed.compareAndSet(false, true)) warmUp()
        logger.addAppender(logged)
    }

    /**
     * Once per JVM, before the first row: one ordinary inventory read through a client of its own (a 5 s wait) on a
     * server of its own. The first exchange of a fresh JVM loads the HTTP client, the handler and the decoder; on a
     * loaded machine that alone outlasted the 400 ms of the first row run (W3, `HttpTimeoutException` before any header,
     * 2026-12-05). No row's server, client, counter, log or window is touched, and a failure here fails every row.
     */
    private fun warmUp() {
        val body = inventoryEnvelope(WS)
        val throwaway =
            HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                createContext(INVENTORY_PATH) { exchange -> exchange.use { ok(it, body) } }
                start()
            }
        try {
            PromotionTargetClient(
                PromotionProperties(
                    target = PromotionProperties.Target(baseUrl = "http://127.0.0.1:${throwaway.address.port}", serverKey = "warm-up"),
                ),
                meterRegistry = SimpleMeterRegistry(),
                requestTimeout = Duration.ofMillis(WARM_UP_MS),
            ).use { it.inventory(WS).workspace shouldBe WS }
        } finally {
            throwaway.stop(0)
        }
    }

    @AfterEach
    fun stop() {
        stallRelease.countDown()
        clients.forEach(PromotionTargetClient::close)
        logger.detachAppender(logged)
        server.stop(0)
        handlerThreads.shutdownNow()
        callers.shutdownNow()
    }

    // ---- B1 to B3: the instant ends the body ----

    @Test
    fun `B1 - inventory, headers then half a body then a stall - answer_deadline with the status, inside the window`() {
        handle = { halfThenStall(it, inventoryEnvelope(WS)) }
        val client = client()

        val (refusal, elapsed) = timed { shouldThrow<ApiException> { client.inventory(WS) } }

        println("event=1167.B1 elapsed_ms=$elapsed")
        refusal.shouldBeRefused(ANSWER_DEADLINE, status = 200)
        elapsed shouldBeGreaterThanOrEqual 350
        elapsed shouldBeLessThan 2_000
    }

    @Test
    fun `B2 - the same through cachedInventory - Unreachable answer_deadline, remembered, one WARN`() {
        handle = { halfThenStall(it, inventoryEnvelope(WS)) }
        val client = client(ttlSeconds = 60)

        val (first, elapsed) = timed { client.cachedInventory(WS) }
        val second = client.cachedInventory(WS)

        println("event=1167.B2 elapsed_ms=$elapsed")
        first shouldBe PromotionTargetClient.CachedInventory.Unreachable(ANSWER_DEADLINE, UNREACHABLE)
        elapsed shouldBeGreaterThanOrEqual 350
        elapsed shouldBeLessThan 2_000
        second shouldBe first
        withClue("the second read in the window makes no request") { requests.get() shouldBe 1 }
        lensWarnings() shouldBe 1
    }

    @Test
    fun `B3 - inventory, UNDECLARED, one byte every 50 ms - the same refusal in the same window, a total budget`() {
        handle = { exchange ->
            exchange.sendResponseHeaders(200, 0)
            val body = inventoryEnvelope(WS).toByteArray()
            val until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(STALL_MAX_MS)
            var index = 0
            while (System.nanoTime() < until && index < body.size) {
                exchange.responseBody.write(body[index++].toInt())
                exchange.responseBody.flush()
                stallRelease.await(DRIBBLE_MS, TimeUnit.MILLISECONDS)
            }
        }
        val client = client()

        val (refusal, elapsed) = timed { shouldThrow<ApiException> { client.inventory(WS) } }

        println("event=1167.B3 elapsed_ms=$elapsed")
        refusal.shouldBeRefused(ANSWER_DEADLINE, status = 200)
        elapsed shouldBeGreaterThanOrEqual 350
        elapsed shouldBeLessThan 2_000
    }

    // ---- B4 to B7: the ceiling ----

    @Test
    fun `B4 - inventory padded to 1 MiB, UNDECLARED - answer_too_large with the status`() {
        val written = AtomicInteger()
        handle = { exchange ->
            exchange.sendResponseHeaders(200, 0)
            val body = padded(inventoryEnvelope(WS), ONE_MIB).toByteArray()
            for (offset in body.indices step WRITE_CHUNK) {
                val length = minOf(WRITE_CHUNK, body.size - offset)
                exchange.responseBody.write(body, offset, length)
                written.addAndGet(length)
            }
        }

        val refusal = shouldThrow<ApiException> { client().inventory(WS) }

        println("event=1167.B4 handler_bytes_written_before_failure=${written.get()}")
        refusal.shouldBeRefused(ANSWER_TOO_LARGE, status = 200)
    }

    @Test
    fun `B5 - inventory DECLARED 1 MiB, no body byte yet - answer_too_large while the latch is still closed`() {
        val bodyGate = CountDownLatch(1)
        handle = { exchange ->
            exchange.sendResponseHeaders(200, ONE_MIB.toLong())
            bodyGate.await(STALL_MAX_MS, TimeUnit.MILLISECONDS)
            exchange.responseBody.write(ByteArray(ONE_MIB) { ' '.code.toByte() })
        }

        val refusal = shouldThrow<ApiException> { client().inventory(WS) }
        val stillClosed = bodyGate.count == 1L
        bodyGate.countDown()

        refusal.shouldBeRefused(ANSWER_TOO_LARGE, status = 200)
        withClue("refused before the first body byte was sent") { stillClosed shouldBe true }
    }

    @Test
    fun `B6 - a valid document padded to exactly the ceiling is decoded, and one byte more is answer_too_large`() {
        handle = { undeclared(it, 200, padded(inventoryEnvelope(WS), CEILING)) }
        client().inventory(WS).workspace shouldBe WS

        handle = { undeclared(it, 200, padded(inventoryEnvelope(WS), CEILING + 1)) }
        shouldThrow<ApiException> { client().inventory(WS) }.shouldBeRefused(ANSWER_TOO_LARGE, status = 200)
    }

    @Test
    fun `B7 - status 500 with 1 MiB of spaces, UNDECLARED - answer_too_large with status 500`() {
        handle = { undeclared(it, 500, " ".repeat(ONE_MIB)) }

        shouldThrow<ApiException> { client().inventory(WS) }.shouldBeRefused(ANSWER_TOO_LARGE, status = 500)
    }

    // ---- B8, B9: the push and the lake question ----

    @Test
    fun `B8a - push, headers then half a body then a stall - unknown, no_answer, inside the window`() {
        handle = { halfThenStall(it, pushAnswer()) }
        val client = client()

        val (pushed, elapsed) = timed { client.push(step()) }

        println("event=1167.B8a elapsed_ms=$elapsed")
        pushed shouldBe PromotionTargetClient.Pushed.Unknown(PromotionTargetClient.Pushed.NO_ANSWER)
        elapsed shouldBeGreaterThanOrEqual 350
        elapsed shouldBeLessThan 2_000
    }

    @Test
    fun `B8b - push, the success answer for the step padded to 1 MiB, UNDECLARED - unknown, unreadable_answer`() {
        handle = { undeclared(it, 200, padded(pushAnswer(), ONE_MIB)) }

        client().push(step()) shouldBe PromotionTargetClient.Pushed.Unknown(PromotionTargetClient.Pushed.UNREADABLE_ANSWER)
        val failed = logged.list.filter { it.formattedMessage.contains("event=pipeline.promotion.push_failed") }
        failed.single().formattedMessage.contains("cause=answer_too_large limit_bytes=$CEILING") shouldBe true
    }

    @Test
    fun `B9a - the lake question, headers then half a body then a stall - answer_deadline, inside the window`() {
        handle = { halfThenStall(it, LAKE_ANSWER) }
        val client = client()

        val (refusal, elapsed) = timed { shouldThrow<ApiException> { client.lakeTableStates(WS, emptyList()) } }

        println("event=1167.B9a elapsed_ms=$elapsed")
        refusal.shouldBeRefused(ANSWER_DEADLINE, status = 200)
        elapsed shouldBeGreaterThanOrEqual 350
        elapsed shouldBeLessThan 2_000
    }

    @Test
    fun `B9b - the lake question padded to 1 MiB, UNDECLARED - answer_too_large, and its one INFO line`() {
        handle = { undeclared(it, 200, padded(LAKE_ANSWER, ONE_MIB)) }

        shouldThrow<ApiException> { client().lakeTableStates(WS, emptyList()) }.shouldBeRefused(ANSWER_TOO_LARGE, status = 200)
        val refused = logged.list.filter { it.formattedMessage.contains("event=pipeline.promotion.answer_refused") }
        refused.single().formattedMessage.contains("reason=answer_too_large status=200 limit_bytes=$CEILING") shouldBe true
    }

    @Test
    fun `B10 - an ordinary answer 100 ms late, requestTimeout 2 s - inventory, push and the lake question decode as before`() {
        val client = client(requestTimeout = Duration.ofSeconds(2))

        handle = { late(it, inventoryEnvelope(WS)) }
        client.inventory(WS).workspace shouldBe WS
        handle = { late(it, pushAnswer()) }
        client.push(step()).shouldBeInstanceOf<PromotionTargetClient.Pushed.Applied>()
        handle = { late(it, LAKE_ANSWER) }
        client.lakeTableStates(WS, emptyList()).rows shouldBe emptyList()
        client.armedDeadlines shouldBe 0
    }

    // ---- B11: closing ----

    @Test
    fun `B11a - after close, nothing is sent - inventory and the lake question client_closed, push connect_failed`() {
        val client = client()
        client.close()

        val inventory = shouldThrow<ApiException> { client.inventory(WS) }
        val lake = shouldThrow<ApiException> { client.lakeTableStates(WS, emptyList()) }
        val pushed = client.push(step())

        listOf(inventory, lake).forEach { refusal ->
            refusal.code shouldBe UNREACHABLE
            refusal.details shouldBe mapOf("target" to baseUrl, "reason" to CLIENT_CLOSED)
        }
        pushed shouldBe PromotionTargetClient.Pushed.Unreachable(PromotionTargetClient.Pushed.CONNECT_FAILED)
        withClue("the server counted no request") { requests.get() shouldBe 0 }
        client.close()
    }

    @Test
    fun `B11b - closed while a reader waits on a body with its task armed - the task still fires at the instant`() {
        handle = { halfThenStall(it, inventoryEnvelope(WS)) }
        val inventoryClient = client()
        val inventory = callers.submit(Callable { timed { runCatching { inventoryClient.inventory(WS) } } })
        awaitArmed(inventoryClient, halfFlushed)
        inventoryClient.close()
        val (inventoryResult, inventoryElapsed) = inventory.get(STALL_MAX_MS * 2, TimeUnit.MILLISECONDS)
        val inventoryStillStalled = stalling.get()

        println("event=1167.B11b exchange=inventory elapsed_ms=$inventoryElapsed")
        (inventoryResult.exceptionOrNull() as ApiException).shouldBeRefused(ANSWER_DEADLINE, status = 200)
        inventoryElapsed shouldBeGreaterThanOrEqual 350
        inventoryElapsed shouldBeLessThan 2_000
        withClue("the handler was still stalled when the call returned") { inventoryStillStalled shouldBe true }

        val pushHalf = CountDownLatch(1)
        handle = { halfThenStall(it, pushAnswer(), pushHalf) }
        val pushClient = client()
        val push = callers.submit(Callable { timed { pushClient.push(step()) } })
        awaitArmed(pushClient, pushHalf)
        pushClient.close()
        val (pushed, pushElapsed) = push.get(STALL_MAX_MS * 2, TimeUnit.MILLISECONDS)
        val pushStillStalled = stalling.get()

        println("event=1167.B11b exchange=push elapsed_ms=$pushElapsed")
        pushed shouldBe PromotionTargetClient.Pushed.Unknown(PromotionTargetClient.Pushed.NO_ANSWER)
        pushElapsed shouldBeGreaterThanOrEqual 350
        pushElapsed shouldBeLessThan 2_000
        withClue("the handler was still stalled when the push returned") { pushStillStalled shouldBe true }
    }

    @Test
    fun `B11c - closed between the send and the headers - the schedule is rejected and the body is never read`() {
        // requestTimeout 2 s, not 400 ms: the test holds the headers, and a slow box must not turn this row into a
        // wait that ends BEFORE the headers (the JDK's own request wait), which is another row's outcome.
        val inventory = closedBeforeHeaders(inventoryEnvelope(WS)) { client -> runCatching { client.inventory(WS) } }
        println("event=1167.B11c exchange=inventory elapsed_ms_from_latch=${inventory.second}")
        (inventory.first.exceptionOrNull() as ApiException).shouldBeRefused(CLIENT_CLOSED, status = 200)
        inventory.second shouldBeLessThan 2_000
        requests.get() shouldBe 1

        val push = closedBeforeHeaders(pushAnswer()) { client -> client.push(step()) }
        println("event=1167.B11c exchange=push elapsed_ms_from_latch=${push.second}")
        push.first shouldBe PromotionTargetClient.Pushed.Unknown(PromotionTargetClient.Pushed.NO_ANSWER)
        push.second shouldBeLessThan 2_000
        requests.get() shouldBe 2
    }

    @Test
    fun `B12 - twenty ordinary reads leave no deadline task armed`() {
        val client = client()

        repeat(20) { client.inventory(WS).workspace shouldBe WS }

        client.armedDeadlines shouldBe 0
    }

    // ---- B13 to B17: readBounded alone ----

    @Test
    fun `B13 - readBounded takes ceiling plus one bytes from the stream and no more`() {
        val stream = CountingStream(total = 65_536)

        val read = readBounded(stream, 5_003, Long.MAX_VALUE / 2, System::nanoTime)

        read shouldBe BoundedRead.TooLarge
        stream.handedOut shouldBe 5_004
    }

    @Test
    fun `B14 - the body gets what the headers LEFT of the budget, not a fresh request wait`() {
        val offset = AtomicLong()
        handle = { exchange ->
            offset.addAndGet(TimeUnit.MILLISECONDS.toNanos(1_700))
            halfThenStall(exchange, inventoryEnvelope(WS))
        }
        val client = client(requestTimeout = Duration.ofSeconds(2), nowNanos = { System.nanoTime() + offset.get() })

        val (refusal, elapsed) = timed { shouldThrow<ApiException> { client.inventory(WS) } }

        println("event=1167.B14 elapsed_ms=$elapsed")
        refusal.shouldBeRefused(ANSWER_DEADLINE, status = 200)
        elapsed shouldBeGreaterThanOrEqual 250
        elapsed shouldBeLessThan 1_200
    }

    @Test
    fun `B15 - the check before every read ends a stream that never ends and never blocks, with no timer`() {
        val stream = EndlessStream(bytesPerRead = 16)
        val deadline = 1_000L

        val read = readBounded(stream, ONE_MIB, deadline) { if (stream.reads >= 10) deadline else 0L }

        read shouldBe BoundedRead.Deadline
        stream.reads shouldBe 10
    }

    @Test
    fun `B16 - an end of the body that arrives after the instant is the deadline - the bytes are not returned`() {
        val stream = LateEndStream(ByteArray(200) { 'x'.code.toByte() })
        val deadline = 1_000L

        val read = readBounded(stream, ONE_MIB, deadline) { if (stream.ended) deadline else 0L }

        read shouldBe BoundedRead.Deadline
    }

    @Test
    fun `B17 - B16's control - the same stream with a clock that does not move returns the 200 bytes`() {
        val stream = LateEndStream(ByteArray(200) { 'x'.code.toByte() })

        val read = readBounded(stream, ONE_MIB, 1_000L) { 0L }

        read.shouldBeInstanceOf<BoundedRead.Bytes>().bytes.size shouldBe 200
    }

    // ---- B18, B19: an interrupt stays an interrupt ----

    @Test
    fun `B18 - a caller interrupted while it waits for the body - InterruptedException, no status, the flag set`() {
        val inventory = interrupted(inventoryEnvelope(WS)) { client -> runCatching { client.inventory(WS) } }
        val lake = interrupted(LAKE_ANSWER) { client -> runCatching { client.lakeTableStates(WS, emptyList()) } }
        val push = interrupted(pushAnswer()) { client -> client.push(step()) }

        listOf("inventory" to inventory, "lake" to lake).forEach { (name, outcome) ->
            withClue(name) {
                val refusal = outcome.result.exceptionOrNull() as ApiException
                refusal.code shouldBe UNREACHABLE
                refusal.details shouldBe mapOf("target" to baseUrl, "reason" to "InterruptedException")
                outcome.flagSet shouldBe true
                outcome.msAfterInterrupt shouldBeLessThan 1_000
            }
        }
        push.result shouldBe PromotionTargetClient.Pushed.Unknown(PromotionTargetClient.Pushed.NO_ANSWER)
        push.flagSet shouldBe true
        push.msAfterInterrupt shouldBeLessThan 1_000
        println(
            "event=1167.B18 inventory_ms=${inventory.msAfterInterrupt} lake_ms=${lake.msAfterInterrupt} " +
                "push_ms=${push.msAfterInterrupt}",
        )
    }

    @Test
    fun `B19 - a peer that closes before the declared length - the failure's class, no status, the flag clear`() {
        handle = { exchange ->
            exchange.sendResponseHeaders(200, 1_000)
            exchange.responseBody.write(ByteArray(10) { ' '.code.toByte() })
            exchange.responseBody.flush()
            // closing an exchange short of its declared length closes the connection
        }

        val refusal = shouldThrow<ApiException> { client().inventory(WS) }
        val inventoryFlag = Thread.interrupted()
        val pushed = client().push(step())
        val pushFlag = Thread.interrupted()

        refusal.code shouldBe UNREACHABLE
        refusal.details.keys shouldBe setOf("target", "reason")
        val reason = refusal.details["reason"] as String
        println("event=1167.B19 reason=$reason")
        listOf("InterruptedException", ANSWER_DEADLINE, ANSWER_TOO_LARGE, CLIENT_CLOSED, WORKSPACE_MISMATCH) shouldNotContain reason
        inventoryFlag shouldBe false
        pushed shouldBe PromotionTargetClient.Pushed.Unknown(PromotionTargetClient.Pushed.NO_ANSWER)
        pushFlag shouldBe false
    }

    // ---- W1 to W4: the workspace asked ----

    @Test
    fun `W1 - an inventory answered for another workspace is workspace_mismatch, and that name travels nowhere`() {
        handle = { ok(it, inventoryEnvelope(FOREIGN)) }

        val refusal = shouldThrow<ApiException> { client().inventory(WS) }

        refusal.shouldBeRefused(WORKSPACE_MISMATCH, status = 200)
        refusal.details.values
            .map { it.toString() }
            .forEach { it shouldNotContain FOREIGN }
        refusal.message.orEmpty() shouldNotContain FOREIGN
        logged.list.forEach { it.formattedMessage shouldNotContain FOREIGN }
        registry.meters.flatMap { it.id.tags }.forEach { it.value shouldNotContain FOREIGN }
        logged.list
            .single { it.formattedMessage.contains("event=pipeline.promotion.answer_refused") }
            .formattedMessage
            .contains("reason=workspace_mismatch status=200") shouldBe true
    }

    @Test
    fun `W2 - the same through cachedInventory - Unreachable workspace_mismatch, one WARN`() {
        handle = { ok(it, inventoryEnvelope(FOREIGN)) }

        val cached = client(ttlSeconds = 60).cachedInventory(WS)

        cached shouldBe PromotionTargetClient.CachedInventory.Unreachable(WORKSPACE_MISMATCH, UNREACHABLE)
        lensWarnings() shouldBe 1
        withClue("the cached read's line is its WARN, never the fresh read's INFO") {
            logged.list.count { it.formattedMessage.contains("answer_refused") } shouldBe 0
        }
    }

    @Test
    fun `W3 - the comparison is exact - Acme is not acme`() {
        handle = { ok(it, inventoryEnvelope("Acme")) }

        shouldThrow<ApiException> { client().inventory(WS) }.shouldBeRefused(WORKSPACE_MISMATCH, status = 200)
    }

    @Test
    fun `W4 - the asked name is trimmed as the target trims it, and the plain case passes`() {
        handle = { ok(it, inventoryEnvelope(WS)) }
        val client = client()

        client.inventory(" $WS ").workspace shouldBe WS
        client.inventory(WS).workspace shouldBe WS
    }

    // ---- harness ----

    private fun client(
        requestTimeout: Duration = Duration.ofMillis(REQUEST_TIMEOUT_MS),
        ttlSeconds: Long = 0,
        nowNanos: () -> Long = System::nanoTime,
    ) = PromotionTargetClient(
        PromotionProperties(
            target = PromotionProperties.Target(baseUrl = baseUrl, serverKey = "sender-side-secret"),
            inventoryCacheTtlSeconds = ttlSeconds,
        ),
        meterRegistry = registry,
        nowNanos = nowNanos,
        requestTimeout = requestTimeout,
        maxResponseBytes = CEILING,
    ).also { clients += it }

    private fun ApiException.shouldBeRefused(
        reason: String,
        status: Int,
    ) {
        code shouldBe UNREACHABLE
        details shouldBe mapOf("target" to baseUrl, "target_status" to status, "reason" to reason)
    }

    private fun lensWarnings(): Int =
        logged.list.count { it.level == Level.WARN && it.formattedMessage.contains("event=pipeline.promotion.lens_unavailable") }

    /** Headers at once (DECLARED), the first half of [body] flushed, then a stall of [STALL_MAX_MS] at most, then the rest. */
    private fun halfThenStall(
        exchange: HttpExchange,
        body: String,
        flushed: CountDownLatch = halfFlushed,
    ) {
        val bytes = body.toByteArray()
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.write(bytes, 0, bytes.size / 2)
        exchange.responseBody.flush()
        stalling.set(true)
        flushed.countDown()
        try {
            stallRelease.await(STALL_MAX_MS, TimeUnit.MILLISECONDS)
        } finally {
            stalling.set(false)
        }
        exchange.responseBody.write(bytes, bytes.size / 2, bytes.size - bytes.size / 2)
    }

    private fun ok(
        exchange: HttpExchange,
        body: String,
    ) {
        val bytes = body.toByteArray()
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.write(bytes)
    }

    private fun undeclared(
        exchange: HttpExchange,
        status: Int,
        body: String,
    ) {
        exchange.sendResponseHeaders(status, 0)
        exchange.responseBody.write(body.toByteArray())
    }

    private fun late(
        exchange: HttpExchange,
        body: String,
    ) {
        stallRelease.await(LATE_MS, TimeUnit.MILLISECONDS)
        ok(exchange, body)
    }

    /** Waits — 2 s at most, longer fails the row — until [flushed] and the client's ONE armed task. */
    private fun awaitArmed(
        client: PromotionTargetClient,
        flushed: CountDownLatch,
    ) {
        val until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ARMED_WAIT_MS)
        withClue("the handler flushed the half") { flushed.await(ARMED_WAIT_MS, TimeUnit.MILLISECONDS) shouldBe true }
        while (client.armedDeadlines != 1 && System.nanoTime() < until) Thread.onSpinWait()
        withClue("one deadline task armed") { client.armedDeadlines shouldBe 1 }
    }

    /** B11c: the handler holds its headers on a latch; the client is closed once the handler has the request. */
    private fun <T> closedBeforeHeaders(
        body: String,
        call: (PromotionTargetClient) -> T,
    ): Pair<T, Long> {
        val arrived = CountDownLatch(1)
        val headersGate = CountDownLatch(1)
        val flushed = CountDownLatch(1)
        handle = { exchange ->
            arrived.countDown()
            headersGate.await(STALL_MAX_MS, TimeUnit.MILLISECONDS)
            halfThenStall(exchange, body, flushed)
        }
        val client = client(requestTimeout = Duration.ofSeconds(2))
        val future = callers.submit(Callable { call(client) })
        withClue("the handler has the request") { arrived.await(ARMED_WAIT_MS, TimeUnit.MILLISECONDS) shouldBe true }
        client.close()
        val opened = System.nanoTime()
        headersGate.countDown()
        val result = future.get(STALL_MAX_MS * 2, TimeUnit.MILLISECONDS)
        return result to TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - opened)
    }

    private class Interrupted<T>(
        val result: T,
        val flagSet: Boolean,
        val msAfterInterrupt: Long,
    )

    /** B18: the call runs on a thread the test owns, interrupted once the half is flushed and ONE task is armed. */
    private fun <T> interrupted(
        body: String,
        call: (PromotionTargetClient) -> T,
    ): Interrupted<T> {
        val flushed = CountDownLatch(1)
        handle = { halfThenStall(it, body, flushed) }
        val client = client(requestTimeout = Duration.ofSeconds(2))
        var outcome: T? = null
        var flag = false
        var returned = 0L
        val caller =
            Thread {
                outcome = call(client)
                returned = System.nanoTime()
                flag = Thread.currentThread().isInterrupted
            }
        caller.start()
        awaitArmed(client, flushed)
        val interruptedAt = System.nanoTime()
        caller.interrupt()
        caller.join(STALL_MAX_MS * 2)
        caller.isAlive shouldBe false
        return Interrupted(checkNotNull(outcome), flag, TimeUnit.NANOSECONDS.toMillis(returned - interruptedAt))
    }

    private fun <T> timed(call: () -> T): Pair<T, Long> {
        val started = System.nanoTime()
        val result = call()
        return result to TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
    }

    /** A valid envelope v1 inventory envelope for [workspace]: the product's type through the product's mapper. */
    private fun inventoryEnvelope(workspace: String): String =
        MAPPER.writeValueAsString(
            mapOf(
                "schema_version" to 1,
                "correlation_id" to "c",
                "data" to
                    PromotionWire.Inventory(
                        envelopeVersion = PromotionWire.ENVELOPE_VERSION,
                        deployment = "uat",
                        authoringEnabled = false,
                        workspace = workspace,
                        lakeTableStates = true,
                        families =
                            linkedMapOf(
                                "template" to PromotionWire.FamilyInventory(),
                                "parameter_set" to PromotionWire.FamilyInventory(),
                                "pipeline" to PromotionWire.FamilyInventory(),
                                "visualization" to PromotionWire.FamilyInventory(),
                                "dashboard" to PromotionWire.FamilyInventory(),
                                "api_endpoint" to PromotionWire.FamilyInventory(),
                            ),
                    ),
            ),
        )

    /** [body] followed by spaces up to [size] bytes (a JSON answer stays valid). */
    private fun padded(
        body: String,
        size: Int,
    ): String {
        val length = body.toByteArray().size
        check(length <= size) { "the document is already $length bytes" }
        return body + " ".repeat(size - length)
    }

    private val sampleStep: PromotionWire.PushStep by lazy {
        val entry =
            PromotionWire.StepEntry(
                identity = listOf(PIPELINE_ID),
                version = 1,
                bodyHash = HASH,
                payload =
                    JsonNodeFactory.instance
                        .objectNode()
                        .put("id", PIPELINE_ID)
                        .put("version", 1),
                pins = emptyList(),
            )
        val draft =
            PromotionWire.PushStep(
                envelopeVersion = PromotionWire.ENVELOPE_VERSION,
                workspace = WS,
                sourceEnv = "dev",
                operationId = OP_ID,
                stepId = 1,
                planSha256 = HASH,
                family = "pipeline",
                formatVersion = 1,
                entries = listOf(entry),
                lakeReferences = emptyList(),
                stageRequired = false,
                payloadSha256 = HASH,
            )
        val withPlan = draft.copy(planSha256 = PromotionWireParser.planSha256(listOf(draft)))
        withPlan.copy(payloadSha256 = PromotionWireParser.payloadSha256(withPlan))
    }

    private fun step() = sampleStep

    /** The valid envelope v1 receipt for [sampleStep]. */
    private fun pushAnswer(): String =
        MAPPER.writeValueAsString(
            mapOf(
                "schema_version" to 1,
                "correlation_id" to "c",
                "data" to
                    PromotionWire.StepReceipt(
                        envelopeVersion = PromotionWire.ENVELOPE_VERSION,
                        operationId = sampleStep.operationId,
                        stepId = sampleStep.stepId,
                        planSha256 = sampleStep.planSha256,
                        payloadSha256 = sampleStep.payloadSha256,
                        workspace = WS,
                        family = "pipeline",
                        formatVersion = 1,
                        objects =
                            listOf(
                                PromotionWire.ReceiptObject(
                                    identity = listOf(PIPELINE_ID),
                                    objectCreated = true,
                                    outcomes =
                                        listOf(
                                            PromotionWire.ReceiptOutcome(
                                                version = 1,
                                                bodyHash = HASH,
                                                result = PromotionWire.RESULT_ADDED,
                                                visibility = PromotionWire.VISIBILITY_ELIGIBLE,
                                            ),
                                        ),
                                ),
                            ),
                        counts = PromotionWire.ReceiptCounts(1, 1, 0, 0),
                        lakeWarnings = PromotionWire.LakeWarnings(compared = true),
                    ),
            ),
        )

    /** A stream of [total] bytes that hands out as many as each read asks for, counting them. */
    private class CountingStream(
        private val total: Int,
    ) : InputStream() {
        var handedOut = 0

        override fun read(): Int = if (handedOut < total) 'x'.code.also { handedOut++ } else -1

        override fun read(
            b: ByteArray,
            off: Int,
            len: Int,
        ): Int {
            if (handedOut >= total) return -1
            val n = minOf(len, total - handedOut)
            b.fill('x'.code.toByte(), off, off + n)
            handedOut += n
            return n
        }
    }

    /** A stream that never ends and never blocks: [bytesPerRead] bytes per read, counting the reads. */
    private class EndlessStream(
        private val bytesPerRead: Int,
    ) : InputStream() {
        var reads = 0

        override fun read(): Int = 'x'.code.also { reads++ }

        override fun read(
            b: ByteArray,
            off: Int,
            len: Int,
        ): Int {
            reads++
            val n = minOf(len, bytesPerRead)
            b.fill('x'.code.toByte(), off, off + n)
            return n
        }
    }

    /** [bytes], then the end; [ended] turns true on the read that returns the end. */
    private class LateEndStream(
        bytes: ByteArray,
    ) : InputStream() {
        private val inner = bytes.inputStream()
        var ended = false

        override fun read(): Int = inner.read().also { if (it < 0) ended = true }

        override fun read(
            b: ByteArray,
            off: Int,
            len: Int,
        ): Int = inner.read(b, off, len).also { if (it < 0) ended = true }
    }

    private companion object {
        const val WS = "acme"
        const val FOREIGN = "other"
        const val OP_ID = "00000000-0000-4000-8000-000000001167"
        val HASH = "a".repeat(64)
        const val CEILING = 4_096
        const val ONE_MIB = 1_048_576
        const val REQUEST_TIMEOUT_MS = 400L
        const val WARM_UP_MS = 5_000L
        const val STALL_MAX_MS = 5_000L
        const val ARMED_WAIT_MS = 2_000L
        const val DRIBBLE_MS = 50L
        const val LATE_MS = 100L
        const val WRITE_CHUNK = 8_192
        const val INVENTORY_PATH = "/api/v1/promotion/inventory"
        const val PUSH_PATH = "/api/v1/promotion/push"
        const val LAKE_PATH = "/api/v1/promotion/lake-table-states"
        const val LAKE_ANSWER = """{"schema_version":1,"correlation_id":"c","data":{"rows":[]}}"""
        const val PIPELINE_ID = "6f1c1c1e-0000-4000-8000-000000001167"
        val UNREACHABLE = PipelineErrorCodes.Versioning.PROMOTION_TARGET_UNREACHABLE
        val WORKSPACE_MISMATCH = PromotionTargetClient.WORKSPACE_MISMATCH
        val ANSWER_TOO_LARGE = PromotionTargetClient.ANSWER_TOO_LARGE
        val ANSWER_DEADLINE = PromotionTargetClient.ANSWER_DEADLINE
        val CLIENT_CLOSED = PromotionTargetClient.CLIENT_CLOSED
        val MAPPER = PipelineJson.objectMapper()

        /** True once [warmUp] has run in this JVM. */
        val warmed = AtomicBoolean(false)
    }
}
