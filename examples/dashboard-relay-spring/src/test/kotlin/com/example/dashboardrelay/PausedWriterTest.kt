package com.example.dashboardrelay

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.core.io.buffer.DataBufferUtils
import org.springframework.core.io.buffer.DefaultDataBufferFactory
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.mock.http.server.reactive.MockServerHttpResponse

/**
 * R18, R10 and S5 on the stream's write path, with the writes, the channel's writability and the clocks in the test's
 * hands: a stand-in browser channel whose writes complete when the test says, a stand-in upstream body fed piece by
 * piece, and virtual time, so no case waits a real silence limit. Each case is named with its rule
 * (docs/dashboard-relay.md "The paused writer"; the design record's "Backpressure").
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PausedWriterTest {
    private val requests = LoggerFactory.getLogger(RequestLog.LOGGER) as Logger
    private val lines = ListAppender<ILoggingEvent>().apply { start() }.also { requests.addAppender(it) }

    @AfterEach
    fun detach() {
        requests.detachAppender(lines)
    }

    /** The upstream body: [reads] counts each read the relay asks for; the test feeds pieces, or null for the end. */
    private class Source : PieceSource {
        val fed = Channel<DataBuffer?>(Channel.UNLIMITED)
        var reads = 0
        var closed = false

        override suspend fun next(): DataBuffer? {
            reads++
            return fed.receive()
        }

        override fun close() {
            closed = true
        }
    }

    /**
     * The browser's channel. Writability is the test's ([writable]) or, with [highWater], Netty's rule: not writable
     * while the bytes not yet taken reach the mark. A cut fails the pending writes, as closing a Netty channel does.
     */
    private class Wire(
        private val highWater: Long? = null,
    ) : BrowserWire {
        val writes = mutableListOf<Pair<Long, CompletableDeferred<Boolean>>>()
        val gone = CompletableDeferred<Unit>()
        var open = true
        var cuts = 0
        var isWritable = true

        val outstanding: Long get() = writes.filter { !it.second.isCompleted }.sumOf { it.first }

        override val writable: Boolean get() = highWater?.let { outstanding < it } ?: isWritable

        override fun noCompression() {}

        override suspend fun sendHeaders() {}

        override fun write(piece: DataBuffer): Deferred<Boolean> {
            val taken = CompletableDeferred<Boolean>()
            writes += piece.readableByteCount().toLong() to taken
            DataBufferUtils.release(piece)
            if (!open) taken.complete(false)
            return taken
        }

        override suspend fun awaitGone() = gone.await()

        override fun cut() {
            cuts++
            failPending()
        }

        fun take(index: Int) = writes[index].second.complete(true)

        fun failPending() {
            open = false
            writes.forEach { it.second.complete(false) }
        }
    }

    private class Taps : RelayTap {
        val events = mutableListOf<String>()
        var released: Long? = null

        override fun readRequested() {
            events += "read_requested"
        }

        override fun writerPaused(retained: Long) {
            events += "writer_paused"
        }

        override fun writerProgress(retained: Long) {
            events += "writer_progress"
        }

        override fun writerResumed() {
            events += "writer_resumed"
        }

        override fun disconnected() {
            events += "disconnected"
        }

        override fun released(retained: Long) {
            events += "released"
            released = retained
        }
    }

    private inner class Stream(
        val wire: Wire = Wire(),
    ) {
        val source = Source()
        val taps = Taps()
        val response = MockServerHttpResponse()
        val request = RelayRequest(response, LogEntry("fixture"), RequestLog()).also { it.tap = taps }
        var upstreamCalls = 0
        val call =
            RelayCall(
                request,
                CallPlan(HttpMethod.POST, RelayUnderTest.visualizations(), emptyMap(), null, true, false, emptyList(), emptyMap(), emptyMap()),
                SETTINGS,
                object : UpstreamCalls {
                    override suspend fun call(
                        method: HttpMethod,
                        relPath: String,
                        headers: Map<String, String>,
                        body: ByteArray?,
                        hooks: UpstreamHooks,
                    ): UpstreamAnswer {
                        upstreamCalls++
                        return UpstreamAnswer(200, HttpHeaders(), source)
                    }
                },
                wire,
                response,
            )
        lateinit var job: Job

        fun TestScope.start() {
            job = launch { request.run { call.run() } }
            runCurrent()
        }

        fun TestScope.feed(bytes: Int = PIECE) {
            source.fed.trySend(DefaultDataBufferFactory.sharedInstance.wrap(ByteArray(bytes)))
            runCurrent()
        }

        fun TestScope.end() {
            source.fed.trySend(null)
            runCurrent()
        }

        fun TestScope.take(index: Int) {
            wire.take(index)
            runCurrent()
        }

        /** Four writes the channel took into its buffer, then a fifth after which it is not writable: the pause. */
        fun TestScope.pauseWithFivePending() {
            repeat(4) { feed() }
            wire.isWritable = false
            feed()
            assertThat(wire.writes).hasSize(5)
            assertThat(taps.events.last()).isEqualTo("writer_paused")
        }

        val ended: Boolean get() = job.isCompleted
        val logLines: List<String> get() = lines.list.filter { it.loggerName == RequestLog.LOGGER }.map { it.formattedMessage }
    }

    @Test
    fun `R18 case 1, the reads stop during the pause and the silence clock stands still`() =
        runTest {
            val s = Stream()
            with(s) {
                start()
                pauseWithFivePending()
                val readsAtPause = source.reads
                advanceTimeBy(SILENCE - 1_000)
                runCurrent()
                assertThat(source.reads).describedAs("reads between the pause and the resume").isEqualTo(readsAtPause)
                // The silence limit passing while paused cuts nothing: the silence clock stands still, the writer's
                // deadline restarts on each completed write.
                take(0)
                advanceTimeBy(SILENCE - 1_000)
                runCurrent()
                assertThat(source.reads).isEqualTo(readsAtPause)
                (1..4).forEach { take(it) }
                assertThat(source.reads).describedAs("the read after the resume").isEqualTo(readsAtPause + 1)
                assertThat(ended).isFalse()
                end()
                assertThat(ended).isTrue()
                assertThat(taps.released).isZero()
                assertThat(logLines).hasSize(1)
            }
        }

    @Test
    fun `R18 case 2, intermittent progress, one write shortly before each deadline, is never cut`() =
        runTest {
            val s = Stream()
            with(s) {
                start()
                pauseWithFivePending()
                val pausedAt = currentTime
                for (k in 0 until 4) {
                    advanceTimeBy(STEP)
                    runCurrent()
                    assertThat(ended).describedAs("cut %d ms into the pause", currentTime - pausedAt).isFalse()
                    take(k)
                }
                take(4)
                val paused = currentTime - pausedAt
                assertThat(paused).describedAs("the paused time it survived").isGreaterThan(2 * SILENCE)
                assertThat(taps.events.count { it == "writer_progress" }).isEqualTo(4)
                assertThat(taps.events.last()).isEqualTo("read_requested")
                end()
                assertThat(wire.cuts).isZero()
                assertThat(taps.released).isZero()
                assertThat(logLines.single()).contains("\"status\":200", "\"left\":false")
                println("R18 case 2: paused $paused ms in all, silence limit $SILENCE ms")
            }
        }

    @Test
    fun `R18 case 3, a full stall after progress is cut one silence limit after the last completed write`() =
        runTest {
            val s = Stream()
            with(s) {
                start()
                pauseWithFivePending()
                advanceTimeBy(STEP)
                take(0)
                val progressAt = currentTime
                advanceTimeBy(SILENCE - 1)
                runCurrent()
                assertThat(ended).describedAs("cut before one silence limit after the last completed write").isFalse()
                advanceTimeBy(1)
                runCurrent()
                assertThat(currentTime - progressAt).isEqualTo(SILENCE)
                assertThat(ended).isTrue()
                assertThat(wire.cuts).describedAs("R17: a cut, no last chunk").isEqualTo(1)
                assertThat(source.closed).isTrue()
                assertThat(taps.released).describedAs("the cut failed the pending writes first").isZero()
                assertThat(logLines).hasSize(1)
            }
        }

    @Test
    fun `R10 case 4, the resume starts the silence clock again from zero`() =
        runTest {
            val s = Stream()
            with(s) {
                start()
                pauseWithFivePending()
                advanceTimeBy(STEP)
                (0..4).forEach { take(it) }
                val resumedAt = currentTime
                assertThat(taps.events.last()).isEqualTo("read_requested")
                advanceTimeBy(SILENCE - 1)
                runCurrent()
                assertThat(ended).describedAs("an upstream silent for less than the limit after the resume").isFalse()
                advanceTimeBy(1)
                runCurrent()
                assertThat(currentTime - resumedAt).isEqualTo(SILENCE)
                assertThat(ended).isTrue()
                assertThat(wire.cuts).isEqualTo(1)
                assertThat(logLines).hasSize(1)
            }
        }

    @Test
    fun `R16 case 5, a departure while paused closes the upstream and releases after the pending writes are gone`() =
        runTest {
            val s = Stream()
            with(s) {
                start()
                pauseWithFivePending()
                advanceTimeBy(STEP)
                take(0)
                wire.gone.complete(Unit)
                wire.failPending()
                runCurrent()
                assertThat(ended).isTrue()
                assertThat(source.closed).describedAs("the upstream call is closed").isTrue()
                assertThat(taps.events.takeLast(2)).containsExactly("disconnected", "released")
                assertThat(taps.released).describedAs("measured after the channel failed its pending writes").isZero()
                assertThat(logLines.single()).contains("\"left\":true", "\"bytes\":$PIECE")
                assertThat(upstreamCalls).isEqualTo(1)
            }
        }

    @Test
    fun `R18 case 5b, the release reports what is still held when pending writes never settle`() =
        runTest {
            val s = Stream()
            with(s) {
                start()
                pauseWithFivePending()
                take(0)
                wire.gone.complete(Unit)
                runCurrent()
                assertThat(taps.released).describedAs("before the bound, nothing is released").isNull()
                advanceTimeBy(RelayRequest.SETTLE_MS)
                runCurrent()
                assertThat(ended).isTrue()
                assertThat(taps.released).describedAs("the relay's own count of the four writes never taken").isEqualTo(4L * PIECE)
            }
        }

    @Test
    fun `R18 case 6, the drain after the upstream's end, progress keeps it alive and a full stall cuts it`() =
        runTest {
            val alive = Stream()
            with(alive) {
                start()
                repeat(3) { feed() }
                end()
                val endAt = currentTime
                for (k in 0 until 3) {
                    advanceTimeBy(STEP)
                    runCurrent()
                    assertThat(ended).describedAs("cut %d ms into the drain", currentTime - endAt).isFalse()
                    take(k)
                }
                assertThat(ended).isTrue()
                assertThat(wire.cuts).isZero()
                assertThat(taps.released).isZero()
                assertThat(logLines).hasSize(1)
            }
            lines.list.clear()
            val stalled = Stream()
            with(stalled) {
                start()
                repeat(3) { feed() }
                end()
                advanceTimeBy(STEP)
                take(0)
                val progressAt = currentTime
                advanceTimeBy(SILENCE - 1)
                runCurrent()
                assertThat(ended).isFalse()
                advanceTimeBy(1)
                runCurrent()
                assertThat(currentTime - progressAt).isEqualTo(SILENCE)
                assertThat(ended).isTrue()
                assertThat(wire.cuts).isEqualTo(1)
                assertThat(logLines).hasSize(1)
            }
        }

    @Test
    fun `R18 the bound, what one stream holds stays at or under 1 MiB`() =
        runTest {
            // Netty's default high-water mark (64 KiB) as the channel's writability; a slow browser that takes one
            // write every second; 4 MiB of upstream in pieces of the size Reactor Netty's client reads.
            val s = Stream(Wire(highWater = HIGH_WATER))
            with(s) {
                start()
                var fed = 0
                var taken = 0
                var steps = 0
                while (!ended && steps++ < MAX_STEPS) {
                    when {
                        source.reads > fed && fed < TOTAL / PIECE -> feed().also { fed++ }
                        source.reads > fed -> end().also { fed++ }
                        taken < wire.writes.size -> {
                            advanceTimeBy(1_000)
                            take(taken++)
                        }
                    }
                }
                assertThat(ended).isTrue()
                assertThat(wire.writes).hasSize(TOTAL / PIECE)
                assertThat(call.mostHeld).isLessThanOrEqualTo(BOUND)
                assertThat(taps.released).isZero()
                println("R18 bound: the most one stream held was ${call.mostHeld} bytes (bound $BOUND)")
            }
        }

    private companion object {
        const val SILENCE = 60_000L
        const val STEP = 59_000L
        const val PIECE = 16 * 1024
        const val HIGH_WATER = 64L * 1024
        const val TOTAL = 4 * 1024 * 1024
        const val BOUND = 1_048_576L
        const val MAX_STEPS = 10_000
        val SETTINGS =
            RelaySettings(
                dpOrigin = "http://127.0.0.1:1", key = DashboardKey("fixture-key"), signIn = SignIn.HEADER,
                allowedDashboards = null, basePath = "", allowedOrigin = null, clientFiles = false, maxStreams = 1,
                maxBodyBytes = 262_144, connectMs = 5_000, headersMs = 60_000, answerMs = 60_000, silenceMs = SILENCE,
                upstreamCaFile = null,
            )
    }
}
