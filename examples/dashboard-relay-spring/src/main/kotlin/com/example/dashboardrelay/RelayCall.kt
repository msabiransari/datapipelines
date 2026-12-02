package com.example.dashboardrelay

import io.netty.channel.Channel
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.core.io.buffer.DataBufferUtils
import org.springframework.core.io.buffer.NettyDataBufferFactory
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatusCode
import org.springframework.http.ResponseEntity
import org.springframework.web.server.ServerWebExchange
import reactor.core.Disposable
import reactor.core.publisher.BaseSubscriber
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.core.publisher.Sinks
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** What one relayed answer needs: the upstream request, and what the answer passes and sets. */
class CallPlan(
    val method: HttpMethod,
    val relPath: String,
    val upstreamHeaders: Map<String, String>,
    val body: ByteArray?,
    val stream: Boolean,
    val file: Boolean,
    val passHeaders: List<String>,
    val setHeaders: Map<String, String>,
    val cors: Map<String, String>,
)

/**
 * One relayed answer, from the upstream call to its one ending (docs/dashboard-relay.md sections 4 and 5).
 *
 * Every step runs on the event loop of the browser's connection: the upstream's callbacks, the clocks and the
 * browser's departure are all handed to that loop ([onLoop]), so the claim of the ending, the commit of the headers
 * and the decision between an envelope and a cut are serialized by one thread, with no lock.
 *
 * The answer is written through the Reactor Netty response under Spring's: the headers are flushed the moment the
 * upstream's headers arrive (R14), and each piece is written to the browser's channel and flushed alone (R18). The next
 * piece is read while the channel is writable, that is while its outbound buffer is under Netty's high-water mark;
 * when it is not, the writer is paused and the upstream is not read until the socket has taken what was written. A
 * cut closes the browser's connection, so it ends without the last chunk (R17).
 */
