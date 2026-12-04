package com.example.dashboardrelay

import io.netty.channel.Channel
import io.netty.channel.ChannelFuture
import io.netty.channel.ChannelFutureListener
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel as Queue
import kotlinx.coroutines.reactor.awaitSingleOrNull
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.reactivestreams.Subscription
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.core.io.buffer.DataBufferUtils
import org.springframework.core.io.buffer.NettyDataBufferFactory
import org.springframework.http.server.reactive.ServerHttpResponse
import reactor.core.Disposable
import reactor.core.publisher.BaseSubscriber
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.netty.http.server.HttpServerResponse
import reactor.util.context.Context
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

// The thin adapters between the relay's coroutine code and the libraries under it. Each one bridges one callback or
// publisher of Netty, Reactor Netty or Reactor into a suspending call or a Deferred; nothing else in the relay touches a
// callback. RelayCall and RelayRequest hold every decision.

/** The browser's side of one relayed answer, as [RelayCall] uses it. [NettyBrowserWire] is the server's. */
interface BrowserWire {
    /** Whether the browser's channel takes more now: its outbound buffer is under Netty's high-water mark (R18). */
    val writable: Boolean

    /** R15: this answer is never compressed, whatever the host turned on. */
    fun noCompression()

    /** R14: sends the committed status and headers now, flushed. Throws when the browser has gone. */
    suspend fun sendHeaders()

    /** Writes one piece and flushes it alone. The result is true when the socket took it, false when the write failed. */
    fun write(piece: DataBuffer): Deferred<Boolean>

    /** Returns when the browser's connection has closed (R16). */
    suspend fun awaitGone()

    /** R17: closes the browser's connection, so the answer ends without its last chunk. */
    fun cut()
}

/**
 * The browser's connection under Spring's response: Reactor Netty's response for the headers, the Netty channel for the
 * pieces. Each piece is written to the channel itself: Reactor Netty's single-object send is for a whole answer and,
 * after the headers, drops the content (measured on Reactor Netty 1.3.9, 2026-12-02).
 */
class NettyBrowserWire(
    private val response: ServerHttpResponse,
) : BrowserWire {
    private val native: HttpServerResponse = Answers.nativeOf(response)
    private val channel: Channel = channelOf(native)

    override val writable: Boolean get() = channel.isWritable

    override fun noCompression() = Answers.noCompression(response)

    /** Bridges Reactor Netty's header send (`then()` writes the headers when none were sent) into a suspending call. */
    override suspend fun sendHeaders() {
        native.then().awaitSingleOrNull()
    }

    override fun write(piece: DataBuffer): Deferred<Boolean> = channel.writeAndFlush(NettyDataBufferFactory.toByteBuf(piece)).asTaken()

    override suspend fun awaitGone() = channel.closeFuture().awaitDone()

    override fun cut() {
        native.withConnection { it.dispose() }
    }
}

/** The browser's channel under Reactor Netty's response; [HttpServerResponse.withConnection] hands it over at once. */
private fun channelOf(native: HttpServerResponse): Channel {
    var found: Channel? = null
    native.withConnection { found = it.channel() }
    return checkNotNull(found) { "the browser's connection has no channel" }
}

/**
 * The browser's event loop as a coroutine dispatcher, or null for a response with no Reactor Netty connection under it
 * (a unit test's mock exchange). A request that runs on it, its clocks included, runs on one thread.
 */
fun loopDispatcher(response: ServerHttpResponse): CoroutineDispatcher? {
    val native = runCatching { Answers.nativeOf(response) }.getOrNull() ?: return null
    var dispatcher: CoroutineDispatcher? = null
    native.withConnection { dispatcher = it.channel().eventLoop().asCoroutineDispatcher() }
    return dispatcher
}

/** Bridges Netty's write future into a Deferred: true when the socket took the bytes, false when the write failed. */
fun ChannelFuture.asTaken(): Deferred<Boolean> {
    val taken = CompletableDeferred<Boolean>()
    addListener(ChannelFutureListener { future -> taken.complete(future.isSuccess) })
    return taken
}

/** Bridges Netty's close future into a suspending call that returns when the channel has closed. */
suspend fun ChannelFuture.awaitDone() {
    if (isDone) return
    suspendCancellableCoroutine { waiting ->
        val listener = ChannelFutureListener { waiting.resume(Unit) }
        addListener(listener)
        waiting.invokeOnCancellation { removeListener(listener) }
    }
}

