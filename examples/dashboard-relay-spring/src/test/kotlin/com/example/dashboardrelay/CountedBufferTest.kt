package com.example.dashboardrelay

import com.example.dashboardrelay.RelayRequest.Ending
import com.example.dashboardrelay.RelayUnderTest.Companion.visualizations
import io.netty.buffer.ByteBuf
import io.netty.buffer.UnpooledByteBufAllocator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.reactivestreams.Subscriber
import org.reactivestreams.Subscription
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.core.io.buffer.DataBufferUtils
import org.springframework.core.io.buffer.NettyDataBufferFactory
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.server.reactive.AbstractServerHttpRequest
import org.springframework.mock.http.server.reactive.MockServerHttpResponse
import org.springframework.web.server.CoWebFilter
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.WebFilterChain
import reactor.core.Disposable
import reactor.core.publisher.Flux
import reactor.netty.http.server.HttpServerRequest
import reactor.test.publisher.TestPublisher
import kotlin.coroutines.CoroutineContext

/**
 * R8, R19, R24: every counted buffer the relay receives has one owner at every moment, so its reference count is 0
 * after every ending. The buffers are Netty's (`UnpooledByteBufAllocator`), so the count is the real one. The request
 * body runs through the filter, with the body's publisher and the request's dispatcher in the test's hands (the
 * dispatcher reaches the filter through [CoWebFilter.COROUTINE_CONTEXT_ATTRIBUTE]); the upstream pieces run through
 * [PieceReader] and [RelayCall] on a dispatcher the test steps one task at a time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CountedBufferTest {
    private val log = LogRecorder()
    private val made = mutableListOf<ByteBuf>()
    private val upstreamCalls = mutableListOf<String>()
    private val tappedBodies = mutableListOf<ByteArray?>()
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
            object : RelayTaps {
                override fun open(answer: TappedAnswer): RelayTap {
                    tappedBodies += answer.body
                    return RelayTap.NONE
                }
            },
        )

    @AfterEach
    fun cleanUp() {
        log.close()
        made.filter { it.refCnt() > 0 }.forEach { it.release(it.refCnt()) }
    }

    /** A counted buffer holding [bytes]; its count is read from [made] afterwards. */
    private fun counted(bytes: ByteArray): DataBuffer {
        val buffer = UnpooledByteBufAllocator.DEFAULT.buffer(bytes.size).writeBytes(bytes)
        made += buffer
        return NettyDataBufferFactory(UnpooledByteBufAllocator.DEFAULT).wrap(buffer)
    }

    private class Held(
        val body: TestPublisher<DataBuffer>,
        val exchange: ServerWebExchange,
        val running: Disposable,
    ) {
        val response get() = exchange.response as MockServerHttpResponse
    }

    /** A POST to the stream route through the filter, its coroutine on [context]. */
    private fun send(context: CoroutineContext): Held {
        val body = TestPublisher.createCold<DataBuffer>()
        val native = mock(HttpServerRequest::class.java)
        `when`(native.uri()).thenReturn(visualizations())
        val request = mock(AbstractServerHttpRequest::class.java)
        `when`(request.getNativeRequest<HttpServerRequest>()).thenReturn(native)
        `when`(request.method).thenReturn(HttpMethod.POST)
        `when`(request.headers).thenReturn(HttpHeaders())
        `when`(request.body).thenReturn(body.flux())
        val exchange = mock(ServerWebExchange::class.java)
        `when`(exchange.request).thenReturn(request)
        `when`(exchange.response).thenReturn(MockServerHttpResponse())
        `when`(exchange.attributes).thenReturn(mutableMapOf<String, Any>(CoWebFilter.COROUTINE_CONTEXT_ATTRIBUTE to context))
        return Held(body, exchange, filter.filter(exchange, mock(WebFilterChain::class.java)).subscribe())
    }

    private fun TestScope.sent(): Held =
        send(StandardTestDispatcher(testScheduler)).also {
            runCurrent()
            assertThat(it.body.wasSubscribed()).describedAs("the body is being read").isTrue()
            assertThat(filter.places.inUse()).isEqualTo(1)
        }

    @Test
    fun `C2 row 1, the body is delivered and the request is cancelled before its coroutine resumes`() =
        runTest {
            val held = sent()
            held.body.emit(counted("{\"selection\":1}".toByteArray()))
            held.running.dispose()
            runCurrent()
            assertThat(made.single().refCnt()).describedAs("the body's buffer after the cancel").isZero()
            assertThat(filter.places.inUse()).describedAs("the stream place").isZero()
            assertThat(log.lines().single()).contains("\"left\":true")
            assertThat(upstreamCalls).isEmpty()
        }

    @Test
    fun `C2 row 2, the body is delivered and the request goes on with the same bytes`() =
        runTest {
            val bytes = "{\"selection\":\"byte for byte\"}".toByteArray()
            val held = sent()
            held.body.emit(counted(bytes))
            runCurrent()
            assertThat(made.single().refCnt()).describedAs("the body's buffer once read").isZero()
            assertThat(tappedBodies.single()).describedAs("the body the call carries upstream").isEqualTo(bytes)
            assertThat(filter.places.inUse()).isZero()
            assertThat(log.lines()).hasSize(1)
        }

    @Test
    fun `C2 row 3, a counted body above the limit is refused 413 and released`() =
        runTest {
            val held = sent()
            held.body.next(counted(ByteArray(MAX_BODY + 1)))
            runCurrent()
            assertThat(held.response.statusCode?.value()).isEqualTo(BODY_TOO_LARGE)
            assertThat(held.response.bodyAsString.block()).contains("\"code\":\"proxy.body_too_large\"")
            assertThat(made.single().refCnt()).describedAs("the body's buffer").isZero()
            assertThat(filter.places.inUse()).isZero()
            assertThat(log.lines().single()).contains("\"status\":413")
            assertThat(upstreamCalls).isEmpty()
        }

    @Test
    fun `C2 row 4, a counted piece of the body and then a failure is 500 and released`() =
        runTest {
            val held = sent()
            held.body.next(counted("{\"part\":".toByteArray()))
            held.body.error(IllegalStateException("the body broke"))
            runCurrent()
            assertThat(held.response.statusCode?.value()).isEqualTo(FAILED)
            assertThat(held.response.bodyAsString.block()).contains("\"code\":\"proxy.failed\"")
            assertThat(made.single().refCnt()).describedAs("the body's buffer").isZero()
            assertThat(filter.places.inUse()).isZero()
            assertThat(log.lines().single()).contains("\"status\":500")
            assertThat(upstreamCalls).isEmpty()
        }

    // ------------------------------------------------------------------------------------- the upstream pieces

    /** Every dispatched task waits until the test runs it, so an ending can be placed between two tasks. */
    private class Stepped : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            queue.addLast(block)
        }

        fun runAll() {
            while (true) (queue.removeFirstOrNull() ?: return).run()
        }
    }

    /** The upstream body as a publisher that ignores a cancel, so a piece can arrive after the call was closed. */
    private class Upstream : Subscription {
        var subscriber: Subscriber<in DataBuffer>? = null
        var cancelled = false

        val flux: Flux<DataBuffer> =
            Flux.from { s ->
                subscriber = s
                s.onSubscribe(this)
            }

        fun emit(piece: DataBuffer) = checkNotNull(subscriber) { "the upstream body has no subscriber" }.onNext(piece)

        override fun request(n: Long) {}

        override fun cancel() {
            cancelled = true
        }
    }

    /** The browser's channel: takes every write at once and releases the piece, as Netty does when a write completes. */
    private class TakingWire : BrowserWire {
        var writes = 0
        override val writable: Boolean get() = true

        override fun noCompression() {}

        override suspend fun sendHeaders() {}

        override fun write(piece: DataBuffer): Deferred<Boolean> {
            writes++
            DataBufferUtils.release(piece)
            return CompletableDeferred(true)
        }

        override suspend fun awaitGone() = CompletableDeferred<Unit>().await()

        override fun cut() {}
    }

    private class Piped {
        val stepped = Stepped()
        val upstream = Upstream()
        val wire = TakingWire()
        val request = RelayRequest(MockServerHttpResponse(), LogEntry("pieces"), RequestLog())
        val job: Job

        init {
            val call =
                RelayCall(
                    request,
                    CallPlan(HttpMethod.POST, visualizations(), emptyMap(), null, true, false, emptyList(), emptyMap(), emptyMap()),
                    PIECE_SETTINGS,
                    object : UpstreamCalls {
                        override suspend fun call(
                            method: HttpMethod,
                            relPath: String,
                            headers: Map<String, String>,
                            body: ByteArray?,
                            hooks: UpstreamHooks,
                        ): UpstreamAnswer = UpstreamAnswer(OK, HttpHeaders(), PieceReader(upstream.flux))
                    },
                    wire,
                    MockServerHttpResponse(),
                )
            job = CoroutineScope(stepped + Job()).launch { request.run { call.run() } }
            stepped.runAll()
        }
    }

    @Test
    fun `C2 row 5, an upstream piece whose receiver has not run when the request ends is released, three endings`() {
        val endings =
            listOf<Pair<String, (Piped) -> Unit>>(
                "the handler cancelled" to { p -> p.job.cancel() },
                "a departure's claim" to { p -> p.request.end(Ending.Left) },
                "a refusal's claim" to { p -> p.request.end(Ending.Refuse(RelayContract.Code.UPSTREAM_TIMEOUT)) },
            )
        for ((name, ending) in endings) {
            val piped = Piped()
            piped.upstream.emit(counted(ByteArray(PIECE)))
            ending(piped)
            piped.stepped.runAll()
            assertThat(piped.job.isCompleted).describedAs("%s: the request ended", name).isTrue()
            assertThat(made.last().refCnt()).describedAs("%s: the piece", name).isZero()
            assertThat(piped.wire.writes).describedAs("%s: written", name).isZero()
        }
        val control = Piped()
        control.upstream.emit(counted(ByteArray(PIECE)))
        control.stepped.runAll()
        assertThat(control.wire.writes).describedAs("the control: the piece is written").isEqualTo(1)
        assertThat(made.last().refCnt()).isZero()
        control.job.cancel()
        control.stepped.runAll()
    }

    @Test
    fun `C2 row 6, an upstream piece that arrives after the call was closed is released`() {
        val piped = Piped()
        piped.request.end(Ending.Left)
        piped.stepped.runAll()
        assertThat(piped.job.isCompleted).isTrue()
        assertThat(piped.upstream.cancelled).describedAs("the upstream body was cancelled").isTrue()
        piped.upstream.emit(counted(ByteArray(PIECE)))
        piped.stepped.runAll()
        assertThat(made.single().refCnt()).describedAs("the late piece").isZero()
        assertThat(piped.wire.writes).isZero()
    }

    private companion object {
        const val MAX_BODY = 1024
        const val PIECE = 4096
        const val OK = 200
        const val BODY_TOO_LARGE = 413
        const val FAILED = 500
        val PIECE_SETTINGS =
            RelaySettings(
                dpOrigin = "http://127.0.0.1:1", key = DashboardKey("fixture-key"), signIn = SignIn.HEADER,
                allowedDashboards = null, basePath = "", allowedOrigin = null, clientFiles = false, maxStreams = 1,
                maxBodyBytes = MAX_BODY, connectMs = 5_000, headersMs = 60_000, answerMs = 60_000, silenceMs = 60_000,
                upstreamCaFile = null,
            )
    }
}