class RelayCall(
    private val exchange: ServerWebExchange,
    private val plan: CallPlan,
    private val settings: RelaySettings,
    private val upstream: UpstreamClient,
    private val log: RequestLog,
    private val entry: LogEntry,
    private val tap: RelayTap,
    private val place: StreamPlaces?,
) : UpstreamHooks {
    private val response = exchange.response
    private val native = Answers.nativeOf(response)
    private lateinit var channel: Channel
    private val done = Sinks.empty<Void>()

    private var ended = false
    private var committed = false
    private var dialStartNanos = 0L
    private var dialed = false
    private var upstreamCall: Disposable? = null
    private var pump: Pump? = null
    private var inFlight = 0L
    private var paused = false
    private var released = false
    private var reading = false
    private var upstreamDone = false
    private var readBytes = 0L
    private var writtenBytes = 0L

    private var connectClock: ScheduledFuture<*>? = null
    private var headersClock: ScheduledFuture<*>? = null
    private var answerClock: ScheduledFuture<*>? = null
    private var silenceClock: ScheduledFuture<*>? = null
    private var pausedClock: ScheduledFuture<*>? = null

    /** The answer; it completes when the relay is done with it. Cancelled = the browser left (R16). */
    fun run(): Mono<Void> =
        Mono
            .defer {
                start()
                done.asMono()
            }.doOnCancel { onLoop { end(Ending.Left) } }

    private fun start() {
        native.withConnection { channel = it.channel() }
        Answers.noCompression(response)
        if (!plan.stream) {
            // R10, S5: the whole plain answer has its limit, from the start of the upstream request, the dial included.
            answerClock = schedule(settings.answerMs) { end(Ending.Refuse(RelayContract.Code.UPSTREAM_TIMEOUT)) }
        }
        upstreamCall =
            upstream
                .call(plan.method, plan.relPath, plan.upstreamHeaders, plan.body, this)
                .subscribe({ answer -> onLoop { onHeaders(answer) } }, { onLoop { onUpstreamFailed() } })
    }

    // ------------------------------------------------------------------ the upstream's moments (UpstreamHooks)

    override fun dialStarted() =
        onLoop {
            dialed = true
            dialStartNanos = System.nanoTime()
            tap.dialStart()
            // R9: the connect clock, from the dial to the usable connection.
            connectClock = schedule(settings.connectMs) { end(Ending.Refuse(RelayContract.Code.UPSTREAM_UNREACHABLE)) }
        }

    override fun tcpConnected() = onLoop { tap.connected((System.nanoTime() - dialStartNanos) / NANOS_PER_MILLI) }

    override fun tlsVerified() = onLoop { tap.tlsVerified() }

    override fun tlsRefused(code: String) = onLoop { tap.tlsRefused(code) }

    override fun usable() = onLoop { connectClock?.cancel(false) }

    override fun requestReady() =
        onLoop {
            if (!dialed) {
                // A reused connection: no dial, so no connect clock; the record still shows the connection it used.
                dialed = true
                tap.dialStart()
                tap.connected(0)
            }
            // R9: the headers clock, from the usable connection, new or reused.
            headersClock = schedule(settings.headersMs) { end(Ending.Refuse(RelayContract.Code.UPSTREAM_TIMEOUT)) }
        }

    // ------------------------------------------------------------------------------------- the answer

    private fun onHeaders(answer: ResponseEntity<Flux<DataBuffer>>) {
        if (ended) {
            discard(answer.body)
            return
        }
        headersClock?.cancel(false)
        tap.headers()
        val status = answer.statusCode.value()
        // R9: a redirect is never followed; on a file route a 304 is a cache answer, not a redirect (S4).
        if (status in REDIRECTS && !(plan.file && status == NOT_MODIFIED)) {
            discard(answer.body)
            end(Ending.Refuse(RelayContract.Code.UPSTREAM_INVALID))
            return
        }
        commit(answer, status)
        val body = answer.body
        if (body == null) upstreamDone = true
        pump = Pump().also { body?.subscribe(it) }
        pull()
    }

    /** R11, R12, R25, R14: the status, the headers passed and set, sent now and flushed. */
    private fun commit(
        answer: ResponseEntity<Flux<DataBuffer>>,
        status: Int,
    ) {
        response.statusCode = HttpStatusCode.valueOf(status)
        val headers = response.headers
        for (name in plan.passHeaders) {
            answer.headers[name]?.let { values -> headers.addAll(name, values) }
        }
        plan.setHeaders.forEach { (name, value) -> headers.set(name, value) }
        plan.cors.forEach { (name, value) -> headers.set(name, value) }
        committed = true
        entry.status = status
        response.setComplete().subscribe()
        native.then().subscribe({}, { onLoop { end(Ending.Left) } })
    }

    /** One read of the upstream, never while the writer is paused. The read that finds the end ends it. */
    private fun pull() {
        if (ended || paused) return
        // R10: reading again, so the silence clock starts again from zero; it stands still while the writer is paused.
        if (plan.stream) armSilence()
        tap.readRequested()
        reading = true
        if (upstreamDone) onUpstreamEnded() else pump?.want()
    }

    private fun onChunk(buffer: DataBuffer) {
        if (ended) {
            DataBufferUtils.release(buffer)
            return
        }
        reading = false
        val size = buffer.readableByteCount().toLong()
        tap.readCompleted(size.toInt())
        readBytes += size
        silenceClock?.cancel(false)
        inFlight += size
        // The piece goes straight to the browser's channel, as one chunk, flushed now; the future says when the socket
        // took it. (Reactor Netty's single-object send is for a whole answer: after the headers it drops the content.)
        val write = channel.writeAndFlush(NettyDataBufferFactory.toByteBuf(buffer))
        // R18: over the high-water mark the browser is not keeping up; this write is the one whose completion resumes.
        val pausing = !channel.isWritable
        if (pausing) {
            paused = true
            tap.writerPaused(inFlight)
            armPausedWriter()
        }
        write.addListener { result -> onLoop { if (result.isSuccess) onWritten(size, pausing) else onWriteFailed() } }
        // A new turn of the loop, so a read that completes at once is not handled inside this call.
        if (!pausing) channel.eventLoop().execute { pull() }
    }

    /** The socket took [size] bytes. Writes complete in order, so the pausing write's completion means all are taken. */
    private fun onWritten(
        size: Long,
        resumes: Boolean,
    ) {
        if (released) return
        writtenBytes += size
        entry.bytes += size
        inFlight -= size
        if (ended) {
            // A finished answer is released when its last bytes are taken (R18: nothing is held at the release).
            if (inFlight == 0L) release(retained = 0)
            return
        }
        if (resumes && paused) {
            paused = false
            pausedClock?.cancel(false)
            tap.writerResumed()
            pull()
        }
    }

    private fun onWriteFailed() {
        if (ended) {
            if (!released) release(retained = 0)
        } else {
            end(Ending.Left)
        }
    }

    private fun onUpstreamEnded() {
        if (ended) return
        reading = false
        tap.readTerminal()
        tap.completed(readBytes, writtenBytes)
        end(Ending.Finish)
    }

    /** Before the headers: 502 (cannot connect, the certificate failed). After them: a cut (R17). */
    private fun onUpstreamFailed() {
        if (!ended) end(if (committed) Ending.Cut else Ending.Refuse(RelayContract.Code.UPSTREAM_UNREACHABLE))
    }

    // ------------------------------------------------------------------------------------- the clocks

    private fun armSilence() {
        pausedClock?.cancel(false)
        silenceClock?.cancel(false)
        silenceClock = schedule(settings.silenceMs) { end(Ending.Cut) }
    }

    /** R18: a writer that stays paused for the silence limit is cut; the silence clock stands still meanwhile. */
    private fun armPausedWriter() {
        silenceClock?.cancel(false)
        pausedClock?.cancel(false)
        pausedClock = schedule(settings.silenceMs) { if (ended) cut() else end(Ending.Cut) }
    }

    private fun schedule(
        ms: Long,
        action: () -> Unit,
    ): ScheduledFuture<*> = channel.eventLoop().schedule({ action() }, ms, TimeUnit.MILLISECONDS)

    // ------------------------------------------------------------------------------------- the one ending

    private sealed interface Ending {
        data object Finish : Ending

        data object Cut : Ending

        data object Left : Ending

        data class Refuse(
            val code: RelayContract.Code,
        ) : Ending
    }

    /** Runs once per request; the first caller wins, every later one returns at once (section 5, "One ending"). */
    private fun end(ending: Ending) {
        if (ended) return
        ended = true
        listOf(connectClock, headersClock, answerClock, silenceClock, pausedClock).forEach { it?.cancel(false) }
        upstreamCall?.dispose()
        pump?.cancel()
        place?.giveBack()
        when (ending) {
            Ending.Finish -> {
                // The handler completes now, so the last chunk follows the pieces already written, in order on the
                // channel. The release waits until the socket has taken them; a browser that stops taking them is cut.
                done.tryEmitEmpty()
                if (inFlight == 0L) release(retained = 0) else armPausedWriter()
            }
            Ending.Cut -> cut()
            Ending.Left -> {
                entry.left = true
                tap.disconnected()
                finish(retained = 0)
            }
            is Ending.Refuse ->
                if (committed) {
                    cut()
                } else {
                    entry.status = ending.code.status
                    Answers
                        .envelope(response, ending.code, plan.cors)
                        .subscribe({}, { finish(retained = 0) }, { finish(retained = 0) })
                    return
                }
        }
    }

    /** R17: the browser's connection is closed, so the answer ends without its last chunk; what it held is dropped. */
    private fun cut() {
        native.withConnection { it.dispose() }
        finish(retained = 0)
    }

    /** The relay is done with the answer: the handler completes and the answer is released. */
    private fun finish(retained: Long) {
        done.tryEmitEmpty()
        release(retained)
    }

    /** [retained]: the bytes still held for the browser when the relay lets go, 0 for every ending. Once per answer. */
    private fun release(retained: Long) {
        if (released) return
        released = true
        pausedClock?.cancel(false)
        tap.released(retained)
        log.write(entry)
    }

    private fun discard(body: Flux<DataBuffer>?) {
        body?.subscribe(
            object : BaseSubscriber<DataBuffer>() {
                override fun hookOnSubscribe(subscription: org.reactivestreams.Subscription) = cancel()
            },
        )
    }

    private fun onLoop(action: () -> Unit) {
        val loop = channel.eventLoop()
        if (loop.inEventLoop()) action() else loop.execute(action)
    }

    /**
     * The upstream body, read one piece at a time: a piece is asked for only by [pull].
     *
     * The subscription can arrive after the first read is asked for: when the upstream connection lives on another
     * event loop (a reused pooled connection, typically), Reactor Netty starts the body's receiver on that loop. A
     * request made before then would be dropped, and the answer would stall with its pieces queued, so the first read
     * is kept until the subscription arrives. Both sides run on the browser's loop ([onLoop]).
     */
    private inner class Pump : BaseSubscriber<DataBuffer>() {
        private var subscribed = false
        private var owed = false

        fun want() {
            if (subscribed) request(1) else owed = true
        }

        override fun hookOnSubscribe(subscription: org.reactivestreams.Subscription) =
            onLoop {
                subscribed = true
                if (owed) {
                    owed = false
                    request(1)
                }
            }

        override fun hookOnNext(value: DataBuffer) = onLoop { onChunk(value) }

        /** The end is taken by the read that asks for it: at once when a read is waiting, else at the next one. */
        override fun hookOnComplete() =
            onLoop {
                upstreamDone = true
                if (reading) onUpstreamEnded()
            }

        override fun hookOnError(throwable: Throwable) = onLoop { onUpstreamFailed() }
    }

    private companion object {
        const val NANOS_PER_MILLI = 1_000_000L
        const val NOT_MODIFIED = 304
        val REDIRECTS = 300..399
    }
}
