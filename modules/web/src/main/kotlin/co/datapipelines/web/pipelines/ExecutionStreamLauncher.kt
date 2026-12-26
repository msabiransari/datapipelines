package co.datapipelines.web.pipelines

import co.datapipelines.application.ExecutionLaunch
import co.datapipelines.application.ExecutionLauncher
import co.datapipelines.application.LaunchDecision
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.events.EventEmitter
import co.datapipelines.executor.CancellationFlags
import co.datapipelines.executor.CancellationRegistry
import co.datapipelines.executor.ExecuteRequest
import co.datapipelines.executor.ExecutedByKeyKind
import co.datapipelines.executor.ExecutionAbortedException
import co.datapipelines.executor.ExecutionEventRepository
import co.datapipelines.executor.ExecutionProgress
import co.datapipelines.executor.ExecutionRepository
import co.datapipelines.executor.ExecutionResult
import co.datapipelines.executor.ExecutionSlots
import co.datapipelines.executor.ExecutionTrigger
import co.datapipelines.executor.ExecutorConfig
import co.datapipelines.executor.ExecutorDispatcher
import co.datapipelines.executor.ExecutorMetrics
import co.datapipelines.executor.PipelineConcurrencyLimitException
import co.datapipelines.executor.PipelineExecutor
import co.datapipelines.executor.ResultStore
import co.datapipelines.executor.ResultUrlFactory
import co.datapipelines.executor.SubPipelineRunner
import co.datapipelines.executor.WritebackRunner
import co.datapipelines.executor.pipelineExecutor
import co.datapipelines.pipeline.Pipeline
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.staging.StagingFactory
import co.datapipelines.templates.WorkspaceTemplateEngines
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.body.StructuredBody
import co.datapipelines.web.api.ApiErrors
import co.datapipelines.web.api.ApiException
import co.datapipelines.web.executions.ResultReaders
import co.datapipelines.web.sse.ExecutionContext
import co.datapipelines.web.sse.ExecutionStream
import co.datapipelines.web.sse.ExecutionStreamRegistry
import co.datapipelines.web.sse.ReplayRead
import co.datapipelines.web.sse.SseEventLog
import co.datapipelines.web.sse.SseLogStreamer
import co.datapipelines.web.sse.WebEventEmitter
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter
import java.time.Duration
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Everything the launcher needs to start one execution — already validated, already authorized. */
data class ExecuteLaunch(
    val pipelineId: UUID,
    val pipelineVersion: Int,
    val pipeline: Pipeline,
    val principal: AuthenticatedPrincipal,
    val parameters: Map<String, JsonNode>,
    val parametersJson: String,
    val correlationId: UUID,
    val resultTtlSeconds: Long?,
    /** The client's `DP-Result-Page-Rows` (R-EP4) — how many rows `data_ready` carries inline. */
    val resultPageRows: Int? = null,
    val idempotencyKey: String?,
    val lakeAppendGrant: co.datapipelines.pipeline.LakeAppendGrant? = null,
    val lakeExecutionMetadata: co.datapipelines.pipeline.LakeExecutionMetadata? = null,
    /** The decoded `request_body` fixture (#1038) — never part of [parametersJson]. */
    val requestBody: StructuredBody = StructuredBody.Absent,
) {
    /** The surface-free half this launch carries into `application` (056/D6). */
    internal fun toLaunch(): ExecutionLaunch =
        ExecutionLaunch(
            pipelineId = pipelineId,
            pipelineVersion = pipelineVersion,
            pipeline = pipeline,
            userId = principal.userId,
            parameters = parameters,
            parametersJson = parametersJson,
            idempotencyKey = idempotencyKey,
            requestBody = requestBody,
        )
}

