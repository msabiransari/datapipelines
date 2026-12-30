package co.datapipelines.executor

import co.datapipelines.dag.Dag
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.datasources.IdentityBind
import co.datapipelines.events.DataReady
import co.datapipelines.events.EventEmitter
import co.datapipelines.events.ExecutionAborted
import co.datapipelines.events.ExecutionEvent
import co.datapipelines.events.ExecutionStarted
import co.datapipelines.events.NodeCompleted
import co.datapipelines.events.NodeFailed
import co.datapipelines.events.NodeProgress
import co.datapipelines.events.NodeStarted
import co.datapipelines.events.PipelineCompleted
import co.datapipelines.events.PipelineFailed
import co.datapipelines.pipeline.CallerNodeResolver
import co.datapipelines.pipeline.NodeOutput
import co.datapipelines.pipeline.NodeSource
import co.datapipelines.pipeline.NodeType
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.RequestBodyAdmission
import co.datapipelines.staging.Staging
import co.datapipelines.staging.StagingFactory
import co.datapipelines.templates.TemplateEngine
import co.datapipelines.typesystem.DatapipelinesException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.transaction.TransactionException
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The runtime engine (dag-executor.md §5): takes a validated pipeline plus parameters, walks the
 * DAG with coroutines, and produces the result dataset.
 *
 * ## The concurrency model in one paragraph
 *
 * Every node gets a coroutine **up front**; each awaits its own dependencies and only then takes
 * a parallelism permit. That is strictly more parallel than wave scheduling, and the permit
 * ordering is not a detail: taking the permit first would let `max-parallel-nodes` coroutines sit
 * blocked on dependencies while holding every permit, so the dependencies they wait for could
 * never acquire one — **any chain longer than `max-parallel-nodes` would deadlock**. Waiting
 * first costs nothing (a suspended `awaitAll` occupies no thread) and the permit then bounds only
 * nodes doing actual SQL work. `PermitAfterAwaitDeadlockTest` is the standing guard.
 *
 * Failure is fail-fast (§5.4): one node failing cancels every sibling through structured
 * concurrency, pending nodes never start, and the execution reports `FAILED` with per-node stats.
 * Cancellation (§8.3) is a separate, first-class path that reports `ABORTED` and carries no error
 * code.
 *
 * `LargeClass` is suppressed: #1033's root-only plan/settle seam belongs to the executor that
 * owns the run's lifetime — commit and rollback ride the five terminal handlers already here.
 */
