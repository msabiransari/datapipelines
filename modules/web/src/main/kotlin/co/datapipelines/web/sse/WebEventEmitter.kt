package co.datapipelines.web.sse

import co.datapipelines.events.DataReady
import co.datapipelines.events.EventEmitter
import co.datapipelines.events.ExecutionAborted
import co.datapipelines.events.ExecutionEvent
import co.datapipelines.events.ExecutionStarted
import co.datapipelines.events.PipelineCompleted
import co.datapipelines.events.PipelineFailed
import co.datapipelines.events.SseEventType
import co.datapipelines.executor.ExecutedByKeyKind
import co.datapipelines.executor.ExecutionEventRepository
import co.datapipelines.executor.ExecutionRecord
import co.datapipelines.executor.ExecutionRepository
import co.datapipelines.executor.ExecutionStatus
import co.datapipelines.executor.ExecutionTrigger
import co.datapipelines.executor.ExecutorMetrics
import co.datapipelines.executor.SettledChild
import co.datapipelines.persistence.FailureShape
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.time.Duration
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Everything one execution needs recorded that the executor does not know (rest-api §10.2,
 * metadata-db §4.6).
 *
 * `triggered_via`, `executed_by` and `executed_by_key_kind` are **not** on the event wire — `ExecuteRequest` carries them
 * and only the surface that built it knows them — so they are captured here, per execution, and
 * used when the `RUNNING` row is inserted.
 */
data class ExecutionContext(
    val pipelineId: UUID,
    val pipelineVersion: Int,
    val userId: UUID,
    val correlationId: UUID,
    val triggeredVia: ExecutionTrigger,
    val parametersJson: String,
    /**
     * The workspace this execution runs in — its pipeline's workspace (design §5.3). Carried
     * explicitly because the emitter only ever sees EVENTS, never the request or the node
     * context (the `EventEmitter` port is a single `emit(event)`), so the `workspaceId` the
     * request/context types carry since 025 A5 cannot reach it. It scopes the execution-row
     * read that derives an aborted execution's duration (`findById` is workspace-scoped).
     */
    val workspaceId: UUID,
    /**
     * Composition lineage (metadata-db §4.6, V3): set only on a child execution spawned by a
     * PIPELINE node — null on roots, which persist `root_execution_id = execution_id`.
     */
    val parentExecutionId: UUID? = null,
    val parentNodeId: String? = null,
    val rootExecutionId: UUID? = null,
    /** D11 — the credential kind behind [userId] when a key started the run; null for a session. */
    val executedByKeyKind: ExecutedByKeyKind? = null,
    /** The receiving execution carries a relay identity in its serialized input and start event. */
    val protectIdentity: Boolean = false,
)