/**
 * Starts pipeline executions for the SSE endpoint (rest-api.md §6) — the one place the servlet
 * world meets the coroutine engine.
 *
 * ## What 056 moved out, and what stayed
 *
 * The version resolution, the parameter binding and the idempotency reservation were the half of
 * this class the MCP execute tool needed and could not reach, so they are now
 * [co.datapipelines.application.ExecutionLauncher] in `modules/application` — the decision is
 * taken once and both surfaces obey it. What remains here is genuinely servlet-shaped and stays:
 * the SSE emitter, the per-user stream cap, the per-run recording emitter, the follow-the-log
 * attach, and the coroutine hand-off. A class that returns an `SseEmitter` is a web class.
 *
 * ## Why a per-run [PipelineExecutor]
 * The executor takes its [EventEmitter] at construction, and the emitter captures per-execution
 * state (the stream, the correlation id, `triggered_via`). Building the executor per run through
 * dag's `pipelineExecutor(...)` factory is what keeps two concurrent executions' streams from
 * cross-wiring; the shared, `EventEmitter.NONE`-wired bean in `EngineConfiguration` exists only
 * as the bean-of-record `mcp-server`'s `@ConditionalOnBean` keys off — MCP runs never touch it,
 * going through [McpRecordingExecutionRunner]'s per-run pair instead (P7).
 *
 * ## Idempotency (§3.5)
 * The reservation is [co.datapipelines.application.ExecutionLauncher]'s and is claimed **before**
 * executing (that is the whole point of the `SET NX`). Its execution id is passed straight to the
 * executor via `ExecuteRequest.executionId`, so the idempotency store maps directly to the real
 * execution id with no alias layer. A retry comes back as [LaunchDecision.Attach] and follows the
 * original's events from the log ([SseLogStreamer.follow]) instead of re-executing.
 *
 * ## Failure semantics
 * Parameter binding runs **before** anything is reserved or streamed, so a bad request is a 400
 * with no execution and no reservation. A failure escaping `execute()` after events flowed has
 * already been reported on the stream as `pipeline_failed` / `execution_aborted`; before the first
 * event (the concurrency limit is the real case) the response is still uncommitted, so the
 * exception completes the emitter with error and the `@ControllerAdvice` renders the envelope.
 */
