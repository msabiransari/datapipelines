package co.datapipelines.executor

import co.datapipelines.datasources.AuthorityLossReason
import co.datapipelines.datasources.ResultRowReader
import co.datapipelines.pipeline.Pipeline
import co.datapipelines.scripting.CompiledScript
import co.datapipelines.scripting.EvaluationLimits
import co.datapipelines.scripting.ScriptEngine
import co.datapipelines.scripting.ScriptEvaluationPool
import co.datapipelines.scripting.ScriptPoolExhaustedException
import co.datapipelines.scripting.ScriptTimeoutException
import co.datapipelines.typesystem.ColumnSchema
import co.datapipelines.typesystem.LogicalType
import com.fasterxml.jackson.databind.JsonNode
import java.io.ByteArrayOutputStream
import java.sql.ResultSet
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Separate composition port for unrecorded Pages execution (#1352, P6 A3).
 * Never shares state with recorded `SubPipelineExecutionRunner` and never writes execution history.
 */
fun interface UnrecordedSubPipelineRunner {
    suspend fun run(
        node: ExecutableNode,
        ctx: NodeExecutionContext,
    ): NodeResult
}

/**
 * One unrecorded in-process Pages execution request (#1352, P6 A3).
 * Bypasses `ExecuteRequest`, `ExecutionSlots`, `EventEmitter`, `ExecutionProgress`, `LocalWritePlanner`,
 * `ResultStore`, `ResultSharing`, `ResultBindings`, `CancellationFlags`, `WritebackRunner`, and `LakeAppendPort`.
 */
@Suppress("LongParameterList")
class UnrecordedExecuteRequest(
    val pipelineId: UUID,
    val pipelineVersion: Int,
    val pipeline: Pipeline,
    val workspaceId: UUID,
    val site: String,
    val purpose: String,
    val approvedSources: Map<String, UUID>,
    val parameters: Map<String, JsonNode> = emptyMap(),
    val directSink: DirectResultSink,
    val deadlineNanos: Long,
    val admitted: () -> Boolean,
    val cancelled: () -> Boolean,
    val templatePins: ExecutionTemplatePins? = null,
    val requirePinnedBodyHash: ((UUID, Int, String) -> Unit)? = null,
    val pipelineAdmission: ((Pipeline, UUID, Int) -> Unit)? = null,
    val compositionDepth: Int = 0,
    val correlationId: UUID? = null,
    val unrecordedSubPipelineRunner: UnrecordedSubPipelineRunner? = null,
    val onCapacityExhausted: (() -> Unit)? = null,
    val maxSourceBytes: Long? = null,
    val nanoClock: () -> Long = System::nanoTime,
) {
    override fun toString(): String =
        "UnrecordedExecuteRequest(pipelineId=$pipelineId, version=$pipelineVersion, purpose=$purpose, depth=$compositionDepth)"
}

/** Result of an unrecorded execution: rows were streamed directly into [UnrecordedExecuteRequest.directSink]. */
data class UnrecordedExecutionResult(
    val durationMs: Long,
    val rowsDelivered: Long,
)

/** Per-node carrier for unrecorded Pages execution state, propagated recursively into child runs. */
@Suppress("LongParameterList")
class UnrecordedNodeContext(
    val site: String,
    val purpose: String,
    val approvedSources: Map<String, UUID>,
    val deadlineNanos: Long,
    val admitted: () -> Boolean,
    val cancelled: () -> Boolean,
    val subPipelineRunner: UnrecordedSubPipelineRunner? = null,
    val onCapacityExhausted: (() -> Unit)? = null,
    val maxSourceBytes: Long? = null,
    val nanoClock: () -> Long = System::nanoTime,
) {
    fun remainingNanos(): Long = deadlineNanos - nanoClock()

    fun isExpired(): Boolean = remainingNanos() <= 0L

    fun requireActive() {
        val failure =
            when {
                isExpired() -> UnrecordedExecutionException.DeadlineExpired()
                !admitted() -> UnrecordedExecutionException.AdmissionRefused()
                cancelled() -> UnrecordedExecutionException.Cancelled()
                else -> null
            }
        if (failure != null) throw failure
    }

    override fun toString(): String = "UnrecordedNodeContext(purpose=$purpose)"
}

/** Typed unrecorded execution outcomes preserved across node and child boundaries. */
sealed class UnrecordedExecutionException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause) {
    class AuthorityLost(
        val reason: AuthorityLossReason,
    ) : UnrecordedExecutionException("Source authority lost: $reason")

    class AuthorityUnavailable : UnrecordedExecutionException("Source authority could not be verified")

    class AdmissionRefused : UnrecordedExecutionException("Pages source execution admission refused or lost")

    class DeadlineExpired : UnrecordedExecutionException("Pages source execution deadline expired")

    class Cancelled : UnrecordedExecutionException("Pages source execution cancelled")

    class CapacityExhausted(
        cause: Throwable? = null,
    ) : UnrecordedExecutionException("Script evaluation pool capacity exhausted", cause)

    class SourceBytesExceeded : UnrecordedExecutionException("Source row bytes exceeded max-source-bytes")

