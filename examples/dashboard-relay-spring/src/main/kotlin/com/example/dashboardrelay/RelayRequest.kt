package com.example.dashboardrelay

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.reactor.ReactorContext
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import org.springframework.http.server.reactive.ServerHttpResponse
import reactor.util.context.Context

/**
 * One request under the base path, from its arrival to its one ending (docs/dashboard-relay.md section 5, "One
 * ending"). The request is one coroutine: [run] holds its steps, and everything that runs beside them (the clocks, the
 * watch for the browser's departure) is a child of it and ends with it.
 *
 * The ending is claimed once, by [end]. In one step under this request's lock, waiting for nothing, the first caller
 * marks the request ended, decides between the envelope and a cut by whether the headers were sent ([commit] takes the
 * same lock), cancels the request's work, closes the upstream call, and starts the answer: the cut, the envelope or the
 * preflight's 204. Every later caller returns without touching anything.
 *
 * What is left runs in one place that every exit reaches, cancellation included ([settle], under `NonCancellable` and
 * bounded): the upstream call is closed once more, the stream place is given back, the started answer is waited for,
 * the pending writes are settled or disposed of, the release is reported only when nothing is held, and the one log
 * line is written last, whatever each step before it did. A step that fails is a warning on [WARNINGS], never a lost
 * line or a lost place.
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
        /** R16: closes the upstream call, whatever state it is in. Called by the claim and again by the settlement. */
        fun closeUpstream()

        /** R17: closes the browser's connection, so the answer ends without its last chunk. */
        fun cut()

        /**
         * Waits, bounded, until every pending write has completed or failed; when some are still pending, disposes of
         * them by closing the browser's connection (unless it is already closed) and waits once more, bounded. Returns
         * the bytes still held: 0 when every write settled.
         */
        suspend fun settleWrites(): Long
    }

    private val lock = Any()
    private var ending: Ending? = null
    private var committed = false
    private var work: Job? = null
    private var place: StreamPlaces? = null
    private var answer: StartedAnswer? = null
    private var claimCloseFailed: Exception? = null

    /**
     * The request's Reactor context, read once as [run] begins: the relay's own answers are started with it, so a
     * response hook of a host filter ordered before the relay reads what that filter put there.
     */
    @Volatile
    private var responseContext: Context = Context.empty()

    private val warnings = LoggerFactory.getLogger(WARNINGS)

    /** R25's headers once a route matched: the relay's own answers after that carry them. */
    var cors: Map<String, String> = emptyMap()

    /** The observation tap of the relayed answer, once there is one. */
    var tap: RelayTap = RelayTap.NONE

    var answering: Answering? = null

    /** R19: the stream place this request took; [settle] gives it back, once. */
    fun hold(places: StreamPlaces) {
        place = places
    }

    /**
     * The one claim. True for the winner, which has, in one step under the lock and without waiting: marked the request
     * ended, decided its answer, cancelled its work, closed the upstream call and started the answer. Nothing thrown by
     * the upstream's close or the answer leaves it.
     */
    fun end(ending: Ending): Boolean {
        synchronized(lock) {
            if (this.ending != null) return false
            val decided = if (ending is Ending.Refuse && committed) Ending.Cut else ending
            this.ending = decided
            // R16 at once: the relay starts stopping the work (every clock) and closing the upstream call before it
            // starts the browser's answer. These are local calls that return at once and wait for nothing; the order is
            // of the relay's own actions, not of what the upstream or the browser observes.
            work?.cancel()
            try {
                answering?.closeUpstream()
            } catch (failed: Exception) {
                // The settlement closes the upstream once more and reports the step once, with this failure if it repeats none.
                claimCloseFailed = failed
            }
            // Starting the answer can call back into this request on the same thread (Netty fails the writes and
            // completes the close inside the cut): the mark above is already set, so such a call loses like any later one.
            startAnswer(decided)
        }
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
        responseContext = currentCoroutineContext()[ReactorContext]?.context ?: Context.empty()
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

    /**
     * The decided answer, started under the claim's lock: the cut, or the envelope's or the preflight's publisher
     * subscribed. A start that throws is an ordinary ending (the browser is gone, or the answer broke): no warning, and
     * the line still says what was decided.
     */
    private fun startAnswer(decided: Ending) {
        try {
            when (decided) {
                Ending.Finish -> Unit
                Ending.Left -> entry.left = true
                Ending.Cut -> answering?.cut()
                is Ending.Refuse -> {
                    entry.status = decided.code.status
                    answer = Answers.envelope(response, decided.code, decided.extra).startedNow(responseContext)
                }
                is Ending.Preflight -> {
                    entry.status = NO_CONTENT
                    answer = Answers.preflight(response, decided.origin).startedNow(responseContext)
                }
            }
        } catch (failed: Exception) {
            // L5: the claim stands and the settlement runs whole.
        }
    }

    private suspend fun settle() {
        try {
            end(Ending.Refuse(RelayContract.Code.FAILED, cors))
            val ending = checkNotNull(synchronized(lock) { ending })
            step("upstream-close") {
                // A second close is harmless and catches an answer that arrived between the claim and here (R16).
                var failed = claimCloseFailed
                try {
                    answering?.closeUpstream()
                } catch (again: Exception) {
                    failed = failed ?: again
                }
                failed?.let { throw it }
            }
            place?.giveBack()
            place = null
            if (ending == Ending.Left) step("tap") { tap.disconnected() }
            try {
                answer?.await(SETTLE_MS)
            } catch (failed: Exception) {
                // The answer failed (the browser is gone, or the answer broke): an ordinary ending, no warning.
            }
            val retained = step("writes-settlement") { answering?.settleWrites() ?: 0L }
            when {
                retained == null -> Unit
                retained == 0L -> step("tap") { tap.released(retained) }
                // L8: never a release while the relay holds bytes of the answer.
                else -> warnings.warn("relay release not reported, bytes still held: correlation={} held={}", entry.correlation, retained)
            }
        } finally {
            log.write(entry)
        }
    }

    /** Runs one step of the settlement; a failure is one warning with the step's name and the exception's class only. */
    private inline fun <T> step(
        name: String,
        action: () -> T,
    ): T? =
        try {
            action()
        } catch (failed: Exception) {
            warnings.warn("relay settlement step failed: correlation={} step={} exception={}", entry.correlation, name, failed.javaClass.name)
            null
        }

    companion object {
        /** The most the ending waits for its started answer, and for the pending writes at each of its two waits. */
        const val SETTLE_MS = 5_000L

        /**
         * The relay's own logger, for what is not the request line: a settlement step that failed, a release not reported.
         * Its lines carry a correlation id, a step name, an exception's class name or a byte count, and nothing else.
         */
        const val WARNINGS = "dashboard.relay"
        private const val NO_CONTENT = 204
    }
}