/**
 * The hub every execution event passes through (dag-executor.md §10).
 *
 * One instance per execution. It does four things, in this order, for every event:
 *
 * 1. **Projects** the executor event onto its wire payload, stamping `correlation_id` on all of
 *    them ([SseEventProjection] — carry-forward #1).
 * 2. **Streams** it to the live SSE consumer, if one is still attached. Never blocks on the
 *    reader and never throws for "nobody is listening" (dag-executor §10).
 * 3. **Persists** it: the durable `execution_events` row (7 days, `dag`'s repository) and the
 *    1-hour Redis replay log (`web`'s, §5.9).
 * 4. **Drives the execution record**: `ExecutionRepository.create` on `execution_started` —
 *    which is where the execution id first becomes known, since `PipelineExecutor.execute` mints
 *    it internally — and `ExecutionRepository.complete` on the terminal event.
 *
 * For `execution_started` alone the record's RUNNING row (step 4's first half) moves IN FRONT of
 * the live send (step 2): an id must never reach a client before the id resolves (#306). The
 * started hook still runs before all of it — it is where the launcher registers the stream, so
 * `execution_started` itself reaches the client. #306: a client that cancels or reads on the id
 * the moment the first frame lands is answered 204 / 200, never `404 result.execution_not_found`
 * — the row is committed before the frame that carries the id exists.
 *
 * ## Dispatching
 * Steps 3 and 4 are blocking JDBC and Redis calls, and `emit` is invoked **on the executor's own
 * bounded dispatcher** (dag-executor §15.2 — a pool sized for SQL work, not for the surface's
 * bookkeeping). The execution row's writes run under [persistenceDispatcher], a pool `web` owns;
 * the event's row and replay-log entry go through [eventRecorder] — since #266 the batching
 * writers, which share one commit across concurrent executions and run their direct fallback on
 * that same pool. Each `emit` still AWAITS its own persistence before returning, which is what
 * preserves event order: the executor calls `emit` sequentially, the writers are FIFO per
 * execution, so an awaited hand-off cannot reorder. Fire-and-forget would be faster and would let
 * `data_ready` land in the table before `pipeline_completed` (the #266 ruling keeps it awaited).
 *
 * Persistence that has STARTED runs to its end even if the execution is cancelled meanwhile, and
 * the cancellation is then rethrown — the shape the single blocking hop always had. It is bounded:
 * the recorder waits at most twice `record-max-wait-ms` per store (dag-executor §10).
 *
 * ## The lifecycle writes' own bound (#311)
 * The RUNNING insert and the terminal UPDATE are single direct statements, and a statement timeout
 * cannot reach a server that never answers (measured: pgjdbc's `queryTimeout` timer cannot deliver
 * its cancel to a paused Postgres). Both writes are therefore bounded at the CALLER by
 * [lifecycleWriteTimeout] — `emit` hands the statement to [persistenceDispatcher] and waits at most
 * the bound; past it the caller returns, the statement keeps running on the pool thread and may
 * still land when the database recovers (the #266 direct-fallback precedent). The statements also
 * carry a JDBC `queryTimeout` of the same bound (`ExecutionRepository`) so the common case — a
 * database that answers slowly — is cancelled at the statement and frees its thread. What each
 * timeout means is stated where it is caught: a RUNNING insert past the bound is `recorded = false`
 * (fail-closed for scheduled runs, WARN-and-continue for interactive ones), a terminal UPDATE past
 * it is counted (`datapipelines.executions.lifecycle_write_failed`) — never a fabricated COMPLETED.
 *
 * ## A terminal write never overtakes its unconfirmed insert (#325)
 * The two writes are dispatched separately, so without an order between them a terminal UPDATE
 * could reach the database BEFORE a RUNNING insert that outlived its bound: 0 rows updated, then
 * the late insert lands RUNNING and the stale sweep marks it ABORTED for a run whose client saw it
 * complete. The emitter therefore keeps the unconfirmed insert's completion handle, and the
 * terminal step registers its UPDATE as a continuation of it instead of dispatching it: the
 * insert lands → the UPDATE is dispatched as a task on [persistenceDispatcher]; the insert fails →
 * the UPDATE is dropped with one WARN (there is no row to complete). No pool thread ever waits for
 * the insert, and the terminal emit adds no second wait — it counts the write once as
 * unconfirmed and returns. A deferred UPDATE that fails or matches no row is logged, not counted
 * again. A fail-closed (scheduled) run never reaches a terminal event, so a late insert of its own
 * is still the stale sweep's to reap.
 *
 * The run's result-history write (`ExecutionRepository.recordResult`, issued by the surface after
 * `execute` returns) follows the same rule through [writeBehindUnconfirmedInsert] (#905): behind a
 * pending insert it would match 0 rows. It needs no order against the terminal UPDATE, which keeps
 * recorded result columns.
 *
 * ## Failure policy
 * A persistence failure is logged and **swallowed** — deliberately, and only here. dag-executor
 * §10 requires the emitter never to throw: an exception raised inside `emit` propagates into the
 * executor's coroutine and would fail an execution whose SQL all succeeded, because a bookkeeping
 * row could not be written. The live stream and the durable row are independent for the same
 * reason: losing one must not cost the other. The one exception is the fail-closed rule below.
 */