/**
 * Starts this publisher now (subscribed here, with the request's [context]; a response hook that finishes later
 * completes the commitment after this returns) and hands back its end, for a bounded wait elsewhere. The relay's own
 * answers use it: the claim starts the envelope or the preflight's 204, and the request's settlement waits for it
 * (docs/dashboard-relay.md "One ending").
 */
fun Mono<Void>.startedNow(context: Context): StartedAnswer {
    val done = CompletableDeferred<Unit>()
    val subscription =
        contextWrite(context).subscribe({}, { error -> done.completeExceptionally(error) }, { done.complete(Unit) })
    return StartedAnswer(done, subscription)
}

/** A started answer: [await] waits for its end, bounded, and stops it when the bound runs out. */
class StartedAnswer internal constructor(
    private val done: Deferred<Unit>,
    private val subscription: Disposable,
) {
    /** Returns when the answer has been sent; throws when it failed; stops it after [ms] milliseconds. */
    suspend fun await(ms: Long) {
        if (withTimeoutOrNull(ms) { done.await() } == null) subscription.dispose()
    }
}

/**
 * Bridges Reactor's single upstream answer into a suspending call. When the waiting coroutine is cancelled after the
 * answer arrived, the answer's body is subscribed and cancelled, so the upstream connection is closed and never held.
 */
suspend fun <T : Any> Mono<T>.awaitAnswer(discard: (T) -> Unit): T =
    suspendCancellableCoroutine { waiting ->
        val subscription =
            subscribe(
                { value -> waiting.resume(value) { _, undelivered, _ -> discard(undelivered) } },
                { error -> waiting.resumeWithException(error) },
                { if (waiting.isActive) waiting.resumeWithException(NoSuchElementException("the upstream call ended with no answer")) },
            )
        waiting.invokeOnCancellation { subscription.dispose() }
    }

/** The upstream body as the relay reads it: one piece per [next], asked for only then (R18). */
interface PieceSource {
    /** The next piece, or null at the upstream's end. Throws when the upstream broke. */
    suspend fun next(): DataBuffer?

    /** Stops reading and closes the upstream body; a piece that arrives later is released. */
    fun close()

    companion object {
        /** An answer with no body. */
        val EMPTY: PieceSource =
            object : PieceSource {
                override suspend fun next(): DataBuffer? = null

                override fun close() {}
            }
    }
}

/**
 * Bridges a Reactor publisher into suspending reads, with exactly one piece asked for per [next] (R18: nothing is read
 * ahead of the relay's own ask). A read asked for before the subscription arrives is kept until it does: when the
 * upstream connection lives on another event loop (a reused pooled connection), Reactor Netty starts the body's receiver
 * on that loop, and a request made before then would be dropped (measured on Reactor Netty 1.3.9, 2026-12-02).
 */
class PieceReader(
    body: Flux<DataBuffer>,
) : BaseSubscriber<DataBuffer>(),
    PieceSource {
    private sealed interface Signal {
        class Piece(
            val buffer: DataBuffer,
        ) : Signal

        data object End : Signal

        class Failed(
            val error: Throwable,
        ) : Signal
    }

    private val signals = Queue<Signal>(Queue.UNLIMITED) { if (it is Signal.Piece) DataBufferUtils.release(it.buffer) }
    private val lock = Any()
    private var subscribed = false
    private var owed = false
    private var finished = false

    init {
        body.subscribe(this)
    }

    override suspend fun next(): DataBuffer? {
        if (finished) return null
        ask()
        return when (val signal = signals.receive()) {
            is Signal.Piece -> signal.buffer
            Signal.End -> null.also { finished = true }
            is Signal.Failed -> throw UpstreamBroke(signal.error)
        }
    }

    override fun close() {
        signals.close()
        cancel()
        while (true) {
            val left = signals.tryReceive().getOrNull() ?: break
            if (left is Signal.Piece) DataBufferUtils.release(left.buffer)
        }
    }

    private fun ask() =
        synchronized(lock) {
            if (subscribed) request(1) else owed = true
        }

    override fun hookOnSubscribe(subscription: Subscription) =
        synchronized(lock) {
            subscribed = true
            if (owed) {
                owed = false
                request(1)
            }
        }

    override fun hookOnNext(value: DataBuffer) {
        if (signals.trySend(Signal.Piece(value)).isFailure) DataBufferUtils.release(value)
    }

    override fun hookOnComplete() {
        signals.trySend(Signal.End)
    }

    override fun hookOnError(throwable: Throwable) {
        signals.trySend(Signal.Failed(throwable))
    }
}

/** The upstream broke after its headers (R17). */
class UpstreamBroke(
    cause: Throwable,
) : RuntimeException("the upstream broke", cause)