    class BindingLocalTemporary(
        cause: Throwable,
    ) : UnrecordedExecutionException("Temporary binding-local failure", cause)

    class BindingDefect(
        val code: String,
        message: String,
        cause: Throwable? = null,
    ) : UnrecordedExecutionException(message, cause)
}

/**
 * Incremental field reader for unrecorded SQL cursors: bounds decoding of `STRING` and `BINARY`
 * columns before materializing an oversized value in memory (#1352, P6 A3).
 */
internal object BoundedFieldReader {
    private const val CHUNK_SIZE = 4096
    private const val ONE_BYTE_LIMIT = 0x80
    private const val TWO_BYTE_LIMIT = 0x800
    private const val THREE_BYTES = 3L
    private const val FOUR_BYTES = 4L

    fun readValue(
        rs: ResultSet,
        index: Int,
        column: ColumnSchema,
        maxSourceBytes: Long,
    ): Any? =
        when (column.type) {
            LogicalType.STRING -> readBoundedString(rs, index, maxSourceBytes)
            LogicalType.BINARY -> readBoundedBytes(rs, index, maxSourceBytes)
            else -> ResultRowReader.readValue(rs, index, column)
        }

    private fun readBoundedString(
        rs: ResultSet,
        index: Int,
        maxBytes: Long,
    ): String? {
        val reader = rs.getCharacterStream(index) ?: return null
        return reader.use { r ->
            val sb = StringBuilder()
            val buf = CharArray(CHUNK_SIZE)
            var utf8Bytes = 0L
            while (true) {
                val read = r.read(buf)
                if (read < 0) break
                utf8Bytes += countUtf8Chunk(buf, read)
                if (utf8Bytes > maxBytes) throw UnrecordedExecutionException.SourceBytesExceeded()
                sb.append(buf, 0, read)
            }
            sb.toString()
        }
    }

    private fun countUtf8Chunk(
        buf: CharArray,
        length: Int,
    ): Long {
        var bytes = 0L
        var i = 0
        while (i < length) {
            val ch = buf[i]
            val code = ch.code
            bytes +=
                when {
                    code < ONE_BYTE_LIMIT -> {
                        1L
                    }

                    code < TWO_BYTE_LIMIT -> {
                        2L
                    }

                    Character.isHighSurrogate(ch) && i + 1 < length && Character.isLowSurrogate(buf[i + 1]) -> {
                        i++
                        FOUR_BYTES
                    }

                    else -> {
                        THREE_BYTES
                    }
                }
            i++
        }
        return bytes
    }

    private fun readBoundedBytes(
        rs: ResultSet,
        index: Int,
        maxBytes: Long,
    ): ByteArray? {
        val stream = rs.getBinaryStream(index) ?: return null
        return stream.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(CHUNK_SIZE)
            var total = 0L
            while (true) {
                val read = input.read(buf)
                if (read < 0) break
                total += read
                // Base64 wire encoding expands 3 raw bytes to 4 chars; even raw > maxBytes guarantees overflow.
                if (total > maxBytes) throw UnrecordedExecutionException.SourceBytesExceeded()
                out.write(buf, 0, read)
            }
            out.toByteArray()
        }
    }
}

/**
 * Runs a single JS or JSONata script evaluation under the unrecorded Pages deadline (#1352, P6 A3).
 *
 * - Caps `EvaluationLimits.wallClock` at `min(nodeWallClock, remaining)` with sub-second precision
 *   BEFORE waiting for a running slot, and recomputes it INSIDE the admitted worker before calling
 *   `engine.evaluate(...)` (skipping evaluation if expired).
 * - Neither queue time nor `ScriptEvaluationPool.abandonGrace` extends the Pages caller's deadline;
 *   the worker thread still retains its pool permit until it actually ends.
 * - Distinguishes `SourceCapacityExhausted` (immediate admission refusal or node-limit expiry with
 *   request time remaining) from `DeadlineExpired` (request-budget wait expiry, including when
 *   millisecond truncation leaves a sub-millisecond remainder on the request clock).
 */
internal object UnrecordedScriptRunner {
    private const val NANOS_PER_MILLI = 1_000_000L
    private const val POLL_SLICE_MS = 10L
    private const val HANDOVER_WAIT_MS = 50L
    private val counter = AtomicInteger(0)
    private val waiterPool =
        Executors.newCachedThreadPool { task ->
            Thread(task, "dp-pages-script-await-${counter.incrementAndGet()}").apply { isDaemon = true }
        }