class WebEventEmitter(
    private val context: ExecutionContext,
    private val stream: ExecutionStream?,
    private val streams: ExecutionStreamRegistry,
    private val eventLog: SseEventLog,
    private val eventRepository: ExecutionEventRepository,
    private val executionRepository: ExecutionRepository,
    private val persistenceDispatcher: CoroutineDispatcher,
    /**
     * #311 — the bound on the two direct lifecycle writes (the RUNNING insert, the terminal
     * UPDATE), from `datapipelines.executor.lifecycle-write-timeout-seconds`. `emit` waits at most
     * this long for each; past it the caller returns and the statement keeps running on
     * [persistenceDispatcher] (see the class KDoc). [Duration.ZERO] — the default every direct
     * construction gets — means unbounded, the pre-#311 shape; the application passes the key's
     * value through [co.datapipelines.executor.ExecutorConfig].
     */
    private val lifecycleWriteTimeout: Duration = Duration.ZERO,
    /**
     * #311 — counts `datapipelines.executions.lifecycle_write_failed` when the terminal UPDATE
     * fails or does not return within [lifecycleWriteTimeout], or is ordered behind a RUNNING insert
     * that did not (#325): the row's outcome is unconfirmed, and the counter is how an operator
     * tells that apart from silence. Null in
     * direct constructions that carry no metrics; the application passes `ExecutorMetrics`.
     */
    private val metrics: ExecutorMetrics? = null,
    /**
     * #9 A14 — the scheduled path's FAIL-CLOSED rule (scheduler design revision §2.1). When true, a
     * `pipeline_executions` RUNNING row that cannot be written stops the execution before its
     * first node: [emit] of `execution_started` throws [ExecutionRecordUnwritableException] into
     * the executor, which unwinds before staging is even created. That is what lets the scheduler
     * treat "no execution row" as "no node ran". False (every interactive surface): the insert
     * failure is logged and the run goes on, exactly as §10's never-throw policy says.
     *
     * #1288 — a run that stores a caller result follows this rule on EVERY surface: its success is a binding to the
     * stored content, committed on this very row, so without the row it could compute and never deliver. What is left
     * of log-and-continue is the run with no caller result.
     */
    private val failClosedOnRecord: Boolean = false,
    /**
     * #266 — where the event's durable row and replay-log entry go. Defaults to the direct path —
     * one write per event per store on [persistenceDispatcher], the shape before #266 and the one
     * `datapipelines.persistence.enabled: false` restores; the application passes the batched
     * recorder. Not function-typed, and placed before the two hooks, so [onExecutionStarted] stays
     * the last parameter (see its note).
     */
    eventRecorder: ExecutionEventRecorder? = null,
    /**
     * #9 — invoked with the execution id once its RUNNING row is durably written (after
     * [onExecutionStarted], which runs BEFORE persistence). The scheduler's adapter waits on it to
     * report "started" only for a recorded execution. A failing hook is logged, never thrown.
     */
    private val onRecorded: (UUID) -> Unit = {},
    /**
     * Invoked with the executor-minted execution id the moment `execution_started` is seen — the
     * first point any code outside the executor learns it, before the RUNNING row (#306) and
     * before the send. The execute launcher uses this to register the live stream and rebind the
     * idempotency reservation (which had to be claimed *before* the id existed) onto the real id;
     * see `ExecutionStreamLauncher`.
     *
     * Keep it the LAST parameter: callers pass it as a trailing lambda, and Kotlin binds a trailing
     * lambda to whichever function-typed parameter is last. #9 once appended [onRecorded] after it,
     * which silently moved the launcher's stream registration after persistence — the live stream
     * lost `execution_started` (`WebEventEmitterTest` pins the order now).
     */
    private val onExecutionStarted: (UUID) -> Unit = {},
) : EventEmitter {
    private val log = LoggerFactory.getLogger(WebEventEmitter::class.java)
    private val eventRecorder: ExecutionEventRecorder =
        eventRecorder ?: DirectEventRecorder(eventRepository, eventLog, persistenceDispatcher)
    private val projection = SseEventProjection(context.correlationId)
    private val executionId = AtomicReference<UUID?>(null)
    private val nextEventId =
        java.util.concurrent.atomic
            .AtomicInteger(0)
    private val emitted =
        java.util.concurrent.atomic
            .AtomicBoolean(false)

    /**
     * #325 — the completion handle of a RUNNING insert that outlived [lifecycleWriteTimeout] (null
     * when the insert was confirmed, failed within the bound, or the bound is off). The terminal
     * UPDATE is ordered behind it (class KDoc).
     */
    private val unconfirmedInsert = AtomicReference<Deferred<*>?>(null)
    private val requiresConfirmedRecord =
        java.util.concurrent.atomic
            .AtomicBoolean(false)
    private val confirmedCompletion =
        java.util.concurrent.atomic
            .AtomicBoolean(false)

    /** The execution id, once `execution_started` has been seen. Null before that. */
    fun executionIdOrNull(): UUID? = executionId.get()

    /**
     * True once any event has passed through [emit]. The launcher reads this to decide whether a
     * failure escaping `execute()` can still become an HTTP error response (nothing sent → the
     * stream's response is uncommitted) or must simply close the stream (events already flowed).
     */
    fun emittedAny(): Boolean = emitted.get()

    override suspend fun emit(event: ExecutionEvent) {
        emitted.set(true)
        if (event is ExecutionStarted) {
            requiresConfirmedRecord.set(failClosedOnRecord || event.storesCallerResult)
            // The hook runs BEFORE everything: it is where the launcher registers this execution's
            // stream (the executor mints the id, so registration cannot happen earlier).
            executionId.set(event.executionId)
            runCatching { onExecutionStarted(event.executionId) }
                .onFailure { log.warn("onExecutionStarted hook failed for execution {}.", event.executionId, it) }
            // #306 — the RUNNING row is committed BEFORE the first frame: the event's own payload
            // carries the execution id, and a client that cancels or reads on that id the moment the
            // frame lands must be answered 204/200, never `404 result.execution_not_found`. The
            // scheduler's start barrier waits on `onRecorded`, which still fires right after the
            // insert — the row now also precedes every event row AND every frame.
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) {
                val recorded = createExecutionRow(event)
                if (!recorded && requiresConfirmedRecord.get()) {
                    // Nothing was sent and nothing ran: the surface answers this as a run that never started.
                    emitted.set(false)
                    throw ExecutionRecordUnwritableException(event.executionId)
                }
                if (recorded) {
                    runCatching { onRecorded(event.executionId) }
                        .onFailure { log.warn("onRecorded hook failed for execution {}.", event.executionId, it) }
                }
            }
            currentCoroutineContext().ensureActive()
        }
        if (event.isProvisional()) {
            // #1035 R2: a child's provisional completion is NOT a history event on any surface. It claims SUCCESS for
            // writes no one has made durable yet; the row keeps its stats pending and the family's root settlement
            // publishes the child's terminal event with the root's final outcome ([publishSettledChildren]). No
            // event id is spent, so the settlement event continues the child's sequence without a gap.
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) { completeExecutionRow(event) }
            currentCoroutineContext().ensureActive()
            return
        }
        if (!confirmBeforeEmit(event)) return
        val target = stream ?: streams.find(event.executionId)
        // The counter lives on the emitter, not on the stream: `event_id` is monotonic **per
        // execution** (§6.3/§6.7) and the durable record's UNIQUE (execution_id, event_id)
        // constraint says so too. Events keep flowing while no consumer is attached (§10), so a
        // counter owned by a stream would restart — or vanish — exactly when nobody is watching.
        val eventId = nextEventId.incrementAndGet()
        val name = projection.eventName(event)
        val payload = projection.payload(event)

        if (target != null) {
            target.send(name, eventId, payload)
            if (event.isTerminalOnTheWire()) target.markTerminal(name)
        }

        // The refusal point the single `withContext(persistenceDispatcher)` hop always had: an emit on
        // an already-cancelled job persists nothing (PipelineExecutor.emitTerminal's NonCancellable is
        // what keeps the terminal emit out of this case).
        currentCoroutineContext().ensureActive()
        // Once started, the writes finish — as the blocking hop's did — and a cancellation that
        // landed meanwhile is rethrown afterwards, as the hop's completion rethrew it.
        withContext(NonCancellable) { persist(event, eventId, name, payload) }
        currentCoroutineContext().ensureActive()
    }

    private suspend fun confirmBeforeEmit(event: ExecutionEvent): Boolean {
        if (event.completesTheRow()) {
            val confirmed = withContext(NonCancellable) { completeExecutionRow(event) }
            if (event is PipelineCompleted && confirmed) confirmedCompletion.set(true)
            return confirmed || !requiresConfirmedRecord.get()
        }
        return event !is DataReady || !requiresConfirmedRecord.get() || confirmedCompletion.get()
    }

    private suspend fun persist(
        event: ExecutionEvent,
        eventId: Int,
        name: String,
        payload: Map<String, Any?>,
    ) {
        // The execution row already exists: for `execution_started` it was persisted before the
        // send (#306), and every other event arrives after it — `execution_events.execution_id` is
        // a foreign key onto pipeline_executions (metadata-db §4.7).
        eventRecorder.record(
            RecordedEvent(
                event.executionId,
                eventId,
                event.type,
                name,
                event.timestamp,
                payload,
                // Every event's durable row carries the root's identity scope, not only
                // execution_started's: the terminal rows and the settled children's history hold
                // the same resolved parameters (#1124, U9). The start row is no longer special.
                protectIdentity = context.protectIdentity,
            ),
        )
    }

    /**
     * Inserts the RUNNING row; false when the insert failed or did not return within
     * [lifecycleWriteTimeout] (logged either way — the false drives the fail-closed rule).
     */
    private suspend fun createExecutionRow(event: ExecutionStarted): Boolean =
        runCatching {
            withinLifecycleBound {
                executionRepository.create(recordFor(event), protectIdentity = context.protectIdentity, admission = event.admission)
            }
        }.onFailure {
            if (it is LifecycleWriteUnconfirmedException) unconfirmedInsert.set(it.pending)
            reportLifecycleWriteFailure(event.executionId, "not created", "not written yet", it)
        }.isSuccess

    private fun recordFor(event: ExecutionStarted) =
        ExecutionRecord(
            executionId = event.executionId,
            pipelineId = context.pipelineId,
            pipelineVersion = context.pipelineVersion,
            status = ExecutionStatus.RUNNING,
            parametersJson = context.parametersJson,
            executedBy = context.userId,
            executedByKeyKind = context.executedByKeyKind,
            triggeredVia = context.triggeredVia,
            correlationId = context.correlationId,
            startedAt = event.startedAt,
            parentExecutionId = context.parentExecutionId,
            parentNodeId = context.parentNodeId,
            rootExecutionId = context.rootExecutionId,
            resultReferenceRequired = event.storesCallerResult,
            resultAccess = event.resultAccess,
        )

    /**
     * The two lifecycle writes' caller-side bound (#311): hands [block] to [persistenceDispatcher]
     * and waits at most [lifecycleWriteTimeout]. Past the bound the WAIT returns — the statement
     * keeps running on the pool thread and may still land when the database recovers — and the
     * caller is told via [LifecycleWriteUnconfirmedException] so it can state the outcome honestly;
     * the exception carries the statement's completion handle (#325: the terminal UPDATE is ordered
     * behind an unconfirmed insert's).
     * Unbounded ([Duration.ZERO]) keeps the plain blocking hop, the pre-#311 shape every direct
     * construction gets. The statements themselves carry the same bound as a JDBC `queryTimeout`
     * (`ExecutionRepository`), so a database that answers slowly is cancelled at the statement and
     * frees its thread; one that never answers is what this caller-side bound is for — measured,
     * a statement timeout cannot reach a paused Postgres.
     */
    private suspend fun <T> withinLifecycleBound(block: () -> T): T {
        if (lifecycleWriteTimeout.isZero()) return withContext(persistenceDispatcher) { block() }
        val done = CompletableDeferred<T>()
        persistenceDispatcher.dispatch(EmptyCoroutineContext) {
            runCatching { block() }.fold(onSuccess = done::complete, onFailure = done::completeExceptionally)
        }
        return withTimeoutOrNull(lifecycleWriteTimeout.toMillis()) { done.await() }
            ?: throw LifecycleWriteUnconfirmedException(lifecycleWriteTimeout, done)
    }

    /**
     * The single terminal UPDATE (metadata-db §4.6), bounded (#311).
     *
     * `data_ready` follows `pipeline_completed` and is not itself terminal, so the row is completed
     * on `pipeline_completed` and the result columns are filled by the caller afterwards from
     * `ExecutionResult` — the event carries no size, and inventing one from the inline page would
     * be wrong for any result larger than a page.
     *
     * A failure — or a write that outlives [lifecycleWriteTimeout] — is counted
     * (`datapipelines.executions.lifecycle_write_failed`) and logged with the execution id. Never a
     * fabricated COMPLETED: an unconfirmed write is reported as unconfirmed, which is also why
     * nothing retries it here (a retry would double the wait and park a second pool thread on the
     * same hung database); an unconfirmed UPDATE may still land when the database recovers.
     *
     * Behind an unconfirmed RUNNING insert (#325) the UPDATE is not dispatched here at all: it is
     * registered as that insert's continuation ([completeBehindUnconfirmedInsert]).
     */
    private suspend fun completeExecutionRow(event: ExecutionEvent): Boolean {
        val (status, failedNodeId, errorJson) =
            when (event) {
                is PipelineCompleted -> {
                    Triple(ExecutionStatus.SUCCESS, null, null)
                }

                is PipelineFailed -> {
                    // 057: error_json is the SAME error object the wire carried — the projected
                    // map, not a bare serialization of the executor's record — so `GET
                    // /executions/{id}`, the detail page and MCP `executions_get` all read what
                    // the live stream showed, `user_message`/`doc_url`/`correlation_id` included.
                    val errorJson = SseJson.mapper.writeValueAsString(projection.errorPayload(event.error))
                    Triple(event.status, event.failedNodeId, errorJson)
                }

                is ExecutionAborted -> {
                    Triple(ExecutionStatus.ABORTED, null, null)
                }

                else -> {
                    return false
                }
            }
        // 072 §0.5: the row's `parameters_json` becomes the FULLY RESOLVED Context the nodes saw —
        // org config, platform keys, parameters, inputs and every calculator output. SseJson's
        // mapper, not ExecutorJson's: the Context holds java.time values, and the one that cannot
        // serialize them is exactly how execution_started went missing from the durable record
        // once before (T36). A serialization failure leaves the insert-time value in place rather
        // than losing the terminal UPDATE with it.
        val contextJson = contextSnapshotOf(event).takeIf { it.isNotEmpty() }?.let { serializedContext(event.executionId, it) }
        // Everything that can throw — the stats serialization, the aborted duration's row read — runs
        // where the UPDATE runs (inside the bound's runCatching, or deferred after the late insert
        // has landed), so it can never escape emit.
        return writeTerminalRow(event.executionId, terminalUpdate(event, status, failedNodeId, errorJson, contextJson))
    }

    private fun nodeStatsOf(event: ExecutionEvent) =
        when (event) {
            is PipelineCompleted -> event.nodeStats
            is PipelineFailed -> event.nodeStats
            is ExecutionAborted -> event.nodeStats
            else -> emptyList()
        }

    private fun contextSnapshotOf(event: ExecutionEvent) =
        when (event) {
            is PipelineCompleted -> event.contextSnapshot
            is PipelineFailed -> event.contextSnapshot
            is ExecutionAborted -> event.contextSnapshot
            else -> emptyMap()
        }

    /** The terminal write of [completeExecutionRow], deferred so everything that can throw runs where the UPDATE runs. */
    private fun terminalUpdate(
        event: ExecutionEvent,
        status: ExecutionStatus,
        failedNodeId: String?,
        errorJson: String?,
        contextJson: String?,
    ): () -> Boolean =
        if (event.isProvisional()) {
            // #1035: a child of an enrolled family — stats and Context are kept, the row stays RUNNING
            // (pending) until the root's terminal write settles the whole family at once.
            {
                executionRepository.completeProvisionally(
                    event.executionId,
                    SseJson.mapper.writeValueAsString(nodeStatsOf(event)),
                    contextJson,
                    protectIdentity = context.protectIdentity,
                )
            }
        } else {
            {
                val updated =
                    executionRepository.complete(
                        executionId = event.executionId,
                        status = status,
                        completedAt = event.timestamp,
                        durationMs = durationMsOf(event),
                        nodeStatsJson = SseJson.mapper.writeValueAsString(nodeStatsOf(event)),
                        failedNodeId = failedNodeId,
                        errorJson = errorJson,
                        contextJson = contextJson,
                        protectIdentity = context.protectIdentity,
                        resultRowCount = (event as? PipelineCompleted)?.resultRowCount,
                        resultSizeBytes = (event as? PipelineCompleted)?.resultSizeBytes,
                        resultUnavailable = (event as? PipelineCompleted)?.resultUnavailable == true,
                    )
                // The root's terminal write is the family's one settlement moment; the sweep repeats it for a
                // root whose instance died before this line.
                if (updated && event.settlesFamilyOnWrite()) {
                    publishSettledChildren(event, executionRepository.settleFamiliesDetailed(event.executionId))
                }
                updated
            }
        }

    /**
     * The terminal UPDATE's dispatch: bounded, as #311 made it — or, behind a RUNNING insert that outlived
     * its bound, ordered behind that insert (#325).
     */
    private suspend fun writeTerminalRow(
        executionId: UUID,
        update: () -> Boolean,
    ): Boolean {
        val insert = pendingInsert()
        if (insert != null) {
            completeBehindUnconfirmedInsert(insert, executionId, update)
            return false
        }
        return runCatching {
            withinLifecycleBound(update)
        }.onSuccess { updated -> if (!updated) reportTerminalRowMissing(executionId) }
            .onFailure {
                metrics?.lifecycleWriteFailed()
                reportLifecycleWriteFailure(executionId, "not completed", "left RUNNING for the stale sweep", it)
            }.getOrDefault(false)
    }

    /**
     * #325 — the terminal UPDATE ordered behind a RUNNING insert that outlived its bound. Nothing
     * waits: the write is counted ONCE as unconfirmed (the existing "did not return within" WARN)
     * and [update] is registered on the insert's completion handle. The continuation runs on the
     * thread that completed the insert (or here, if it completed meanwhile) and only DISPATCHES —
     * never runs — the UPDATE as a task on [persistenceDispatcher]: the insert landed → the UPDATE
     * runs there (its own failure or 0 rows is one WARN, not a second count); the insert failed →
     * the UPDATE is dropped with one WARN. An aborted run's duration is read in that task, after
     * the row exists. The continuation is [runBehindInsert], the one [writeBehindUnconfirmedInsert]
     * registers too.
     */
    private fun completeBehindUnconfirmedInsert(
        insert: Deferred<*>,
        id: UUID,
        update: () -> Boolean,
    ) {
        metrics?.lifecycleWriteFailed()
        reportLifecycleWriteFailure(
            id,
            "not completed",
            "ordered behind its unconfirmed RUNNING insert",
            LifecycleWriteUnconfirmedException(lifecycleWriteTimeout),
        )
        runBehindInsert(insert, id, TERMINAL_UPDATE, update)
    }

    /**
     * #905 — a later write to this execution's row (the §10.2 result-history columns,
     * `ExecutionRepository.recordResult`) under the rule the terminal UPDATE follows (#325): with no
     * RUNNING insert pending, [write] runs here, on the caller's thread, as such writes always did;
     * behind a RUNNING insert that outlived [lifecycleWriteTimeout] it is registered on that insert's
     * completion handle and, once the insert lands, runs once as a task on [persistenceDispatcher] —
     * dropped with one WARN when the insert failed. Never waits for a pending insert, never throws, never counts
     * `lifecycle_write_failed` (the run's terminal UPDATE already counted the unconfirmed insert).
     * [write] returning false (0 rows updated) or throwing is one WARN naming the execution id and
     * [what], wherever it ran.
     *
     * Only the database write belongs in [write]: anything the caller can compute itself (describing
     * the stored result) stays on its own thread.
     */
    fun writeBehindUnconfirmedInsert(
        executionId: UUID,
        what: String,
        write: () -> Boolean,
    ) {
        val insert = pendingInsert()
        if (insert == null) {
            runRowWrite(executionId, what, write)
        } else {
            runBehindInsert(insert, executionId, what, write)
        }
    }

    /**
     * #325 — the unconfirmed RUNNING insert a write must wait for, or null. A late insert that has
     * landed by now is a confirmed one (the write proceeds as usual); one still running, or one that
     * failed late (a failed Deferred reads as cancelled), is returned.
     */
    private fun pendingInsert(): Deferred<*>? = unconfirmedInsert.get()?.takeIf { !it.isCompleted || it.isCancelled }

    /**
     * #325/#905 — the ONE continuation behind an unconfirmed RUNNING insert. It runs on the thread
     * that completed the insert (or here, if it completed meanwhile) and only DISPATCHES — never
     * runs — [write] as a task on [persistenceDispatcher]: the insert landed → [write] runs there via
     * [runRowWrite]; the insert failed → [write] is dropped with one WARN.
     */
    private fun runBehindInsert(
        insert: Deferred<*>,
        id: UUID,
        what: String,
        write: () -> Boolean,
    ) {
        insert.invokeOnCompletion { insertFailure ->
            if (insertFailure != null) {
                log.warn(
                    "pipeline_executions row for execution {} was never created (error={} sql_state={}) — its {} is dropped.",
                    id,
                    insertFailure.javaClass.simpleName,
                    FailureShape.sqlState(insertFailure),
                    what,
                )
            } else {
                // A completion handler must not throw: a pool that refuses the task is one WARN.
                runCatching { persistenceDispatcher.dispatch(EmptyCoroutineContext) { runRowWrite(id, "deferred $what", write) } }
                    .onFailure {
                        log.warn(
                            "pipeline_executions row for execution {}: its deferred {} could not be dispatched: error={}",
                            id,
                            what,
                            it.javaClass.simpleName,
                        )
                    }
            }
        }
    }

    /** One row write whose outcome is logged, never counted or thrown: 0 rows or a failure is one WARN. */
    private fun runRowWrite(
        executionId: UUID,
        what: String,
        write: () -> Boolean,
    ) {
        runCatching(write)
            .onSuccess { updated ->
                if (!updated) {
                    log.warn("pipeline_executions row for execution {} not found by its {} (0 rows updated).", executionId, what)
                }
            }.onFailure {
                log.warn(
                    "pipeline_executions row for execution {} not written by its {}: error={} sql_state={}",
                    executionId,
                    what,
                    it.javaClass.simpleName,
                    FailureShape.sqlState(it),
                )
            }
    }

    /**
     * The UPDATE matched no row: the RUNNING insert never landed (failed inside its bound). Counted like a
     * failed terminal write; nothing here fabricates a COMPLETED. An insert that outlived its bound never
     * reaches this point — its UPDATE is ordered behind it (#325).
     */
    private fun reportTerminalRowMissing(executionId: UUID) {
        metrics?.lifecycleWriteFailed()
        log.warn(
            "pipeline_executions row for execution {} not found at completion (0 rows updated).",
            executionId,
        )
    }

    /** Class and SQLState only (observability §3.4G): the driver's message quotes the statement. */
    private fun reportLifecycleWriteFailure(
        executionId: UUID,
        what: String,
        pastBound: String,
        failure: Throwable,
    ) {
        if (failure is LifecycleWriteUnconfirmedException) {
            log.warn(
                "pipeline_executions row for execution {} did not return within {} — {}.",
                executionId,
                lifecycleWriteTimeout,
                pastBound,
            )
        } else {
            log.warn(
                "pipeline_executions row for execution {} {}: error={} sql_state={}",
                executionId,
                what,
                failure.javaClass.simpleName,
                FailureShape.sqlState(failure),
            )
        }
    }

    private fun durationMsOf(event: ExecutionEvent): Long =
        when (event) {
            is PipelineCompleted -> event.durationMs

            is PipelineFailed -> event.durationMs

            // `execution_aborted` carries no duration; derive it from the row's own start instant
            // rather than writing null — metadata-db §8.3 (F1) requires every terminal row to
            // carry one, so a consumer never has to special-case the aborted shape.
            else -> abortedDurationMs(event.executionId, event)
        }

    /**
     * The context snapshot serialized for the terminal row (#336 D5): a failure is one WARN —
     * the designed degradation (the row keeps its insert-time value) still says so, because a
     * terminal record that silently kept stale parameters looked exactly like a fresh one.
     */
    private fun serializedContext(
        executionId: UUID,
        snapshot: Map<String, Any?>,
    ): String? =
        runCatching { SseJson.mapper.writeValueAsString(snapshot) }
            .onFailure {
                log.warn(
                    "execution {} context snapshot could not be serialized — the row keeps its" +
                        " insert-time parameters: error={} sql_state={}",
                    executionId,
                    FailureShape.cause(it),
                    FailureShape.sqlState(it),
                )
            }.getOrNull()

    private fun abortedDurationMs(
        executionId: UUID,
        event: ExecutionEvent,
    ): Long =
        runCatching {
            executionRepository.findById(context.workspaceId, executionId)?.let {
                java.time.Duration
                    .between(it.startedAt, event.timestamp)
                    .toMillis()
            }
        }.onFailure {
            // #336 D5: metadata-db §8.3 (F1) requires every terminal row to carry a duration,
            // so the read failure records the 0 sentinel — but the record must SAY the duration
            // is unknown, never present it as measured.
            log.warn(
                "execution {} aborted duration could not be read — recorded 0 (unknown): error={} sql_state={}",
                executionId,
                FailureShape.cause(it),
                FailureShape.sqlState(it),
            )
        }.getOrNull() ?: 0

    /**
     * (#1035 R2) The terminal history of every child the root's settlement just decided: the SAME outcome the
     * rows now carry — `pipeline_completed` after a SUCCESS root, `pipeline_failed` (status FAILED or
     * OUTCOME_UNKNOWN, the root's error) after a failed one, `execution_aborted` (the root's reason) after an
     * abort. Written to both stores with the child's next event id; a failure is one WARN and costs that
     * child's history entry only, never the settlement. Runs where the settlement UPDATE runs (a pool thread).
     */
    private fun publishSettledChildren(
        root: ExecutionEvent,
        settled: List<SettledChild>,
    ) {
        settled.forEach { child ->
            runCatching {
                val (name, type, payload) = settledChildEvent(root, child)
                val eventId = eventRepository.lastEventId(child.executionId) + 1
                // The settled child's history row carries the ROOT's identity scope: the same
                // settlement decided the child's stats, which hold the parameters.
                eventRepository.append(
                    child.executionId,
                    eventId,
                    type,
                    child.completedAt,
                    SseJson.mapper.writeValueAsString(payload),
                    protectIdentity = context.protectIdentity,
                )
                eventLog.append(child.executionId, LoggedSseEvent(eventId, name, payload))
            }.onFailure {
                log.warn(
                    "terminal history of settled child {} (root {}) not written: error={} sql_state={}",
                    child.executionId,
                    root.executionId,
                    FailureShape.cause(it),
                    FailureShape.sqlState(it),
                )
            }
        }
    }

    private fun settledChildEvent(
        root: ExecutionEvent,
        child: SettledChild,
    ): Triple<String, SseEventType, Map<String, Any?>> {
        val stamped = child.correlationId ?: context.correlationId
        val nodeStats: List<Any?> = child.nodeStatsJson?.let { SseJson.mapper.readValue(it, List::class.java) } ?: emptyList<Any?>()
        val common =
            mapOf<String, Any?>(
                "execution_id" to child.executionId,
                "pipeline_id" to child.pipelineId,
                "status" to child.status.name,
                "node_stats" to nodeStats,
                "correlation_id" to stamped,
            )
        return when (root) {
            is PipelineCompleted -> {
                Triple(
                    SseEventType.PIPELINE_COMPLETED.wire,
                    SseEventType.PIPELINE_COMPLETED,
                    common +
                        mapOf(
                            "pipeline_version" to child.pipelineVersion,
                            "started_at" to child.startedAt,
                            "completed_at" to child.completedAt,
                            "duration_ms" to child.durationMs,
                        ),
                )
            }

            is ExecutionAborted -> {
                Triple(
                    SseEventType.EXECUTION_ABORTED.wire,
                    SseEventType.EXECUTION_ABORTED,
                    common + mapOf("aborted_at" to child.completedAt, "reason" to root.reason.wire),
                )
            }

            else -> {
                Triple(
                    SseEventType.PIPELINE_FAILED.wire,
                    SseEventType.PIPELINE_FAILED,
                    common +
                        mapOf(
                            "pipeline_version" to child.pipelineVersion,
                            "started_at" to child.startedAt,
                            "failed_at" to child.completedAt,
                            "duration_ms" to child.durationMs,
                            "failed_node_id" to child.failedNodeId,
                            "error" to child.errorJson?.let { SseJson.mapper.readValue(it, Map::class.java) },
                        ),
                )
            }
        }
    }

    private fun ExecutionEvent.settlesFamilyOnWrite(): Boolean =
        when (this) {
            is PipelineCompleted -> settlesFamily
            is PipelineFailed -> settlesFamily
            is ExecutionAborted -> settlesFamily
            else -> false
        }

    private fun ExecutionEvent.isProvisional(): Boolean = this is PipelineCompleted && provisional

    private fun ExecutionEvent.completesTheRow(): Boolean = this is PipelineCompleted || this is PipelineFailed || this is ExecutionAborted

    private fun ExecutionEvent.isTerminalOnTheWire(): Boolean =
        this is PipelineCompleted || this is PipelineFailed || this is ExecutionAborted || this is DataReady

    private companion object {
        /** The terminal UPDATE's name in the deferred-write WARNs (#325). */
        const val TERMINAL_UPDATE = "terminal update"
    }
}