@Suppress("LongParameterList", "LargeClass")
class PipelineExecutor(
    private val nodeRunner: NodeRunner,
    private val stagingFactory: StagingFactory,
    private val resultStore: ResultStore,
    private val eventEmitter: EventEmitter,
    private val cancellationRegistry: CancellationRegistry,
    private val cancellationFlags: CancellationFlags,
    private val executionSlots: ExecutionSlots,
    private val dispatcher: ExecutorDispatcher,
    private val config: ExecutorConfig,
    private val metrics: ExecutorMetrics = ExecutorMetrics.inMemory(),
    /**
     * Where LIVE progress goes (108 §D). Defaulted to [ExecutionProgress.NONE], which is exactly
     * the pre-108 behaviour: node stats written once, at the end.
     */
    private val progress: ExecutionProgress = ExecutionProgress.NONE,
    /**
     * No default (F6). `rest-api` §6.4.7 requires `data_ready.result_url` to be **absolute**, and a
     * relative default silently shipped a wire-invalid payload to every client that did not
     * override it. Making it required turns "forgot to wire the base URL" from a runtime protocol
     * violation into a compile error in `app`; [ResultUrlFactory.RELATIVE] survives as a test-only
     * fixture.
     */
    private val resultUrls: ResultUrlFactory,
    /** Managed delivery integration, inverted through pipeline-contract; absent when the lake is disabled. */
    private val lakeAppendPort: co.datapipelines.pipeline.LakeAppendPort? = null,
    /**
     * The calculator-catalog lookup (121) — the registry is a deployment constant, so production
     * constructs this class unchanged; a test injects a fixture kind through the seam. Threaded
     * to [RunContext.create] (binding and the all-or-nothing refusal) and to the [NodeRunner]
     * (evaluation), which must resolve kinds through the SAME lookup or the two halves of one
     * node would disagree about what it is.
     */
    private val calculatorKinds: (String) -> co.datapipelines.calculators.CalculatorKind? =
        co.datapipelines.calculators.CalculatorRegistry::find,
    /**
     * (write-transactions §3.1) The preflight write-set planner. Wired, a ROOT execution plans
     * its write set before any business SQL and enrolls one local write transaction when every
     * eligible write targets a single registration; the root alone commits/rolls it back and
     * hands it to children through [ExecuteRequest.localWriteTransaction]. Null (tests, or a
     * runtime without a pipeline resolver) keeps today's per-statement autocommit behaviour.
     */
    private val localWritePlanner: LocalWritePlanner? = null,
    /** #1287 — local result retention policy for root execution admission when not pre-resolved by a surface. */
    private val resultRetentionPolicy: ResultRetentionPolicy = ResultRetentionPolicy(config.result),
    /** #1287 — atomic per-workspace Redis budget tracker for policy-controlled caller results. */
    private val resultBudgetTracker: ResultBudgetTracker = ResultBudgetTracker.NONE,
    /**
     * #1288 — commits a run's success together with the binding to its stored content, before any success is announced.
     * The application wires the metadata repository; [ResultBindings.EXECUTION_OWNED] is for executors without one.
     */
    private val resultBindings: ResultBindings = ResultBindings.EXECUTION_OWNED,
    /** #1288 — the server-owned reuse policy and its index; [ResultSharing.NONE], the application's, grants nothing. */
    private val resultSharing: ResultSharing = ResultSharing.NONE,
    /** #1352 — separate unrecorded composition runner for Pages executions; never shares recorded state. */
    private val unrecordedSubPipelineRunner: UnrecordedSubPipelineRunner? = null,
) {
    private val reusePlanner = ResultReusePlanner(resultSharing)

    init {
        check(resultSharing.provider === ResultSharingProvider.NONE || resultBindings !== ResultBindings.EXECUTION_OWNED) {
            "result sharing needs durable result bindings"
        }
        check(resultSharing.provider === ResultSharingProvider.NONE || resultSharing.fills != null) {
            "result sharing needs the coordinator of shared fills"
        }
    }

    /**
     * Runs one unrecorded Pages execution end to end (#1352, P6 A3).
     *
     * Streams the caller node directly into [UnrecordedExecuteRequest.directSink], uses no execution slot,
     * emits no events or progress, writes no execution history or result-store entries, never touches
     * Redis cancellation flags, and refuses writeback and managed lake append effects.
     */
    suspend fun executeUnrecorded(request: UnrecordedExecuteRequest): UnrecordedExecutionResult {
        if (request.cancelled()) throw UnrecordedExecutionException.Cancelled()
        if (request.deadlineNanos - request.nanoClock() <= 0L) throw UnrecordedExecutionException.DeadlineExpired()
        if (!request.admitted()) throw UnrecordedExecutionException.AdmissionRefused()
        val startedNanos = request.nanoClock()
        val startedAt = Instant.now()
        val ephemeralId = UUID.randomUUID()
        val plan = ExecutablePipeline.from(request.pipeline)
        val context =
            RunContext.create(
                config.orgContext,
                request.pipeline,
                request.parameters,
                ephemeralId,
                startedAt,
                calculatorKinds,
            )
        val localRegistry = InMemoryCancellationRegistry()
        val handle = localRegistry.register(ephemeralId)
        val unrecordedCtx =
            UnrecordedNodeContext(
                site = request.site,
                purpose = request.purpose,
                approvedSources = request.approvedSources,
                deadlineNanos = request.deadlineNanos,
                admitted = request.admitted,
                cancelled = request.cancelled,
                subPipelineRunner = request.unrecordedSubPipelineRunner ?: unrecordedSubPipelineRunner,
                onCapacityExhausted = request.onCapacityExhausted,
                maxSourceBytes = request.maxSourceBytes,
                nanoClock = request.nanoClock,
            )
        var staging: Staging? = null
        return try {
            val openedStaging =
                withContext(dispatcher.context) {
                    stagingFactory
                        .create(ephemeralId, request.pipeline.settings.tempdb.engine)
                        .also { staging = it }
                }
            val budgetMb =
                request.pipeline.settings.tempdb.maxMemoryMb
                    ?.toLong()
                    ?.coerceAtMost(config.stagingMaxMemoryMb)
                    ?: config.stagingMaxMemoryMb
            val nodeCtx =
                NodeExecutionContext(
                    executionId = ephemeralId,
                    staging = openedStaging,
                    handle = handle,
                    values = context,
                    warnings = WarningSink(),
                    resultTtlSeconds = 0L,
                    renderBudgetChars = config.renderOutputBudgetChars(budgetMb),
                    stagingMaxMemoryMb = budgetMb,
                    tempdbDialect = request.pipeline.settings.tempdb.engine.dialect,
                    pipelineQueryTimeoutSeconds = request.pipeline.settings.queryTimeoutSeconds,
                    userId = UNRECORDED_NIL_USER,
                    rootExecutionId = ephemeralId,
                    compositionDepth = request.compositionDepth,
                    directSink = request.directSink,
                    correlationId = request.correlationId,
                    workspaceId = request.workspaceId,
                    readOnly = true,
                    pipelineAdmission = request.pipelineAdmission,
                    boundedDiagnostics = true,
                    privateNodeValues = true,
                    templatePins = request.templatePins,
                    requirePinnedBodyHash = request.requirePinnedBodyHash,
                    unrecorded = unrecordedCtx,
                )
            val results = runUnrecordedNodes(plan.dag, nodeCtx, handle, unrecordedCtx)
            val rowsDelivered = plan.callerNodeId?.let { results[it]?.rowsOut } ?: 0L
            val elapsedMs = ((request.nanoClock() - startedNanos) / UNRECORDED_NANOS_PER_MS).coerceAtLeast(0L)
            UnrecordedExecutionResult(durationMs = elapsedMs, rowsDelivered = rowsDelivered)
        } catch (e: UnrecordedExecutionException) {
            handle.cancelStatements()
            throw e
        } catch (e: CancellationException) {
            handle.cancelStatements()
            throw unrecordedCancellationOutcome(unrecordedCtx, e)
        } finally {
            localRegistry.deregister(ephemeralId)
            staging?.let { opened -> withContext(dispatcher.context + NonCancellable) { opened.close() } }
        }
    }

    private suspend fun runUnrecordedNodes(
        dag: Dag<ExecutableNode>,
        ctx: NodeExecutionContext,
        handle: CancellationHandle,
        unrecorded: UnrecordedNodeContext,
    ): Map<String, NodeResult> =
        coroutineScope {
            val execJob = coroutineContext.job
            handle.bind(execJob)
            val watchdog =
                launch(dispatcher.context) {
                    watchUnrecordedDeadline(unrecorded, handle, execJob)
                }
            try {
                val permits = Semaphore(config.maxParallelNodes)
                val scheduled = LinkedHashMap<String, Deferred<NodeResult>>()
                dag.topologicalOrder().forEach { nodeId ->
                    val node = dag.node(nodeId)
                    val dependencies = node.dependsOn.map { scheduled.getValue(it) }
                    scheduled[nodeId] =
                        async(dispatcher.context) {
                            dependencies.awaitAll()
                            permits.withPermit {
                                checkUnrecordedPreconditions(unrecorded)
                                nodeRunner.run(node, ctx, Instant.now())
                            }
                        }
                }
                scheduled.mapValues { (_, deferred) -> deferred.await() }
            } finally {
                watchdog.cancel()
            }
        }

    private suspend fun watchUnrecordedDeadline(
        unrecorded: UnrecordedNodeContext,
        handle: CancellationHandle,
        execJob: kotlinx.coroutines.Job,
    ) {
        while (execJob.isActive) {
            val remainingNanos = unrecorded.remainingNanos()
            val stopReason =
                when {
                    unrecorded.cancelled() -> UnrecordedExecutionException.Cancelled()
                    remainingNanos <= 0L -> UnrecordedExecutionException.DeadlineExpired()
                    !unrecorded.admitted() -> UnrecordedExecutionException.AdmissionRefused()
                    else -> null
                }
            if (stopReason != null) {
                handle.cancelStatements()
                execJob.cancel(CancellationException(stopReason.message, stopReason))
                return
            }
            val sleepMs = (remainingNanos / UNRECORDED_NANOS_PER_MS).coerceIn(1L, UNRECORDED_WATCHDOG_SLICE_MS)
            delay(sleepMs)
        }
    }

    private fun checkUnrecordedPreconditions(unrecorded: UnrecordedNodeContext) {
        if (unrecorded.cancelled()) throw UnrecordedExecutionException.Cancelled()
        if (unrecorded.isExpired()) throw UnrecordedExecutionException.DeadlineExpired()
        if (!unrecorded.admitted()) throw UnrecordedExecutionException.AdmissionRefused()
    }

    private fun unrecordedCancellationOutcome(
        unrecorded: UnrecordedNodeContext,
        e: CancellationException,
    ): Throwable {
        val typed = generateSequence<Throwable>(e) { it.cause }.filterIsInstance<UnrecordedExecutionException>().firstOrNull()
        if (typed != null) return typed
        return when {
            unrecorded.cancelled() -> UnrecordedExecutionException.Cancelled()
            unrecorded.isExpired() -> UnrecordedExecutionException.DeadlineExpired()
            !unrecorded.admitted() -> UnrecordedExecutionException.AdmissionRefused()
            else -> e
        }
    }

    /**
     * Runs one execution end to end (§5.1).
     *
     * The execution slot is taken **first** and held for the whole run (§5.1 step 2), so a
     * pipeline can never run out of slots halfway through.
     *
     * @throws PipelineConcurrencyLimitException no slot was free.
     * @throws PipelineExecutionFailed a node failed.
     * @throws PipelineTimeoutException the execution timeout fired.
     * @throws ExecutionAbortedException the execution was cancelled (§8.3).
     */
    suspend fun execute(request: ExecuteRequest): ExecutionResult {
        val executionId = request.executionId ?: UUID.randomUUID()
        // #337 (observability §3.3): the ids are known here, on every trigger, so the context
        // element is built from the REQUEST and installed once for the whole run. It flows
        // through every `withContext`/`launch`/`async(dispatcher.context)` below; the one fresh
        // scope a node runs under adds it again explicitly (see runWithNodeDeadline).
        return withContext(LogContext(request.correlationId, executionId)) {
            // Design §4.4 (corrected 2026-08-13): only ROOT executions take a concurrency slot. A
            // child holding its own slot while its parent waits on it deadlocks any family larger
            // than the cap; composition volume is bounded by depth and the per-pipeline node cap.
            if (request.rootExecutionId != null) {
                runExecution(executionId, request)
            } else {
                executionSlots.withSlot(request.userId, request.slotLease) { runExecution(executionId, request) }
            }
        }
    }

    private suspend fun runExecution(
        executionId: UUID,
        request: ExecuteRequest,
    ): ExecutionResult {
        val startedAt = Instant.now()
        val plan =
            try {
                ExecutablePipeline.from(request.pipeline)
            } catch (e: IllegalArgumentException) {
                // Defence-in-depth: save-time validation makes this unreachable, but a DAG
                // that somehow carries a duplicate id, dangling dep, self-dep or cycle is
                // mapped to a catalogued code rather than surfacing as a raw uncatalogued 500.
                throw DatapipelinesException(
                    code = PipelineErrorCodes.Validation.CYCLE_DETECTED,
                    message = "Pipeline DAG is malformed: ${e.message}",
                    details = mapOf("pipeline_id" to request.pipelineId.toString()),
                    cause = e,
                )
            }
        // Binding runs before the stream opens, and stays there: a rejected parameter is a 400
        // with no execution at all, and §8.2 catalogues no executor code for it. Everything the
        // catalogue DOES cover moves below the emit (F9).
        // §7.1 steps 1-4 / calculators §0.2: org config, then the platform keys, then the
        // declared parameters resolved against the request's inputs. LIVE — a CALCULATOR node
        // writes tier 5 into this same map at its DAG position, and every node scheduled after
        // it renders and binds against the value (RunContext's KDoc).
        // #1038: the request body is admitted on the same footing as the parameters — before the
        // stream opens, so a missing required body or a body the pipeline does not take is a 400
        // with no execution at all. Every surface also checks it earlier; this is the last line.
        RequestBodyAdmission.check(request.pipeline, request.requestBody, request.parameters.keys)
        val context = RunContext.create(config.orgContext, request.pipeline, request.parameters, executionId, startedAt, calculatorKinds)
        val run = ExecutionRun(executionId, request, plan, startedAt, context, resolveRootRetention(request))
        // #1287: nothing runs between taking the workspace's result reservation and this `finally` — a refused
        // `execution_started` or a cancellation before the first node releases it like any later exit.
        // #1288: a run that may reuse a result reserves only when it has to compute one, under the fill's own id.
        run.admit(planReuse(run))
        return try {
            if (run.reusePlan?.restore == null) reserveResultBudgetIfNeeded(run, ResultReference.ExecutionSpecific(executionId))
            runAdmitted(run)
        } finally {
            releaseUncommittedBudget(run)
        }
    }

    /** The graph lookup is JDBC, and a run whose graph cannot be read is simply not one that shares. */
    private suspend fun planReuse(run: ExecutionRun): ReusePlan? {
        val fills = resultSharing.fills
        if (fills == null || resultSharing.provider === ResultSharingProvider.NONE) return null
        return withContext(dispatcher.context) {
            try {
                reusePlanner.plan(run.request, run.context, run.resolvedRetention, confirmedRestore(fills, run))
            } catch (e: DataAccessException) {
                metrics.resultReuse(ExecutorMetrics.REUSE_LOOKUP_FAILED)
                LOG.warn("Reuse decision of execution {} failed ({}); computing its own result", run.executionId, e.javaClass.simpleName)
                null
            }
        }
    }

    /** The restore state to share under, or null: then the run computes its own result, under the same authorization. */
    private fun confirmedRestore(
        fills: ResultFillCoordinator,
        run: ExecutionRun,
    ): ResultRestoreState? {
        val problem =
            try {
                return fills.requireReady()
            } catch (e: DataAccessException) {
                e.javaClass.simpleName
            } catch (e: TransactionException) {
                e.javaClass.simpleName
            } catch (e: DatapipelinesException) {
                e.code
            }
        metrics.resultReuse(ExecutorMetrics.REUSE_LOOKUP_FAILED)
        LOG.warn("Execution {} may not share a result now ({}); computing its own", run.executionId, problem)
        return null
    }

    /** The run's own computation, or the shared path when a plan was made for it. */
    private suspend fun deliver(
        run: ExecutionRun,
        handle: CancellationHandle,
    ): ExecutionResult {
        val plan = run.reusePlan
        return if (plan?.restore == null) succeed(run, computeNodes(run, handle), plan) else serveShared(run, handle, plan)
    }

    /**
     * An admitted execution, from `execution_started` to its one terminal event. The start event is emitted
     * OUTSIDE the `try` below: an execution whose start could not be announced has no terminal event either.
     */
    @Suppress("LongMethod")
    private suspend fun runAdmitted(run: ExecutionRun): ExecutionResult {
        val executionId = run.executionId
        val request = run.request
        val context = run.context
        val startedAt = run.startedAt

        // §5.1 step 4 before steps 8-10: `execution_started` precedes every allocation whose
        // failure §8.2 names (`staging.creation_failed`, `staging.engine_unavailable`). Creating
        // staging first meant such a failure escaped with ZERO events on an execution the caller
        // had already been handed an id for.
        emit(
            ExecutionStarted(
                executionId = executionId,
                pipelineId = request.pipelineId,
                pipelineVersion = request.pipelineVersion,
                parameters = context.snapshot(),
                correlationId = request.correlationId,
                startedAt = startedAt,
                storesCallerResult = request.directSink == null && run.plan.callerNodeId != null,
                resultAccess = run.admittedPins,
                admission = admissionOf(run),
            ),
        )

        var localWrite: LocalWriteTransaction? = null
        val handle = cancellationRegistry.register(executionId)
        // One expression, one return: every catch below passes through [settledOr] first (#1035).
        return try {
            // (write-transactions §4 row 1, §7; pipeline-contract §12.4, #1034) Every execution —
            // root or child, writable or read-only — re-applies the DML shape rules to the PINNED
            // body before any business write.
            DmlAdmission.refuseInvalidShape(request.pipeline)
            // (write-transactions §3.1/§3.4) Run admission's write-set gate — ROOT executions of
            // writable runs only. `rootExecutionId == null` marks a root structurally (a child
            // carries it even when the family enrolled nothing), so a planner wired into a child
            // executor by mistake can never make a child plan its own transaction — the root's
            // verdict covers the whole family, children and all, and only the root settles.
            // Read-only runs (dashboards, GET endpoints) have no durable writes to cover and keep
            // today's path. A refusal is a catalogued setup failure on an execution that has
            // already emitted `execution_started` (F9): the run ends FAILED before any business
            // write or staging allocation.
            val planner = localWritePlanner
            if (planner != null && request.rootExecutionId == null && !request.readOnly) {
                // §15.2: the plan walks children and reads the registry — blocking I/O, so it
                // belongs on the executor's own pool, not a caller thread.
                when (val verdict = withContext(dispatcher.context) { planner.plan(request.pipeline, request.workspaceId) }) {
                    is LocalWriteVerdict.Refuse -> {
                        throw DatapipelinesException(
                            code = PipelineErrorCodes.Execution.LOCAL_WRITE_REFUSED,
                            message = localWriteRefusalMessage(verdict.reason),
                            details = verdict.details + ("reason" to verdict.reason),
                        )
                    }

                    is LocalWriteVerdict.Enroll -> {
                        // R7: the lease must be bounded by the execution's own deadline — the
                        // `withTimeout` below starts just after planning, so `startedAt + timeout`
                        // is a close, conservative lower bound. A detached node body that acquires
                        // past it returns its lease instead of enlisting behind the settlement.
                        val transaction =
                            planner.open(
                                verdict,
                                executionId,
                                request.workspaceId,
                                metrics,
                                dispatcher,
                                startedAt.plusSeconds(config.executionTimeoutSeconds),
                            )
                        run.localWriteTransaction = transaction
                        localWrite = transaction
                    }

                    LocalWriteVerdict.Ordinary -> {
                        // No transaction: every node leases from its own pool, §16's ordinary seam.
                    }
                }
            }
            withTimeout(config.executionTimeoutSeconds.seconds) {
                handle.bind(coroutineContext.job)
                deliver(run, handle)
            }
        } catch (e: NodeExecutionException) {
            settledOr(run, e) {
                run.lakeSession?.failed(e.errorCode)
                failWithNode(run, e)
            }
        } catch (e: TimeoutCancellationException) {
            settledOr(run, e) {
                // Ours, or an ancestor's? kotlinx passes a cancellation cause that is ALREADY a
                // `CancellationException` down to children **verbatim** (`getChildJobCancellationCause`),
                // so a parent's expired deadline arrives here as this exact type — see [cancelledByAncestor].
                if (cancelledByAncestor()) abortStructurally(run, e) else failWithTimeout(run, e)
            }
        } catch (e: ExecutionAbortedException) {
            settledOr(run, e) { abort(run, e) }
        } catch (e: DatapipelinesException) {
            settledOr(run, e) {
                run.lakeSession?.failed(e.code)
                // A catalogued setup failure — staging creation is the one §8.2 names (F9). It reaches
                // the stream as `pipeline_failed` on the execution the caller is already watching.
                failWithSetup(run, e)
            }
        } catch (e: CancellationException) {
            settledOr(run, e) {
                // Everything ABOVE this clause is a cancellation this execution decided for itself.
                // This one is decided by the machinery: our scope was cancelled by an ANCESTOR — see
                // [abortStructurally].
                abortStructurally(run, e)
            }
        } finally {
            cleanup(executionId, run.staging, run.lakeSession, localWrite, request.endUserIdentity)
        }
    }

    /** Opens the run's staging database and runs every node once. [fill] is set when the caller result is a reusable one. */
    private suspend fun computeNodes(
        run: ExecutionRun,
        handle: CancellationHandle,
        fill: ReusableFillWrite? = null,
    ): Map<String, NodeResult> {
        // §15.2: staging creation opens JDBC connections — blocking work, so it belongs on the
        // executor's own pool, never on whatever thread the caller happened to arrive on.
        // The opened database is recorded INSIDE the block, for `finally` to close: withContext
        // dispatches its result back "with a prompt cancellation guarantee" — a caller cancelled
        // by then gets CancellationException and the result is discarded (its KDoc) — so an
        // assignment after the call would never run and the database would leak (#795 F5).
        val opened =
            withContext(dispatcher.context) {
                LakeExecutionSetup.open(
                    run.request,
                    run.scratchId,
                    run.context,
                    stagingFactory,
                    lakeAppendPort,
                    handle,
                    onStaging = { run.staging = it },
                    onSession = { run.lakeSession = it },
                )
            }
        val ctx = nodeContext(run.request, opened, handle, run, run.context, fill)
        return coroutineScope {
            handle.bind(coroutineContext.job)
            val poller = launch(dispatcher.context) { pollCancelFlag(run, handle) }
            // A shared computation is kept alive by its lease; the executions waiting for it report for themselves.
            val beat = if (run.origin == null) launch(dispatcher.context) { heartbeat(run) } else null
            val pump = launch(dispatcher.context) { pumpProgress(run, ctx) }
            try {
                runNodes(run.plan.dag, ctx, run)
            } finally {
                poller.cancel()
                beat?.cancel()
                pump.cancel()
            }
        }
    }

    /** What joins the execution's row in its own transaction: its place at the shared result it was planned for. */
    private fun admissionOf(run: ExecutionRun): ExecutionAdmission? {
        val plan = run.reusePlan?.takeIf { it.restore != null } ?: return null
        val fills = requireNotNull(resultSharing.fills)
        return ExecutionAdmission { executionId -> run.ticket = fills.admit(executionId, plan, run.remaining(config)) }
    }

    /**
     * A run the server's policy granted reuse (#1288), served through the one coordinated computation of its result
     * (#1289). This execution only waits: a cancellation, a deadline or a lost stream ends its waiting and nothing
     * else. It binds to the outcome of the attempt it was assigned to, under its own authorization.
     */
    private suspend fun serveShared(
        run: ExecutionRun,
        handle: CancellationHandle,
        admitted: ReusePlan,
    ): ExecutionResult {
        val fills = requireNotNull(resultSharing.fills)
        val ticket = run.ticket ?: throw reuseRefused(run, "execution_unrecorded")
        val request =
            ResultFillRequest(
                executionId = run.executionId,
                correlationId = run.request.correlationId,
                plan = admitted,
                mode = ResultCallerMode.Execution(ticket),
                remaining = run.remaining(config),
                replan = { planReuse(run)?.takeIf { it.restore != null && it.hasSameAuthorityAs(admitted) } },
                recheck = { holdsAuthority(run) },
                compute = { work -> computeFill(run, work) },
            )
        return try {
            finishShared(run, awaitShared(run, handle, fills, request), ticket)
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Exception,
        ) {
            stopWaiting(run, fills, e)
            throw e
        }
    }

    private suspend fun awaitShared(
        run: ExecutionRun,
        handle: CancellationHandle,
        fills: ResultFillCoordinator,
        request: ResultFillRequest,
    ): ResultResolution.Ready {
        val resolution =
            try {
                whileWaiting(run, handle, fills) { fills.resolve(request, run.request.resultPageRows) }
            } catch (unanswered: DataAccessException) {
                // A store that did not answer; the computation's own error is in the resolution, never thrown here.
                throw ResultFailureSanitizer.sanitize(run.executionId, unanswered)
            }
        throw when (resolution) {
            is ResultResolution.Ready -> return resolution
            is ResultResolution.Failed -> failureOf(run, resolution)
            is ResultResolution.Pending -> executionTimedOut(run)
        }
    }

    /**
     * The wait ends at this execution's own deadline, the shared computation at its own, and [runAdmitted]'s timer at
     * nearly the same moment: whichever is noticed first, the execution timed out and says so.
     */
    private fun executionTimedOut(run: ExecutionRun) =
        PipelineTimeoutException(run.stats.runningNodeIds().firstOrNull(), run.elapsedMsAt(Instant.now()))

    private fun failureOf(
        run: ExecutionRun,
        failed: ResultResolution.Failed,
    ): Throwable =
        if (failed.code == PipelineErrorCodes.Execution.TIMEOUT) {
            executionTimedOut(run)
        } else {
            failed.cause ?: refusedFill(run, failed.failure)
        }

    private fun refusedFill(
        run: ExecutionRun,
        failure: ResultFailure,
    ): DatapipelinesException {
        if (failure.reason == "grant_withdrawn") metrics.resultReuse(ExecutorMetrics.REUSE_DENIED)
        return failure.exception(run.executionId)
    }

    private suspend fun finishShared(
        run: ExecutionRun,
        ready: ResultResolution.Ready,
        ticket: FillTicket,
    ): ExecutionResult {
        val view = ready.firstPage.copy(expiresAt = ready.expiresAt)
        run.reusePlan = ready.plan
        if (ticket.role != FillRole.CLAIMED) metrics.resultBytesReused(view.bytes)
        val computedHere = run.stats.hasRecordedNodes()
        if (!computedHere) run.warnings.addAll(view.warnings)
        return completeSuccess(run, view, if (computedHere) run.stats.snapshot(run.plan.dag.nodeIds) else emptyList(), ready.plan)
    }

    /** Keeps the execution's row and its waiter alive, and hears a cancel that was asked for on another instance. */
    private suspend fun <T> whileWaiting(
        run: ExecutionRun,
        handle: CancellationHandle,
        fills: ResultFillCoordinator,
        wait: suspend () -> T,
    ): T =
        coroutineScope {
            val poller = launch(dispatcher.context) { pollCancelFlag(run, handle) }
            val beat = launch(dispatcher.context) { heartbeat(run) { fills.beat(run.executionId) } }
            try {
                wait()
            } finally {
                poller.cancel()
                beat.cancel()
            }
        }

    /**
     * Settles this execution's waiter before its own terminal event. Skipped when nobody knows whether the binding
     * landed: the waiter stays, and the stale sweep reconciles it with its attempt.
     */
    private suspend fun stopWaiting(
        run: ExecutionRun,
        fills: ResultFillCoordinator,
        cause: Exception,
    ) {
        if (run.bindingUnconfirmed.get()) return
        val cancelled = cause is CancellationException && cause !is TimeoutCancellationException
        val state = if (cancelled) ResultWaiterState.CANCELLED else ResultWaiterState.FAILED
        withContext(NonCancellable + dispatcher.context) {
            runCatching { fills.leave(run.executionId, state, ResultFailure.of(cause).takeUnless { cancelled }) }
                .onFailure {
                    LOG.warn(
                        "Waiter of execution {} was not settled ({}); the sweep does",
                        run.executionId,
                        it.javaClass.simpleName,
                    )
                }
        }
    }

    /**
     * Computes one attempt's fill for everyone who waits for it. Runs in the coordinator's scope, under the attempt's
     * cancellation handle: the run that started it is only told how it goes, for as long as it listens.
     */
    private suspend fun computeFill(
        run: ExecutionRun,
        work: FillWork,
    ) {
        val detached = run.detached(work.attempt.attemptId)
        try {
            reserveResultBudgetIfNeeded(detached, work.attempt.reference)
            computeNodes(detached, work.handle, work.write)
            work.publish(resolveStoredResult(detached, work.attempt.reference))
        } finally {
            // A lease loss can cancel the producer while cleanup is on the executor's dispatcher.
            withContext(NonCancellable + dispatcher.context) {
                try {
                    detached.lakeSession.use { detached.staging?.close() }
                } finally {
                    detached.resultCommitted.set(work.mayBeVisible)
                    releaseUncommittedBudget(detached)
                }
            }
        }
    }

    private suspend fun holdsAuthority(run: ExecutionRun): Boolean = decide(run, binding = null) == ResultAccessDecision.ALLOWED

    private suspend fun decide(
        run: ExecutionRun,
        binding: ExecutionResultBinding?,
    ): ResultAccessDecision =
        resultCall(run) {
            ResultAccess.decide(
                run.executionId,
                run.admittedPins,
                ResultAccess.binderOf(run.admittedPins, run.request),
                resultSharing.provider,
                resultSharing.originAuthorizer,
                binding,
            )
        }

    private suspend fun requireLiveBinding(
        run: ExecutionRun,
        binding: ExecutionResultBinding,
    ) {
        if (decide(run, binding) == ResultAccessDecision.ALLOWED) return
        metrics.resultReuse(ExecutorMetrics.REUSE_DENIED)
        throw reuseRefused(run, "grant_withdrawn")
    }

    private suspend fun <T> resultCall(
        run: ExecutionRun,
        call: () -> T,
    ): T =
        withContext(dispatcher.context) {
            try {
                call()
            } catch (failure: DataAccessException) {
                throw ResultFailureSanitizer.sanitize(run.executionId, failure)
            } catch (failure: DatapipelinesException) {
                throw ResultFailureSanitizer.sanitize(run.executionId, failure)
            }
        }

    private fun reuseRefused(
        run: ExecutionRun,
        reason: String,
    ) = DatapipelinesException(
        code = PipelineErrorCodes.Result.STORAGE_UNAVAILABLE,
        message = "The result of execution ${run.executionId} could not be completed for its current data and authorization.",
        details = mapOf("execution_id" to run.executionId.toString(), "reason" to reason),
    )

    /**
     * Schedules every node up front (§5.2). Dependencies are awaited **before** the parallelism
     * permit is taken — see the class KDoc.
     */
    private suspend fun runNodes(
        dag: Dag<ExecutableNode>,
        ctx: NodeExecutionContext,
        run: ExecutionRun,
    ): Map<String, NodeResult> =
        coroutineScope {
            val permits = Semaphore(config.maxParallelNodes)
            val scheduled = LinkedHashMap<String, Deferred<NodeResult>>()
            // Topological order guarantees a node's dependencies are already scheduled.
            dag.topologicalOrder().forEach { nodeId ->
                val node = dag.node(nodeId)
                val dependencies = node.dependsOn.map { scheduled.getValue(it) }
                scheduled[nodeId] =
                    async(dispatcher.context) {
                        // Dependencies FIRST, holding no permit; only then occupy a slot (§5.2).
                        dependencies.awaitAll()
                        permits.withPermit { executeNode(node, ctx, run) }
                    }
            }
            scheduled.mapValues { (_, deferred) -> deferred.await() }
        }

    /**
     * One node's lifecycle: `node_started`, then exactly one of `node_completed` or `node_failed`
     * (§2 principle 5, §5.2). `node_completed` is **never** emitted for a failed node.
     */
    private suspend fun executeNode(
        node: ExecutableNode,
        ctx: NodeExecutionContext,
        run: ExecutionRun,
    ): NodeResult {
        // §8.3.1: the Redis flag is checked at node boundaries as well as on the poll tick, so a
        // cross-instance cancel does not have to wait a full interval to stop the next node.
        checkCancelFlag(run)
        val startedAt = Instant.now()
        run.stats.started(node.id, startedAt)
        emitNode(run, NodeStarted(run.executionId, node.id, startedAt))
        // NOT throttled: a node starting is the event a watcher is waiting for, there are at most
        // a few dozen per execution, and delaying it by up to the throttle would leave the screen
        // naming the wrong node — the one thing this feature exists to fix.
        recordProgress(run)
        return try {
            completeNode(node, ctx, run, startedAt)
        } catch (e: CancellationException) {
            // Cancellation is not a node failure: it emits nothing and maps to no code (§5.2).
            // But if the cancellation *replaced* a real failure — `withStatement` converts a
            // cancel-induced driver error, and carries the original as a suppressed exception —
            // the stats still record it. Suppressing the event is right; losing the reason is not.
            recordSuppressedFailure(node, run, e)
            // 149: the operation's terminal sample is not a node event — it is the observation
            // "this write stopped here, uncommitted", which is exactly what a watcher of an
            // aborted run needs. One bounded emit under NonCancellable, then the seal.
            withContext(NonCancellable) { flushOperation(node, ctx, run, OperationOutcome.ABORTED) }
            throw e
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Exception,
        ) {
            throw failNode(node, ctx, run, e)
        }
    }

    /**
     * Runs the node under its own WALL-CLOCK deadline (§5.3, 108) — RENDER → CONNECT → EXECUTE →
     * STAGE → MATERIALIZE, staging included, because staging a result IS the node's work.
     *
     * ## Why the body runs in its own scope
     *
     * `withTimeout` cancels a coroutine; it cannot take a thread back out of a blocking JDBC
     * call. So the deadline has two halves, and both are needed. Expiry (a) interrupts the
     * statements THIS node registered — which is what actually stops the query on the source
     * server — and (b) waits at most `cancel-grace-seconds` for the driver to return. A driver
     * that honours neither `queryTimeout` nor `cancel()` is then **abandoned**: the node fails on
     * schedule and the leaked statement is logged once with the execution id. That is the §8.3.2
     * residual overshoot, now with a bound and a log line instead of an admission.
     *
     * Abandoning is only safe because the body is a detached [async] whose value nobody reads
     * afterwards: a late completion resolves a `Deferred` no one awaits, records nothing and
     * emits nothing (the stats write and `node_completed` are the CALLER's, deliberately outside
     * this function), so it cannot put a second outcome on a stream whose terminal event has
     * already gone. `SupervisorJob` keeps a late failure from reaching an unrelated handler.
     *
     * ## Whose deadline fired
     *
     * kotlinx passes a cancellation cause that is already a `CancellationException` to children
     * **unwrapped**, so the execution's own `withTimeout` — or an ancestor's — arrives here as
     * this exact type (see [cancelledByAncestor], and MISTAKES' coroutine entry). The
     * discriminator is scope liveness, never exception shape: our own `withTimeout` cancels only
     * the scope INSIDE it, so the node's context is still active exactly when the node's own
     * deadline is what fired.
     *
     * A PIPELINE node that declared no deadline of its own is deliberately exempt: its work is a
     * CHILD EXECUTION, already bounded by `execution-timeout-seconds` one level down, and the
     * default node deadline (300 s) sits BELOW the default execution timeout (600 s) — bounding
     * it here would stop legal children early and report `pipeline.node.timeout` for a child that
     * never exceeded any budget anyone set. An author who writes `settings.timeout_seconds` on a
     * PIPELINE node means it, and gets it.
     */
    private suspend fun runWithNodeDeadline(
        node: ExecutableNode,
        ctx: NodeExecutionContext,
        run: ExecutionRun,
        startedAt: Instant,
    ): NodeResult {
        if (node.type == NodeType.PIPELINE && node.timeoutSeconds == null) return nodeRunner.run(node, ctx, startedAt)
        val seconds = config.nodeTimeoutSecondsFor(node.timeoutSeconds)
        // A fresh scope inherits NO caller context elements (#337, observability §3.3) — the
        // execution's log context is rebuilt here from the same request, so the node's body and
        // every task it submits log with the execution's ids. Without this the deadline scope's
        // lines are the one gap in the execution's correlation.
        val context = dispatcher.context + SupervisorJob() + LogContext(run.request.correlationId, run.executionId)
        val scope = CoroutineScope(if (isManagedAppend(node, ctx)) context + ManagedAppendUnwind { run.unwinding.get() } else context)
        val lease = ctx.physicalWorker?.invoke()
        // Started only once recorded as the caller body: a body that times out at once is still one the run can see.
        val body = scope.async(start = CoroutineStart.LAZY) { nodeRunner.run(node, ctx, startedAt) }
        if (lease != null) body.invokeOnCompletion { lease.close() }
        if (node.id == run.plan.callerNodeId) run.callerBody = body
        body.start()
        try {
            return withTimeout(seconds.seconds) { body.await() }
        } catch (e: TimeoutCancellationException) {
            throw if (ctx.physicalWorker != null && cancelledByAncestor()) {
                e
            } else {
                deadlineOutcome(node, ctx, run, seconds, startedAt, body, e)
            }
        } catch (e: CancellationException) {
            throw if (ctx.physicalWorker != null) e else bodyCancellationOutcome(node, ctx, body, e)
        } finally {
            // Every non-timeout exit too: a sibling's failure, a cancel, an ancestor's deadline.
            // The body is done on the success path, so this is a no-op there; on every other it is
            // the same guarantee the deadline gives — the node's statements stop when the node
            // stops, rather than running on against a source database nobody is waiting for.
            if (body.isActive) {
                ctx.handle.cancelStatements(node.id)
                body.cancel()
            }
            scope.cancel()
        }
    }

    /**
     * A `TimeoutCancellationException` arrived — decide whose deadline it was, and return what to
     * raise.
     *
     * kotlinx hands a cancellation cause that is already a `CancellationException` to children
     * **unwrapped**, so the execution's own deadline, or an ancestor's, reaches this handler as
     * the very type the node would raise for its own. Scope liveness is the discriminator; the
     * exception's type carries no information at all here (see [cancelledByAncestor], and the
     * coroutine entry in MISTAKES).
     *
     * Returns rather than throws so the caller has exactly one `throw` per branch — a function
     * that raises three different things three different ways is hard to follow, and detekt is
     * right to say so.
     */
    private suspend fun deadlineOutcome(
        node: ExecutableNode,
        ctx: NodeExecutionContext,
        run: ExecutionRun,
        seconds: Long,
        startedAt: Instant,
        body: Deferred<NodeResult>,
        cause: TimeoutCancellationException,
    ): Throwable =
        if (cancelledByAncestor()) {
            bodyCancellationOutcome(node, ctx, body, cause)
        } else {
            nodeDeadlineExpired(node, ctx, run, seconds, startedAt, body, cause)
        }

    private fun isManagedAppend(
        node: ExecutableNode,
        ctx: NodeExecutionContext,
    ): Boolean {
        val output = node.output as? NodeOutput.Datasource ?: return false
        val session = ctx.lakeAppendSession ?: return false
        return node.type == NodeType.DQL && node.source is NodeSource.Tempdb && output.datasource == session.datasourceName
    }

    private suspend fun bodyCancellationOutcome(
        node: ExecutableNode,
        ctx: NodeExecutionContext,
        body: Deferred<NodeResult>,
        cancellation: CancellationException,
    ): Throwable =
        if (isManagedAppend(node, ctx)) {
            managedBodyOutcomeOr(node, ctx, body, cancellation)
        } else {
            bodyOutcomeOr(body, cancellation, ctx.handle)
        }

    private suspend fun managedBodyOutcomeOr(
        node: ExecutableNode,
        ctx: NodeExecutionContext,
        body: Deferred<NodeResult>,
        cancellation: CancellationException,
    ): Throwable {
        if (!body.isCompleted) {
            body.cancel(ctx.handle.abortReason?.let(::ExecutionAbortedException) ?: cancellation)
            ctx.handle.cancelStatements(node.id)
        }
        return preservedCancellation(cancellation, bodyOutcomeOr(body, cancellation, ctx.handle), ctx.handle)
    }

    private fun preservedCancellation(
        cancellation: CancellationException,
        bodyError: Throwable,
        handle: CancellationHandle,
    ): Throwable {
        if (bodyError === cancellation) return cancellation
        if (bodyError is ExecutionAbortedException && handle.abortReason != null) return bodyError
        if (bodyError is CancellationException) {
            copySuppressed(cancellation, bodyError)
            return cancellation
        }
        val abortReason = handle.abortReason
        return if (abortReason != null) {
            ExecutionAbortedException(abortReason).apply { addSuppressed(bodyError) }
        } else {
            if (bodyError !in cancellation.suppressed) cancellation.addSuppressed(bodyError)
            cancellation
        }
    }

    private fun copySuppressed(
        target: Throwable,
        source: Throwable,
    ) {
        source.suppressed.forEach { suppressed ->
            if (suppressed !== target && suppressed !in target.suppressed) target.addSuppressed(suppressed)
        }
    }

    /**
     * What the node ITSELF ended with, when our `await` was cancelled from outside (108 §A).
     *
     * With the body in a detached scope, a cancellation lands on the `await`, not on the body — so
     * the exception this function is here to recover would otherwise be lost, and with it the F8
     * guarantee that an aborted node still records what it hit. `CancellationHandle.withStatement`
     * converts a cancel-induced driver error into an `ExecutionAbortedException` carrying the
     * original as a **suppressed** exception, and `recordSuppressedFailure` reads exactly that
     * field; hand it the await's own cancellation instead and the abort snapshot shows a bare
     * ABORTED with no cause.
     *
     * The wait is bounded by `cancel-grace-seconds` and is not a new one: before the body was
     * detached, structured concurrency waited for the node to unwind with no bound at all. It runs
     * under `NonCancellable` because our scope is already cancelled and every suspension point on
     * a cancelled scope is skipped before it starts.
     *
     * ## The abort bound (#143)
     *
     * When the cancellation carries an [ExecutionAbortedException] the execution's outcome is
     * already decided — `ABORTED`, reason recorded, statements cancelled — and the only thing the
     * wait can still buy is the F8 suppressed driver record. That record arrives, when it arrives
     * at all, inside the cancel machinery's own active window: past
     * [CancellationHandle.reissueHorizonMillis] nothing is provoking the driver any more, and a
     * body still running is doing work the cancel cannot stop (measured on #143's witness: a
     * staging drain in H2 batch inserts, all of it beyond `Statement.cancel()`'s reach). Waiting
     * out the full abandonment grace there put the whole grace between the cancel's `204` and the
     * stream's `execution_aborted` — 4 980–5 023 ms over 20 trials against a client fallback of
     * exactly 5 000 ms — so an abort's wait is bounded by the horizon instead. The grace stays
     * the bound on every other path (timeout, ancestor), where the body's outcome IS the
     * decision.
     *
     * @return the body's own throwable, or [cancellation] when the body produced none in time.
     */
    private suspend fun bodyOutcomeOr(
        body: Deferred<NodeResult>,
        cancellation: CancellationException,
        handle: CancellationHandle,
    ): Throwable =
        withContext(NonCancellable) {
            val boundMillis =
                if (abortReasonOrNull(cancellation) != null) {
                    minOf(
                        config.cancelGraceSeconds.seconds.inWholeMilliseconds,
                        handle.reissueHorizonMillis,
                    )
                } else {
                    config.cancelGraceSeconds.seconds.inWholeMilliseconds
                }
            withTimeoutOrNull(boundMillis.milliseconds) {
                runCatching { body.await() }.exceptionOrNull()
            } ?: cancellation
        }

    /**
     * The node's deadline fired: interrupt its statements, wait out the grace, and build the
     * failure.
     *
     * The wait is on the BODY, not on the query — `join()` returns the moment the coroutine
     * completes however it completed, and the driver error the interrupt provoked is discarded
     * with it (the node's outcome is already decided, and a `57014` reported instead of
     * `pipeline.node.timeout` is exactly the mislabelling T202 fixed one level down).
     */
    private suspend fun nodeDeadlineExpired(
        node: ExecutableNode,
        ctx: NodeExecutionContext,
        run: ExecutionRun,
        seconds: Long,
        startedAt: Instant,
        body: Deferred<NodeResult>,
        cause: TimeoutCancellationException,
    ): Exception {
        if (isManagedAppend(node, ctx)) body.cancel(cause)
        val interrupted = ctx.handle.cancelStatements(node.id)
        // A PIPELINE node registers no statement of its own — its work is a CHILD execution with
        // its own registry — so the interrupt above is a no-op there and the only stop signal the
        // child can receive is this scope's cancellation. Send it BEFORE the wait, not after it
        // (merge-time review finding, 2026-09-10): otherwise the child runs on for the whole grace
        // period after the parent has already reported the timeout.
        if (node.type == NodeType.PIPELINE) body.cancel()
        val returned = withTimeoutOrNull(config.cancelGraceSeconds.seconds) { body.join() }
        if (returned == null && node.type != NodeType.PIPELINE) {
            LOG.warn(
                "event=node.statement_abandoned execution_id={} node_id={} timeout_seconds={} grace_seconds={} " +
                    "interrupted_statements={} still_registered={} correlation_id={} " +
                    "message=\"the driver did not return after cancel(); the node failed on schedule and this " +
                    "statement is no longer waited on\"",
                run.executionId,
                node.id,
                seconds,
                config.cancelGraceSeconds,
                interrupted,
                ctx.handle.registeredStatements(node.id),
                run.request.correlationId,
            )
        }
        return NodeTimeoutException(seconds, Duration.between(startedAt, Instant.now()).toMillis(), ctx.phases.current(node.id))
    }

    /** Records the failure a cancellation stood in front of, if there was one (F8). */
    private fun recordSuppressedFailure(
        node: ExecutableNode,
        run: ExecutionRun,
        cancellation: CancellationException,
    ) {
        val original = cancellation.suppressed.firstOrNull() ?: return
        val mapped = disclosed(run, (original as? NodeFailedSignal)?.error ?: ErrorCodeMapper.map(original, NodePhase.EXECUTE, node.id))
        run.stats.abortedWithCause(node.id, mapped)
    }

    private suspend fun completeNode(
        node: ExecutableNode,
        ctx: NodeExecutionContext,
        run: ExecutionRun,
        startedAt: Instant,
    ): NodeResult {
        // #1043: a published mutation's ordinary history keeps no node-computed value (ExecuteRequest.privateNodeValues).
        val result = runWithNodeDeadline(node, ctx, run, startedAt).let { if (run.request.privateNodeValues) it.withoutValues() else it }
        run.stats.completed(result)
        if (node.source is NodeSource.Datasource) metrics.resultSourceRead()
        metrics.nodeFinished(run.request.pipelineId, node.id, node.source, Duration.ofMillis(result.durationMs), result.rowsOut)
        // 149: the terminal progress sample precedes the node's own terminal event, always.
        flushOperation(node, ctx, run, OperationOutcome.COMPLETED)
        emitNode(run, NodeCompleted(run.executionId, node.id, NodeStats.of(result)))
        recordProgress(run)
        return result
    }

    /**
     * Records the failure, emits `node_failed` **exactly once**, and returns the exception to throw.
     *
     * The first branch is the funnel guard: `CancellationHandle.withStatement` already converts a
     * cancel-induced driver error, but a failure raised *outside* a registered statement — staging,
     * the result-store drain, write-back — can still land here while the execution is already
     * aborting. `node_failed` must never be emitted for one of those, because §10 allows exactly
     * one terminal event and an `execution_aborted` is already on its way.
     */
    private suspend fun failNode(
        node: ExecutableNode,
        ctx: NodeExecutionContext,
        run: ExecutionRun,
        cause: Exception,
    ): Exception {
        val signal = cause as? NodeFailedSignal
        val original = signal?.cause ?: cause
        val phase =
            if (cause is NodeTimeoutException && isManagedAppend(node, ctx)) {
                cause.phase ?: NodePhase.EXECUTE
            } else {
                NodePhase.EXECUTE
            }
        val rawMapped = disclosed(run, signal?.error ?: ErrorCodeMapper.map(cause, phase, node.id))
        val storageFailure = ResultFailureSanitizer.isStorageFailure(rawMapped, original)
        val mapped = if (storageFailure) ResultFailureSanitizer.sanitizeNodeError(run.executionId, node.id, rawMapped) else rawMapped
        val bounded = run.request.boundedDiagnostics

        // F8: the reason is recorded on EVERY path, including the two suppressed ones — only the
        // *event* is suppressed. On those two the node is `ABORTED`-with-cause rather than `FAILED`:
        // it was stopped by the execution ending, not by a fault of its own.
        ctx.handle.abortReason?.let {
            run.stats.abortedWithCause(node.id, mapped)
            flushOperation(node, ctx, run, OperationOutcome.ABORTED)
            return ExecutionAbortedException(it)
        }
        if (run.unwinding.get()) {
            run.stats.abortedWithCause(node.id, mapped)
            flushOperation(node, ctx, run, OperationOutcome.ABORTED)
            // The scope is already unwinding and this node's statement was interrupted by
            // [pollCancelFlag]'s cleanup to make that unwind actually stop the source query. The
            // resulting driver error is a *consequence* of the decided outcome, not an independent
            // failure: emitting `node_failed` for it would put a spurious query_execution_failed on
            // a stream whose terminal event is already pipeline_failed(timeout) or another node's.
            return CancellationException("node ${node.id} interrupted while the execution unwound")
        }
        run.stats.failed(node.id, mapped)
        // 057/T85: the failure record, completed ONCE here — the only place that holds the
        // unwrapped original cause — and then carried unchanged into `node_failed`, the
        // terminal `pipeline_failed` and `error_json`. The node runner attached the node
        // context and rendered SQL at the failure site; the recorder fills anything still
        // missing and adds the exception detail under `error-detail=full`.
        val failure = completeRecord(mapped, node, ctx, cause, bounded, omitException = storageFailure)
        // The log half of the page↔log pair: one ERROR line whose correlation id is the
        // join key the screen now shows, and whose throwable prints the SAME chain the
        // record transports. A streamed failure previously logged nothing at all — the
        // record was in the event and error_json only, so grepping the log by the
        // correlation id the UI displayed found silence (found on the 057 gate stack).
        // #1038: a body execution's line carries the code and no throwable — its message and
        // chain can quote the body, an extracted value or author text (BoundedFailure).
        if (bounded || storageFailure) {
            LOG.error(
                "node {} failed ({}) execution_id={} correlation_id={}",
                node.id,
                failure.code,
                run.executionId,
                run.request.correlationId,
            )
        } else {
            LOG.error(
                "node {} failed ({}) execution_id={} correlation_id={}",
                node.id,
                failure.code,
                run.executionId,
                run.request.correlationId,
                original,
            )
        }
        flushOperation(node, ctx, run, OperationOutcome.FAILED)
        emitNode(run, NodeFailed(run.executionId, node.id, failure, run.stats.snapshot(listOf(node.id)).first()))
        val thrownCause =
            when {
                bounded -> BoundedFailure.Cause(mapped.code)
                storageFailure -> ResultFailureSanitizer.nodeException(mapped)
                else -> original
            }
        return NodeExecutionException(node.id, mapped.code, mapped.details, thrownCause, failure)
    }

    /**
     * Completes the 057 failure record: node context for a failure the runner never
     * decorated (a PIPELINE node fails before render), and the [ExceptionDetail] of the
     * ORIGINAL failure — `cause.cause ?: cause` unwraps a [NodeFailedSignal] to the driver
     * throwable it wraps, the same unwrapping the thrown [NodeExecutionException] performs.
     */
    @Suppress("LongParameterList")
    private fun completeRecord(
        mapped: MappedError,
        node: ExecutableNode,
        ctx: NodeExecutionContext,
        cause: Exception,
        bounded: Boolean,
        omitException: Boolean = false,
    ): MappedError {
        val original = cause.cause ?: cause
        val base = mapped.copy(node = mapped.node ?: NodeErrorContext.of(node, dialectOf(node, ctx)))
        // A bounded or storage-failure record never carries the exception chain, whatever `error-detail` says (#1038, #1288).
        return if (config.errorDetail == ErrorDetail.FULL && !bounded && !omitException) {
            base.copy(exception = ExceptionDetail.of(original))
        } else {
            base
        }
    }

    private fun dialectOf(
        node: ExecutableNode,
        ctx: NodeExecutionContext,
    ): String? = if (node.source is NodeSource.Tempdb) ctx.tempdbDialect.name else null

    // -------------------------------------------------------------- outcomes

    /**
     * The success path — but the stored caller result is resolved **before** the terminal event.
     *
     * That ordering is the whole point (B3). Emitting `pipeline_completed` first and only then
     * discovering that `describe()` returns null left exactly one legal-looking outcome for a
     * lost result: `SUCCESS` with no `data_ready` — which is **wire-identical** to a legal
     * zero-caller run (§4.1, §10). A caller pipeline that silently returns no data is the worst
     * possible failure mode, and D9's "no fallback, fail loud" says so directly. Resolving first
     * means a vanished result fails the execution with `result.storage_unavailable` instead.
     */
    private suspend fun succeed(
        run: ExecutionRun,
        results: Map<String, NodeResult>,
        plan: ReusePlan? = null,
    ): ExecutionResult {
        // §4.1: no caller node → no data_ready at all. Legal, not an error.
        val resultRef = run.plan.callerNodeId?.let { results.getValue(it).callerResultRef }
        val view = resultRef?.let { resolveStoredResult(run, it) }

        // (write-transactions §3.5) The family's writes become durable HERE — after every
        // required node (children included) succeeded and the caller result was prepared,
        // before the terminal event claims SUCCESS. Root-owned by construction: only the root's
        // planning gate ever sets `run.localWriteTransaction` (a child inherits the family's
        // transaction through its request and settles nothing).
        val transaction = run.localWriteTransaction
        if (transaction != null) {
            // (#1035) The result is prepared and held: nothing below publishes it until the commit is
            // confirmed. `commit()` persists the attempt boundary first, so from the instant it is entered
            // every terminal path (cancellation, deadline, a lost acknowledgement, a dead instance's sweep)
            // reads "may have committed" and none may report ABORTED or FAILED for it.
            run.heldResultRef = resultRef
            run.heldResultView = view
            run.dataReadyPending.set(view != null)
            transaction.commit()
            return settleCommitted(run)
        }

        if (view !=
            null
        ) {
            metrics.resultComputed(ExecutorMetrics.COMPUTED_ISOLATED)
        }
        return completeSuccess(run, view, run.stats.snapshot(run.plan.dag.nodeIds), plan)
    }

    /**
     * The ordinary terminal success, for a computed result, a reused one and a run with none.
     *
     * A caller result is BOUND first (#1288): the metadata database commits the success, the counts and the exact content
     * this execution is served from in one transaction, and only then may anything say so — the event, the URL, the
     * returned result. An unconfirmed binding fails the run. From the binding to the announcement the steps run under
     * [NonCancellable]: a cancellation either lands before the binding and aborts the run, or after it and finds a
     * success that is already durable.
     */
    private suspend fun completeSuccess(
        run: ExecutionRun,
        view: StoredResultView?,
        stats: List<NodeStats>,
        plan: ReusePlan? = null,
    ): ExecutionResult {
        // (#1035) A CHILD of an enrolled family finished provisionally: its writes are not durable until
        // the root commits. Its record is withheld (pending settlement), no event claims success to a
        // stream, and no result URL is announced — the root's terminal write settles it.
        val provisional = run.request.localWriteTransaction != null
        if (view == null) return publishSuccess(run, null, stats, provisional)
        currentCoroutineContext().ensureActive()
        return withContext(NonCancellable) {
            bindResult(run, view, settlesStatus = !provisional, plan = plan)
            publishSuccess(run, view, stats, provisional)
        }
    }

    private suspend fun publishSuccess(
        run: ExecutionRun,
        view: StoredResultView?,
        stats: List<NodeStats>,
        provisional: Boolean,
    ): ExecutionResult {
        val completedAt = Instant.now()
        run.emitTerminal {
            emit(
                PipelineCompleted(
                    executionId = run.executionId,
                    pipelineId = run.request.pipelineId,
                    pipelineVersion = run.request.pipelineVersion,
                    startedAt = run.startedAt,
                    completedAt = completedAt,
                    durationMs = run.elapsedMsAt(completedAt),
                    nodeStats = stats,
                    contextSnapshot = historySnapshot(run),
                    provisional = provisional,
                    // (#1035) The terminal row carries the caller result's counts: a reader can never see a
                    // SUCCESS that had a caller result as one with none, whatever later happens to the store.
                    resultRowCount = view?.totalRows,
                    resultSizeBytes = view?.bytes,
                ),
            )
        }
        // §6.4.2: built from the **stored** result, never from the ResultSet.
        if (!provisional && view != null) announceResult(run, view)
        metrics.executionFinished(run.request.pipelineId, ExecutionStatus.SUCCESS, run.elapsed(completedAt))
        return run.result(ExecutionStatus.SUCCESS, stats, view?.reference, completedAt)
    }

    /**
     * Authorizes and commits the run's binding, or throws. The reuse policy is asked again for a shared fill: what
     * allowed the lookup may have been withdrawn while the run was working.
     *
     * The write has the lifecycle writes' bound. Past it the statement may still land, which is safe either way: it only
     * applies to a row the run has not ended yet, and the failure this throws ends in a terminal write of its own.
     */
    private suspend fun bindResult(
        run: ExecutionRun,
        view: StoredResultView,
        settlesStatus: Boolean,
        plan: ReusePlan? = null,
    ) {
        val binding = run.bindingTo(view, plan)
        requireLiveBinding(run, binding)
        val success = run.boundSuccess(view, settlesStatus)
        run.lastBoundReference = view.reference
        run.lastBoundSuccess = success
        val attempt = CoroutineScope(dispatcher.context + SupervisorJob()).async { commitBinding(binding, success) }
        run.bindingAttempt = attempt
        val confirmed =
            try {
                withTimeoutOrNull(config.lifecycleWriteTimeoutSeconds.seconds) { attempt.await() } == true
            } catch (e: DataAccessException) {
                LOG.error("Result binding of execution {} failed ({})", run.executionId, e.javaClass.simpleName)
                false
            }
        if (confirmed) {
            if (resultBindings !== ResultBindings.EXECUTION_OWNED) run.resultCommitted.set(true)
            return
        }
        val commitConfirmed = run.localWriteTransaction?.commitConfirmed == true
        val settled =
            withContext(NonCancellable + dispatcher.context) {
                resultBindings.settleBinding(run.executionId, success, commitConfirmed)
            }
        when (settled) {
            BindingSettlement.Bound -> {
                if (resultBindings !== ResultBindings.EXECUTION_OWNED) run.resultCommitted.set(true)
            }

            BindingSettlement.FencedFailed, BindingSettlement.FencedUnavailable -> {
                throw ResultFailureSanitizer.unavailable(run.executionId, "binding_unconfirmed")
            }

            BindingSettlement.Unconfirmed -> {
                run.bindingUnconfirmed.set(true)
                throw ResultFailureSanitizer.unavailable(run.executionId, "binding_unconfirmed")
            }
        }
    }

    /** A shared fill is bound together with the settlement of this execution's waiter, and only to that one's attempt. */
    private fun commitBinding(
        binding: ExecutionResultBinding,
        success: BoundSuccess,
    ): Boolean =
        if (binding.reference is ResultReference.Reusable) {
            requireNotNull(resultSharing.fills).bind(binding, success)
        } else {
            resultBindings.bindSuccess(binding, success)
        }

    /**
     * Announces an ordinary run's stored result, and only then marks it delivered (#1287): a result nobody was
     * told about is discarded with its workspace charge. Both steps run under [NonCancellable], because an emit
     * that has already reached the stream may still end by rethrowing a cancellation — and an announced result
     * must never be deleted.
     */
    private suspend fun announceResult(
        run: ExecutionRun,
        view: StoredResultView,
    ) = withContext(NonCancellable) {
        val ttl = view.ttlSeconds ?: run.resultTtlSeconds(config)
        emit(DataReady.from(run.executionId, run.request.pipelineId, view, resultUrls.urlFor(run.executionId), ttl))
        run.resultCommitted.set(true)
    }

    /**
     * (#1035) The root's confirmed commit: publishes terminal SUCCESS and the designated caller
     * result. Reached from the normal success path and from every handler that finds the commit
     * already confirmed (a late cancellation, a deadline, a failed delivery) — the writes are
     * durable, so the execution is SUCCESS whatever happened to delivery. A delivery failure after
     * the confirmation is recorded separately (`result_unavailable`) and never changes the status
     * or re-runs any business SQL.
     *
     * The held result is re-checked against the store BEFORE the terminal event ([heldDelivery]):
     * a result lost between its preparation and now is recorded on the terminal row itself
     * (`result_unavailable`, with the prepared counts) and is never announced.
     */
    private suspend fun settleCommitted(run: ExecutionRun): ExecutionResult {
        val delivery = heldDelivery(run)
        val completedAt = Instant.now()
        val stats = run.stats.snapshot(run.plan.dag.nodeIds)
        val unavailable = delivery is HeldResultDelivery.Unavailable
        if (run.bindingUnconfirmed.get()) {
            run.resultUnavailable.set(true)
            metrics.executionFinished(run.request.pipelineId, ExecutionStatus.SUCCESS, run.elapsed(completedAt))
            return run.result(ExecutionStatus.SUCCESS, stats, run.heldResultRef, completedAt, resultUnavailable = true)
        }
        run.emitTerminal {
            emit(
                PipelineCompleted(
                    executionId = run.executionId,
                    pipelineId = run.request.pipelineId,
                    pipelineVersion = run.request.pipelineVersion,
                    startedAt = run.startedAt,
                    completedAt = completedAt,
                    durationMs = run.elapsedMsAt(completedAt),
                    nodeStats = stats,
                    contextSnapshot = historySnapshot(run),
                    resultUnavailable = unavailable,
                    settlesFamily = true,
                    resultRowCount = delivery.prepared?.totalRows,
                    resultSizeBytes = delivery.prepared?.bytes,
                ),
            )
            metrics.executionFinished(run.request.pipelineId, ExecutionStatus.SUCCESS, run.elapsed(completedAt))
        }
        if (unavailable) markResultUnavailable(run)
        deliverHeldResult(run, delivery)
        return run.result(ExecutionStatus.SUCCESS, stats, run.heldResultRef, completedAt, resultUnavailable = run.resultUnavailable.get())
    }

    /**
     * (#1035) Decides, once per run, what the confirmed commit can publish of its held caller result
     * ([HeldResultDelivery]). Runs after the confirmation and before the terminal event, under
     * [NonCancellable] (a cancellation after the confirmation must not cost the caller a durable
     * commit's result). The announcement's URL is built first, then the stored result is read back
     * from the store: a key that is gone, or a store or URL failure, makes the result unavailable —
     * the status stays SUCCESS and nothing is announced. Never throws.
     */
    private suspend fun heldDelivery(run: ExecutionRun): HeldResultDelivery {
        run.heldDelivery.get()?.let { return it }
        val decided = withContext(NonCancellable) { verifyHeldResult(run) }
        return if (run.heldDelivery.compareAndSet(null, decided)) decided else requireNotNull(run.heldDelivery.get())
    }

    private suspend fun verifyHeldResult(run: ExecutionRun): HeldResultDelivery {
        val prepared = run.heldResultView ?: return HeldResultDelivery.NoCaller
        return try {
            val url = resultUrls.urlFor(run.executionId)
            // §15.2: a Redis read is blocking I/O and belongs on the executor's own pool.
            val stored = resultCall(run) { resultStore.verifyComplete(prepared.reference, run.request.resultPageRows) }
            if (stored == null) {
                LOG.error(
                    "Stored result of execution {} is gone after its confirmed commit; status stays SUCCESS, result unavailable",
                    run.executionId,
                )
                HeldResultDelivery.Unavailable(prepared)
            } else {
                // #1288: the commit stands whatever happens here, so a binding that is not confirmed makes the result
                // unavailable instead of failing the run, and nothing is executed again.
                bindResult(run, stored, settlesStatus = true)
                HeldResultDelivery.Deliverable(prepared, stored, url)
            }
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Exception,
        ) {
            LOG.error(
                "Result of execution {} could not be prepared for delivery after its confirmed commit ({}); status stays SUCCESS",
                run.executionId,
                e.javaClass.simpleName,
            )
            HeldResultDelivery.Unavailable(prepared)
        }
    }

    /**
     * Announces the held caller result (`data_ready`) exactly once, after the confirmed commit, from
     * the view [heldDelivery] read back after the confirmation. Runs under [NonCancellable]: a
     * cancellation that landed after the confirmation must not cost the caller the result of a commit
     * that is durable. A failure is NOT rethrown — the commit stands — it marks the row's
     * `result_unavailable` and is logged without row data.
     */
    private suspend fun deliverHeldResult(
        run: ExecutionRun,
        delivery: HeldResultDelivery,
    ) {
        if (delivery !is HeldResultDelivery.Deliverable) return
        if (!run.dataReadyPending.compareAndSet(true, false)) return
        withContext(NonCancellable) {
            try {
                val ttl = delivery.view.ttlSeconds ?: run.resultTtlSeconds(config)
                emit(DataReady.from(run.executionId, run.request.pipelineId, delivery.view, delivery.url, ttl))
                run.resultCommitted.set(true)
            } catch (
                @Suppress("TooGenericExceptionCaught") e: Exception,
            ) {
                LOG.error(
                    "Result delivery of execution {} failed after its confirmed commit ({}); status stays SUCCESS",
                    run.executionId,
                    e.javaClass.simpleName,
                )
                markResultUnavailable(run)
            }
        }
    }

    /** (#1035) Records the confirmed commit's undelivered result on the run and its row; best effort, never throws. */
    private suspend fun markResultUnavailable(run: ExecutionRun) {
        run.resultUnavailable.set(true)
        withContext(NonCancellable + dispatcher.context) { run.localWriteTransaction?.markResultUnavailable() }
    }

    /**
     * (#1035) What a terminal path does when the family's commit boundary was crossed — the single
     * funnel every `catch` of [runExecution] passes through before its ordinary handler.
     *
     * - boundary not crossed (no transaction, or no commit attempt): returns null — the ordinary
     *   rollback-and-fail/abort handler runs, with rollback evidence on confirmation;
     * - crossed and the driver CONFIRMED: settles SUCCESS ([settleCommitted]) and returns the result;
     * - crossed and NOT confirmed: the commit may have landed — terminal OUTCOME_UNKNOWN, never a
     *   rollback claim and never a replay; throws the catalogued commit failure.
     *
     * When the cause is a cancellation from an ANCESTOR the terminal row is still written, then the
     * cancellation is rethrown so the ancestor's structured concurrency unwinds as before.
     */
    private suspend fun settleCommitWindow(
        run: ExecutionRun,
        cause: Throwable,
    ): ExecutionResult? {
        val transaction = run.localWriteTransaction ?: return null
        if (!transaction.commitAttempted) return null
        val unwoundByAncestor = cause is CancellationException && cancelledByAncestor()
        if (transaction.commitConfirmed) {
            val result = settleCommitted(run)
            if (unwoundByAncestor) throw cause
            return result
        }
        val failure = settleOutcomeUnknown(run, cause)
        throw if (unwoundByAncestor) cause else failure
    }

    /**
     * (#1035) The funnel every `catch` of [runExecution] passes through: the commit boundary decides first
     * ([settleCommitWindow]); only when it was not crossed does the ordinary handler [ordinary] run.
     */
    private suspend inline fun settledOr(
        run: ExecutionRun,
        cause: Throwable,
        ordinary: () -> Nothing,
    ): ExecutionResult = settleCommitWindow(run, cause) ?: ordinary()

    /** Terminal OUTCOME_UNKNOWN: the commit was attempted and its acknowledgement never arrived. */
    private suspend fun settleOutcomeUnknown(
        run: ExecutionRun,
        cause: Throwable,
    ): DatapipelinesException {
        val failedAt = Instant.now()
        // #1038: a body execution's failure keeps no driver text or cause chain (BoundedFailure).
        val bounded = run.request.boundedDiagnostics
        val failure =
            (cause as? DatapipelinesException)
                ?.takeIf { it.code == PipelineErrorCodes.Execution.LOCAL_WRITE_COMMIT_FAILED && !bounded }
                ?: DatapipelinesException(
                    code = PipelineErrorCodes.Execution.LOCAL_WRITE_COMMIT_FAILED,
                    message = "The pipeline's local write transaction could not be committed; its outcome is unknown",
                    details = mapOf("execution_id" to run.executionId.toString()),
                    cause = cause.takeUnless { bounded },
                )
        val record =
            MappedError(failure.code, failure.message.orEmpty(), failure.details)
                .let { if (config.errorDetail == ErrorDetail.FULL) it.copy(exception = ExceptionDetail.of(failure)) else it }
        run.emitTerminal {
            emit(
                pipelineFailed(run, failedAt, failedNodeId = null, error = record)
                    .copy(status = ExecutionStatus.OUTCOME_UNKNOWN),
            )
            metrics.executionFinished(run.request.pipelineId, ExecutionStatus.OUTCOME_UNKNOWN, run.elapsed(failedAt))
        }
        return failure
    }

    /** Verifies the whole stored result before the run pays out terminal success. */
    private suspend fun resolveStoredResult(
        run: ExecutionRun,
        resultRef: ResultReference,
    ): StoredResultView {
        val view = resultCall(run) { resultStore.verifyComplete(resultRef, run.request.resultPageRows) }
        if (view != null) return view
        val error = ResultFailureSanitizer.unavailable(run.executionId, "content_unreadable")
        if (!run.stats.hasRecordedNodes()) throw error
        val callerId = run.plan.callerNodeId ?: ""
        val record =
            MappedError(
                code = error.code,
                message = error.message.orEmpty(),
                details = error.details,
                node = run.plan.callerNodeId?.let { NodeErrorContext.of(run.plan.dag.node(it)) },
                exception = null,
            )
        throw NodeExecutionException(callerId, error.code, error.details, error, record)
    }

    private suspend fun failWithNode(
        run: ExecutionRun,
        e: NodeExecutionException,
    ): Nothing {
        val failedAt = Instant.now()
        // node_failed was already emitted at the failure site — not re-emitted here (§5.2).
        // 057: the terminal event carries the SAME failure record, already completed at the
        // recording site — rebuilt from code/details only on the one path that never passed
        // through failNode (the vanished-result throw in resolveStoredResult carries its own).
        val record = e.errorRecord ?: MappedError(e.errorCode, e.message.orEmpty(), e.errorDetails)
        // §4 row 3: a failed node rolls the family's writes back — root-owned (see [succeed]),
        // best-effort, BEFORE the terminal event reports FAILED.
        run.localWriteTransaction?.rollbackQuietly()
        run.emitTerminal { emit(pipelineFailed(run, failedAt, e.nodeId, record)) }
        metrics.executionFinished(run.request.pipelineId, ExecutionStatus.FAILED, run.elapsed(failedAt))
        throw PipelineExecutionFailed(e.nodeId, e.errorCode, e.errorDetails, e.errorRecord)
    }

    /** A timeout is a **failure**, not a cancellation: status `FAILED`, code `execution.timeout`. */
    private suspend fun failWithTimeout(
        run: ExecutionRun,
        cause: TimeoutCancellationException,
    ): Nothing {
        val failedAt = Instant.now()
        val timeout = PipelineTimeoutException(run.stats.runningNodeIds().firstOrNull(), run.elapsedMsAt(failedAt))
        // 057: the same exception detail a node failure carries — a timeout's stack names the
        // coroutine machinery that fired, and the record stays shape-identical across causes.
        val error =
            MappedError(timeout.code, timeout.message.orEmpty(), timeout.details)
                .let { if (config.errorDetail == ErrorDetail.FULL) it.copy(exception = ExceptionDetail.of(cause)) else it }
        run.localWriteTransaction?.rollbackQuietly()
        run.emitTerminal { emit(pipelineFailed(run, failedAt, timeout.timedOutNodeId, error)) }
        metrics.executionFinished(run.request.pipelineId, ExecutionStatus.FAILED, run.elapsed(failedAt))
        throw timeout.also { it.addSuppressed(cause) }
    }

    /**
     * A catalogued failure from execution setup (§5.1 steps 8-10) — today only staging creation.
     *
     * It reaches the stream as `pipeline_failed` with the code the raising module chose, on an
     * execution that has already emitted `execution_started` (F9). No node ever started, so every
     * node reports `ABORTED` in the snapshot.
     */
    private suspend fun failWithSetup(
        run: ExecutionRun,
        e: DatapipelinesException,
    ): Nothing {
        val failedAt = Instant.now()
        val failure = ResultFailureSanitizer.sanitize(run.executionId, e) as DatapipelinesException
        // 057: setup failures carry the exception detail too (no node context, no SQL —
        // neither exists yet); the raised module's own cause chain walks exactly like a
        // driver's.
        val error =
            MappedError(failure.code, failure.message.orEmpty(), failure.details)
                .let {
                    if (config.errorDetail == ErrorDetail.FULL && failure.code != PipelineErrorCodes.Result.STORAGE_UNAVAILABLE) {
                        it.copy(exception = ExceptionDetail.of(failure))
                    } else {
                        it
                    }
                }
        run.localWriteTransaction?.rollbackQuietly()
        if (!run.bindingUnconfirmed.get()) {
            val failedNodeId = (failure as? PipelineTimeoutException)?.timedOutNodeId
            run.emitTerminal { emit(pipelineFailed(run, failedAt, failedNodeId, error)) }
        }
        metrics.executionFinished(run.request.pipelineId, ExecutionStatus.FAILED, run.elapsed(failedAt))
        throw failure
    }

    private suspend fun abort(
        run: ExecutionRun,
        e: ExecutionAbortedException,
    ): Nothing {
        val abortedAt = Instant.now()
        run.localWriteTransaction?.rollbackQuietly()
        run.emitTerminal {
            emit(
                ExecutionAborted(
                    executionId = run.executionId,
                    pipelineId = run.request.pipelineId,
                    reason = e.reason,
                    abortedAt = abortedAt,
                    nodeStats = run.stats.snapshot(run.plan.dag.nodeIds),
                    contextSnapshot = historySnapshot(run),
                    settlesFamily = run.localWriteTransaction != null,
                ),
            )
        }
        metrics.executionAborted(e.reason)
        metrics.executionFinished(run.request.pipelineId, ExecutionStatus.ABORTED, run.elapsed(abortedAt))
        throw e
    }

    /**
     * True when this execution's scope was cancelled by something ABOVE it rather than by its own
     * deadline or its own registry (F1).
     *
     * `runExecution`'s own `coroutineContext` is its **caller's** — for a child execution, the
     * parent PIPELINE node's coroutine; for a root, the launcher's scope. Its own
     * `withTimeout`/`handle.cancel()` cancel only the scopes *inside* the `try`, so that job is
     * still active when the execution stopped itself, and inactive exactly when an ancestor stopped
     * it. That is the whole discriminator, and it needs no exception-shape guesswork: kotlinx hands
     * a cancellation cause that is already a `CancellationException` down to children **unwrapped**
     * (`JobSupport.getChildJobCancellationCause`), so a parent's `TimeoutCancellationException`
     * arrives at a child as the very type the child would raise for its own expired deadline.
     */
    private suspend fun cancelledByAncestor(): Boolean = !coroutineContext.isActive

    /**
     * The execution's scope was cancelled from **outside** it — structural cancellation (F1).
     *
     * A child execution runs inside its parent's node coroutine, so a parent that times out (or is
     * cancelled with a cause the family does not share) takes the child down with it. Before this
     * handler the child reported that as its OWN `pipeline.execution.timeout` — a `FAILED` row
     * quoting an elapsed time far below the configured timeout, for an execution that never
     * exceeded its deadline. Cancellation is not failure (§8.3), so the outcome is `ABORTED`.
     *
     * A root reaches here by the same route whenever the scope that launched it is cancelled from
     * outside (`ExecutionStreamLauncher`'s `scope` at shutdown) — the path was never child-specific, only
     * child-*reachable* in normal operation, which is why the handler lives on the shared path
     * rather than in the composition runner.
     *
     * The ORIGINAL exception is rethrown untouched, so the ancestor's structured concurrency
     * unwinds exactly as before. Persistence of the terminal event survives the cancelled scope
     * because [ExecutionRun.emitTerminal] runs its block under [NonCancellable] — see its KDoc; the
     * metrics sit inside that block so a terminal event that already won the CAS cannot be
     * double-counted.
     */
    private suspend fun abortStructurally(
        run: ExecutionRun,
        cancellation: CancellationException,
    ): Nothing {
        val reason = familyAbortReason(cancellation)
        val abortedAt = Instant.now()
        // Outside the `emitTerminal` block on purpose as well as inside it: this path runs on an
        // already-cancelled scope, and rollbackQuietly carries its own NonCancellable hop (§3.3).
        run.localWriteTransaction?.rollbackQuietly()
        run.emitTerminal {
            emit(
                ExecutionAborted(
                    executionId = run.executionId,
                    pipelineId = run.request.pipelineId,
                    reason = reason,
                    abortedAt = abortedAt,
                    nodeStats = run.stats.snapshot(run.plan.dag.nodeIds),
                    contextSnapshot = historySnapshot(run),
                    settlesFamily = run.localWriteTransaction != null,
                ),
            )
            metrics.executionAborted(reason)
            metrics.executionFinished(run.request.pipelineId, ExecutionStatus.ABORTED, run.elapsed(abortedAt))
        }
        throw cancellation
    }

    /**
     * The family's own abort reason if the cancellation chain carries one, else [AbortReason.CANCELLED].
     *
     * A `DELETE /executions/{id}` against an ancestor reaches here as
     * `JobCancellationException(cause = … = ExecutionAbortedException(reason))` — one wrapping layer
     * per generation — so the reason a user asked for survives onto the descendant's row. A parent
     * *timeout* carries `TimeoutCancellationException` instead, and there is no `AbortReason` for
     * "an ancestor timed out": `cancelled` is the honest catalogued answer (§6.4.8 lists three, and
     * adding a fourth would be a wire-catalogue change this finding does not need). The walk is
     * depth-bounded so a pathological cause cycle cannot spin.
     */
    private fun familyAbortReason(cancellation: CancellationException): AbortReason =
        abortReasonOrNull(cancellation) ?: AbortReason.CANCELLED

    private fun abortReasonOrNull(cancellation: CancellationException): AbortReason? =
        generateSequence(cancellation as Throwable) { it.cause }
            .take(MAX_CAUSE_DEPTH)
            .filterIsInstance<ExecutionAbortedException>()
            .firstOrNull()
            ?.reason

    /**
     * [error] as the execution may disclose it: unchanged, or — for an execution that carries a
     * structured request body or is a child of one — the bounded form ([BoundedFailure]).
     */
    private fun disclosed(
        run: ExecutionRun,
        error: MappedError,
    ): MappedError = if (run.request.boundedDiagnostics) BoundedFailure.of(error) else error

    /**
     * The Context snapshot the terminal events carry into ordinary history: the whole resolved Context, or — on a run
     * whose node values are private (#1043, [ExecuteRequest.privateNodeValues]) — only the run's inputs (org config,
     * platform keys, typed parameters), never a value a node computed.
     */
    private fun historySnapshot(run: ExecutionRun): Map<String, Any?> =
        if (run.request.privateNodeValues) run.context.inputSnapshot() else run.context.snapshot()

    private fun pipelineFailed(
        run: ExecutionRun,
        failedAt: Instant,
        failedNodeId: String?,
        error: MappedError,
    ) = PipelineFailed(
        executionId = run.executionId,
        pipelineId = run.request.pipelineId,
        pipelineVersion = run.request.pipelineVersion,
        startedAt = run.startedAt,
        failedAt = failedAt,
        durationMs = run.elapsedMsAt(failedAt),
        failedNodeId = failedNodeId,
        error = disclosed(run, error),
        nodeStats = run.stats.snapshot(run.plan.dag.nodeIds),
        contextSnapshot = historySnapshot(run),
        settlesFamily = run.localWriteTransaction != null,
    )

    // ------------------------------------------------------------ plumbing

    /**
     * The `finally` of §5.1 step 16, which runs on **every** path — success, failure, timeout,
     * cancellation. `Staging.close()` is contractually non-throwing (staging §3.4), so tempdb
     * cleanup cannot mask the real outcome — and since #118 it never WAITS either: a node body
     * abandoned by [runWithNodeDeadline] may still hold a staging lease inside a driver call,
     * and `close()` quarantines that lease rather than blocking this thread on it; the lease's
     * own return finishes the cleanup (staging §6).
     */
    private suspend fun cleanup(
        executionId: UUID,
        staging: Staging?,
        lakeSession: co.datapipelines.pipeline.LakeAppendSession?,
        localWrite: LocalWriteTransaction?,
        endUserIdentity: IdentityBind?,
    ) {
        cancellationRegistry.deregister(executionId)
        // The one path every execution takes, which is why the progress sink's per-execution state
        // is released here rather than on any of the outcome branches.
        progress.forget(executionId)
        // §15.2: a Redis DELETE and an H2 table sweep are both blocking; neither may run on a
        // caller thread that might be a Netty event loop. `NonCancellable` because cleanup must
        // complete even when we got here by cancellation.
        withContext(dispatcher.context + NonCancellable + ExecutionIdentityJdbc.forIdentity(endUserIdentity)) {
            try {
                // The local write transaction's connection goes back to the pool on every path —
                // after the terminal settle (commit/rollback) the handlers already performed, and
                // as the last resort before the pool's own reset (§3.3).
                localWrite?.close()
                cancellationFlags.clear(executionId)
            } finally {
                try {
                    staging?.close()
                } finally {
                    lakeSession?.close()
                }
            }
        }
    }

    /**
     * The `node_progress` pump (149 §4): every [PROGRESS_PUMP_TICK_MS] it asks each tracker for
     * a due sample and emits it. The tick decides only how promptly a state change is NOTICED;
     * how many samples exist is the tracker's rule (first sample, first entry into a state,
     * then at most once per `progress-sample-interval-seconds`). A tracker whose terminal sample
     * the node coroutine already published is skipped, and the per-tracker lock means a pump
     * sample can never follow that terminal one on the wire.
     *
     * Cancelled from the same `finally` as the poller, so it stops before any terminal event.
     */
    private suspend fun pumpProgress(
        run: ExecutionRun,
        ctx: NodeExecutionContext,
    ) {
        while (true) {
            delay(PROGRESS_PUMP_TICK_MS)
            ctx.operations.all().forEach { tracked ->
                if (tracked.terminalPublished) return@forEach
                tracked.publishLock.withLock {
                    // Drains the queued first-entry samples, then at most one periodic one.
                    while (!tracked.terminalPublished) {
                        val sample = tracked.tracker.sampleIfDue() ?: break
                        emitNode(run, NodeProgress(run.executionId, sample))
                    }
                }
            }
        }
    }

    /**
     * The terminal `node_progress` sample (149 §2): exactly once per started operation, emitted
     * by the node's own coroutine BEFORE its `node_completed`/`node_failed` — the tracker is
     * sealed here, so an abandoned driver body's later observations publish nothing.
     *
     * `committed` is commit EVIDENCE decided by the tracker from the writer's own reports — a
     * confirmed commit survives a node that fails afterwards, a confirmed rollback reads false,
     * and an unobserved outcome stays absent ([NodeOperationTracker.finish], review R149-1).
     */
    private suspend fun flushOperation(
        node: ExecutableNode,
        ctx: NodeExecutionContext,
        run: ExecutionRun,
        outcome: OperationOutcome,
    ) {
        val tracked = ctx.operations.tracked(node.id) ?: return
        tracked.publishLock.withLock {
            if (tracked.terminalPublished) return
            tracked.terminalPublished = true
            val tracker = tracked.tracker
            // First-entry samples the pump has not collected yet go out first, in sequence.
            tracker.drainPending().forEach { emitNode(run, NodeProgress(run.executionId, it)) }
            emitNode(run, NodeProgress(run.executionId, tracker.finish(outcome)))
        }
    }

    /** Writes the execution's live per-node state (108 §D) — node boundaries, unthrottled. */
    private fun recordProgress(run: ExecutionRun) {
        if (!run.listenedTo) return
        progress.record(run.executionId, run.stats.liveSnapshot(run.plan.dag.nodeIds))
    }

    /**
     * Stamps `heartbeat_at` every `heartbeat-seconds` for as long as this execution runs (108 §D).
     *
     * Its own coroutine rather than a ride-along on [pollCancelFlag], even though the two default
     * to the same interval, because they are two different facts with two different tuning
     * pressures: the poll interval is how fast a CANCEL lands, the heartbeat is how fast a DEAD
     * INSTANCE's rows are reaped. An operator lowering one has no reason to be moving the other,
     * and coupling them would make the sweep's ~45-second promise depend on an SSE setting.
     *
     * Cancelled from the same `finally` as the poller, so it stops the instant the execution ends.
     */
    private suspend fun heartbeat(
        run: ExecutionRun,
        alongside: () -> Unit = {},
    ) {
        val interval = Duration.ofSeconds(config.heartbeatSeconds).toMillis()
        while (true) {
            delay(interval)
            progress.heartbeat(run.executionId)
            try {
                alongside()
            } catch (e: DataAccessException) {
                LOG.warn("Waiter heartbeat of execution {} not written ({})", run.executionId, e.javaClass.simpleName)
            }
        }
    }

    /**
     * Re-reads the cross-instance cancel flag on the §8.3.1 tick until the execution ends — and, on
     * the way out, interrupts any statement still in flight.
     *
     * That `finally` is how a timeout reaches the source query (B4a). `withTimeout` cancels this
     * coroutine the instant the deadline passes — a suspended `delay` is cancellable, so the block
     * runs immediately, while the blocked node is still inside `executeQuery`. Hooking the poller's
     * cancellation rather than arming a second timer is what makes it race-free: there is one
     * deadline, not two that can fire in either order.
     *
     * It fires on the failure path too, which §8.3.3 asks for in as many words ("running siblings
     * have their registered `Statement.cancel()` invoked by the same handle") and which was equally
     * missing. On the clean path there is nothing running, so it is a no-op.
     */
    private suspend fun pollCancelFlag(
        run: ExecutionRun,
        handle: CancellationHandle,
    ) {
        val interval = Duration.ofSeconds(config.cancelPollIntervalSeconds).toMillis()
        try {
            while (true) {
                delay(interval)
                checkCancelFlag(run)
            }
        } finally {
            if (run.stats.runningNodeIds().isNotEmpty()) {
                run.unwinding.set(true)
                handle.cancelStatements()
            }
        }
    }

    /**
     * Reads the cross-instance flag for this execution — and, for a CHILD, for its family root
     * too (design §4.3, D8). Flags are keyed per execution id (`dp:cancel:{execution_id}`), so
     * both reads are required: the child's own flag stops it alone, the root's flag — set by
     * `DELETE /executions/{id}` against the ancestor — stops the whole family.
     */
    private fun checkCancelFlag(run: ExecutionRun) {
        // A shared computation is not cancelled with the execution that started it; its own handle is.
        if (run.origin != null) return
        cancellationFlags.read(run.executionId)?.let { cancellationRegistry.cancel(run.executionId, it) }
        val root = run.request.rootExecutionId
        if (root != null && root != run.executionId && !run.request.sharedComputation) {
            cancellationFlags.read(root)?.let { cancellationRegistry.cancel(run.executionId, it) }
        }
    }

    private fun nodeContext(
        request: ExecuteRequest,
        resources: ExecutionStaging,
        handle: CancellationHandle,
        run: ExecutionRun,
        values: RunContext,
        fill: ReusableFillWrite?,
    ): NodeExecutionContext {
        val tempdbDialect = request.pipeline.settings.tempdb.engine.dialect
        // 2026-12-08 ruling (#1124 r10): nodes get the staging engine itself even when an end
        // user's id is bound — H2 tempdb accepts the id like any other value, and the refusal
        // wrapper this call site used to select is gone.
        val staging = resources.staging
        // B2: the pipeline's `settings.tempdb.config.max_memory_mb` may only ever LOWER the
        // operator's global ceiling, never raise it. Save-time validation only checks `> 0`, so an
        // author could otherwise declare 1_000_000 MB and disable `checkStagingBudget` — the ONLY
        // ceiling on the `withConnection` paths — turning one `CREATE TABLE AS SELECT` over a
        // generated range into a whole-instance OOM for every tenant on the box. D6 gives the
        // pipeline an override; reading it as "may relax the operator's limit" is not a reading
        // any deployment could safely run.
        val budgetMb =
            request.pipeline.settings.tempdb.maxMemoryMb
                ?.toLong()
                ?.coerceAtMost(config.stagingMaxMemoryMb)
                ?: config.stagingMaxMemoryMb
        return NodeExecutionContext(
            executionId = run.executionId,
            staging = staging,
            handle = handle,
            values = values,
            warnings = run.warnings,
            resultTtlSeconds = run.resultTtlSeconds(config),
            resultRetention = run.resolvedRetention,
            resultFill = fill,
            withoutClock = request.withoutClock || run.reusePlan != null,
            renderBudgetChars = config.renderOutputBudgetChars(budgetMb),
            stagingMaxMemoryMb = budgetMb,
            tempdbDialect = tempdbDialect,
            pipelineQueryTimeoutSeconds = request.pipeline.settings.queryTimeoutSeconds,
            userId = request.userId,
            executedByKeyKind = request.executedByKeyKind,
            // A null rootExecutionId on the request marks a ROOT execution — its own id is the
            // family's root, exactly as the repository persists it (metadata-db §4.6).
            rootExecutionId = request.rootExecutionId ?: run.executionId,
            sharedComputation = run.origin != null || request.sharedComputation,
            compositionDepth = request.compositionDepth,
            directSink = request.directSink,
            // F5: carried so a PIPELINE node's child request can inherit it. Without it the child
            // minted a fresh random id and the family could not be joined by the one field that
            // exists to join it.
            correlationId = request.correlationId,
            workspaceId = request.workspaceId,
            // A13: the frozen reference travels with the context so a PIPELINE node's child
            // request can inherit it — the family resolves bindings on one logical time.
            reference = request.reference,
            lakeAppendGrant = request.lakeAppendGrant,
            lakeAppendSession = resources.session,
            lakeLineage = resources.lineage,
            lakeDeliveryNodeId = resources.deliveryNodeId,
            readOnly = request.readOnly,
            pipelineAdmission = request.pipelineAdmission,
            requestBody = request.requestBody,
            boundedDiagnostics = request.boundedDiagnostics,
            privateNodeValues = request.privateNodeValues,
            valueCapture = request.valueCapture,
            endUserIdentity = request.endUserIdentity,
            templatePins = request.templatePins,
            requirePinnedBodyHash = request.requirePinnedBodyHash,
            physicalWorker = workerWithSlot(request),
            // §3.3: the family's transaction — a child inherits the root's through its request;
            // a root uses the one its planning gate enrolled. Null on ordinary runs.
            localWriteTransaction = request.localWriteTransaction ?: run.localWriteTransaction,
            // 108 §D: the staging drain's per-batch count lands in the stats collector and, at
            // most once per `progress-write-interval-seconds`, in the row. The snapshot is built
            // inside the lambda so a throttled tick that decides not to write does not build it.
            nodeProgress =
                NodeProgressSink { nodeId, rows ->
                    run.stats.progress(nodeId, rows)
                    if (run.listenedTo) progress.recordThrottled(run.executionId) { run.stats.liveSnapshot(run.plan.dag.nodeIds) }
                },
            // 149: the periodic-sample cadence of `node_progress` (configuration §3.2).
            operations = NodeOperations(sampleIntervalMs = Duration.ofSeconds(config.progressSampleIntervalSeconds).toMillis()),
        )
    }

    private fun workerWithSlot(request: ExecuteRequest): (() -> AutoCloseable)? {
        val worker = request.physicalWorker ?: return null
        val slot = request.slotLease ?: return worker
        return {
            val retained = slot.retain()
            val physical =
                try {
                    worker()
                } catch (
                    @Suppress("TooGenericExceptionCaught") failure: Exception,
                ) {
                    // The worker setup may fail before it can hand back a lease to close.
                    retained.close()
                    throw failure
                }
            AutoCloseable {
                try {
                    retained.close()
                } finally {
                    physical.close()
                }
            }
        }
    }

    private fun resolveRootRetention(request: ExecuteRequest): ResolvedResultRetention? {
        if (request.rootExecutionId != null || request.directSink != null) return null
        request.resolvedResultRetention?.let { return it }
        return try {
            resultRetentionPolicy.resolveForExecution(
                workspaceId = request.workspaceId,
                pipelineName = request.pipeline.name,
                bodyHash = request.lakeExecutionMetadata?.bodyHash,
                resultSettings = request.pipeline.settings.result,
                callerRequestedTtlSeconds = request.resultTtlSeconds,
            )
        } catch (e: DatapipelinesException) {
            if (e.code == PipelineErrorCodes.Result.POLICY_UNAVAILABLE) {
                metrics.resultPolicyRefused(e.details["reason"]?.toString() ?: ResultPolicyReasons.DATA_CLASS)
            }
            throw e
        }
    }

    /**
     * Takes the workspace's result reservation for a policy-controlled caller result, before any event or work
     * (#1287). The reservation is recorded on [run] INSIDE the dispatched block: `withContext` drops its result when the caller
     * was cancelled meanwhile, so a value returned from here could be lost with the reservation already held
     * (the same trap as the staging open, #795 F5).
     *
     * A budget store that does not answer refuses the run with `result.storage_unavailable` — never an
     * unbudgeted run. The message is fixed: the driver's own text can name the internal Redis host. The
     * reservation may still have landed before the failure, so it is released like one that did.
     */
    private suspend fun reserveResultBudgetIfNeeded(
        run: ExecutionRun,
        reference: ResultReference,
    ) {
        val retention = run.resolvedRetention?.takeIf { it.isPolicyControlled } ?: return
        if (!CallerNodeResolver.hasCallerNode(run.request.pipeline)) return
        val workspaceId = retention.workspaceId ?: run.request.workspaceId
        val outcome =
            withContext(dispatcher.context) {
                try {
                    if (reference is ResultReference.Reusable) {
                        val seconds = retention.ttlSeconds + config.executionTimeoutSeconds + RESULT_BUDGET_LEASE_SLACK_SECONDS
                        resultBudgetTracker.recordFill(workspaceId, reference, Duration.ofSeconds(seconds))
                    }
                    resultBudgetTracker
                        .reserve(
                            workspaceId = workspaceId,
                            executionId = reference.contentId,
                            reservedBytes = config.result.maxSizeBytes,
                            budget = retention.budget ?: config.result.budgetFor(workspaceId),
                            leaseExpiresAt = run.startedAt.plusSeconds(config.executionTimeoutSeconds + RESULT_BUDGET_LEASE_SLACK_SECONDS),
                        ).also { if (it is BudgetReservationOutcome.Admitted) run.reservation = ResultReservation(workspaceId, reference) }
                } catch (e: DataAccessException) {
                    LOG.warn("Workspace result budget check for execution {} failed ({})", run.executionId, e.javaClass.simpleName)
                    run.reservation = ResultReservation(workspaceId, reference)
                    throw DatapipelinesException(
                        code = PipelineErrorCodes.Result.STORAGE_UNAVAILABLE,
                        message = "Result storage is unavailable; workspace result capacity could not be reserved.",
                        details = mapOf("execution_id" to run.executionId.toString(), "reason" to "budget_store_unavailable"),
                    )
                }
            }
        if (outcome is BudgetReservationOutcome.Exhausted) {
            metrics.resultPolicyRefused(ResultPolicyReasons.BUDGET)
            throw resultRetentionPolicy.policyUnavailable(
                requireNotNull(retention.profile),
                ResultPolicyReasons.BUDGET,
                "Workspace result retention budget is exhausted (${outcome.limit}).",
            )
        }
    }

    /**
     * Ends the reservation of a run that announced no result (#1287): the stored rows and header go first,
     * the workspace charge after them.
     *
     * A caller node abandoned at its deadline ([runWithNodeDeadline]) can still be writing. Until its body ends the
     * whole reservation stays — the fill slot and the byte charge — held as abandoned under a lease renewed while it
     * runs, so no admission counts on capacity a late write is about to use. When the body ends, its result is
     * deleted and only then released. The body is read BEFORE the hold: one that ends in between is still covered.
     */
    private suspend fun releaseUncommittedBudget(run: ExecutionRun) {
        if (run.resultCommitted.get()) return
        val reservation = run.reservation
        val refToDiscard =
            reservation?.reference
                ?: run.lastBoundReference?.takeIf { it is ResultReference.ExecutionSpecific && it.executionId == run.executionId }
                ?: return
        run.reservation = null
        val stillWriting = run.callerBody?.takeUnless { it.isCompleted }
        val stillBinding = run.bindingAttempt?.takeUnless { it.isCompleted }
        if (stillWriting == null && stillBinding == null) {
            withContext(NonCancellable + dispatcher.context) { finishUncommitted(run, reservation, refToDiscard) }
            return
        }
        if (stillWriting != null && reservation != null) {
            withContext(NonCancellable + dispatcher.context) { holdAbandoned(reservation, run.executionId) }
        }
        if (stillWriting?.isCompleted != false && stillBinding?.isCompleted != false) {
            withContext(NonCancellable + dispatcher.context) { finishUncommitted(run, reservation, refToDiscard) }
            return
        }
        CoroutineScope(dispatcher.context + SupervisorJob()).launch {
            try {
                awaitActive(stillWriting, reservation, run.executionId)
                awaitActive(stillBinding, reservation = null, run.executionId)
            } finally {
                finishUncommitted(run, reservation, refToDiscard)
            }
        }
    }

    private suspend fun awaitActive(
        job: Deferred<*>?,
        reservation: ResultReservation?,
        executionId: UUID,
    ) {
        if (job == null) return
        while (!job.isCompleted) {
            val done = withTimeoutOrNull(ABANDONED_LEASE_RENEWAL) { job.join() }
            if (done == null && reservation != null) holdAbandoned(reservation, executionId)
        }
    }

    private fun finishUncommitted(
        run: ExecutionRun,
        reservation: ResultReservation?,
        reference: ResultReference,
    ) {
        if (run.resultCommitted.get()) return
        if (!run.bindingUnconfirmed.get()) {
            discardUncommitted(reservation, reference, run.executionId)
            return
        }
        val success = run.lastBoundSuccess
        if (success == null) {
            LOG.warn("Keeping result bytes of execution {} through expiry after unconfirmed binding", run.executionId)
            return
        }
        val settled =
            resultBindings.settleBinding(
                run.executionId,
                success,
                commitConfirmed = run.localWriteTransaction?.commitConfirmed == true,
            )
        if (settled == BindingSettlement.FencedFailed || settled == BindingSettlement.FencedUnavailable) {
            discardUncommitted(reservation, reference, run.executionId)
        } else {
            LOG.warn("Keeping result bytes of execution {} through expiry after settlement {}", run.executionId, settled)
        }
    }

    private fun discardUncommitted(
        reservation: ResultReservation?,
        reference: ResultReference,
        executionId: UUID,
    ) {
        if (reservation != null) {
            discardUndelivered(reservation, executionId)
            return
        }
        runCatching { resultStore.discard(reference) }.onFailure {
            LOG.warn("Undelivered result of execution {} was not deleted ({})", executionId, it.javaClass.simpleName)
        }
    }

    /** Holds or renews an abandoned writer's reservation for one more execution timeout plus slack. Never throws. */
    private fun holdAbandoned(
        reservation: ResultReservation,
        executionId: UUID,
    ) {
        val leaseExpiresAt = Instant.now().plusSeconds(config.executionTimeoutSeconds + RESULT_BUDGET_LEASE_SLACK_SECONDS)
        runCatching {
            resultBudgetTracker.holdAbandoned(
                reservation.workspaceId,
                reservation.reference.contentId,
                leaseExpiresAt,
            )
        }.onFailure {
            LOG.warn("Reservation of abandoned caller of execution {} was not renewed ({})", executionId, it.javaClass.simpleName)
        }
    }

    /**
     * Deletes the stored result, then releases its charge — in that order, and the second only when the first
     * succeeded: bytes that could not be deleted stay charged and are marked pending discard, which the retention
     * cleanup deletes and releases once the store answers again. Never throws.
     */
    private fun discardUndelivered(
        reservation: ResultReservation,
        executionId: UUID,
    ) {
        val (workspaceId, reference) = reservation
        val deleted = runCatching { resultStore.discard(reference) }
        if (deleted.isFailure) {
            runCatching { resultBudgetTracker.markPendingDiscard(workspaceId, reference.contentId) }
            LOG.warn(
                "Undelivered result of execution {} was not deleted ({}); its workspace charge is kept for cleanup",
                executionId,
                deleted.exceptionOrNull()?.javaClass?.simpleName,
            )
            return
        }
        runCatching {
            resultBudgetTracker.release(workspaceId, reference.contentId)
            if (reference is ResultReference.Reusable) resultBudgetTracker.forgetFill(workspaceId, reference.contentId)
        }.onFailure {
            LOG.warn("Workspace charge of execution {} was not released ({}); expiry frees it", executionId, it.javaClass.simpleName)
        }
    }

    private suspend fun emit(event: ExecutionEvent) = eventEmitter.emit(event)

    /** A node's event. A shared computation tells the execution that started it, until that one ends. */
    private suspend fun emitNode(
        run: ExecutionRun,
        event: ExecutionEvent,
    ) {
        if (run.origin == null) return emit(event)
        run.tell {
            try {
                emit(event)
            } catch (e: CancellationException) {
                throw e
            } catch (
                @Suppress("TooGenericExceptionCaught") e: Exception,
            ) {
                LOG.warn("Execution {} was not told of its computation's progress ({})", run.executionId, e.javaClass.simpleName)
            }
        }
    }

    private companion object {
        val LOG = LoggerFactory.getLogger(PipelineExecutor::class.java)

        /** Bound on [familyAbortReason]'s cause walk — one link per composition generation, plus slack. */
        const val MAX_CAUSE_DEPTH = 32

        /** Slack added to the execution timeout for in-flight workspace result budget leases (#1287). */
        const val RESULT_BUDGET_LEASE_SLACK_SECONDS = 60L

        /** How often an abandoned caller's held reservation is renewed while its body still runs (#1287). */
        val ABANDONED_LEASE_RENEWAL = (RESULT_BUDGET_LEASE_SLACK_SECONDS / 2).coerceAtLeast(1).seconds

        /**
         * How often the progress pump looks for a due sample (149 §4) — a constant, not an
         * operator control: it bounds the LATENCY of noticing a state change, never the number of
         * samples, which `progress-sample-interval-seconds` and the first-entry rule bound.
         */
        const val PROGRESS_PUMP_TICK_MS = 250L
        const val UNRECORDED_NANOS_PER_MS = 1_000_000L
        const val UNRECORDED_WATCHDOG_SLICE_MS = 25L
        val UNRECORDED_NIL_USER: UUID = UUID(0L, 0L)
    }
}

