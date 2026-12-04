package com.example.dashboardrelay

import com.example.dashboardrelay.RelayRequest.Ending
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.reactor.awaitSingleOrNull
import kotlinx.coroutines.withTimeoutOrNull
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatusCode
import org.springframework.http.server.reactive.ServerHttpResponse

/**
 * One relayed answer, from the upstream call to the pieces written (docs/dashboard-relay.md sections 4 and 5), as
 * suspending code inside its request's coroutine ([RelayRequest.run]). Beside the steps run three children of that
 * coroutine: the watch for the browser's departure (R16), the upstream's connection moments with the connect and
 * headers clocks (R9), and on the plain routes the whole-answer clock (R10). The silence clock (R10) and the
 * paused-writer clock (R18) are timeouts on the pump's own waits. Every clock that runs out, and the departure, ends the
 * request through [RelayRequest.end]; none of them touches the answer itself.
 *
 * The pump (R13, R14, R18) reads the next piece while the browser's channel is writable and pauses when it is not, as
 * the reference relay reads on while its write returns true. While paused it reads nothing; each write that completes
 * starts the paused-writer deadline again, and reading resumes when every pending write has completed.
 */
class RelayCall(
    private val request: RelayRequest,
    private val plan: CallPlan,
    private val settings: RelaySettings,
    private val upstream: UpstreamCalls,
    private val wire: BrowserWire,
    private val response: ServerHttpResponse,
) : RelayRequest.Answering {
    private class Pending(
        val size: Long,
        val taken: Deferred<Boolean>,
    )

    private sealed interface Moment {
        data object Dial : Moment

        data object TcpConnected : Moment

        data object TlsVerified : Moment

        class TlsRefused(
            val code: String,
        ) : Moment

        data object Usable : Moment

        data object RequestReady : Moment
    }

    private val tap = request.tap
    private val moments = Channel<Moment>(Channel.UNLIMITED)
    private val pending = ArrayDeque<Pending>()
    private var body: PieceSource? = null
    private var headersArrived = false
    private var headersClock: Job? = null
    private var held = 0L
    private var closedBrowser = false
    private var readBytes = 0L
    private var writtenBytes = 0L

    /** The most this answer held at once: the pieces written and not yet taken by the browser's socket (R18). */
    var mostHeld = 0L
        private set

    /** Runs the answer until its outcome is claimed; the request's ending does the rest. */
    suspend fun run() {
        request.answering = this
        coroutineScope {
            wire.noCompression()
            launch { departure() }
            launch { follow(this) }
            if (!plan.stream) {
                // R10, S5: the whole plain answer has its limit, from the start of the upstream request, the dial included.
                launch {
                    delay(settings.answerMs)
                    request.end(Ending.Refuse(RelayContract.Code.UPSTREAM_TIMEOUT, plan.cors))
                }
            }
            request.end(answer())
        }
    }

    private suspend fun answer(): Ending {
        val answer =
            try {
                upstream.call(plan.method, plan.relPath, plan.upstreamHeaders, plan.body, Hooks())
            } catch (stopped: CancellationException) {
                throw stopped
            } catch (failed: Exception) {
                // R9: cannot connect, or the certificate failed: 502 before the headers.
                return Ending.Refuse(RelayContract.Code.UPSTREAM_UNREACHABLE, plan.cors)
            }
        body = answer.body
        headersArrived = true
        headersClock?.cancel()
        tap.headers()
        // R9: a redirect is never followed; on a file route a 304 is a cache answer, not a redirect (S4).
        if (answer.status in REDIRECTS && !(plan.file && answer.status == NOT_MODIFIED)) {
            return Ending.Refuse(RelayContract.Code.UPSTREAM_INVALID, plan.cors)
        }
        // The ending was claimed first (a clock, the departure): its claim stands and this one is refused.
        if (!request.commit { applyHeaders(answer) }) return Ending.Left
        try {
            response.setComplete().awaitSingleOrNull()
            wire.sendHeaders()
        } catch (stopped: CancellationException) {
            throw stopped
        } catch (gone: Exception) {
            return Ending.Left
        }
        return pump(answer.body)
    }

    /** R11, R12, R25: the status and the headers passed and set; sent by the caller right after (R14). */
    private fun applyHeaders(answer: UpstreamAnswer) {
        response.statusCode = HttpStatusCode.valueOf(answer.status)
        val headers = response.headers
        for (name in plan.passHeaders) {
            answer.headers[name]?.let { values -> headers.addAll(name, values) }
        }
        plan.setHeaders.forEach { (name, value) -> headers.set(name, value) }
        plan.cors.forEach { (name, value) -> headers.set(name, value) }
        request.entry.status = answer.status
    }

    /** R13, R14, R18: each piece as it comes, written and flushed alone; the reads stop while the writer is paused. */
    private suspend fun pump(source: PieceSource): Ending {
        while (true) {
            tap.readRequested()
            val read = readOne(source) ?: return Ending.Cut
            val piece = read.piece
            if (read.broke) return Ending.Cut
            if (piece == null) {
                tap.readTerminal()
                tap.completed(readBytes, writtenBytes)
                // The upstream has ended: the answer ends normally once the browser has taken every piece (R18).
                return awaitTaken(report = false) ?: Ending.Finish
            }
            val size = piece.readableByteCount().toLong()
            tap.readCompleted(size.toInt())
            readBytes += size
            held += size
            mostHeld = maxOf(mostHeld, held)
            pending.addLast(Pending(size, wire.write(piece)))
            if (!takeCompleted()) return Ending.Left
            if (!wire.writable) {
                tap.writerPaused(held)
                awaitTaken(report = true)?.let { return it }
                tap.writerResumed()
            }
        }
    }

    private class Read(
        val piece: DataBuffer?,
        val broke: Boolean,
    )

    /**
     * One read of the upstream. On the stream it is bounded by the silence clock, which starts from zero at each read
     * and so stands still while the writer is paused (R10): null when it runs out. A broken upstream is a [Read] that
     * broke (R17).
     */
    private suspend fun readOne(source: PieceSource): Read? {
        val reading: suspend CoroutineScope.() -> Read = {
            try {
                Read(source.next(), broke = false)
            } catch (stopped: CancellationException) {
                throw stopped
            } catch (broke: Exception) {
                Read(null, broke = true)
            }
        }
        return if (plan.stream) withTimeoutOrNull(settings.silenceMs, reading) else coroutineScope(reading)
    }

    /**
     * R18, the paused writer: waits until every pending write is taken. Each completed write starts the deadline again
     * (the document: "Each completed write starts it again"); when the silence limit passes with no completed write,
     * the answer is cut. Null when every write was taken; [Ending.Cut] on a stall; [Ending.Left] when a write failed.
     * While paused ([report]), each completed write with more still pending is reported as progress.
     */
    private suspend fun awaitTaken(report: Boolean): Ending? {
        while (pending.isNotEmpty()) {
            val head = pending.first()
            val taken = withTimeoutOrNull(settings.silenceMs) { head.taken.await() } ?: return Ending.Cut
            if (!settle(head, taken)) return Ending.Left
            if (report && pending.isNotEmpty()) tap.writerProgress(held)
        }
        return null
    }

    /** Settles the writes that have already completed; false when one of them failed (the browser left). */
    private fun takeCompleted(): Boolean {
        while (true) {
            val head = pending.firstOrNull() ?: return true
            if (!head.taken.isCompleted) return true
            if (!settle(head, outcomeOf(head))) return false
        }
    }

    /** A completed write's outcome, read without suspending. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun outcomeOf(write: Pending): Boolean = write.taken.getCompleted()

    private fun settle(
        head: Pending,
        taken: Boolean,
    ): Boolean {
        pending.remove(head)
        held -= head.size
        if (taken) {
            writtenBytes += head.size
            request.entry.bytes += head.size
        }
        return taken
    }

    // ------------------------------------------------------------------------------------- the children

    /** R16: the browser's connection closed. */
    private suspend fun departure() {
        wire.awaitGone()
        request.end(Ending.Left)
    }

    /** The upstream's connection moments, in the order they happened, and the connect and headers clocks (R9). */
    private suspend fun follow(scope: CoroutineScope) {
        var connectClock: Job? = null
        var dialed = false
        var dialAt = 0L
        for (moment in moments) {
            when (moment) {
                Moment.Dial -> {
                    dialed = true
                    dialAt = System.nanoTime()
                    tap.dialStart()
                    // R9: the connect clock, from the dial to the usable connection.
                    connectClock = scope.clock(settings.connectMs, RelayContract.Code.UPSTREAM_UNREACHABLE)
                }
                Moment.TcpConnected -> tap.connected((System.nanoTime() - dialAt) / NANOS_PER_MILLI)
                Moment.TlsVerified -> tap.tlsVerified()
                is Moment.TlsRefused -> tap.tlsRefused(moment.code)
                Moment.Usable -> connectClock?.cancel()
                Moment.RequestReady -> {
                    if (!dialed) {
                        // A reused connection: no dial, so no connect clock; the record still shows the connection it used.
                        dialed = true
                        tap.dialStart()
                        tap.connected(0)
                    }
                    // R9: the headers clock, from the usable connection, new or reused.
                    if (!headersArrived) headersClock = scope.clock(settings.headersMs, RelayContract.Code.UPSTREAM_TIMEOUT)
                }
            }
        }
    }

    private fun CoroutineScope.clock(
        ms: Long,
        code: RelayContract.Code,
    ): Job =
        launch {
            delay(ms)
            request.end(Ending.Refuse(code, plan.cors))
        }

    /** Hands the upstream client's moments, reported on its own event loop, to [follow]. */
    private inner class Hooks : UpstreamHooks {
        override fun dialStarted() {
            moments.trySend(Moment.Dial)
        }

        override fun tcpConnected() {
            moments.trySend(Moment.TcpConnected)
        }

        override fun tlsVerified() {
            moments.trySend(Moment.TlsVerified)
        }

        override fun tlsRefused(code: String) {
            moments.trySend(Moment.TlsRefused(code))
        }

        override fun usable() {
            moments.trySend(Moment.Usable)
        }

        override fun requestReady() {
            moments.trySend(Moment.RequestReady)
        }
    }

    // ------------------------------------------------------------------------------------- the ending's part

    override fun closeUpstream() {
        moments.close()
        body?.close()
    }

    /** R17, L9: closes the browser's connection, at most once for this answer. */
    override fun cut() {
        if (closedBrowser) return
        closedBrowser = true
        wire.cut()
    }

    /**
     * The release's measurement (R18). After a cut or a departure the channel fails its pending writes as it closes;
     * this waits for them, bounded. Writes still pending when the bound runs out are disposed of: the browser's
     * connection is closed (the cut's action, unless this answer already closed it) and the channel is waited for once
     * more, with the same bound. After this answer's own cut there is no second close and no second wait. Returns what
     * is still held, read from the relay's own count: 0 when every write settled.
     */
    override suspend fun settleWrites(): Long {
        // After this answer's own cut the one bounded wait decides: a second close would dispose of nothing new (L9).
        if (writesSettled() || closedBrowser) return held
        cut()
        writesSettled()
        return held
    }

    /** Waits, bounded, for every pending write; settles the ones that completed. True when none is pending. */
    private suspend fun writesSettled(): Boolean {
        withTimeoutOrNull(RelayRequest.SETTLE_MS) { pending.toList().forEach { it.taken.await() } }
        pending.filter { it.taken.isCompleted }.forEach { settle(it, outcomeOf(it)) }
        return pending.isEmpty()
    }

    private companion object {
        const val NANOS_PER_MILLI = 1_000_000L
        const val NOT_MODIFIED = 304
        val REDIRECTS = 300..399
    }
}