/**
 * An execution's RUNNING row could not be written, so it stops before its first node (the scheduler records such a run
 * `not_started` / `record_unwritable` — no row, no node). Thrown by an emitter built with `failClosedOnRecord = true`
 * (#9 A14), and by every emitter for a run that stores a caller result (#1288).
 *
 * A client sees `503 result.storage_unavailable` with `reason: execution_unrecorded`: nothing ran, so it may retry.
 */
class ExecutionRecordUnwritableException(
    val executionId: UUID,
) : DatapipelinesException(
        code = PipelineErrorCodes.Result.STORAGE_UNAVAILABLE,
        message = "The execution could not be recorded, so it was not started. Nothing ran.",
        details = mapOf("execution_id" to executionId.toString(), "reason" to "execution_unrecorded"),
    )

/**
 * #311: a lifecycle write (the RUNNING insert, the terminal UPDATE) did not return within the
 * emitter's bound. "Not confirmed" — the statement may still be running on the pool thread and
 * may land when the database recovers — so the callers report the outcome honestly: the insert's
 * false drives the fail-closed rule (and its [pending] handle orders the terminal UPDATE behind
 * it, #325), the terminal UPDATE's is counted. Never thrown as a CancellationException subtype: the await's timeout is
 * converted here, inside the `NonCancellable` block, so no caller can mistake it for the job's
 * own cancellation.
 */
private class LifecycleWriteUnconfirmedException(
    val bound: Duration,
    /** The statement's completion handle: it completes when the abandoned statement does (#325). */
    val pending: Deferred<*>? = null,
) : RuntimeException("The lifecycle write did not return within $bound; its outcome is unconfirmed.")