/** The workspace capacity a run holds, and the content it is for (#1288). */
internal data class ResultReservation(
    val workspaceId: UUID,
    val reference: ResultReference,
)

/** One execution's mutable bookkeeping, kept out of [PipelineExecutor]'s method signatures. */
internal class ExecutionRun(
    val executionId: UUID,
    val request: ExecuteRequest,
    val plan: ExecutablePipeline,
    val startedAt: Instant,
    /**
     * The execution's LIVE Context. Held here so the three terminal events can carry its final
     * state (calculators design §0.5) without the emit sites reaching back into the executor —
     * and read as a SNAPSHOT at emit time, because a calculator may still have been writing to it
     * a moment earlier.
     */
    val context: RunContext,
    /** #1287 — trusted server-resolved retention outcome for a root non-direct execution. */
    val resolvedRetention: ResolvedResultRetention? = null,
    /** #1289 — the execution a shared computation was started for; null for a run that is its own execution. */
    val origin: ExecutionRun? = null,
) {
    /** This run's nodes; from the moment it starts a shared computation, that computation's. */
    @Volatile
    var stats = NodeStatsCollector()
        private set

    @Volatile
    var warnings = WarningSink()
        private set

    /** #1289 — the attempt this execution was assigned to in the transaction that inserted its row. */
    @Volatile
    var ticket: FillTicket? = null

    private val telling = Mutex()

    @Volatile
    private var ended = false

    /** The computation started last for this execution; one that was replaced has nothing more to say about it. */
    @Volatile
    private var computation: ExecutionRun? = null

    /** The id this run's scratch database goes by; a shared computation's own, because two may overlap on one server. */
    var scratchId: UUID = executionId
        private set

    /** Whether an execution is to be told about this run: its own always, a shared computation's initiator until it ended. */
    val listenedTo: Boolean get() = origin == null || (!origin.ended && origin.computation === this)

    /** Passes one of this computation's events on, never after its initiator's own terminal event. */
    suspend fun tell(event: suspend () -> Unit) = requireNotNull(origin).telling.withLock { if (listenedTo) event() }

    /** The bookkeeping of a computation that outlives this execution, whose nodes and warnings are this one's to show. */
    fun detached(attemptId: UUID): ExecutionRun =
        ExecutionRun(executionId, request, plan, startedAt, context, resolvedRetention, origin = this).also {
            it.reusePlan = reusePlan
            it.scratchId = attemptId
            computation = it
            stats = it.stats
            warnings = it.warnings
        }

    fun remaining(config: ExecutorConfig): Duration =
        Duration.between(Instant.now(), startedAt.plusSeconds(config.executionTimeoutSeconds)).coerceAtLeast(Duration.ofMillis(1))

    /** #1287 — the stored caller result was announced (`data_ready`): its bytes and its workspace charge stay. */
    val resultCommitted = AtomicBoolean()

    /** #1288 — set when the server's policy granted this run reuse; null on every ordinary run. */
    @Volatile
    var reusePlan: ReusePlan? = null

    var admittedPins: ResultAccessPins = request.resultAccess ?: ResultAccessPins.workspaceRun(request)
        private set

    fun admit(plan: ReusePlan?) {
        reusePlan = plan
        if (plan != null) admittedPins = plan.grant.pins
    }

    /** #1287 — the capacity this run still has to give back; null when it took none or gave it back. */
    @Volatile
    var reservation: ResultReservation? = null

    /** The run's open scratch database and lake session, closed by [PipelineExecutor.cleanup]. */
    @Volatile
    var staging: Staging? = null

    @Volatile
    var lakeSession: co.datapipelines.pipeline.LakeAppendSession? = null

    /** #1287 — the detached body of the caller node, which can outlive the run when its deadline abandoned it. */
    @Volatile
    var callerBody: Deferred<NodeResult>? = null

    /** #1288 — the detached metadata binding call, tracked so settlement and cleanup wait for any late JDBC write. */
    @Volatile
    var bindingAttempt: Deferred<Boolean>? = null

    /** #1288 — set when an ambiguous binding could not be settled (PostgreSQL unreachable). */
    val bindingUnconfirmed = AtomicBoolean()

    @Volatile
    var lastBoundReference: ResultReference? = null

    @Volatile
    var lastBoundSuccess: BoundSuccess? = null

    /**
     * (write-transactions §3.3) The family's local write transaction — set by the ROOT's
     * planning gate only, after `execution_started` and before any node runs. Null on children
     * (they carry the family's through [ExecuteRequest.localWriteTransaction]) and on ordinary
     * runs. Mutability is the point: the run is constructed before the verdict exists.
     */
    var localWriteTransaction: LocalWriteTransaction? = null

    /**
     * (#1035) The caller result prepared before the commit and HELD until it is confirmed: its
     * stored reference and its first-page view. Written once on the root's success path, read by
     * whichever terminal path settles the confirmed commit.
     */
    @Volatile
    var heldResultRef: ResultReference? = null

    @Volatile
    var heldResultView: StoredResultView? = null

    /** `data_ready` still owed after the confirmed commit — flipped once by [PipelineExecutor.deliverHeldResult]. */
    val dataReadyPending = AtomicBoolean()

    /** (#1035) What the confirmed commit can publish of the held result — decided once by [PipelineExecutor.heldDelivery]. */
    val heldDelivery = AtomicReference<HeldResultDelivery?>()

    /** (#1035) The confirmed commit's caller result could not be delivered; carried onto [ExecutionResult.resultUnavailable]. */
    val resultUnavailable = AtomicBoolean()

    /**
     * Set once the execution scope is unwinding with an outcome already decided, and the in-flight
     * statements have been interrupted to make that unwind reach the source databases (B4a).
     *
     * A node failing *after* this is failing because we stopped it, so its `node_failed` is
     * suppressed — the stats still record the real driver error (F8).
     */
    val unwinding = AtomicBoolean()
    private val terminalEmitted = AtomicBoolean()

    fun elapsed(at: Instant): Duration = Duration.between(startedAt, at)

    fun elapsedMsAt(at: Instant): Long = elapsed(at).toMillis()

    fun resultTtlSeconds(config: ExecutorConfig): Long =
        resolvedRetention?.ttlSeconds ?: config.result.effectiveTtlSeconds(request.resultTtlSeconds)

    /**
     * Emits a terminal event at most once (§12.1): "whichever of `pipeline_completed` /
     * `execution_aborted` wins, the other is suppressed". A cancellation that lands while the
     * success path is already emitting must not produce two terminal events on one stream.
     *
     * ## Why [NonCancellable] (F1)
     *
     * Every terminal path reaches here *while the execution is ending*, and three of them —
     * timeout, abort, structural cancellation — reach here on a scope that is **already
     * cancelled**. The emitter's own persistence hop is a `withContext(persistenceDispatcher)`
     * (`WebEventEmitter.emit`), and `withContext` refuses to start on a cancelled job: the event
     * was therefore dropped before `ExecutionRepository.complete` ever ran, leaving the row
     * `status = RUNNING`, `completed_at = NULL` **permanently**. Measured on a real composition
     * family: a child killed by its parent's deadline stayed `RUNNING` in `pipeline_executions`
     * forever, with no event to notice it by.
     *
     * The guard belongs here rather than at each call site because it is a property of terminal
     * emission itself: the row's single terminal UPDATE is the last thing an execution owes the
     * world, and it cannot be conditional on the scope still being alive. Same reasoning as
     * [PipelineExecutor.cleanup]'s `NonCancellable`, one layer up. The work inside is bounded (one
     * SSE write plus the emitter's own JDBC/Redis persistence, which swallows its own failures), so
     * this cannot turn a cancellation into a hang.
     */
    suspend fun emitTerminal(block: suspend () -> Unit) {
        if (!terminalEmitted.compareAndSet(false, true)) return
        withContext(NonCancellable) {
            telling.withLock { ended = true }
            block()
        }
    }

    /** The binding of this execution to [view]'s content, under the pins the run was started with. */
    fun bindingTo(
        view: StoredResultView,
        plan: ReusePlan? = null,
    ): ExecutionResultBinding =
        ExecutionResultBinding(
            executionId = executionId,
            reference = view.reference,
            pins = plan?.grant?.pins ?: admittedPins,
            resource = PinnedResource(request.pipelineId, request.pipelineVersion, request.lakeExecutionMetadata?.bodyHash),
            attribution =
                ResultAttribution(
                    triggeredVia = request.triggeredVia.name,
                    correlationId = request.correlationId,
                    keyKind = request.executedByKeyKind?.wire,
                    profile = resolvedRetention?.profile,
                    pipelineName = resolvedRetention?.pipelineName,
                    bodyHash = resolvedRetention?.bodyHash,
                    writtenAt = view.writtenAt,
                ),
            expiresAt = view.expiresAt,
        )

    fun boundSuccess(
        view: StoredResultView,
        settlesStatus: Boolean,
    ): BoundSuccess {
        val completedAt = Instant.now()
        return BoundSuccess(completedAt, elapsedMsAt(completedAt), view.totalRows, view.bytes, view.schema, settlesStatus)
    }

    /** Closes an earlier attempt's scratch database before the next one opens its own. */
    suspend fun closeStaging(dispatcher: ExecutorDispatcher) {
        val previous = staging ?: return
        withContext(dispatcher.context + NonCancellable) { previous.close() }
        staging = null
    }

    fun result(
        status: ExecutionStatus,
        nodeStats: List<NodeStats>,
        resultRef: ResultReference?,
        completedAt: Instant,
        resultUnavailable: Boolean = false,
    ): ExecutionResult =
        ExecutionResult(
            executionId = executionId,
            status = status,
            nodeStats = nodeStats,
            resultRef = resultRef,
            startedAt = startedAt,
            completedAt = completedAt,
            durationMs = elapsedMsAt(completedAt),
            warnings = warnings.collected(),
            resultUnavailable = resultUnavailable,
        )
}

