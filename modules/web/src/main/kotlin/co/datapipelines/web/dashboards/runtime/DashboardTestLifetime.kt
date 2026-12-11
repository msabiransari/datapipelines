package co.datapipelines.web.dashboards.runtime

import co.datapipelines.application.dashboards.RefreshEvent
import co.datapipelines.mcp.DashboardTestCancellationRegistry
import co.datapipelines.mcp.McpToolContext
import co.datapipelines.parameters.EvaluateResponse
import co.datapipelines.parameters.ParameterState
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.visualization.RefreshStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.nanoseconds

/** Logical tool completion and physical worker exit have independent owners. */
internal class DashboardTestLifetime(
    private val ctx: McpToolContext,
    private val external: DashboardTestCancellationRegistry.Handle,
    timeoutSeconds: Long,
    graceSeconds: Long,
    private val residual: AtomicInteger,
) {
    private val entered = ctx.entryNanos ?: System.nanoTime()
    private val grace = TimeUnit.SECONDS.toNanos(graceSeconds)
    private val lock = Any()
    private val shortened = Channel<Unit>(Channel.CONFLATED)
    private val terminal = CompletableDeferred<Terminal>()
    private val drained = CompletableDeferred<Unit>()
    private var deadline = entered + TimeUnit.SECONDS.toNanos(timeoutSeconds)
    private var projection: DashboardTestResult? = null
    private var refreshId: UUID? = null
    private var workers = 0
    private var stopped: Terminal.Stop? = null
    private var runtimeEnded = false
    private var normalStatus: RefreshStatus? = null
    private var residualMarked = false

    private sealed interface Terminal {
        data class Finished(
            val result: Result<Any>,
        ) : Terminal

        data class Stop(
            val expired: Boolean,
            val time: Long,
        ) : Terminal {
            val state get() = if (expired) "timed_out" else "cancelled"
        }
    }

    fun clamp(seconds: Int) {
        synchronized(lock) {
            deadline = minOf(deadline, entered + TimeUnit.SECONDS.toNanos(seconds.toLong()))
            observeSignals()
        }
        shortened.trySend(Unit)
        checkpoint()
    }

    fun checkpoint() {
        synchronized(lock) {
            observeSignals()
            if (terminal.isCompleted) throw CancellationException("The dashboard test already ended")
        }
    }

    fun validated(result: DashboardTestResult) {
        synchronized(lock) {
            checkpoint()
            projection = result
        }
    }

    /** Called while the newly inserted row is still in the metadata transaction. A pre-row winner rolls it back. */
    fun admitted(id: UUID) {
        synchronized(lock) {
            checkpoint()
            refreshId = id
        }
    }

    fun evaluated(response: EvaluateResponse) {
        synchronized(lock) {
            checkpoint()
            projection?.evaluated(response)
        }
    }

    fun parameter(
        name: String,
        state: ParameterState,
    ) {
        synchronized(lock) {
            observeSignals()
            if (!terminal.isCompleted) projection?.parameter(name, state)
        }
    }

    /** The refresh engine makes its terminal decision before writing the row. */
    fun ended(): RefreshStatus? =
        synchronized(lock) {
            observeSignals()
            val stop = stopped
            if (stop == null) {
                runtimeEnded = true
                external.close()
                shortened.trySend(Unit)
                null
            } else if (stop.expired) {
                RefreshStatus.TIMED_OUT
            } else {
                RefreshStatus.ABORTED
            }
        }

    fun deadlineNanos(): Long = synchronized(lock) { deadline }

    fun resultReady(status: RefreshStatus) {
        synchronized(lock) {
            if (!runtimeEnded || terminal.isCompleted) return
            normalStatus = status
            if (System.nanoTime() >= deadline) publishNormal()
        }
    }

    fun summary(
        refreshId: UUID?,
        state: String,
        code: String? = null,
    ): Any =
        synchronized(lock) {
            // The top-level runtime worker will return after it hands off this result.
            val cleanup = if (workers <= 1) "complete" else "pending"
            checkNotNull(projection).summary(refreshId, state, cleanup, code)
        }

    fun event(event: RefreshEvent): Boolean =
        synchronized(lock) {
            observeSignals()
            if (terminal.isCompleted) return false
            projection?.record(event)
            true
        }

    fun worker(): AutoCloseable {
        synchronized(lock) {
            checkpoint()
            workers++
        }
        return AutoCloseable {
            synchronized(lock) {
                workers--
                if (residualMarked) {
                    residual.decrementAndGet()
                    if (workers == 0) drained.complete(Unit)
                }
            }
        }
    }

    suspend fun run(
        scope: CoroutineScope,
        stopRefresh: (UUID) -> Unit,
        operation: suspend () -> Any,
    ): Any =
        coroutineScope {
            val work =
                scope.launch(Dispatchers.IO) {
                    val result = runCatching { worker().use { operation() } }
                    synchronized(lock) {
                        observeSignals()
                        if (!terminal.isCompleted) {
                            markResidual()
                            external.close()
                            terminal.complete(Terminal.Finished(result))
                        }
                    }
                }
            val watches =
                listOfNotNull(
                    launch { watchDeadline() },
                    launch {
                        external.cancelled.await()
                        observe()
                    },
                    ctx.disconnected?.let { signal ->
                        launch {
                            signal.await()
                            observe()
                        }
                    },
                )
            try {
                when (val winner = terminal.await()) {
                    is Terminal.Finished -> winner.result.getOrThrow()
                    is Terminal.Stop -> stoppedResult(winner, work, stopRefresh)
                }
            } finally {
                watches.forEach { it.cancel() }
                work.cancel()
            }
        }

    private suspend fun watchDeadline() {
        while (!terminal.isCompleted) {
            val remaining =
                synchronized(lock) {
                    deadline - System.nanoTime()
                }
            if (remaining <= 0) {
                synchronized(lock) {
                    if (runtimeEnded) publishNormal() else observeSignals()
                }
                return
            }
            withTimeoutOrNull(remaining.nanoseconds) { shortened.receive() }
        }
    }

    private fun observe() = synchronized(lock) { observeSignals() }

    private fun publishNormal() {
        val status = normalStatus ?: return
        if (terminal.isCompleted) return
        markResidual()
        val cleanup = if (workers == 0) "complete" else "pending"
        val result = checkNotNull(projection).summary(refreshId, DashboardTestResult.state(status), cleanup)
        terminal.complete(Terminal.Finished(Result.success(result)))
    }

    private fun observeSignals() {
        if (runtimeEnded || terminal.isCompleted) return
        val now = System.nanoTime()
        val cancelled = listOfNotNull(external.cancelled.completedTime(), ctx.disconnected?.completedTime()).minOrNull()
        val expired = now >= deadline && (cancelled == null || deadline <= cancelled)
        if (!expired && cancelled == null) return
        val winner = Terminal.Stop(expired, if (expired) deadline else requireNotNull(cancelled))
        stopped = winner
        markResidual()
        external.close()
        terminal.complete(winner)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun Deferred<Long>.completedTime(): Long? = if (isCompleted) getCompleted() else null

    private fun markResidual() {
        residualMarked = true
        residual.addAndGet(workers)
        if (workers == 0) drained.complete(Unit)
    }

    private suspend fun stoppedResult(
        winner: Terminal.Stop,
        work: Job,
        stopRefresh: (UUID) -> Unit,
    ): Any {
        refreshId?.let(stopRefresh)
        work.cancel()
        val remaining = winner.time + grace - System.nanoTime()
        if (remaining > 0) withTimeoutOrNull(remaining.nanoseconds) { drained.await() }
        val result = projection ?: throw stopError(winner.expired)
        return result.summary(refreshId, winner.state, if (drained.isCompleted) "complete" else "pending")
    }

    private fun stopError(expired: Boolean): DatapipelinesException =
        if (expired) {
            DatapipelinesException(PipelineErrorCodes.Execution.TIMEOUT, "The dashboard test timed out.")
        } else {
            DatapipelinesException(PipelineErrorCodes.Execution.ABORTED, "The dashboard test was cancelled.")
        }
}