@Suppress("LongParameterList")
class ExecutionStreamLauncher(
    private val templateEngines: WorkspaceTemplateEngines,
    private val datasourceRegistry: DatasourceRegistry,
    private val stagingFactory: StagingFactory,
    private val writebackRunner: WritebackRunner,
    private val resultStore: ResultStore,
    private val cancellationRegistry: CancellationRegistry,
    private val cancellationFlags: CancellationFlags,
    private val executionSlots: ExecutionSlots,
    private val executorDispatcher: ExecutorDispatcher,
    private val executorConfig: ExecutorConfig,
    private val resultUrls: ResultUrlFactory,
    private val executorMetrics: ExecutorMetrics,
    /**
     * The live-progress sink (108 §D). Constructor-injected like [executorMetrics] and for the
     * same reason: this is a per-run executor, and a progress sink left at the factory default
     * would make the feature work in the bean-of-record — which nothing runs — and nowhere else.
     */
    private val executionProgress: ExecutionProgress,
    private val persistenceDispatcher: CoroutineDispatcher,
    private val streams: ExecutionStreamRegistry,
    private val eventLog: SseEventLog,
    private val streamer: SseLogStreamer,
    /**
     * #230 (P4): the subscriber re-judgement both stream shapes share — the live stream asks it
     * before every write (via the [ExecutionStream] it registers), the idempotent-retry follow
     * hands it the subscriber at attach.
     */
    private val authority: co.datapipelines.web.sse.ExecutionStreamAuthority,
    private val eventRepository: ExecutionEventRepository,
    private val executionRepository: ExecutionRepository,
    /** The cross-aggregate decision: resolve, bind, reserve (056/D6). */
    private val launcher: ExecutionLauncher,
    private val mapper: ObjectMapper,
    private val scope: CoroutineScope,
    /**
     * Test seam: builds the per-run executor. Null in production wiring, where [newExecutor]
     * assembles the real one from the shared collaborators; tests substitute a fake so the launch
     * flow (streams, alias, idempotency) is exercisable without staging and datasources.
     */
    private val executorFactory: ((WebEventEmitter) -> PipelineExecutor)? = null,
    /**
     * The composition port (design 2026-08-13-pipeline-node-type §4.1) this run's PIPELINE nodes
     * dispatch to. Passed through to the per-run executor; null only in module-slice wiring, where
     * a PIPELINE node fails `pipeline.node.child_execution_failed` ("not wired in this runtime").
     */
    private val subPipelineRunner: SubPipelineRunner? = null,
    /**
     * The SCRIPT-node collaborators (7c, #7) — handed to the per-run executor; null only in
     * module-slice wiring, where a SCRIPT node fails `pipeline.script.evaluation_failed`
     * ("not wired in this runtime"), exactly as [subPipelineRunner] fails a PIPELINE node.
     */
    private val scriptSupport: co.datapipelines.executor.ScriptSupport? = null,
    private val lakeAppendPort: co.datapipelines.pipeline.LakeAppendPort? = null,
    /**
     * (write-transactions §3.1) The write-set planner handed to each per-run executor — this
     * launcher serves INTERACTIVE roots, the runs a person or key starts. Null only in
     * module-slice wiring, where no run enrolls a local write transaction.
     */
    private val localWritePlanner: co.datapipelines.executor.LocalWritePlanner? = null,
    /**
     * #266 — the emitter's event recorder: the batched one in the application (PersistenceConfiguration),
     * null in module-slice wiring and unit tests, where the emitter's direct default applies.
     */
    private val eventRecorder: co.datapipelines.web.sse.ExecutionEventRecorder? = null,
    private val resultRetentionPolicy: co.datapipelines.executor.ResultRetentionPolicy? = null,
    private val resultBudgetTracker: co.datapipelines.executor.ResultBudgetTracker =
        co.datapipelines.executor.ResultBudgetTracker.NONE,
    /** #1288 — commits a run's success with the binding to its stored result; the application passes the metadata repository. */
    private val resultBindings: co.datapipelines.executor.ResultBindings = co.datapipelines.executor.ResultBindings.EXECUTION_OWNED,
    /** #1288 — the server-owned reuse policy; nothing a request carries reaches it, and the application's grants nothing. */
    private val resultSharing: co.datapipelines.executor.ResultSharing = co.datapipelines.executor.ResultSharing.NONE,
    /** #1288 — asked before a retry is attached to the original run; null only in module-slice wiring and unit tests. */
    private val results: co.datapipelines.executor.ExecutionResults? = null,
) {
    private val log = LoggerFactory.getLogger(ExecutionStreamLauncher::class.java)

    /** Starts — or attaches to — the execution, returning the SSE emitter to serve. */
    fun launch(request: ExecuteLaunch): SseEmitter {
        // §12.1 — the per-user concurrent stream cap, enforced where the streams live.
        // Check-then-register is not atomic: a bounded overshoot, documented on
        // ExecutionStreamRegistry.atStreamLimit (gate C, F11).
        if (streams.atStreamLimit(request.principal.userId)) {
            throw ApiErrors.streamLimitExceeded(streams.maxStreamsPerUser)
        }
        // Parameter binding and the reservation are the launcher's, in that order: a rejected
        // parameter is a 400 with no execution, no reservation and no stream.
        return when (val decision = launcher.decide(request.toLaunch())) {
            is LaunchDecision.Attach -> attachToOriginal(decision.executionId, request.principal)
            is LaunchDecision.Start -> startFresh(request, decision.executionId)
        }
    }

    /**
     * §3.5 — "a retried request with the same key returns the original execution instead of
     * re-executing". The original's events are served from the Redis log; if the original is
     * still running the stream follows it live. A log with no entry anymore (> 1h, §10.3) is
     * the same `410` the replay endpoint gives. The retry's own principal rides along (#230, P4):
     * the follow re-judges THIS subscriber before every event it serves.
     *
     * #324 — a log with no entry yet is NOT an expired log: the first entry is appended only
     * after the RUNNING row commits and the live send (#306's order), so a retry can land inside
     * that start window while the original is milliseconds — or up to the lifecycle write bound —
     * from its insert, and a `410` here would name an id that `GET /executions/{id}` cannot yet
     * resolve. The ROW decides: absent or still RUNNING (`completedAt == null`) means the original
     * is starting or running, and the attach becomes a FOLLOW — the streamer's give-up patience
     * (≥ 15 s, above the 10 s lifecycle write bound) is the wait for the log to appear, and it
     * runs on the streamer's scheduler, never on the servlet thread. Only a TERMINAL row has
     * truly finished and lost its log, and that keeps the 410 with the id (the reservation already
     * gave this caller the id) and `reason: event_log_expired`.
     *
     * #505 — the attach makes the ONE read of the log itself ([SseLogStreamer.load] — no boolean
     * pre-read that would consult the log a second time) and acts on all three answers: [ReplayRead.Log] follows;
     * [ReplayRead.Absent] is the row question above, unchanged; [ReplayRead.Unavailable] — Redis
     * did not answer, so nothing is known about the log — is `503 result.storage_unavailable`
     * with `reason: event_log_unavailable` ([ApiErrors.eventLogUnavailable]), thrown BEFORE any
     * stream is committed: a fault is neither an expiry nor a missing log, for a terminal and a
     * running original alike. The id is disclosed because the reservation already gave this
     * caller the id — the same grant the `410` path states.
     *
     * #1315 — the run's access pins are written with its row, so "no row" is not a refusal: it is the start window
     * above. The pins are then judged by the follow, once, before the first event it releases.
     */
    private fun attachToOriginal(
        executionId: UUID,
        principal: AuthenticatedPrincipal,
    ): SseEmitter {
        // The original's own access pins: an attach is a read of that run (#1288). A recorded run is judged here, before its
        // log is read; one with no row yet has no pins to judge (#1315), so the follow judges them before its first event.
        val admit: () -> Unit = { results?.requireAuthorized(executionId, ResultReaders.rest(principal)) }
        if (executionRepository.findById(principal.requireWorkspace().id, executionId) != null) admit()
        return when (val read = streamer.load(executionId)) {
            is ReplayRead.Log -> {
                streamer.follow(executionId, principal, admit)
            }

            is ReplayRead.Unavailable -> {
                throw ApiErrors.eventLogUnavailable(executionId.toString(), read.cause)
            }

            ReplayRead.Absent -> {
                val record = executionRepository.findById(principal.requireWorkspace().id, executionId)
                if (record == null || record.completedAt == null) {
                    return streamer.follow(executionId, principal, admit)
                }
                throw ApiException(
                    PipelineErrorCodes.Result.EXPIRED,
                    "The original execution '$executionId' finished and its event stream has expired; " +
                        "its record remains available via GET /executions/{id}.",
                    mapOf("execution_id" to executionId.toString(), "reason" to "event_log_expired"),
                )
            }
        }
    }

    @Suppress("LongMethod")
    private fun startFresh(
        request: ExecuteLaunch,
        executionId: UUID?,
    ): SseEmitter {
        var emitter: WebEventEmitter? = null
        val registeredStream = AtomicReference<ExecutionStream?>(null)
        val releaseAttempted = AtomicBoolean(false)
        val releaseNeverStarted = {
            if (emitter?.emittedAny() != true && releaseAttempted.compareAndSet(false, true)) {
                launcher.releaseNeverStarted(request.principal.userId, request.idempotencyKey, executionId)
            }
        }
        try {
            val workspaceId = request.principal.requireWorkspace().id
            val resolvedRetention = resolveRetention(request, workspaceId)
            val sse = SseEmitter(NEVER_TIMEOUT)
            val context =
                ExecutionContext(
                    pipelineId = request.pipelineId,
                    pipelineVersion = request.pipelineVersion,
                    userId = request.principal.userId,
                    executedByKeyKind = request.principal.executedByKeyKind(),
                    correlationId = request.correlationId,
                    triggeredVia = ExecutionTrigger.REST,
                    parametersJson = request.parametersJson,
                    workspaceId = workspaceId,
                )
            val eventEmitter =
                WebEventEmitter(
                    context = context,
                    stream = null,
                    streams = streams,
                    eventLog = eventLog,
                    eventRepository = eventRepository,
                    executionRepository = executionRepository,
                    persistenceDispatcher = persistenceDispatcher,
                    lifecycleWriteTimeout = Duration.ofSeconds(executorConfig.lifecycleWriteTimeoutSeconds.toLong()),
                    metrics = executorMetrics,
                    eventRecorder = eventRecorder,
                ) { onExecutionStarted(it, request, sse, registeredStream) }
            emitter = eventEmitter
            val executor = executorFactory?.invoke(eventEmitter) ?: newExecutor(eventEmitter, workspaceId)

            // Completion also owns cleanup when cancellation prevents the body from ever running.
            // The body's finally releases before a fatal error reaches the coroutine error boundary.
            scope
                .launch {
                    try {
                        runExecution(
                            executor,
                            request,
                            eventEmitter,
                            sse,
                            registeredStream,
                            executionId,
                            workspaceId,
                            resolvedRetention,
                            releaseNeverStarted,
                        )
                    } finally {
                        releaseNeverStarted()
                    }
                }.invokeOnCompletion { releaseNeverStarted() }
            return sse
        } catch (
            @Suppress("TooGenericExceptionCaught") error: Throwable,
        ) {
            releaseNeverStarted()
            throw error
        }
    }

    /** The stream registration + idempotency alias, at the first moment the real id exists. */
    private fun onExecutionStarted(
        executionId: UUID,
        request: ExecuteLaunch,
        sse: SseEmitter,
        registeredStream: AtomicReference<ExecutionStream?>,
    ) {
        // The stream carries its subscriber and the authority guard (#230, P4): every event and
        // heartbeat it serves is re-judged against the subscriber's CURRENT authority.
        val stream =
            ExecutionStream(
                executionId,
                request.principal.userId,
                sse,
                mapper,
                subscriber = request.principal,
                authority = authority,
            )
        registeredStream.set(stream)
        streams.register(stream)
    }

    @Suppress("LongParameterList")
    private suspend fun runExecution(
        executor: PipelineExecutor,
        request: ExecuteLaunch,
        emitter: WebEventEmitter,
        sse: SseEmitter,
        registeredStream: AtomicReference<ExecutionStream?>,
        executionId: UUID?,
        workspaceId: UUID,
        resolvedRetention: co.datapipelines.executor.ResolvedResultRetention?,
        releaseNeverStarted: () -> Unit,
    ) {
        try {
            val result =
                executor.execute(
                    ExecuteRequest(
                        pipelineId = request.pipelineId,
                        pipelineVersion = request.pipelineVersion,
                        pipeline = request.pipeline,
                        userId = request.principal.userId,
                        // The pipeline's workspace IS the execution's workspace (025 A5):
                        // runtime datasource resolution scopes by it, matching save-time
                        // validation. Same value the engine was built with, two lines up.
                        workspaceId = workspaceId,
                        parameters = request.parameters,
                        idempotencyKey = request.idempotencyKey,
                        resultTtlSeconds = request.resultTtlSeconds,
                        resultPageRows = request.resultPageRows,
                        correlationId = request.correlationId,
                        triggeredVia = ExecutionTrigger.REST,
                        executedByKeyKind = request.principal.executedByKeyKind(),
                        lakeAppendGrant = request.lakeAppendGrant,
                        lakeExecutionMetadata = request.lakeExecutionMetadata,
                        executionId = executionId,
                        requestBody = request.requestBody,
                        resolvedResultRetention = resolvedRetention,
                    ),
                )
            recordResultColumns(result, emitter)
        } catch (e: PipelineConcurrencyLimitException) {
            if (!emitter.emittedAny()) {
                failBeforeStart(sse, emitter, registeredStream.get(), e, releaseNeverStarted)
                return
            }
            log.debug("Execution refused concurrency after its events were streamed.")
        } catch (e: ExecutionAbortedException) {
            log.debug("Execution aborted ({}); the stream already carried the event.", e.reason.wire)
        } catch (e: DatapipelinesException) {
            // pipeline_failed / a setup failure was streamed when anything was emitted; otherwise
            // the response is still uncommitted and the advice renders the envelope.
            if (!emitter.emittedAny()) {
                failBeforeStart(sse, emitter, registeredStream.get(), e, releaseNeverStarted)
                return
            }
            log.debug("Execution ended with {} after its events were streamed.", e.code)
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Exception,
        ) {
            if (!emitter.emittedAny()) {
                failBeforeStart(sse, emitter, registeredStream.get(), e, releaseNeverStarted)
                return
            }
            log.error("Execution failed outside the executor's mapped paths.", e)
        } finally {
            emitter.executionIdOrNull()?.let(streams::close)
        }
    }

    private fun failBeforeStart(
        sse: SseEmitter,
        emitter: WebEventEmitter,
        stream: ExecutionStream?,
        error: Exception,
        releaseNeverStarted: () -> Unit,
    ) {
        releaseNeverStarted()
        if (stream == null) {
            emitter.executionIdOrNull()?.let(streams::withdraw)
            sse.completeWithError(error)
            return
        }
        // #1338 r8 (W2): read the fact from the stream itself, never only from emitter.emittedAny().
        // Only an unwritten stream may be completed with an HTTP error; one that already wrote
        // closes through its own authority gate (revoked cut if refused, plain end if still admitted).
        if (stream.tryWithdrawBeforeWrite()) {
            streams.withdraw(stream.executionId)
            sse.completeWithError(error)
        } else {
            streams.close(stream.executionId)
        }
    }

    /**
     * The §10.2 result-history columns (`result_row_count` / `result_size_bytes`).
     *
     * The emitter completes the row on the terminal event, which carries no result size, so these
     * land here — after `execute` returns the `resultRef` — described from the stored result
     * itself rather than inferred from the inline page (wrong for anything over one page). Without
     * them the cursor cannot tell "succeeded with a result" from "zero caller nodes". Bookkeeping
     * only: a failure here is logged, never fails the completed execution (dag-executor §10's
     * emitter policy applied to its sibling write).
     *
     * #905: the describe runs here; the write goes through the run's [emitter], which orders it
     * behind a RUNNING insert that outlived its bound (otherwise it would match no row) and logs a
     * write that matches no row or fails.
     */
    private fun recordResultColumns(
        result: ExecutionResult,
        emitter: WebEventEmitter,
    ) {
        val ref = result.resultRef ?: return
        runCatching {
            val view = resultStore.describe(ref) ?: return
            emitter.writeBehindUnconfirmedInsert(result.executionId, RESULT_COLUMNS_WRITE) {
                executionRepository.recordResult(result.executionId, view.totalRows, view.bytes, view.schema)
            }
        }.onFailure { log.warn("Result columns for execution {} not recorded.", result.executionId, it) }
    }

    /** #1287 — the run's trusted retention outcome, resolved once before its executor exists. */
    private fun resolveRetention(
        request: ExecuteLaunch,
        workspaceId: UUID,
    ): co.datapipelines.executor.ResolvedResultRetention? {
        val settings = request.pipeline.settings.result
        val policy =
            resultRetentionPolicy
                ?: if (settings?.isPolicyControlled == true) {
                    co.datapipelines.executor.ResultRetentionPolicy(executorConfig.result)
                } else {
                    return null
                }
        return try {
            policy.resolveForExecution(
                workspaceId = workspaceId,
                pipelineName = request.pipeline.name,
                bodyHash = request.lakeExecutionMetadata?.bodyHash,
                resultSettings = settings,
                callerRequestedTtlSeconds = request.resultTtlSeconds,
            )
        } catch (e: DatapipelinesException) {
            if (e.code == PipelineErrorCodes.Result.POLICY_UNAVAILABLE) {
                executorMetrics.resultPolicyRefused(
                    e.details["reason"]?.toString() ?: co.datapipelines.executor.ResultPolicyReasons.DATA_CLASS,
                )
            }
            throw e
        }
    }

    /**
     * One executor per run — see the class KDoc. The engine is the workspace's own (T24):
     * template resolution and the render caches are scoped to it.
     */
    private fun newExecutor(
        emitter: WebEventEmitter,
        workspaceId: UUID,
    ): PipelineExecutor =
        pipelineExecutor(
            templateEngine = templateEngines.engineFor(workspaceId),
            datasourceRegistry = datasourceRegistry,
            stagingFactory = stagingFactory,
            writebackRunner = writebackRunner,
            resultStore = resultStore,
            eventEmitter = emitter,
            cancellationRegistry = cancellationRegistry,
            cancellationFlags = cancellationFlags,
            executionSlots = executionSlots,
            dispatcher = executorDispatcher,
            config = executorConfig,
            resultUrls = resultUrls,
            metrics = executorMetrics,
            progress = executionProgress,
            subPipelineRunner = subPipelineRunner,
            scripts = scriptSupport,
            lakeAppendPort = lakeAppendPort,
            localWritePlanner = localWritePlanner,
            resultRetentionPolicy = resultRetentionPolicy ?: co.datapipelines.executor.ResultRetentionPolicy(executorConfig.result),
            resultBudgetTracker = resultBudgetTracker,
            resultBindings = resultBindings,
            resultSharing = resultSharing,
        )

    private companion object {
        const val NEVER_TIMEOUT = 0L
    }
}

/**
 * D11 — the credential kind an execution is attributed to: the presented API key's kind when
 * one authenticated this request, null for a session. The ONE derivation every launcher uses —
 * this one (a `user` key over MCP) and the published-endpoint serve path (an `endpoint` key,
 * #215 A.5) — so no launcher hard-codes a kind the credential does not have.
 */
internal fun AuthenticatedPrincipal.executedByKeyKind(): ExecutedByKeyKind? = keyKind?.let { ExecutedByKeyKind.fromWire(it.wire) }

/**
 * #905 — the result-history write's name in the emitter's WARNs (`WebEventEmitter.writeBehindUnconfirmedInsert`),
 * shared by the three surfaces that record it (this launcher, `RecordingExecutionRunner`, `SubPipelineExecutionRunner`).
 */
internal const val RESULT_COLUMNS_WRITE = "result columns write"