    @Suppress("LongParameterList", "ThrowsCount", "ReturnCount")
    fun evaluate(
        unrecorded: UnrecordedNodeContext,
        pool: ScriptEvaluationPool,
        baseLimits: EvaluationLimits,
        label: String,
        physicalWorker: (() -> AutoCloseable)?,
        engine: ScriptEngine,
        script: CompiledScript,
        inputObject: Map<String, Any?>,
    ): Any? {
        checkPreconditions(unrecorded)
        val beforeWaitNanos = unrecorded.nanoClock()
        val remainingBeforeWait = unrecorded.deadlineNanos - beforeWaitNanos
        if (remainingBeforeWait <= 0L) throw UnrecordedExecutionException.DeadlineExpired()

        val nodeWallNanos = baseLimits.wallClock.toNanos()
        val requestBoundActive = remainingBeforeWait < nodeWallNanos
        val waitDuration =
            Duration.ofNanos(if (requestBoundActive) remainingBeforeWait else nodeWallNanos).coerceAtLeast(Duration.ofNanos(1L))
        val waitMillis = waitDuration.toMillis()
        val poolLimits = baseLimits.copy(wallClock = waitDuration)

        val resultFuture = CompletableFuture<Any?>()
        val submitter =
            waiterPool.submit {
                try {
                    val value =
                        pool.run(poolLimits, label) {
                            val remainingInside = unrecorded.deadlineNanos - unrecorded.nanoClock()
                            if (unrecorded.cancelled()) throw UnrecordedExecutionException.Cancelled()
                            if (remainingInside <= 0L) throw UnrecordedExecutionException.DeadlineExpired()
                            val evalNanos = minOf(nodeWallNanos, remainingInside).coerceAtLeast(1L)
                            val evalLimits = baseLimits.copy(wallClock = Duration.ofNanos(evalNanos))
                            physicalWorker?.invoke().use { engine.evaluate(script, inputObject, evalLimits) }
                        }
                    resultFuture.complete(value)
                } catch (
                    @Suppress("TooGenericExceptionCaught") t: Throwable,
                ) {
                    resultFuture.completeExceptionally(t)
                }
            }

        return awaitEvaluation(
            unrecorded = unrecorded,
            resultFuture = resultFuture,
            submitter = submitter,
            beforeWaitNanos = beforeWaitNanos,
            requestBoundActive = requestBoundActive,
            waitMillis = waitMillis,
        )
    }

    @Suppress("LongParameterList", "ReturnCount", "CyclomaticComplexMethod", "ThrowsCount", "SwallowedException")
    private fun awaitEvaluation(
        unrecorded: UnrecordedNodeContext,
        resultFuture: CompletableFuture<Any?>,
        submitter: java.util.concurrent.Future<*>,
        beforeWaitNanos: Long,
        requestBoundActive: Boolean,
        waitMillis: Long,
    ): Any? {
        while (true) {
            if (unrecorded.cancelled()) {
                submitter.cancel(true)
                throw UnrecordedExecutionException.Cancelled()
            }
            val remaining = unrecorded.deadlineNanos - unrecorded.nanoClock()
            if (remaining <= 0L) {
                // Allow a brief handover window for a worker whose engine watchdog just stopped at wallClock
                // to release its pool permit, without ever extending the deadline by abandonGrace.
                runCatching { resultFuture.get(HANDOVER_WAIT_MS, TimeUnit.MILLISECONDS) }
                submitter.cancel(true)
                throw UnrecordedExecutionException.DeadlineExpired()
            }
            val slice = minOf(remaining, TimeUnit.MILLISECONDS.toNanos(POLL_SLICE_MS))
            try {
                return resultFuture.get(slice, TimeUnit.NANOSECONDS)
            } catch (_: TimeoutException) {
                continue
            } catch (e: ExecutionException) {
                throw classifyFailure(e.cause, unrecorded, beforeWaitNanos, requestBoundActive, waitMillis)
            } catch (
                @Suppress("SwallowedException") e: InterruptedException,
            ) {
                Thread.currentThread().interrupt()
                submitter.cancel(true)
                throw UnrecordedExecutionException.Cancelled()
            }
        }
    }

    private fun checkPreconditions(unrecorded: UnrecordedNodeContext) = unrecorded.requireActive()

    @Suppress("ReturnCount")
    private fun classifyFailure(
        cause: Throwable?,
        unrecorded: UnrecordedNodeContext,
        beforeWaitNanos: Long,
        requestBoundActive: Boolean,
        waitMillis: Long,
    ): Throwable {
        if (cause is UnrecordedExecutionException) return cause
        if (cause is ScriptPoolExhaustedException) {
            val afterNanos = unrecorded.nanoClock()
            val remainingAfter = unrecorded.deadlineNanos - afterNanos
            val elapsedNanos = afterNanos - beforeWaitNanos
            val waitFloorNanos = waitMillis * NANOS_PER_MILLI
            val expiredOnRequestWait =
                remainingAfter <= 0L ||
                    (requestBoundActive && remainingAfter < NANOS_PER_MILLI && (elapsedNanos >= waitFloorNanos || waitMillis == 0L))
            if (expiredOnRequestWait) {
                return UnrecordedExecutionException.DeadlineExpired()
            }
            unrecorded.onCapacityExhausted?.invoke()
            return UnrecordedExecutionException.CapacityExhausted(cause)
        }
        if (cause is ScriptTimeoutException) {
            val remainingAfter = unrecorded.deadlineNanos - unrecorded.nanoClock()
            if (requestBoundActive || remainingAfter <= 0L) {
                return UnrecordedExecutionException.DeadlineExpired()
            }
        }
        return cause ?: RuntimeException("Script evaluation failed")
    }
}
