package com.example.dashboardrelay

import com.example.dashboardrelay.RelayUnderTest.Companion.abort
import com.example.dashboardrelay.RelayUnderTest.Companion.visualizations
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** R14, R16 to R19, R23: the stream, as it moves. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class StreamTest {
    private val standIn = StandIn()
    private val relay = RelayUnderTest("http://127.0.0.1:${standIn.port}", mapOf("relay.max-streams" to "2"))
    /** Holds the stand-in's open streams until the test ends; a new one for every test. */
    @Volatile
    private var gate = CountDownLatch(1)

    @AfterEach
    fun reset() {
        gate.countDown()
        gate = CountDownLatch(1)
        standIn.behavior = { _, x -> x.respond(200, StandIn.JSON, "{\"ok\":true}") }
        standIn.drain(0)
    }

    @AfterAll
    fun stop() {
        relay.close()
        standIn.close()
    }

    @Test
    fun `R14 the headers come when the upstream's headers come, and each piece when it comes`() {
        val next = java.util.concurrent.SynchronousQueue<String>()
        standIn.behavior = { _, x ->
            x.startChunked(200, StandIn.EVENT_STREAM)
            while (true) {
                val piece = next.poll(5, TimeUnit.SECONDS) ?: break
                if (piece == "END") break
                x.chunk(piece)
            }
            x.end()
        }
        Browser(relay.port, timeoutMs = 2_000).use { browser ->
            browser.send("POST", visualizations(), Browser.SIGNED_IN, "{}".toByteArray())
            // No body byte has been sent yet: the head arrives alone.
            assertThat(browser.head().first).isEqualTo(200)
            for (frame in listOf("data: 1\n\n", ": comment\n\n", "data: 3\n\n")) {
                next.put(frame)
                assertThat(browser.nextChunk()?.toString(Charsets.UTF_8)).isEqualTo(frame)
            }
            next.put("END")
            assertThat(browser.nextChunk()).isNull()
        }
    }

    @Test
    fun `R16 when the browser leaves, the upstream connection is closed within one second`() {
        val closedAfter = CompletableFuture<Long?>()
        standIn.behavior = { _, x ->
            x.startChunked(200, StandIn.EVENT_STREAM)
            x.chunk(": heartbeat\n\n")
            closedAfter.complete(x.awaitClosedByRelay(5_000))
        }
        val left = AtomicLong()
        Browser(relay.port).use { browser ->
            browser.send("POST", visualizations(), Browser.SIGNED_IN, "{}".toByteArray())
            browser.head()
            browser.nextChunk()
            left.set(System.nanoTime())
        }
        val total = closedAfter.get(10, TimeUnit.SECONDS)
        assertThat(total).isNotNull()
        assertThat((System.nanoTime() - left.get()) / 1_000_000).isLessThan(1_000)
    }

    @Test
    fun `R17 an upstream that ends normally ends the answer normally`() {
        standIn.behavior = { _, x ->
            x.startChunked(200, StandIn.EVENT_STREAM)
            x.chunk("data: 1\n\n")
            x.end()
        }
        val answer = Browser.post(relay.port, visualizations())
        assertThat(answer.ended).isTrue()
        assertThat(answer.text).isEqualTo("data: 1\n\n")
    }

    @Test
    fun `R17 an upstream that breaks after the headers cuts the browser's connection and writes nothing more`() {
        standIn.behavior = { _, x ->
            x.startChunked(200, StandIn.EVENT_STREAM)
            x.chunk("data: 1\n\n")
            Thread.sleep(100)
            x.breakOff()
        }
        val answer = Browser.post(relay.port, visualizations())
        assertThat(answer.status).isEqualTo(200)
        assertThat(answer.ended).isFalse()
        assertThat(answer.text).isEqualTo("data: 1\n\n")
    }

    @Test
    fun `R10 R17 a stream silent past the silence limit is cut, and its upstream closed`() {
        val closedAfter = CompletableFuture<Long?>()
        standIn.behavior = { _, x ->
            x.startChunked(200, StandIn.EVENT_STREAM)
            x.chunk("data: 1\n\n")
            closedAfter.complete(x.awaitClosedByRelay(5_000))
        }
        val start = System.nanoTime()
        val answer = Browser.post(relay.port, visualizations())
        val ms = (System.nanoTime() - start) / 1_000_000
        assertThat(answer.ended).isFalse()
        assertThat(ms).isBetween(900L, 3_000L)
        assertThat(closedAfter.get(10, TimeUnit.SECONDS)).isNotNull()
    }

    @Test
    fun `R10 a stream with no limit on its whole answer, pieces inside the silence limit keep it open`() {
        standIn.behavior = { _, x ->
            x.startChunked(200, StandIn.EVENT_STREAM)
            repeat(6) {
                x.chunk(": heartbeat\n\n")
                Thread.sleep(500)
            }
            x.end()
        }
        val answer = Browser.post(relay.port, visualizations())
        assertThat(answer.ended).isTrue()
        assertThat(answer.text).isEqualTo(": heartbeat\n\n".repeat(6))
    }

    @Test
    fun `R18 a browser that does not read stops the relay reading the upstream`() {
        val sent = AtomicLong()
        val piece = ByteArray(64 * 1024) { 'x'.code.toByte() }
        standIn.behavior = { _, x ->
            x.startChunked(200, StandIn.EVENT_STREAM)
            runCatching {
                while (sent.get() < 64L * 1024 * 1024) {
                    x.chunk(piece)
                    sent.addAndGet(piece.size.toLong())
                }
            }
        }
        Browser(relay.port, timeoutMs = 5_000).use { browser ->
            browser.send("POST", visualizations(), Browser.SIGNED_IN, "{}".toByteArray())
            browser.head()
            Thread.sleep(500)
            val held = sent.get()
            Thread.sleep(500)
            // Bounded: what the sockets' buffers hold, far below the 64 MiB the upstream would send.
            assertThat(sent.get()).isEqualTo(held).isLessThan(16L * 1024 * 1024)
            // And it moves again when the browser reads: what the sockets held drains, then the upstream is read again.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (sent.get() <= held && System.nanoTime() < deadline) browser.nextChunk()
            assertThat(sent.get()).isGreaterThan(held)
        }
    }

    /** The moments row f reads: when the writer last paused or progressed, and when and with what the release came. */
    private class ReleaseTap : RelayTaps, RelayTap {
        @Volatile var lastStallStart = 0L

        @Volatile var releasedAt = 0L
        val released = CompletableFuture<Long>()

        override fun open(answer: TappedAnswer): RelayTap = this

        override fun writerPaused(retained: Long) {
            lastStallStart = System.nanoTime()
        }

        override fun writerProgress(retained: Long) {
            lastStallStart = System.nanoTime()
        }

        override fun released(retained: Long) {
            releasedAt = System.nanoTime()
            released.complete(retained)
        }
    }

    @Test
    fun `R18 C3 row f, a browser that stops reading is cut and the real channel's close settles the writes, released 0`() {
        val piece = ByteArray(64 * 1024) { 'z'.code.toByte() }
        val silenceMs = 500L
        val taps = ReleaseTap()
        StandIn().use { upstream ->
            upstream.behavior = { _, x ->
                x.startChunked(200, StandIn.EVENT_STREAM)
                runCatching { repeat(1024) { x.chunk(piece) } }
            }
            RelayUnderTest("http://127.0.0.1:${upstream.port}", mapOf("relay.silence-ms" to "$silenceMs"), taps).use { relay ->
                LogRecorder().use { log ->
                    Browser(relay.port, timeoutMs = 20_000).use { browser ->
                        browser.send("POST", visualizations(), Browser.SIGNED_IN, "{}".toByteArray())
                        assertThat(browser.head().first).isEqualTo(200)
                        // The browser reads nothing more: the relay's writes stop completing, and the stall cuts it.
                        val retained = taps.released.get(20, TimeUnit.SECONDS)
                        val cutAt = taps.lastStallStart + TimeUnit.MILLISECONDS.toNanos(silenceMs)
                        val afterCutMs = (taps.releasedAt - cutAt) / 1_000_000
                        assertThat(retained).describedAs("what the relay held at its release").isZero()
                        assertThat(afterCutMs).describedAs("from the cut to the release, ms").isLessThan(RelayRequest.SETTLE_MS)
                        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                        while (log.lines().isEmpty() && System.nanoTime() < deadline) Thread.onSpinWait()
                        assertThat(log.lines()).hasSize(1)
                        println("R18 C3 row f: released $retained bytes, $afterCutMs ms after the cut (silence $silenceMs ms)")
                    }
                }
            }
        }
    }

    @Test
    fun `R18 a stream on a reused upstream connection arrives whole, its first read included`() {
        StandIn(keepAlive = true).use { kept ->
            val piece = ByteArray(16 * 1024) { 'y'.code.toByte() }
            kept.behavior = { _, x ->
                x.startChunked(200, StandIn.EVENT_STREAM)
                repeat(PIECES) { x.chunk(piece) }
                x.end()
            }
            RelayUnderTest("http://127.0.0.1:${kept.port}").use { reusing ->
                repeat(ROUNDS) { round ->
                    Browser(reusing.port).use { browser ->
                        browser.send("POST", visualizations(), Browser.SIGNED_IN, "{}".toByteArray())
                        assertThat(browser.head().first).isEqualTo(200)
                        var bytes = 0L
                        while (true) {
                            bytes += (browser.nextChunk() ?: break).size
                        }
                        assertThat(bytes).describedAs("round $round").isEqualTo(PIECES.toLong() * piece.size)
                    }
                }
            }
            // The rounds shared connections: the pool reused them, which is the case under test.
            assertThat(kept.connections).isLessThan(ROUNDS)
        }
    }

    @Test
    fun `R19 beyond the stream limit the relay answers 503 with Retry-After, and the place returns when a stream ends`() {
        standIn.behavior = { _, x ->
            x.startChunked(200, StandIn.EVENT_STREAM)
            x.chunk(": open\n\n")
            gate.await(10, TimeUnit.SECONDS)
            x.end()
        }
        val open = (1..2).map { Browser(relay.port).send("POST", visualizations(), Browser.SIGNED_IN, "{}".toByteArray()) }
        open.forEach { assertThat(it.head().first).isEqualTo(200) }
        val refused = Browser.post(relay.port, visualizations())
        assertThat(refused.status).isEqualTo(503)
        assertThat(refused.code).isEqualTo("proxy.busy")
        assertThat(refused.header("retry-after")).isEqualTo("1")
        open.first().close()
        Thread.sleep(300)
        standIn.behavior = { _, x -> x.respond(200, StandIn.EVENT_STREAM, ": done\n\n") }
        assertThat(Browser.post(relay.port, visualizations()).status).isEqualTo(200)
        open.last().close()
    }

    @Test
    fun `R19 two streams arriving together at the last place get one place and one 503`() {
        val places = StreamPlaces(1)
        val start = CountDownLatch(1)
        val results = (1..2).map { CompletableFuture.supplyAsync { start.await(); places.take() } }
        start.countDown()
        assertThat(results.map { it.get() }).containsExactlyInAnyOrder(true, false)
        places.giveBack()
        assertThat(places.inUse()).isZero()
    }

    @Test
    fun `R23 the abort route is answered while a stream of the same person is open`() {
        standIn.behavior = { seen, x ->
            if (seen.path.endsWith("/abort")) {
                x.respond(200, StandIn.JSON, "{\"aborted\":true}")
            } else {
                x.startChunked(200, StandIn.EVENT_STREAM)
                x.chunk(": open\n\n")
                gate.await(10, TimeUnit.SECONDS)
                x.end()
            }
        }
        Browser(relay.port).use { stream ->
            stream.send("POST", visualizations(), Browser.SIGNED_IN, "{}".toByteArray())
            assertThat(stream.head().first).isEqualTo(200)
            val answer = Browser.post(relay.port, abort())
            assertThat(answer.status).isEqualTo(200)
            assertThat(answer.text).isEqualTo("{\"aborted\":true}")
        }
    }

    @Test
    fun `R17 the cut is a cut, not an error body in the stream`() {
        standIn.behavior = { _, x ->
            x.startChunked(200, StandIn.EVENT_STREAM)
            x.breakOff()
        }
        Browser(relay.port).use { browser ->
            browser.send("POST", visualizations(), Browser.SIGNED_IN, "{}".toByteArray())
            assertThat(browser.head().first).isEqualTo(200)
            assertThatThrownBy { browser.nextChunk() }.isInstanceOf(Browser.Cut::class.java)
        }
    }

    private companion object {
        const val PIECES = 64
        const val ROUNDS = 6
    }
}
