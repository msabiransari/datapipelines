package com.example.dashboardrelay

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.example.dashboardrelay.RelayUnderTest.Companion.parameters
import com.example.dashboardrelay.RelayUnderTest.Companion.visualizations
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.slf4j.LoggerFactory
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.core.io.buffer.DefaultDataBufferFactory
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.server.reactive.AbstractServerHttpRequest
import org.springframework.mock.http.server.reactive.MockServerHttpResponse
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.WebFilterChain
import reactor.core.Disposable
import reactor.netty.http.server.HttpServerRequest
import reactor.test.publisher.TestPublisher
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * R19 and R24: from the moment a stream place is taken, exactly one owner gives it back and writes the one log line,
 * whatever ends the request and wherever it is. The first rows hold the request's body in the test's hands (a publisher
 * the test subscribes, cancels and fails), through the filter with a stand-in exchange; the last row runs the whole
 * relay against the stand-in upstream. Places are read from [StreamPlaces.inUse], lines from the request logger, and
 * upstream calls from a recording client or the stand-in.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EndingLifecycleTest {
    private val requests = LoggerFactory.getLogger(RequestLog.LOGGER) as Logger
    private val lines = ListAppender<ILoggingEvent>().apply { start() }
    private val upstreamCalls = mutableListOf<String>()
    private val filter =
        RelayFilter(
            RelaySettings(
                dpOrigin = "http://127.0.0.1:1", key = DashboardKey("fixture-key"), signIn = SignIn.HEADER,
                allowedDashboards = null, basePath = "", allowedOrigin = null, clientFiles = false, maxStreams = 1,
                maxBodyBytes = MAX_BODY, connectMs = 5_000, headersMs = 60_000, answerMs = 60_000, silenceMs = 60_000,
                upstreamCaFile = null,
            ),
            object : CallerResolver {
                override suspend fun caller(exchange: ServerWebExchange): String = "fixture-caller"

                override fun endUserIdFor(caller: String): String = caller
            },
            object : DashboardAccess {
                override suspend fun mayOpen(
                    caller: String,
                    dashboardId: String,
                ) = true
            },
            object : UpstreamCalls {
                override suspend fun call(
                    method: HttpMethod,
                    relPath: String,
                    headers: Map<String, String>,
                    body: ByteArray?,
                    hooks: UpstreamHooks,
                ): UpstreamAnswer {
                    upstreamCalls += relPath
                    error("no upstream in this fixture")
                }
            },
            RequestLog(),
            RelayTaps.NONE,
        )
    private val chain = mock(WebFilterChain::class.java)

    /** Spring's start resets logback, which detaches and stops every appender: the recorder is started and attached again. */
    private fun attach() {
        if (!lines.isStarted) lines.start()
        if (!requests.isAttached(lines)) requests.addAppender(lines)
    }

    @BeforeEach
    fun clear() {
        attach()
        synchronized(lines) { lines.list.clear() }
        upstreamCalls.clear()
    }

    @AfterAll
    fun detach() {
        requests.detachAppender(lines)
    }

    private class Held(
        val body: TestPublisher<DataBuffer>,
        val exchange: ServerWebExchange,
        val running: Disposable,
    ) {
        val status: Int? get() = exchange.response.statusCode?.value()
    }

    private fun send(target: String): Held {
        val body = TestPublisher.createCold<DataBuffer>()
        val native = mock(HttpServerRequest::class.java)
        `when`(native.uri()).thenReturn(target)
        val request = mock(AbstractServerHttpRequest::class.java)
        `when`(request.getNativeRequest<HttpServerRequest>()).thenReturn(native)
        `when`(request.method).thenReturn(HttpMethod.POST)
        `when`(request.headers).thenReturn(HttpHeaders())
        `when`(request.body).thenReturn(body.flux())
        val exchange = mock(ServerWebExchange::class.java)
        `when`(exchange.request).thenReturn(request)
        `when`(exchange.response).thenReturn(MockServerHttpResponse())
        return Held(body, exchange, filter.filter(exchange, chain).subscribe())
    }

    /** The recorded lines; read under the appender's own lock, which logback holds while it appends from the relay's loop. */
    private fun logLines(): List<String> =
        synchronized(lines) { lines.list.toList() }.filter { it.loggerName == RequestLog.LOGGER }.map { it.formattedMessage }

    /** With the limit at 1: the next stream proceeds to read its body, and a second beside it gets 503, place unchanged. */
    private fun nextStreamProceedsOnce() {
        val next = send(visualizations())
        assertThat(next.body.wasSubscribed()).describedAs("the next stream reads its body").isTrue()
        assertThat(filter.places.inUse()).isEqualTo(1)
        val beside = send(visualizations())
        assertThat(beside.status).describedAs("a second stream beside it").isEqualTo(503)
        assertThat(beside.body.wasSubscribed()).isFalse()
        assertThat(filter.places.inUse()).describedAs("the place came back once, not twice").isEqualTo(1)
        next.running.dispose()
        assertThat(filter.places.inUse()).isZero()
    }

    @Test
    fun `R19 R24 the browser leaves while the body is being read`() {
        val held = send(visualizations())
        assertThat(held.body.wasSubscribed()).isTrue()
        assertThat(filter.places.inUse()).isEqualTo(1)
        held.running.dispose()
        assertThat(held.body.wasCancelled()).describedAs("the body's subscription is cancelled").isTrue()
        assertThat(filter.places.inUse()).describedAs("place after").isZero()
        assertThat(logLines().single()).contains("\"route\":\"visualizations\"", "\"left\":true")
        assertThat(upstreamCalls).isEmpty()
        assertThat(held.status).describedAs("no answer").isNull()
        nextStreamProceedsOnce()
    }

    @Test
    fun `R19 R24 the body's publisher fails with an error that is not the size limit`() {
        val held = send(visualizations())
        held.body.error(IllegalStateException("the body broke"))
        assertThat(held.status).isEqualTo(500)
        assertThat((held.exchange.response as MockServerHttpResponse).bodyAsString.block()).contains("\"code\":\"proxy.failed\"")
        assertThat(filter.places.inUse()).describedAs("place after").isZero()
        assertThat(logLines().single()).contains("\"status\":500", "\"left\":false")
        assertThat(upstreamCalls).isEmpty()
        nextStreamProceedsOnce()
    }

    @Test
    fun `R8 R19 R24 the body above the limit is refused 413 and its place returns`() {
        val held = send(visualizations())
        held.body.next(DefaultDataBufferFactory.sharedInstance.wrap(ByteArray(MAX_BODY + 1)))
        assertThat(held.status).isEqualTo(413)
        assertThat(filter.places.inUse()).describedAs("place after").isZero()
        assertThat(logLines().single()).contains("\"status\":413")
        assertThat(upstreamCalls).isEmpty()
        nextStreamProceedsOnce()
    }

    @Test
    fun `R19 R24 at the limit the relay answers 503 and takes no place`() {
        val first = send(visualizations())
        assertThat(filter.places.inUse()).isEqualTo(1)
        val refused = send(visualizations())
        assertThat(refused.status).isEqualTo(503)
        assertThat(refused.exchange.response.headers.getFirst("retry-after")).isEqualTo("1")
        assertThat(filter.places.inUse()).describedAs("unchanged, none taken").isEqualTo(1)
        assertThat(logLines().single()).contains("\"status\":503")
        assertThat(upstreamCalls).isEmpty()
        first.running.dispose()
        assertThat(filter.places.inUse()).isZero()
    }

    @Test
    fun `R24 on a route with no place, a departure and a failed body each write one line and call nothing`() {
        val left = send(parameters())
        left.running.dispose()
        assertThat(left.body.wasCancelled()).isTrue()
        val failed = send(parameters())
        failed.body.error(IllegalStateException("the body broke"))
        assertThat(failed.status).isEqualTo(500)
        val all = logLines()
        assertThat(all).hasSize(2)
        assertThat(all[0]).contains("\"route\":\"parameters\"", "\"left\":true")
        assertThat(all[1]).contains("\"route\":\"parameters\"", "\"status\":500")
        assertThat(upstreamCalls).isEmpty()
        assertThat(filter.places.inUse()).isZero()
    }

    @Test
    fun `R19 R24 a normal end, a cut, an upstream failure and a departure after the call each end once`() {
        StandIn().use { standIn ->
            RelayUnderTest("http://127.0.0.1:${standIn.port}", mapOf("relay.max-streams" to "1")).use { relay ->
                attach()
                val places = relay.bean(RelayFilter::class.java).places
                val endings =
                    listOf<Pair<String, (Seen, UpstreamExchange) -> Unit>>(
                        "normal end" to { _, x -> x.respond(200, StandIn.EVENT_STREAM, "data: 1\n\n") },
                        "cut" to { _, x ->
                            x.startChunked(200, StandIn.EVENT_STREAM)
                            x.chunk("data: 1\n\n")
                            x.breakOff()
                        },
                        "upstream failure" to { _, x -> x.breakOff() },
                    )
                for ((name, behavior) in endings) {
                    synchronized(lines) { lines.list.clear() }
                    standIn.drain(0)
                    standIn.behavior = behavior
                    Browser.post(relay.port, visualizations())
                    awaitLines(1)
                    assertThat(logLines()).describedAs(name).hasSize(1)
                    assertThat(places.inUse()).describedAs(name).isZero()
                    assertThat(standIn.drain(0)).describedAs(name).hasSize(1)
                }
                synchronized(lines) { lines.list.clear() }
                standIn.drain(0)
                val gate = CountDownLatch(1)
                val called = CountDownLatch(1)
                standIn.behavior = { _, x ->
                    called.countDown()
                    gate.await(10, TimeUnit.SECONDS)
                    x.respond(200, StandIn.EVENT_STREAM, "data: late\n\n")
                }
                Browser(relay.port).use { browser ->
                    browser.send("POST", visualizations(), Browser.SIGNED_IN, "{}".toByteArray())
                    assertThat(called.await(5, TimeUnit.SECONDS)).isTrue()
                }
                awaitLines(1)
                gate.countDown()
                assertThat(logLines().single()).describedAs("departure").contains("\"left\":true")
                assertThat(places.inUse()).describedAs("departure").isZero()
                assertThat(standIn.drain(0)).describedAs("departure").hasSize(1)
            }
        }
    }

    /** The request's line is written as it ends, on the relay's loop: wait for it, bounded. */
    private fun awaitLines(count: Int) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (logLines().size < count && System.nanoTime() < deadline) Thread.onSpinWait()
    }

    private companion object {
        const val MAX_BODY = 1024
    }
}
