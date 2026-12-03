package com.example.dashboardrelay

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.reactor.awaitSingleOrNull
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.springframework.http.server.reactive.ServerHttpResponse

/**
 * One request under the base path, from its arrival to its one ending (docs/dashboard-relay.md section 5, "One
 * ending"). The request is one coroutine: [run] holds its steps, and everything that runs beside them (the clocks, the
 * watch for the browser's departure) is a child of it and ends with it.
 *
 * The ending is claimed once, by [end], in one synchronous step under this request's lock: the first caller marks the
 * request ended and, when it is a refusal, decides there between the envelope and a cut by whether the headers were
 * sent ([commit] takes the same lock). Every later caller returns without touching anything. The winner's effects run in
 * one place that every exit reaches, cancellation included ([settle], under `NonCancellable` and bounded): the upstream
 * call is closed, the stream place is given back, the response action runs, the pending writes are waited for, the
 * release is reported with what is still held, and the one log line is written, even if the response action failed.
 */
class RelayRequest(
    private val response: ServerHttpResponse,
    val entry: LogEntry,
    private val log: RequestLog,
) {
    /** How a request ends. A refusal claimed after the headers were sent is a [Cut]. */
    sealed interface Ending {
        data object Finish : Ending

        data object Cut : Ending

        data object Left : Ending

        data class Refuse(
            val code: RelayContract.Code,
            val extra: Map<String, String> = emptyMap(),
        ) : Ending

        data class Preflight(
            val origin: String,
        ) : Ending
    }

    /** What the answer itself must do at the ending: [RelayCall] once the upstream call starts. */
    interface Answering {
        /** R16: closes the upstream call, whatever state it is in. */
        fun closeUpstream()

        /** R17: closes the browser's connection. */
        fun cut()

        /** Waits, bounded, until every pending write has completed or failed; returns the bytes still held. */
        suspend fun settleWrites(): Long
    }

    private val lock = Any()
    private var ending: Ending? = null
    private var committed = false
    private var work: Job? = null
    private var place: StreamPlaces? = null

    /** R25's headers once a route matched: the relay's own answers after that carry them. */
    var cors: Map<String, String> = emptyMap()

    /** The observation tap of the relayed answer, once there is one. */
    var tap: RelayTap = RelayTap.NONE

    var answering: Answering? = null

    /** R19: the stream place this request took; [settle] gives it back, once. */
    fun hold(places: StreamPlaces) {
        place = places
    }

    /** The one claim. True for the winner, which has marked the request ended and stopped its work. */
    fun end(ending: Ending): Boolean {
        synchronized(lock) {
            if (this.ending != null) return false
            this.ending = if (ending is Ending.Refuse && committed) Ending.Cut else ending
        }
        work?.cancel()
        return true
    }

    /** R14, R24: marks the headers as sent and runs [apply], unless the request has ended; false when it has. */
    fun commit(apply: () -> Unit): Boolean =
        synchronized(lock) {
            if (ending != null) return false
            committed = true
            apply()
            true
        }

    /** Runs [steps] as this request's work, then settles the one ending, on every exit. */
    suspend fun run(steps: suspend CoroutineScope.() -> Unit) {
        try {
            coroutineScope {
                work = coroutineContext.job
                steps()
            }
        } catch (stopped: CancellationException) {
            // Something above this request stopped it: WebFlux cancels the handler when the browser leaves (R16).
            // Otherwise the work was cancelled by end(), whose ending is already claimed.
            if (!currentCoroutineContext().isActive) {
                end(Ending.Left)
                throw stopped
            }
        } catch (failed: Exception) {
            // R21: an unexpected failure is proxy.failed before the headers, a cut after them; it never reaches a browser.
            end(Ending.Refuse(RelayContract.Code.FAILED, cors))
        } finally {
            withContext(NonCancellable) { settle() }
        }
    }

    private suspend fun settle() {
        end(Ending.Refuse(RelayContract.Code.FAILED, cors))
        val ending = checkNotNull(synchronized(lock) { ending })
        answering?.closeUpstream()
        place?.giveBack()
        place = null
        try {
            respond(ending)
        } catch (failed: Exception) {
            // The response action failed (the browser is gone, or the answer broke): the line below is still written.
        }
        val retained = answering?.settleWrites() ?: 0L
        tap.released(retained)
        log.write(entry)
    }

    private suspend fun respond(ending: Ending) {
        when (ending) {
            Ending.Finish -> Unit
            Ending.Cut -> answering?.cut()
            Ending.Left -> {
                entry.left = true
                tap.disconnected()
            }
            is Ending.Refuse -> {
                entry.status = ending.code.status
                withTimeoutOrNull(SETTLE_MS) { Answers.envelope(response, ending.code, ending.extra).awaitSingleOrNull() }
            }
            is Ending.Preflight -> {
                entry.status = NO_CONTENT
                withTimeoutOrNull(SETTLE_MS) { Answers.preflight(response, ending.origin).awaitSingleOrNull() }
            }
        }
    }

    companion object {
        /** The most the ending waits for one response action or for the pending writes to settle. */
        const val SETTLE_MS = 5_000L
        private const val NO_CONTENT = 204
    }
}