/**
 * Builds a [PipelineExecutor] from the collaborator list dag-executor.md §5.2 names.
 *
 * §5.2's constructor takes the template engine, datasource registry, write-back runner and result
 * store directly; this implementation groups the first three (plus the result store) into
 * [NodeRunner] so node execution is unit-testable without an event emitter or a slot pool. This
 * factory keeps the spec's construction shape available to `app`.
 */
@Suppress("LongParameterList")
fun pipelineExecutor(
    templateEngine: TemplateEngine,
    datasourceRegistry: DatasourceRegistry,
    stagingFactory: StagingFactory,
    writebackRunner: WritebackRunner,
    resultStore: ResultStore,
    eventEmitter: EventEmitter,
    cancellationRegistry: CancellationRegistry,
    cancellationFlags: CancellationFlags,
    executionSlots: ExecutionSlots,
    dispatcher: ExecutorDispatcher,
    config: ExecutorConfig,
    resultUrls: ResultUrlFactory,
    metrics: ExecutorMetrics = ExecutorMetrics.inMemory(),
    auditSink: ExecutionAwareAuditSink? = null,
    /**
     * The composition port (design §4.1) every PIPELINE node of this executor dispatches to. The
     * assembling layer (web) wires its `SubPipelineExecutionRunner`; left null, a PIPELINE node
     * fails with `pipeline.node.child_execution_failed` ("not wired in this runtime").
     */
    subPipelineRunner: SubPipelineRunner? = null,
    /**
     * Where LIVE progress goes (108 §D). `web` wires the JDBC one; left at [ExecutionProgress.NONE]
     * the executor writes node stats once, at the end, exactly as it did before 108.
     */
    progress: ExecutionProgress = ExecutionProgress.NONE,
    /** The neutral managed-delivery port; keep calculatorKinds as the last function-typed parameter. */
    lakeAppendPort: co.datapipelines.pipeline.LakeAppendPort? = null,
    /**
     * The calculator-catalog lookup (121) — see [PipelineExecutor.calculatorKinds]. Defaulted to
     * the deployment's registry; a test wires a fixture kind here and it reaches both the
     * binding half ([RunContext.create]) and the evaluation half ([NodeRunner]).
     */
    calculatorKinds: (String) -> co.datapipelines.calculators.CalculatorKind? =
        co.datapipelines.calculators.CalculatorRegistry::find,
    /**
     * The SCRIPT-node collaborators (7c, #7) — the pool, engines, resolver and bounds a
     * SCRIPT node dispatches to. The assembling layer (web) wires its `ScriptSupport`
     * bean; left null, a SCRIPT node fails with `pipeline.script.evaluation_failed`
     * ("not wired in this runtime"), exactly as a PIPELINE node fails on an unwired
     * composition port.
     */
    scripts: ScriptSupport? = null,
    /**
     * (write-transactions §3.1) The write-set planner — see the class parameter of the same
     * name. The assembling layer wires it with the repository pipeline resolver, the
     * datasource registry and `max-composition-depth`; left null, no run enrolls.
     */
    localWritePlanner: LocalWritePlanner? = null,
    resultRetentionPolicy: ResultRetentionPolicy = ResultRetentionPolicy(config.result),
    resultBudgetTracker: ResultBudgetTracker = ResultBudgetTracker.NONE,
    resultBindings: ResultBindings = ResultBindings.EXECUTION_OWNED,
    resultSharing: ResultSharing = ResultSharing.NONE,
    unrecordedSubPipelineRunner: UnrecordedSubPipelineRunner? = null,
): PipelineExecutor =
    PipelineExecutor(
        nodeRunner =
            NodeRunner(
                templateEngine,
                datasourceRegistry,
                writebackRunner,
                resultStore,
                config,
                auditSink,
                metrics,
                subPipelineRunner,
                calculatorKinds,
                scripts,
                unrecordedSubPipelineRunner,
            ),
        stagingFactory = stagingFactory,
        resultStore = resultStore,
        eventEmitter = eventEmitter,
        cancellationRegistry = cancellationRegistry,
        cancellationFlags = cancellationFlags,
        executionSlots = executionSlots,
        dispatcher = dispatcher,
        config = config,
        metrics = metrics,
        progress = progress,
        resultUrls = resultUrls,
        lakeAppendPort = lakeAppendPort,
        calculatorKinds = calculatorKinds,
        localWritePlanner = localWritePlanner,
        resultRetentionPolicy = resultRetentionPolicy,
        resultBudgetTracker = resultBudgetTracker,
        resultBindings = resultBindings,
        resultSharing = resultSharing,
        unrecordedSubPipelineRunner = unrecordedSubPipelineRunner,
    )
