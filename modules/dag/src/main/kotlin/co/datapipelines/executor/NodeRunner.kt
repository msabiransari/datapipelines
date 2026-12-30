package co.datapipelines.executor

import co.datapipelines.calculators.CalculatorEvaluationException
import co.datapipelines.calculators.CalculatorKind
import co.datapipelines.calculators.CalculatorRegistry
import co.datapipelines.datasources.Datasource
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.datasources.IdentityBind
import co.datapipelines.datasources.LakeBrokenTable
import co.datapipelines.datasources.ReadOnlyConnectionMode
import co.datapipelines.datasources.ResultRowReader
import co.datapipelines.persistence.FailureShape
import co.datapipelines.pipeline.CalculatorInputResolver
import co.datapipelines.pipeline.DmlOperation
import co.datapipelines.pipeline.NodeOutput
import co.datapipelines.pipeline.NodeSource
import co.datapipelines.pipeline.NodeType
import co.datapipelines.pipeline.Pipeline
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.staging.Staging
import co.datapipelines.staging.StagingMemoryLimitException
import co.datapipelines.templates.TemplateEngine
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.Dialect
import co.datapipelines.typesystem.TypeMappingWarning
import co.datapipelines.typesystem.body.StructuredBody
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Statement
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Per-execution collector for the non-fatal type-mapping warnings that `StageResult.warnings` and
 * the caller-result schema mapping produce (staging §8.2, type-system §8.2).
 *
 * Per **execution**, not per executor: node coroutines run in parallel and all write here, and a
 * collector shared across executions would leak one run's warnings into another's response.
 */
class WarningSink {
    private val warnings = ConcurrentLinkedQueue<TypeMappingWarning>()

    fun addAll(more: Collection<TypeMappingWarning>) {
        warnings.addAll(more)
    }

    /** Everything collected so far, in collection order. */
    fun collected(): List<TypeMappingWarning> = warnings.toList()
}

/** Everything one node execution needs that is fixed for the whole execution. */
data class NodeExecutionContext(
    val executionId: UUID,
    val staging: Staging,
    val handle: CancellationHandle,
    /**
     * The execution's LIVE Context ([RunContext]) — org config, platform keys, parameters and,
     * as the run proceeds, each CALCULATOR node's output. Deliberately not a snapshot: a node
     * scheduled after a calculator must render and bind against the value the calculator wrote.
     */
    val values: RunContext,
    val warnings: WarningSink,
    /** Already-clamped effective result TTL for this execution (REST §7.4). */
    val resultTtlSeconds: Long,
    /** #1287 — trusted server-resolved retention outcome for policy-controlled caller results. */
    val resultRetention: ResolvedResultRetention? = null,
    /** The per-execution render output budget (§6.1 / Staging §8) — never the engine default. */
    val renderBudgetChars: Long,
    /** The effective `max_memory_mb` for this execution's tempdb (D6). */
    val stagingMaxMemoryMb: Long,
    /** The dialect of `source: "tempdb"` nodes, from `settings.tempdb.engine` (§12.6, D6). */
    val tempdbDialect: Dialect,
    /**
     * `pipeline.settings.query_timeout_seconds` (156, #2) — the pipeline-wide default SQL
     * statement timeout, or null when the pipeline declares none. Consulted by
     * [ExecutorConfig.queryTimeoutSecondsFor] when a node declares no `query_timeout_seconds`
     * of its own.
     */
    val pipelineQueryTimeoutSeconds: Int? = null,
    /**
     * The principal this execution runs as ([ExecuteRequest.userId]). A PIPELINE node's child
     * inherits it (design D9): composition carries no new scopes, and authorization was checked
     * on the parent's execute call.
     */
    val userId: UUID,
    /**
     * The credential kind behind [userId] ([ExecuteRequest.executedByKeyKind], D11) — inherited
     * by a PIPELINE node's child for the same reason [userId] is: a run started by a published
     * endpoint's key stays the endpoint's all the way down its family.
     */
    val executedByKeyKind: ExecutedByKeyKind? = null,
    /**
     * The execution family's top ancestor (metadata-db §4.6): [ExecuteRequest.rootExecutionId],
     * or this execution's own id when it IS the root. A PIPELINE node's child request carries it
     * verbatim, which is what makes family-wide cancellation (design §4.3, D8) reach every
     * descendant.
     */
    val rootExecutionId: UUID,
    /** #1289 — the nodes compute a shared result; carried to a PIPELINE node's child ([ExecuteRequest.sharedComputation]). */
    val sharedComputation: Boolean = false,
    /**
     * How many PIPELINE-node hops sit above this execution ([ExecuteRequest.compositionDepth]) —
     * 0 for a root. The sub-pipeline runner refuses a child whose depth would exceed
     * `datapipelines.pipelines.max-composition-depth` (design §4.4's runtime backstop).
     */
    val compositionDepth: Int = 0,
    /**
     * The `direct` delivery target for this execution's caller result (design §4.2) — set on a
     * child execution spawned by a PIPELINE node, null on roots. When present, the caller node's
     * result streams here and the [ResultStore] is never touched.
     */
    val directSink: DirectResultSink? = null,
    /**
     * (write-transactions §3.3) The family's local write transaction — the root's plan created
     * it (or a child inherited it via [ExecuteRequest.localWriteTransaction]). A node whose
     * resolved datasource IS [LocalWriteTransaction.registration] runs as a PARTICIPANT: its
     * statements and cursors take that one connection inside serialized spans, and its writes
     * settle only at the root's commit. Null on ordinary executions (no eligible writer) and
     * read-only runs — today's per-lease autocommit behaviour, untouched.
     */
    val localWriteTransaction: LocalWriteTransaction? = null,
    /**
     * The id of the REQUEST that started this execution ([ExecuteRequest.correlationId]) — the one
     * field designed to join everything one request caused (rest-api §3.4, observability §3.3).
     *
     * A PIPELINE node's child request carries it verbatim, so a whole composition family — every
     * `pipeline_executions` row, every SSE payload, every log line — is joinable by a single id.
     * Null only when the surface that built the request supplied none; `web` always does.
     */
    val correlationId: UUID? = null,
    /**
     * The workspace this execution runs IN ([ExecuteRequest.workspaceId], design §5.3) —
     * the pipeline's workspace. Runtime datasource resolution is scoped by it: a node's
     * `source`/`output.target` datasource resolves through [DatasourceRegistry.getVisible],
     * so a datasource re-bound away from this workspace after the pipeline was saved fails
     * at the NEXT execution as `datasource_not_found` — the same answer save-time
     * validation would give, instead of silently executing against a row the workspace can
     * no longer see (025 A5).
     */
    val workspaceId: UUID,
    /**
     * The execution's frozen logical time ([ExecuteRequest.reference], #9 slice 3 / A13) —
     * threaded from the request, inherited by a PIPELINE node's child request so the whole
     * family resolves bindings (TODAY / YESTERDAY) against one reference. Deliberately NOT in
     * [values] ([RunContext]): §5.1 keeps authoritative occurrence metadata outside the
     * overridable SQL Context. Null for every direct execution.
     */
    val reference: ExecutionReference? = null,
    /**
     * Which phase each node of this execution is currently inside (108) — read by the node
     * wall-clock deadline to name the phase on `pipeline.node.timeout`. Defaulted so every
     * existing construction site (four in `web`, every fixture) is unchanged.
     */
    val phases: NodePhases = NodePhases(),
    /**
     * Where a node's mid-flight staged-row count goes (108 §D). Defaulted to a no-op so every
     * existing construction site and every fixture is unchanged.
     */
    val nodeProgress: NodeProgressSink = NodeProgressSink.NONE,
    /**
     * The measured operation of each node (149) — written by the runner and the writers, read
     * by the executor's pump and terminal flush. Defaulted so every construction site and
     * fixture is unchanged.
     */
    val operations: NodeOperations = NodeOperations(),
    /** The root's checked append authority, inherited without deriving anything from [userId]. */
    val lakeAppendGrant: co.datapipelines.pipeline.LakeAppendGrant? = null,
    /** Execution-owned managed delivery; never inherited by a child with a different staging database. */
    val lakeAppendSession: co.datapipelines.pipeline.LakeAppendSession? = null,
    /** Actual template versions used by this execution's recipe. */
    val lakeLineage: co.datapipelines.pipeline.LakeExecutionLineage? = null,
    /** The one delivery node whose successful SQL must be followed by the trusted re-list. */
    val lakeDeliveryNodeId: String? = null,
    /** [ExecuteRequest.readOnly]: DQL datasource statements run in the per-lease read-only mode (#463). */
    val readOnly: Boolean = false,
    /** The root surface's admission check, retained through every composed child execution. */
    val pipelineAdmission: ((Pipeline, UUID, Int) -> Unit)? = null,
    /** [ExecuteRequest.requestBody] (#1038): read only by a SCRIPT body input; never inherited by a child. */
    val requestBody: StructuredBody = StructuredBody.Absent,
    /** [ExecuteRequest.boundedDiagnostics] (#1038): failures and script console text leave only bounded metadata; children inherit it. */
    val boundedDiagnostics: Boolean = false,
    /** [ExecuteRequest.privateNodeValues] (#1043): node values stay out of ordinary history; children inherit it. */
    val privateNodeValues: Boolean = false,
    /** [ExecuteRequest.valueCapture] (#1043): the root execution's administrator capture, or null; never inherited. */
    val valueCapture: NodeValueCapture? = null,
    /** Relay identity received by this execution, kept out of the SQL Context's public representation. */
    val endUserIdentity: IdentityBind? = null,
    /** The caller's captured template versions and eligibility checks, inherited by every composed execution. */
    val templatePins: ExecutionTemplatePins? = null,
    /** Checks a child version's exact loaded row before it can run. */
    val requirePinnedBodyHash: ((UUID, Int, String) -> Unit)? = null,
    /** Registers a physical worker for an authoring test. */
    val physicalWorker: (() -> AutoCloseable)? = null,
    /** #1288: the reusable fill the caller node writes instead of this execution's own content; null on ordinary runs. */
    val resultFill: ReusableFillWrite? = null,
    /** #1288: a reusable computation and its children read no clock: a script that asks for one is refused. */
    val withoutClock: Boolean = false,
    /** #1352: non-null only on unrecorded Pages executions, propagated recursively into child runs. */
    val unrecorded: UnrecordedNodeContext? = null,
)

/**
 * The seam between the staging drain and the execution's progress row (108 §D).
 *
 * A one-method interface rather than a lambda field so the no-op has a name and shows up in a
 * stack trace as itself, and so the executor's implementation — which touches the stats collector
 * AND the throttled writer — reads as one thing rather than a closure nested in a builder.
 */
fun interface NodeProgressSink {
    /** [rowsStaged] rows of [nodeId] have been staged so far. Must not block. */
    fun staged(
        nodeId: String,
        rowsStaged: Long,
    )

    companion object {
        val NONE = NodeProgressSink { _, _ -> }
    }
}

/**
 * Runs one node: render → connect → dispatch on `type` → dispatch on `output`
 * (dag-executor.md §6).
 *
 * Failures are raised as [NodeFailedSignal] carrying an already-mapped catalog code (§8.2); the
 * caller ([PipelineExecutor]) owns event emission, so this class never emits and can be tested
 * without an emitter.
 *
 * ## Where this departs from §5.2's sketch, and why
 *
 * §5.2 reads `staging.connection` and calls `staging.stage(rs, table)` from inside a cursor over
 * the same connection. Neither is reachable against the shipped `Staging` contract: the
 * connection is private behind `withConnection`, and a staging lease must **never be nested** —
 * calling `stage` from inside `withQuery` deadlocks at `max-connections = 1` and, above it, holds
 * one of the execution's few connections idle while waiting for another (staging.md §3.3, §9.2
 * and the `Staging` KDoc say so explicitly). So a `tempdb` → `tempdb` DQL node runs as a single
 * `CREATE TABLE … AS <sql>` on one leased connection instead of cursor-plus-stage: one
 * statement, one lease, and the copy never leaves H2.
 *
 * Every tempdb statement this class issues — the CTAS, DML/DDL, and the read cursors of
 * [tempdbCursor] — runs through `withConnection` on a statement the executor owns, so all of them
 * carry `node-query-timeout-seconds` and are registered for `Statement.cancel()` (§6.3, §8.3.1).
 * `withQuery` is deliberately unused: a statement created inside `staging` cannot be registered,
 * and an unregistered statement is an uncancellable one.
 *
 * Since #118 each `withConnection` block owns ONE physical connection out of a bounded
 * per-execution pool, so independent nodes' tempdb work overlaps inside H2 up to the cap.
 * Session state (`SET SCHEMA`, `SET @var`, local temporary tables, an open transaction) is
 * reset when the lease returns and must not be relied on across nodes — a node's data reaches
 * another node through ordinary tables and `depends_on` (staging §9.2).
 *
 * `LargeClass` is suppressed: #1033's participant routing is one more seam this dispatcher
 * already owned — the per-datasource dispatch centre cannot shed it without fragmenting the
 * CONNECT-phase ordering.
 */
@Suppress("LongParameterList", "LargeClass")
class NodeRunner(
    private val templateEngine: TemplateEngine,
    private val datasourceRegistry: DatasourceRegistry,
    private val writebackRunner: WritebackRunner,
    private val resultStore: ResultStore,
    private val config: ExecutorConfig,
    private val auditSink: ExecutionAwareAuditSink? = null,
    /** `datapipelines.staging.rows` had zero call sites before F10 — it was permanently 0. */
    private val metrics: ExecutorMetrics = ExecutorMetrics.inMemory(),
    /**
     * The composition port (design §4.1) a PIPELINE node dispatches to. Null means this runtime
     * has no composition wired — a PIPELINE node then fails with
     * `pipeline.node.child_execution_failed` rather than reaching render or source resolution,
     * which it has no fields for.
     */
    private val subPipelineRunner: SubPipelineRunner? = null,
    /**
     * The calculator-catalog lookup (121) — the registry is a deployment constant, so production
     * constructs this class unchanged; a test injects a fixture kind through the seam, exactly
     * as `PipelineValidator.calculatorKinds` established on the save-time side.
     */
    private val calculatorKinds: (String) -> CalculatorKind? = CalculatorRegistry::find,
    /**
     * The SCRIPT-node collaborators (§4.12): the pinned-version resolver, the script
     * evaluation pool, the engines and the script bounds. Null means this runtime has no
     * script evaluation wired — a SCRIPT node then fails with
     * `pipeline.script.evaluation_failed`, exactly as a PIPELINE node fails
     * `child_execution_failed` on an unwired composition port. Production wires it from
     * `ScriptConfiguration`'s pool; dag's own fixtures leave it null unless the node under
     * test is a SCRIPT.
     */
    private val scripts: ScriptSupport? = null,
    /** #1352: separate unrecorded composition runner for Pages executions; never shares recorded state. */
    private val unrecordedSubPipelineRunner: UnrecordedSubPipelineRunner? = null,
) {
    /**
     * A CALCULATOR node dispatches to [CalculatorNodeRuns] — its own object for the reason
     * [SourceStreaming] is its own object: this class is at detekt's size ceiling, and the
     * calculator leg (single and 121's multi-output shape, the caller-supplied skip, the live
     * [RunContext] write) is self-contained.
     */
    private fun runCalculator(
        node: ExecutableNode,
        ctx: NodeExecutionContext,
        startedAt: Instant,
    ): NodeResult = CalculatorNodeRuns.run(node, ctx, startedAt, calculatorKinds)

    /**
     * The SCRIPT leg of [run] (§4.12), beside [runCalculator] for the same reason: this
     * class is at detekt's size ceiling and the script run — resolve, input check, batched
     * pooled evaluation, gate, write, invariants, strict — is self-contained in
     * [ScriptNodeRuns].
     */
    private suspend fun runScript(
        node: ExecutableNode,
        ctx: NodeExecutionContext,
        startedAt: Instant,
    ): NodeResult =
        ScriptNodeRuns.run(
            node,
            ctx,
            startedAt,
            scripts
                ?: throw DatapipelinesException(
                    code = PipelineErrorCodes.Script.EVALUATION_FAILED,
                    message = "SCRIPT nodes are not wired in this runtime.",
                    details = mapOf("node" to node.id),
                ),
            config,
            resultStore,
        )

    /** Executes [node] and returns its result. Throws [NodeFailedSignal] on any failure. */
    suspend fun run(
        node: ExecutableNode,
        ctx: NodeExecutionContext,
        startedAt: Instant = Instant.now(),
    ): NodeResult {
        val identity = ctx.endUserIdentity ?: return runNode(node, ctx, startedAt)
        return withContext(ExecutionIdentityJdbc.forIdentity(identity)) { runNode(node, ctx, startedAt) }
    }

    private suspend fun runNode(
        node: ExecutableNode,
        ctx: NodeExecutionContext,
        startedAt: Instant,
    ): NodeResult {
        // BEFORE render/source dispatch (design §4.1): a PIPELINE node carries neither a
        // template nor a source, so it never enters the SQL paths below.
        if (node.type == NodeType.PIPELINE) {
            return runPipelineNode(node, ctx)
        }
        // Same reason, one step earlier in the same dispatch: a CALCULATOR node has no template
        // and no source either. It evaluates a pure catalog function and writes ONE typed value
        // into the shared Context (§4.10) — everything below this line is about SQL.
        if (node.type == NodeType.CALCULATOR) {
            return runCalculator(node, ctx, startedAt)
        }
        // A SCRIPT node is dispatched here too (§4.12): its template is a script, not SQL,
        // so it never enters render — [ScriptNodeRuns] resolves the pinned version's
        // contract, evaluates on the script pool and writes tempdb, the Context or the caller.
        if (node.type == NodeType.SCRIPT) {
            return runScript(node, ctx, startedAt)
        }
        val sql = phase(ctx, NodePhase.RENDER, node.id) { render(node, ctx) }
        val result = dispatchRendered(node, ctx, startedAt, sql)
        if (node.id == ctx.lakeDeliveryNodeId) ctx.lakeAppendSession?.readCompleted()
        return result
    }

    /**
     * The translated-and-beyond leg of [run] (057): everything here is a failure AT OR AFTER
     * RENDER — the rendered SQL exists and belongs on the failure record. The wrapper only
     * fills facts still missing: a signal the datasource path already decorated (dialect in
     * hand) passes through untouched, same as [asNodeFailure] re-labels nothing.
     */
    private suspend fun dispatchRendered(
        node: ExecutableNode,
        ctx: NodeExecutionContext,
        startedAt: Instant,
        sql: String,
    ): NodeResult =
        try {
            // 042 C1/C2: translate the rendered SQL once, before any connection is leased — a
            // `:name` the context does not declare fails loudly HERE (`sql_parameter_missing`),
            // never on a statement that half-executed with a silent null.
            //
            // A DML insert binds per-ROW names (#1034) that exist only once its input is loaded:
            // this translation serves the CONNECT gates only, and [DmlNodeRuns] re-translates
            // every row strictly before anything executes.
            val bound =
                phase(ctx, NodePhase.RENDER, node.id) {
                    if (node.dml?.operation == DmlOperation.INSERT) {
                        SqlBindTranslator.translateForRowScope(sql, ctx.values)
                    } else {
                        SqlBindTranslator.translate(sql, ctx.values)
                    }
                }
            // 149: the operation's kind and real destination are decided from the node's shape,
            // before any connection is leased; every boundary below reports onto this tracker.
            val (kind, destination) = NodeOperations.operationFor(node)
            ctx.operations.begin(node.id, kind, destination)
            when (node.source) {
                is NodeSource.Tempdb -> {
                    runOnTempdb(node, bound, ctx, startedAt)
                }

                is NodeSource.Datasource -> {
                    runOnDatasource(node, node.source.name, bound, ctx, startedAt)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Exception,
        ) {
            throw decorateFailure(e, node, ctx, sql)
        }

    /**
     * The outer 057 decorator: stamps the failure record's node context (dialect: the tempdb
     * engine's for a tempdb source, else whatever the datasource path attached) and the
     * rendered SQL onto an escaping signal — [MappedError.withNodeFacts] fills only what is
     * still null, so an inner decoration always wins.
     */
    private fun decorateFailure(
        error: Exception,
        node: ExecutableNode,
        ctx: NodeExecutionContext,
        sql: String,
    ): Exception =
        when (error) {
            is NodeFailedSignal -> {
                NodeFailedSignal(
                    error.error.withNodeFacts(node, tempdbDialectOf(node, ctx), sql, config.errorDetail),
                    error.cause ?: error,
                )
            }

            else -> {
                error
            }
        }

    private fun tempdbDialectOf(
        node: ExecutableNode,
        ctx: NodeExecutionContext,
    ): String? = if (node.source is NodeSource.Tempdb) ctx.tempdbDialect.name else null

    /**
     * The per-execution output budget is passed explicitly (§6.1): letting the engine-wide
     * default apply would render against a backstop that knows nothing about this execution's
     * staging memory budget.
     */
    private fun render(
        node: ExecutableNode,
        ctx: NodeExecutionContext,
    ): String {
        val lineage = ctx.lakeLineage
        val observer: (co.datapipelines.pipeline.TemplateRef, String) -> Unit = { ref, hash ->
            lineage?.templateUsed(co.datapipelines.pipeline.LakeArtifactReference(ref.id, ref.version, hash))
        }
        val captured = ctx.templatePins
        val sql =
            when {
                captured != null -> {
                    captured.check(node.template)
                    templateEngine.renderFrom(captured.snapshot, node.template, ctx.values, ctx.renderBudgetChars, observer)
                }

                lineage == null -> {
                    templateEngine.render(node.template, ctx.values, ctx.renderBudgetChars)
                }

                else -> {
                    templateEngine.render(node.template, ctx.values, ctx.renderBudgetChars, observer)
                }
            }
        lineage?.nodeResolved(node.id)
        return sql
    }

    // ---------------------------------------------------------------- tempdb

    private suspend fun runOnTempdb(
        node: ExecutableNode,
        bound: SqlBindTranslator.BoundSql,
        ctx: NodeExecutionContext,
        startedAt: Instant,
    ): NodeResult {
        // tempdb is not a datasource, so there is no per-datasource override to consider (§5.5);
        // the node/pipeline author tiers and the tempdb dialect's own operator default still apply.
        val resolved =
            config.queryTimeoutSecondsFor(
                datasourceQueryTimeoutSeconds = null,
                dialect = ctx.tempdbDialect,
                nodeQueryTimeoutSecondsOverride = node.queryTimeoutSeconds,
                pipelineQueryTimeoutSecondsOverride = ctx.pipelineQueryTimeoutSeconds,
            )
        return when (node.type) {
            NodeType.DQL -> {
                tempdbQuery(node, bound, ctx, startedAt, resolved)
            }

            NodeType.DML -> {
                DmlNodeRuns.run(node, ctx, startedAt, bound.originalSql, tempdbDmlTarget(node, ctx, resolved), resultStore)
            }

            NodeType.DDL -> {
                tempdbWrite(node, bound, ctx, startedAt, resolved)
            }

            NodeType.PIPELINE, NodeType.CALCULATOR, NodeType.SCRIPT -> {
                error("unreachable: ${node.type.wire} dispatched before source resolution")
            }
        }
    }

    private suspend fun tempdbQuery(
        node: ExecutableNode,
        bound: SqlBindTranslator.BoundSql,
        ctx: NodeExecutionContext,
        startedAt: Instant,
        resolved: ResolvedQueryTimeout,
    ): NodeResult =
        when (val output = requireOutput(node)) {
            is NodeOutput.Tempdb -> {
                tempdbCreateTableAs(node, output, bound, ctx, startedAt, resolved)
            }

            NodeOutput.Discard -> {
                discardUnreachable(node)
            }

            is NodeOutput.Caller -> {
                phase(ctx, NodePhase.MATERIALIZE, node.id) {
                    tempdbCursor(node, bound, ctx, resolved) { rs -> deliverToCaller(node, rs, ctx, startedAt, ctx.tempdbDialect) }
                }
            }

            is NodeOutput.Datasource -> {
                phase(ctx, NodePhase.WRITEBACK, node.id) {
                    val lake = ctx.lakeAppendSession?.takeIf { it.datasourceName == output.datasource }
                    if (lake != null) {
                        val target =
                            datasourceRegistry.getVisible(output.datasource, ctx.workspaceId)
                                ?: throw NodeRefusals.datasourceNotFound(output.datasource)
                        if (target.dialect != Dialect.LAKE) throw NodeRefusals.writebackTargetReadonly(output)
                        LakeNodeWriteback.run(node, output, bound, ctx, resolved, startedAt, lake) { checkStagingBudget(node, ctx) }
                    } else {
                        tempdbCursor(node, bound, ctx, resolved) { rs ->
                            val op = ctx.operations.observerFor(node.id)
                            // Participant write-back when the target is the family's registration
                            // (§3.3) — the tempdb READ side is untouched; only the write joins.
                            val written =
                                writebackRunner.writeback(
                                    rs,
                                    output,
                                    ctx.tempdbDialect,
                                    ctx.workspaceId,
                                    op,
                                    ctx.localWriteTransaction,
                                )
                            NodeResult.of(node.id, written, startedAt)
                        }
                    }
                }
            }
        }

    /**
     * Opens a read cursor over tempdb for [block], on a statement **this class owns**.
     *
     * ## Why not `staging.withQuery` (B4b)
     *
     * `withQuery` creates the statement inside `staging`, so the executor never sees it — and a
     * statement the executor cannot see is a statement it cannot register with
     * [CancellationHandle.withStatement]. The consequence was concrete: a tempdb-sourced caller or
     * write-back node was **uncancellable**. `DELETE /executions/{id}`, the disconnect-grace timer
     * and the execution timeout all reached the coroutine and none of them reached the query, so a
     * long tempdb read ran to completion with nobody waiting for it — exactly the hole §8.3 exists
     * to close, and inconsistent with the sibling `tempdbCreateTableAs`/`tempdbWrite` paths that
     * already did this correctly.
     *
     * ## The §6.4.2 lease-across-drain guarantee is preserved, not traded away
     *
     * `withConnection` owns its leased connection for the whole block, so the cursor and the
     * caller's suspending drain to the result store are still covered end to end: nothing else
     * can execute on THAT connection while the cursor is open (a concurrent `stage`/`execute`
     * runs on another connection of the pool, #118). The two methods differ only in who creates
     * the statement, which is the one thing that matters here.
     *
     * The statement is `TYPE_FORWARD_ONLY`/`CONCUR_READ_ONLY` (§6.3.1) and carries the node query
     * timeout, so tempdb reads now honour `node-query-timeout-seconds` — which, through
     * `withQuery`, they never did.
     */
    private suspend fun <T> tempdbCursor(
        node: ExecutableNode,
        bound: SqlBindTranslator.BoundSql,
        ctx: NodeExecutionContext,
        resolved: ResolvedQueryTimeout,
        block: suspend (ResultSet) -> T,
    ): T {
        // 149: a tempdb READ lease is a source connection (connecting), then the query executes.
        val op = ctx.operations.observerFor(node.id)
        op.phase(OperationPhase.CONNECTING)
        return ctx.staging.withConnection { connection ->
            ctx.unrecorded?.requireActive()
            BoundStatements.statementFor(connection, bound).use { statement ->
                ctx.unrecorded?.requireActive()
                statement.queryTimeout = resolved.seconds
                ctx.handle.withStatement(node.id, statement) {
                    op.phase(OperationPhase.EXECUTING)
                    withQueryTimeoutSource(resolved) {
                        ctx.handle.whileExecuting(node.id, statement) {
                            ctx.unrecorded?.requireActive()
                            BoundStatements.query(statement, bound)
                        }
                    }.use { rs -> block(rs) }
                }
            }
        }
    }

    /**
     * `CREATE TABLE <table> AS <sql>` on the staging connection.
     *
     * Run through `withConnection` rather than `Staging.execute` so the statement gets the node's
     * `queryTimeout` and is registered for the node's `Statement.cancel()`: staging bounds
     * `execute` and `withQuery` with its own `query-timeout-seconds` and cancels them only when the
     * whole database closes, and it bounds **no** `withConnection` statement, so this one is the
     * executor's to bound — otherwise author tempdb SQL could hold its leased connection for as
     * long as it liked with the execution timeout as the only backstop. The memory budget
     * `execute` would have checked is checked explicitly afterwards ([checkStagingBudget]).
     *
     * ## Why the row count is a second statement
     *
     * `executeUpdate` on `CREATE TABLE … AS …` returns **0** on H2 (verified against the pinned
     * 2.3.232 driver — `NodeRunnerTest` caught it): the JDBC contract only promises a count for
     * DML, and a CTAS is DDL. Reporting that 0 as `rows_out` would put a silent lie in every
     * `node_completed` payload and in `node_stats_json` for the most common node shape there is.
     * So the freshly created table is counted, inside the **same** `withConnection` block — one
     * lease, one connection, so the count is the node's own view of the table it just built.
     * The honest bound stops there: `sql` is author-authored and H2 accepts multiple
     * statements, so an author who appends their own `INSERT` after the projection can still
     * influence the number this reports. `rows_out` is therefore "rows in the table when the node
     * finished", which is the useful quantity anyway — not a tamper-proof count of the projection.
     */
    private suspend fun tempdbCreateTableAs(
        node: ExecutableNode,
        output: NodeOutput.Tempdb,
        bound: SqlBindTranslator.BoundSql,
        ctx: NodeExecutionContext,
        startedAt: Instant,
        resolved: ResolvedQueryTimeout,
    ): NodeResult {
        // Phase code, not the save-time validation code (§8.2 coherence): this is the STAGE phase.
        val table =
            SqlIdentifiers.quote(
                SqlIdentifiers.requireValidTable(output.table, PipelineErrorCodes.Node.STAGING_FAILED),
            )
        val rows =
            phase(ctx, NodePhase.STAGE, node.id) {
                // 042 C1: the executed statement is the assembled `CREATE TABLE … AS <sql>`, so the
                // translation runs over the FULL text here — the run()-level BoundSql carried the
                // node SQL alone, and a prepared statement's placeholders must line up with the
                // statement actually sent. The missing-parameter gate already ran in [run], so a
                // name cannot fail it twice.
                val fullBound = SqlBindTranslator.translate("CREATE TABLE $table AS ${bound.originalSql}", ctx.values)
                // 149: the lease is an OUTPUT wait; the CTAS itself is one combined, indivisible
                // executing interval (query and materialisation are the same statement); the
                // count is the finalization.
                val op = ctx.operations.observerFor(node.id)
                op.phase(OperationPhase.WAITING_OUTPUT)
                ctx.staging.withConnection { connection ->
                    ctx.unrecorded?.requireActive()
                    BoundStatements.statementFor(connection, fullBound).use { statement ->
                        ctx.unrecorded?.requireActive()
                        statement.queryTimeout = resolved.seconds
                        ctx.handle.withStatement(node.id, statement) {
                            op.phase(OperationPhase.EXECUTING)
                            withQueryTimeoutSource(resolved) {
                                ctx.handle.whileExecuting(node.id, statement) {
                                    ctx.unrecorded?.requireActive()
                                    BoundStatements.update(statement, fullBound)
                                }
                            }
                            op.phase(OperationPhase.FINALIZING)
                            // The row count runs on its OWN statement: H2 (and other drivers)
                            // refuse Statement-level `executeQuery(String)` on a prepared
                            // statement, so the count cannot ride the one that executed the CTAS.
                            countTempdbTable(connection, node, ctx, resolved, table)
                        }
                    }
                }
            }
        checkStagingBudget(node, ctx)
        ctx.operations.observerFor(node.id).let {
            it.written(rows)
            it.committed()
        }
        // `datapipelines.staging.rows` counts rows staged across ALL executions, and a
        // tempdb→tempdb CTAS stages just as surely as `stage()` does — it simply does it inside H2
        // rather than through a cursor. Counting only the `stage()` path left the metric blind to
        // the commonest multi-node shape there is, which is worse than leaving it at zero: a
        // half-populated counter reads as a real number.
        metrics.rowsStaged(rows)
        return NodeResult.of(node.id, rows, startedAt)
    }

    private suspend fun countTempdbTable(
        connection: Connection,
        node: ExecutableNode,
        ctx: NodeExecutionContext,
        resolved: ResolvedQueryTimeout,
        quotedTable: String,
    ): Long {
        ctx.unrecorded?.requireActive()
        return connection.createStatement().use { countStatement ->
            ctx.unrecorded?.requireActive()
            countStatement.queryTimeout = resolved.seconds
            ctx.handle.withStatement(node.id, countStatement) {
                withQueryTimeoutSource(resolved) {
                    ctx.handle.whileExecuting(node.id, countStatement) {
                        ctx.unrecorded?.requireActive()
                        countRows(countStatement, quotedTable)
                    }
                }
            }
        }
    }

    /** `SELECT COUNT(*)` over a table this class just created — exactly one row; no row is a failure, never a count of 0. */
    private fun countRows(
        statement: Statement,
        quotedTable: String,
    ): Long =
        statement.executeQuery("SELECT COUNT(*) FROM $quotedTable").use { rs ->
            check(rs.next()) { "the tempdb row count returned no row" }
            rs.getLong(1)
        }

    /** DDL against tempdb — same timeout and cancellation reasoning as [tempdbCreateTableAs]; DML runs in [DmlNodeRuns]. */
    private suspend fun tempdbWrite(
        node: ExecutableNode,
        bound: SqlBindTranslator.BoundSql,
        ctx: NodeExecutionContext,
        startedAt: Instant,
        resolved: ResolvedQueryTimeout,
    ): NodeResult {
        val op = ctx.operations.observerFor(node.id)
        op.phase(OperationPhase.WAITING_OUTPUT)
        val affected =
            phase(ctx, NodePhase.EXECUTE, node.id) {
                ctx.staging.withConnection { connection ->
                    ctx.unrecorded?.requireActive()
                    BoundStatements.statementFor(connection, bound).use { statement ->
                        ctx.unrecorded?.requireActive()
                        statement.queryTimeout = resolved.seconds
                        ctx.handle.withStatement(node.id, statement) {
                            op.phase(OperationPhase.EXECUTING)
                            withQueryTimeoutSource(resolved) {
                                ctx.handle.whileExecuting(node.id, statement) {
                                    ctx.unrecorded?.requireActive()
                                    BoundStatements.executeDdl(statement, bound)
                                }
                            }
                        }
                    }
                }
            }
        checkStagingBudget(node, ctx)
        recordStatement(op, node, affected)
        return NodeResult.of(node.id, affected, startedAt)
    }

    /** A DML node on tempdb (#1034): one staging lease, the budget re-checked after the write. */
    private fun tempdbDmlTarget(
        node: ExecutableNode,
        ctx: NodeExecutionContext,
        resolved: ResolvedQueryTimeout,
    ): DmlTarget =
        object : DmlTarget {
            override val dialect = ctx.tempdbDialect
            override val resolved = resolved
            override val participant = false
            override val connectPhase = NodePhase.EXECUTE

            override suspend fun <T> withConnection(block: suspend (Connection) -> T): T = ctx.staging.withConnection(block)

            override suspend fun afterWrite() = checkStagingBudget(node, ctx)
        }

    /**
     * The measured-footprint check staging performs after each of its own writes (staging §8.2),
     * re-applied here because this class issues tempdb DML through `withConnection`, which does
     * not check it. Skipping it would let a `CREATE TABLE AS SELECT` blow through the budget the
     * `stage()` path enforces.
     */
    private suspend fun checkStagingBudget(
        node: ExecutableNode,
        ctx: NodeExecutionContext,
    ) {
        val usedBytes = phase(ctx, NodePhase.STAGE, node.id) { ctx.staging.stats().memoryUsedBytes }
        if (usedBytes / BYTES_PER_KB > ctx.stagingMaxMemoryMb * KB_PER_MB) {
            val overflow = StagingMemoryLimitException(usedBytes, ctx.stagingMaxMemoryMb)
            throw NodeFailedSignal(ErrorCodeMapper.map(overflow, NodePhase.STAGE, node.id), overflow)
        }
    }

    // ------------------------------------------------------------ datasource

    private suspend fun runOnDatasource(
        node: ExecutableNode,
        name: String,
        bound: SqlBindTranslator.BoundSql,
        ctx: NodeExecutionContext,
        startedAt: Instant,
    ): NodeResult {
        val unrecorded = ctx.unrecorded
        if (unrecorded != null) {
            return runUnrecordedOnDatasource(node, name, bound, ctx, unrecorded, startedAt)
        }
        // Workspaces design §5.3 at EXECUTION time (025 A5): resolve through the
        // execution's workspace, not by bare name — the same visibility save-time
        // validation applied. A datasource re-bound away from this workspace after the
        // pipeline was saved is the same `datasource_not_found` an unknown name gets (no
        // existence oracle), instead of executing against a row the workspace cannot see.
        val datasource =
            phase(ctx, NodePhase.CONNECT, node.id) {
                datasourceRegistry.getVisible(name, ctx.workspaceId) ?: throw NodeRefusals.datasourceNotFound(name)
            }
        return withResolvedDatasource(node, datasource, bound, ctx, startedAt)
    }

    @Suppress("LongParameterList", "ThrowsCount", "TooGenericExceptionCaught")
    private suspend fun runUnrecordedOnDatasource(
        node: ExecutableNode,
        name: String,
        bound: SqlBindTranslator.BoundSql,
        ctx: NodeExecutionContext,
        unrecorded: UnrecordedNodeContext,
        startedAt: Instant,
    ): NodeResult {
        if (node.type != NodeType.DQL || node.output is NodeOutput.Datasource) {
            throw UnrecordedExecutionException.BindingDefect(
                PipelineErrorCodes.Endpoint.PIPELINE_NOT_READONLY,
                "Unrecorded Pages execution refuses write or datasource-output node '${node.id}'",
            )
        }
        unrecorded.requireActive()
        val leased = acquireUnrecordedLease(name, ctx, unrecorded)
        val postLeaseFailure = postLeaseTermination(unrecorded)
        if (postLeaseFailure != null) {
            runCatching { leased.connection.close() }
            throw postLeaseFailure
        }
        val remainingNanos = unrecorded.remainingNanos()
        val ceilingSeconds =
            ((remainingNanos + NANOS_CEILING_OFFSET) / NANOS_PER_SECOND).coerceAtLeast(1L).toInt()
        val resolvedTimeout = ResolvedQueryTimeout(ceilingSeconds, QueryTimeoutSource.NODE)
        return executeOnUnrecordedLease(node, bound, ctx, unrecorded, startedAt, leased, resolvedTimeout)
    }

    private fun postLeaseTermination(unrecorded: UnrecordedNodeContext): UnrecordedExecutionException? =
        when {
            unrecorded.isExpired() -> UnrecordedExecutionException.DeadlineExpired()
            !unrecorded.admitted() -> UnrecordedExecutionException.AdmissionRefused()
            unrecorded.cancelled() -> UnrecordedExecutionException.Cancelled()
            else -> null
        }

    private suspend fun runPipelineNode(
        node: ExecutableNode,
        ctx: NodeExecutionContext,
    ): NodeResult {
        val unrecorded = ctx.unrecorded
        if (unrecorded != null) {
            val runner =
                unrecorded.subPipelineRunner ?: unrecordedSubPipelineRunner
                    ?: throw UnrecordedExecutionException.BindingDefect(
                        PipelineErrorCodes.Node.CHILD_EXECUTION_FAILED,
                        "Unrecorded pipeline composition is not wired in this runtime.",
                    )
            return runner.run(node, ctx)
        }
        ctx.operations.begin(node.id, OperationKind.CHILD, NodeOperations.destinationOf(node.output)).enter(OperationPhase.EXECUTING)
        return subPipelineRunner?.run(node, ctx)
            ?: throw DatapipelinesException(
                code = PipelineErrorCodes.Node.CHILD_EXECUTION_FAILED,
                message = "Pipeline composition is not wired in this runtime.",
                details = mapOf("node" to node.id),
            )
    }

    private fun acquireUnrecordedLease(
        name: String,
        ctx: NodeExecutionContext,
        unrecorded: UnrecordedNodeContext,
    ): co.datapipelines.datasources.CertifiedLeaseOutcome.Leased {
        val expectedIncarnation =
            unrecorded.approvedSources[name]
                ?: throw UnrecordedExecutionException.AuthorityLost(
                    co.datapipelines.datasources.AuthorityLossReason.STALE_OR_MISSING_SOURCE,
                )
        val outcome =
            datasourceRegistry.acquireCertifiedConnection(
                name = name,
                workspaceId = ctx.workspaceId,
                expectedIncarnationId = expectedIncarnation,
                deadlineNanos = unrecorded.deadlineNanos,
                admitted = unrecorded.admitted,
                cancelled = unrecorded.cancelled,
                nanoClock = unrecorded.nanoClock,
            )
        if (outcome is co.datapipelines.datasources.CertifiedLeaseOutcome.Leased) return outcome
        throw mapUnrecordedLeaseRefusal(outcome)
    }

    private fun mapUnrecordedLeaseRefusal(outcome: co.datapipelines.datasources.CertifiedLeaseOutcome): UnrecordedExecutionException =
        when (outcome) {
            is co.datapipelines.datasources.CertifiedLeaseOutcome.AuthorityLost -> {
                UnrecordedExecutionException.AuthorityLost(outcome.reason)
            }

            co.datapipelines.datasources.CertifiedLeaseOutcome.AuthorityUnavailable -> {
                UnrecordedExecutionException.AuthorityUnavailable()
            }

            co.datapipelines.datasources.CertifiedLeaseOutcome.AdmissionLost -> {
                UnrecordedExecutionException.AdmissionRefused()
            }

            co.datapipelines.datasources.CertifiedLeaseOutcome.DeadlineExpired -> {
                UnrecordedExecutionException.DeadlineExpired()
            }

            co.datapipelines.datasources.CertifiedLeaseOutcome.Cancelled -> {
                UnrecordedExecutionException.Cancelled()
            }

            is co.datapipelines.datasources.CertifiedLeaseOutcome.BindingLocalTemporary -> {
                UnrecordedExecutionException.BindingLocalTemporary(outcome.cause)
            }

            is co.datapipelines.datasources.CertifiedLeaseOutcome.Leased -> {
                UnrecordedExecutionException.Cancelled()
            }
        }

    @Suppress("LongParameterList", "TooGenericExceptionCaught", "ThrowsCount")
    private suspend fun executeOnUnrecordedLease(
        node: ExecutableNode,
        bound: SqlBindTranslator.BoundSql,
        ctx: NodeExecutionContext,
        unrecorded: UnrecordedNodeContext,
        startedAt: Instant,
        leased: co.datapipelines.datasources.CertifiedLeaseOutcome.Leased,
        resolvedTimeout: ResolvedQueryTimeout,
    ): NodeResult {
        var discarded = false
        val discardOnce: (Connection) -> Unit = { conn ->
            if (!discarded) {
                discarded = true
                leased.pool.discard(conn)
            }
        }
        return try {
            leased.connection.use { conn ->
                runUnrecordedWithDiscard(node, conn, bound, ctx, unrecorded, startedAt, leased, resolvedTimeout, discardOnce)
            }
        } catch (e: UnrecordedExecutionException) {
            throw e
        } catch (e: CancellationException) {
            runCatching { discardOnce(leased.connection) }
            throw e
        } catch (e: Exception) {
            if (unrecorded.isExpired()) throw UnrecordedExecutionException.DeadlineExpired()
            if (!unrecorded.admitted()) throw UnrecordedExecutionException.AdmissionRefused()
            if (unrecorded.cancelled()) throw UnrecordedExecutionException.Cancelled()
            throw e
        }
    }

    @Suppress("LongParameterList", "TooGenericExceptionCaught")
    private suspend fun runUnrecordedWithDiscard(
        node: ExecutableNode,
        conn: Connection,
        bound: SqlBindTranslator.BoundSql,
        ctx: NodeExecutionContext,
        unrecorded: UnrecordedNodeContext,
        startedAt: Instant,
        leased: co.datapipelines.datasources.CertifiedLeaseOutcome.Leased,
        resolvedTimeout: ResolvedQueryTimeout,
        discardOnce: (Connection) -> Unit,
    ): NodeResult =
        try {
            unrecorded.requireActive()
            runUnrecordedReadOnlyQuery(node, conn, bound, ctx, startedAt, leased, resolvedTimeout, discardOnce)
        } catch (e: Throwable) {
            if (shouldDiscardConnection(e, unrecorded)) {
                discardOnce(conn)
            }
            throw e
        }

    @Suppress("LongParameterList")
    private suspend fun runUnrecordedReadOnlyQuery(
        node: ExecutableNode,
        conn: Connection,
        bound: SqlBindTranslator.BoundSql,
        ctx: NodeExecutionContext,
        startedAt: Instant,
        leased: co.datapipelines.datasources.CertifiedLeaseOutcome.Leased,
        resolvedTimeout: ResolvedQueryTimeout,
        discardOnce: (Connection) -> Unit,
    ): NodeResult =
        co.datapipelines.datasources.ReadOnlyConnectionMode.within(
            connection = conn,
            dialect = leased.datasource.dialect,
            discard = discardOnce,
            active = true,
            onEntryFailure = { UnrecordedExecutionException.BindingLocalTemporary(it) },
            onExitFailure = { UnrecordedExecutionException.BindingLocalTemporary(it) },
        ) {
            ctx.unrecorded?.requireActive()
            datasourceQuery(node, conn, bound, ctx, startedAt, resolvedTimeout, leased.datasource.dialect)
        }

    private fun shouldDiscardConnection(
        e: Throwable,
        unrecorded: UnrecordedNodeContext,
    ): Boolean =
        when (e) {
            is CancellationException,
            is UnrecordedExecutionException.DeadlineExpired,
            is UnrecordedExecutionException.AdmissionRefused,
            is UnrecordedExecutionException.Cancelled,
            -> true

            else -> unrecorded.isExpired() || !unrecorded.admitted() || unrecorded.cancelled()
        }

    /**
     * The resolved-datasource leg (057): from resolution on, the failure record can name the
     * DIALECT — the one fact only this leg holds. This wrapper decorates first (inner), so
     * [decorateFailure] above keeps whatever it attached. Everything a failed CONNECT can
     * report — the T85 shape: registry resolved, pool init failed — happens inside this block.
     */
    private suspend fun withResolvedDatasource(
        node: ExecutableNode,
        datasource: Datasource,
        bound: SqlBindTranslator.BoundSql,
        ctx: NodeExecutionContext,
        startedAt: Instant,
    ): NodeResult =
        try {
            runOnResolvedDatasource(node, datasource, bound, ctx, startedAt)
        } catch (e: CancellationException) {
            throw e
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Exception,
        ) {
            throw decorateWithDialect(e, node, datasource.dialect)
        }

    private suspend fun runOnResolvedDatasource(
        node: ExecutableNode,
        datasource: Datasource,
        bound: SqlBindTranslator.BoundSql,
        ctx: NodeExecutionContext,
        startedAt: Instant,
    ): NodeResult {
        // 109 §A (datasources.md §8C.2): a LAKE table whose connect-time view creation failed
        // has NO view on any connection the pool would lease — the engine could only answer a
        // raw "table not found", which says nothing about WHY. Refuse HERE, at CONNECT, with
        // the registry's recorded reason (details carry `table` and `last_error`). The check is
        // a registry read against the rendered SQL's table references — no connection is leased
        // for a node that cannot succeed. The managed lake's own refusal (a table its generation
        // serves no view for, #818) runs at the lease below, against the generation leased.
        if (datasource.dialect == Dialect.LAKE) {
            phase(ctx, NodePhase.CONNECT, node.id) {
                LakeTableGate.enforceAvailable(datasourceRegistry, datasource, bound)
            }
        }
        // Workspaces design §6 layer 2a (D10): the save-time readonly check read the registry
        // as of the SAVE; this backstop re-reads the LIVE entry (past the metadata cache) at
        // node execution time, so a datasource flagged readonly after this version was saved
        // fails HERE instead of shipping its DML/DDL. DQL reads are untouched — the check is
        // on the node type, never on the datasource alone. Deliberately name-keyed, not
        // visibility-scoped: `name` is the datasource PK, so the row the gate resolved one
        // line above is the same row this reads — scoping here would duplicate the read for
        // no new decision.
        //
        // Fail-closed (044 F2/F3): null from the live read (the row was soft-deleted out of
        // band — the D10 channel) refuses as datasource_not_found, never "no signal"; a
        // metadata-DB failure during the read refuses naming the METADATA db (carried code
        // `pipeline.execution.aborted`), never the healthy target. See [ReadonlyBackstop].
        if (node.type == NodeType.DML || node.type == NodeType.DDL) {
            phase(ctx, NodePhase.CONNECT, node.id) { enforceSourceReadonly(datasource.name, node) }
        }
        // A DQL node whose output is a datasource target is a write too (the third §5.7 shape),
        // and its refusal must not wait for the SOURCE query to finish (020 F9): during a flip
        // window the old shape ran the full — possibly long — SELECT and only then refused in
        // the write-back shell. The same fail-closed backstop, applied to the TARGET at the
        // same CONNECT phase, mirrors the DML/DDL check; the write-back shell re-checks at
        // write time (that check is authoritative — this one is the cheap early refusal).
        (node.output as? NodeOutput.Datasource)?.takeIf { node.type == NodeType.DQL }?.let { target ->
            phase(ctx, NodePhase.CONNECT, node.id) { enforceWritebackTargetReadonly(target) }
        }
        val resolved =
            config.queryTimeoutSecondsFor(
                datasourceQueryTimeoutSeconds = datasource.queryTimeoutSeconds,
                dialect = datasource.dialect,
                nodeQueryTimeoutSecondsOverride = node.queryTimeoutSeconds,
                pipelineQueryTimeoutSecondsOverride = ctx.pipelineQueryTimeoutSeconds,
            )
        ctx.operations.observerFor(node.id).phase(OperationPhase.CONNECTING)
        // (write-transactions §3.3) A node whose resolved datasource IS the family's registration
        // runs as a participant — see [runAsParticipant].
        val participant = ctx.localWriteTransaction?.takeIf { it.registration == datasource.name }
        if (node.type == NodeType.DML) {
            val target = datasourceDmlTarget(node, datasource, bound, ctx, resolved, participant)
            return DmlNodeRuns.run(node, ctx, startedAt, bound.originalSql, target, resultStore)
        }
        if (participant != null) {
            return runAsParticipant(participant, node, bound, ctx, startedAt, resolved, datasource)
        }
        val connection = lease(node, datasource, bound, ctx)
        return connection.use { conn ->
            when (node.type) {
                // #463: on a read-only run the per-lease mode encloses datasourceQuery whole and owns the restore;
                // an entry failure fails closed with the connect code (this `use` closes the lease), a restore
                // failure after a returned query fails like a refused streaming commit.
                NodeType.DQL -> {
                    ReadOnlyConnectionMode.within(
                        connection = conn,
                        dialect = datasource.dialect,
                        discard = { datasourceRegistry.poolFor(datasource).discard(it) },
                        active = ctx.readOnly,
                        onEntryFailure = { asNodeFailure(it, NodePhase.CONNECT, node.id) },
                        onExitFailure = SourceCommit::commitFailedSignal,
                    ) { datasourceQuery(node, conn, bound, ctx, startedAt, resolved, datasource.dialect) }
                }

                NodeType.DDL -> {
                    datasourceDdl(node, conn, bound, ctx, startedAt, resolved)
                }

                // DML left above for [DmlNodeRuns]; the other three never reach source resolution.
                NodeType.DML, NodeType.PIPELINE, NodeType.CALCULATOR, NodeType.SCRIPT -> {
                    error("unreachable: ${node.type.wire} dispatched before source resolution")
                }
            }
        }
    }

    /**
     * (write-transactions §3.3) A node whose resolved datasource IS the family's registration
     * runs as a PARTICIPANT: one span on the transaction's single connection — no pool lease,
     * and deliberately NO ReadOnlyConnectionMode wrapper. The wrapper would set a
     * session-readonly flag on a connection the family still writes through (poisoning every
     * later span), and it can never be wanted here: read-only runs never enroll a transaction
     * (the root planner skips them), so a participant run is writable by construction.
     *
     * The span wraps the whole node body, so its CONNECT-phase mapping mirrors the ordinary
     * lease: an enlist failure (pool exhausted, registration repointed ineligible mid-run —
     * §3.4's late-repoint refuse) maps as CONNECT, while inner EXECUTE/STAGE failures are
     * already NodeFailedSignals by the time this phase sees them and pass through untouched.
     * The connection is NOT closed here — the transaction owns its lifetime; the root settles.
     */
    private suspend fun runAsParticipant(
        participant: LocalWriteTransaction,
        node: ExecutableNode,
        bound: SqlBindTranslator.BoundSql,
        ctx: NodeExecutionContext,
        startedAt: Instant,
        resolved: ResolvedQueryTimeout,
        datasource: Datasource,
    ): NodeResult =
        phase(ctx, NodePhase.CONNECT, node.id) {
            participant.withParticipant { conn ->
                when (node.type) {
                    NodeType.DQL -> {
                        datasourceQuery(node, conn, bound, ctx, startedAt, resolved, datasource.dialect)
                    }

                    NodeType.DDL -> {
                        datasourceDdl(node, conn, bound, ctx, startedAt, resolved, participant = true)
                    }

                    NodeType.DML, NodeType.PIPELINE, NodeType.CALCULATOR, NodeType.SCRIPT -> {
                        error("unreachable: ${node.type.wire} dispatched before source resolution")
                    }
                }
            }
        }

    /** One ordinary pooled lease of [datasource] for [node], under the audit cause (B5). */
    private suspend fun lease(
        node: ExecutableNode,
        datasource: Datasource,
        bound: SqlBindTranslator.BoundSql,
        ctx: NodeExecutionContext,
    ): Connection =
        phase(ctx, NodePhase.CONNECT, node.id) {
            // B5: `poolFor` must be INSIDE `withCause`. `pool_build` is emitted from inside
            // `poolFor`'s `computeIfAbsent`, not from `leaseConnection` — resolving the pool
            // first meant the ThreadLocal was still unset when the event fired, so
            // `DatasourceAuditEvent.cause` was null on every executor-triggered pool build and
            // the whole carry-forward was inert. The audit trail could not answer "which
            // execution caused this credential to be decrypted", which is the one question
            // datasources §7.4 exists to answer.
            auditSink?.withCause(ctx.executionId, node.id) {
                ManagedLakeTableGate.leaseServing(datasourceRegistry, datasource, bound)
            } ?: ManagedLakeTableGate.leaseServing(datasourceRegistry, datasource, bound)
        }

    /**
     * A DML node on a datasource (#1034): the family's transaction connection when [participant]
     * is set (§3.3 — the root settles, the connection is never closed here), else one ordinary
     * lease closed when the statement returns. Either way the result is delivered after.
     */
    @Suppress("LongParameterList") // the resolved leg's fixed facts
    private fun datasourceDmlTarget(
        node: ExecutableNode,
        datasource: Datasource,
        bound: SqlBindTranslator.BoundSql,
        ctx: NodeExecutionContext,
        resolved: ResolvedQueryTimeout,
        participant: LocalWriteTransaction?,
    ): DmlTarget =
        object : DmlTarget {
            override val dialect = datasource.dialect
            override val resolved = resolved
            override val participant = participant != null
            override val connectPhase = NodePhase.CONNECT
            override val preparesAlways = true

            override suspend fun <T> withConnection(block: suspend (Connection) -> T): T =
                participant?.withParticipant(block) ?: lease(node, datasource, bound, ctx).use { block(it) }
        }

    /** The DML/DDL source leg of the layer-2a backstop — see [ReadonlyBackstop] for the semantics. */
    private fun enforceSourceReadonly(
        name: String,
        node: ExecutableNode,
    ) {
        when (ReadonlyBackstop.signal(datasourceRegistry, name)) {
            ReadonlySignal.READONLY -> throw NodeRefusals.datasourceReadonly(name, node.type)
            ReadonlySignal.ABSENT -> throw NodeRefusals.datasourceNotFound(name)
            ReadonlySignal.WRITABLE -> Unit
        }
    }

    /** The write-back TARGET leg (020 F9): same backstop, at CONNECT, before the source query. */
    private fun enforceWritebackTargetReadonly(target: NodeOutput.Datasource) {
        when (ReadonlyBackstop.signal(datasourceRegistry, target.datasource)) {
            ReadonlySignal.READONLY -> throw NodeRefusals.writebackTargetReadonly(target)
            ReadonlySignal.ABSENT -> throw NodeRefusals.datasourceNotFound(target.datasource)
            ReadonlySignal.WRITABLE -> Unit
        }
    }

    private suspend fun datasourceQuery(
        node: ExecutableNode,
        conn: Connection,
        bound: SqlBindTranslator.BoundSql,
        ctx: NodeExecutionContext,
        startedAt: Instant,
        resolved: ResolvedQueryTimeout,
        dialect: Dialect,
    ): NodeResult {
        val tookOutOfAutocommit = SourceStreaming.enable(conn, dialect, config.sourceFetchSize)
        // The primary failure, if the query raises one — the commit in the finally needs to know
        // whether it is finalizing a success or unwinding alongside a failure (#336 D1).
        var primary: Throwable? = null
        // ANY in-flight failure rides as primary — SQLException, cancellation (§5.2: a commit
        // refusal during cancellation is suppressed onto it, never re-labelled) — so the catch
        // is deliberately Throwable-wide (#336 D1).
        @Suppress("TooGenericExceptionCaught")
        try {
            return runDatasourceQuery(node, conn, bound, ctx, startedAt, resolved, dialect)
        } catch (t: Throwable) {
            primary = t
            throw t
        } finally {
            // Restore autocommit's NET effect, on every path including failure (108 §B).
            //
            // Author SQL on a DQL node may legitimately be multi-statement, and under autocommit
            // each of those statements committed as it ran — including the ones that had already
            // run when a later one failed. Taking the connection out of autocommit for the read
            // and then only committing on success would silently change that: a failed node's
            // earlier side effects would roll back. Streaming is a transport decision and must not
            // become a transaction-semantics decision, so the commit is unconditional.
            SourceCommit.settle(conn, tookOutOfAutocommit, primary)
        }
    }

    private suspend fun runDatasourceQuery(
        node: ExecutableNode,
        conn: Connection,
        bound: SqlBindTranslator.BoundSql,
        ctx: NodeExecutionContext,
        startedAt: Instant,
        resolved: ResolvedQueryTimeout,
        dialect: Dialect,
    ): NodeResult {
        ctx.unrecorded?.requireActive()
        return BoundStatements.statementFor(conn, bound).use { statement ->
            ctx.unrecorded?.requireActive()
            statement.queryTimeout = resolved.seconds
            SourceStreaming.fetchSizeFor(dialect, config.sourceFetchSize)?.let { statement.fetchSize = it }
            ctx.handle.withStatement(node.id, statement) {
                ctx.operations.observerFor(node.id).phase(OperationPhase.EXECUTING)
                val rs =
                    phase(ctx, NodePhase.EXECUTE, node.id) {
                        withQueryTimeoutSource(resolved) {
                            ctx.handle.whileExecuting(node.id, statement) {
                                ctx.unrecorded?.requireActive()
                                BoundStatements.query(statement, bound)
                            }
                        }
                    }
                // Every branch consumes the cursor INSIDE this `use` — no live ResultSet escapes.
                dispatchOutput(node, rs, ctx, startedAt, dialect)
            }
        }
    }

    private suspend fun dispatchOutput(
        node: ExecutableNode,
        rs: ResultSet,
        ctx: NodeExecutionContext,
        startedAt: Instant,
        dialect: Dialect,
    ): NodeResult {
        val op = ctx.operations.observerFor(node.id)
        return when (val output = requireOutput(node)) {
            is NodeOutput.Tempdb -> {
                val staged =
                    phase(ctx, NodePhase.STAGE, node.id) {
                        // The SOURCE node's dialect, never H2's (staging §3.2) — mapping a Postgres
                        // or Oracle cursor through H2's table picks the wrong storage type and
                        // loses data before egress re-derivation can see it.
                        ctx.staging
                            .stage(rs, output.table, dialect, StagingObserverBridge(node.id, op, ctx.nodeProgress))
                            .also { ctx.warnings.addAll(it.warnings) }
                    }
                // B2 (second half): staging enforces the budget it was CONSTRUCTED with — the
                // operator global — because `StagingFactory.create(executionId, engine)` has no
                // budget parameter, so a *lower* per-pipeline `max_memory_mb` never reaches it.
                // Re-checking here closes that without a staging signature change: the effective
                // (already clamped, possibly lower) budget is enforced by the executor after every
                // staged write, exactly as it is after every `withConnection` write.
                op.phase(OperationPhase.FINALIZING)
                checkStagingBudget(node, ctx)
                op.committed()
                metrics.rowsStaged(staged.rowsStaged)
                NodeResult.of(node.id, staged.rowsStaged, startedAt)
            }

            NodeOutput.Discard -> {
                discardUnreachable(node)
            }

            is NodeOutput.Caller -> {
                phase(ctx, NodePhase.MATERIALIZE, node.id) { deliverToCaller(node, rs, ctx, startedAt, dialect) }
            }

            is NodeOutput.Datasource -> {
                phase(ctx, NodePhase.WRITEBACK, node.id) {
                    // The trailing transaction engages the write-back as a participant span when
                    // the target is the family's registration (§3.3); reentrant with this node's
                    // own read span when the source is the same connection.
                    NodeResult.of(
                        node.id,
                        writebackRunner.writeback(rs, output, dialect, ctx.workspaceId, op, ctx.localWriteTransaction),
                        startedAt,
                    )
                }
            }
        }
    }

    /**
     * The caller-output fork (design §4.2): with a [NodeExecutionContext.directSink] the result
     * streams straight to the in-process consumer and the [ResultStore] is never touched; without
     * one it materializes into the store as it always has.
     */
    private suspend fun deliverToCaller(
        node: ExecutableNode,
        rs: ResultSet,
        ctx: NodeExecutionContext,
        startedAt: Instant,
        dialect: Dialect,
    ): NodeResult {
        // 149: the store (or the parent) consumes the cursor; only this wrapper sees it advance,
        // so fetch counts and the fetching boundary are measured here on both branches.
        val observed = FetchObservingResultSet(rs, ctx.operations.observerFor(node.id))
        return ctx.directSink
            ?.let { streamToSink(node, observed, ctx, startedAt, dialect, it) }
            ?: materialize(node, observed, ctx, startedAt, dialect)
    }

    /**
     * `direct` delivery: the caller result streams to the execution's [DirectResultSink] instead
     * of the result store — nothing is written to Redis, there is no cursor, and the result is not
     * re-fetchable afterwards; re-running the child is the recovery path.
     *
     * Schema and row decoding go through [ResultRowReader] — the exact path
     * [ResultStore.materialize] uses — so `direct` and cursor deliveries see identical wire
     * values. The sequence is lazy over the still-open cursor and is consumed inside
     * [DirectResultSink.accept]; [NodeResult.rowsOut] counts the rows actually delivered.
     */
    private suspend fun streamToSink(
        node: ExecutableNode,
        rs: ResultSet,
        ctx: NodeExecutionContext,
        startedAt: Instant,
        dialect: Dialect,
        sink: DirectResultSink,
    ): NodeResult {
        val schema = ResultRowReader.schemaOf(rs.metaData, dialect)
        val maxSourceBytes = ctx.unrecorded?.maxSourceBytes
        var rowsOut = 0L
        val rows =
            sequence {
                while (rs.next()) {
                    yield(
                        schema.columns.mapIndexed { index, column ->
                            if (maxSourceBytes != null) {
                                BoundedFieldReader.readValue(rs, index + 1, column, maxSourceBytes)
                            } else {
                                ResultRowReader.readValue(rs, index + 1, column)
                            }
                        },
                    )
                    rowsOut++
                }
            }
        sink.accept(schema.columns, rows)
        ctx.warnings.addAll(schema.warnings)
        // `direct` delivery: every yielded row was accepted by the parent's sink (design §4.2);
        // the parent's own write is the PARENT node's operation.
        ctx.operations.observerFor(node.id).let {
            it.written(rowsOut)
            it.committed()
        }
        return NodeResult.of(nodeId = node.id, rowsOut = rowsOut, startedAt = startedAt, callerResultRef = null)
    }

    private suspend fun materialize(
        node: ExecutableNode,
        rs: ResultSet,
        ctx: NodeExecutionContext,
        startedAt: Instant,
        dialect: Dialect,
    ): NodeResult {
        val stored =
            resultStore.materializeCaller(
                ctx.executionId,
                ctx.resultFill,
                rs,
                dialect,
                ctx.resultTtlSeconds,
                ctx.operations.observerFor(node.id),
                ctx.resultRetention,
            )
        ctx.warnings.addAll(stored.warnings)
        return NodeResult.of(
            nodeId = node.id,
            rowsOut = stored.totalRows,
            startedAt = startedAt,
            callerResultRef = stored.reference,
            bytesOutEstimate = stored.bytes,
        )
    }

    private suspend fun datasourceDdl(
        node: ExecutableNode,
        conn: Connection,
        bound: SqlBindTranslator.BoundSql,
        ctx: NodeExecutionContext,
        startedAt: Instant,
        resolved: ResolvedQueryTimeout,
        participant: Boolean = false,
    ): NodeResult =
        BoundStatements.statementFor(conn, bound).use { statement ->
            statement.queryTimeout = resolved.seconds
            ctx.handle.withStatement(node.id, statement) {
                val op = ctx.operations.observerFor(node.id)
                op.phase(OperationPhase.EXECUTING)
                phase(ctx, NodePhase.EXECUTE, node.id) {
                    withQueryTimeoutSource(resolved) {
                        ctx.handle.whileExecuting(node.id, statement) { BoundStatements.executeDdl(statement, bound) }
                    }
                }
                recordStatement(op, node, affected = 0L, participant = participant)
                NodeResult.of(node.id, 0L, startedAt)
            }
        }

    /**
     * 149: a DML statement's update count is what its destination accepted (autocommitted by
     * the driver on return); DDL invents no row write — its destination is `none`.
     *
     * A PARTICIPANT statement (§3.5) is not committed when it returns — the root's settle is
     * the family's only commit — so its `committed` evidence is withheld until the root
     * confirms (#1035 owns what publishes after that); `written` still reports the count now.
     */
    private fun recordStatement(
        op: OperationObserver,
        node: ExecutableNode,
        affected: Long,
        participant: Boolean = false,
    ) {
        if (node.type == NodeType.DML) op.written(affected)
        if (!participant) op.committed()
    }

    /** `discard` is a DML target only — §12.4 refuses it on a DQL node at save AND at run admission. */
    private fun discardUnreachable(node: ExecutableNode): Nothing = error("unreachable: DQL node '${node.id}' declares a discard output")

    /** DQL always has a concrete output by deserialization time (§4.1). */
    private fun requireOutput(node: ExecutableNode): NodeOutput =
        requireNotNull(node.output) { "DQL node '${node.id}' reached the executor with no output block" }

    /**
     * Runs [body], converting any failure into a [NodeFailedSignal] with this phase's §8.2 code —
     * and recording the phase entry, so a node stopped by its wall-clock deadline can say WHERE
     * its budget went (108, [NodePhases]).
     *
     * The record is written here rather than at each call site for the reason every such record
     * should be: this is the one function every phase already passes through, so a phase added
     * later cannot forget to announce itself.
     */
    private suspend fun <T> phase(
        ctx: NodeExecutionContext,
        phase: NodePhase,
        nodeId: String,
        body: suspend () -> T,
    ): T =
        try {
            ctx.phases.enter(nodeId, phase)
            body()
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Exception,
        ) {
            throw asNodeFailure(e, phase, nodeId)
        }

    /**
     * Cancellation passes through untouched — it is **not** a node failure (§5.2), and mapping it
     * to an error code would turn an `ABORTED` execution into a `FAILED` one. An inner phase's
     * already-mapped signal passes through too, so the outermost phase cannot re-label it.
     */
    private fun asNodeFailure(
        error: Exception,
        phase: NodePhase,
        nodeId: String,
    ): Exception =
        when (error) {
            is CancellationException -> error
            is UnrecordedExecutionException -> error
            is NodeFailedSignal -> error
            else -> NodeFailedSignal(ErrorCodeMapper.map(error, phase, nodeId), error)
        }

    private companion object {
        const val BYTES_PER_KB = 1024L
        const val KB_PER_MB = 1024L
        const val NANOS_PER_SECOND = 1_000_000_000L
        const val NANOS_CEILING_OFFSET = 999_999_999L

        val log: org.slf4j.Logger = org.slf4j.LoggerFactory.getLogger(NodeRunner::class.java)
    }
}

/**
 * The inner 057 decorator: stamps the resolved dialect onto the failure record's node
 * context, filling the whole context when the signal carries none yet. Rebuilding the
 * signal (not mutating it — [MappedError] is immutable by design) preserves the original
 * cause chain, which [PipelineExecutor.failNode] unwraps for the exception detail.
 */
private fun decorateWithDialect(
    error: Exception,
    node: ExecutableNode,
    dialect: Dialect,
): Exception =
    when (error) {
        is NodeFailedSignal -> {
            val context = error.error.node?.copy(dialect = dialect.name) ?: NodeErrorContext.of(node, dialect.name)
            NodeFailedSignal(error.error.copy(node = context), error.cause ?: error)
        }

        else -> {
            error
        }
    }

/**
 * A node failure that already knows its catalog code — thrown by [NodeRunner], caught by
 * [PipelineExecutor], which emits `node_failed` exactly once and rethrows it as a
 * [NodeExecutionException].
 *
 * It is not itself the public failure type because §5.2 puts the `node_failed` emission at the
 * failure site's caller; one exception used for both would make "was this already emitted?"
 * ambiguous, which is exactly the duplicate-emission bug SPEC-REVIEW 2.6.2 removed.
 */
class NodeFailedSignal(
    val error: MappedError,
    cause: Throwable,
) : RuntimeException(error.message, cause)

/**
 * Putting a source connection and its statement into the state their driver needs to hand back
 * rows **incrementally** (108 §B).
 *
 * Its own object rather than two more private methods on [NodeRunner]: the class is already at
 * detekt's size ceiling, and this is a self-contained piece of per-dialect driver knowledge with
 * no dependency on the runner's state — which makes it independently readable and independently
 * testable, and keeps the per-dialect exceptions in one place where a new dialect's entry is
 * obviously missing.
 */
internal object SourceStreaming {
    /**
     * Puts the source connection in the state its driver needs to hand back rows **incrementally**
     * (108 §B, finding #1).
     *
     * pgjdbc uses a server-side cursor only when the connection is NOT in autocommit AND the
     * statement carries a `fetchSize > 0`. The executor set neither, so every Postgres source node
     * materialised its entire result set inside the driver before `stage()` was handed a cursor —
     * which makes the staging memory budget a statement about a copy that already exists, and
     * makes `insert-batch-size` a batching of rows that are all in the heap anyway.
     *
     * Only Postgres is switched, because only Postgres pays for the switch this way: MySQL streams
     * on `Integer.MIN_VALUE` regardless of autocommit ([fetchSizeFor]), the embedded engines have
     * no network hop to stream over, and taking a connection out of autocommit changes visibility
     * semantics — worth it exactly where it buys streaming, nowhere else. The pool restores
     * `autoCommit` when the lease is returned (HikariCP resets it on `close()`), and the node's
     * `connection.use` is what returns it. The caller commits unconditionally on the way out —
     * see `NodeRunner.datasourceQuery` for why that is not optional.
     *
     * @return true when this call is what switched autocommit off, so the caller knows to commit.
     *
     * This runs on the DQL cursor path only. A DML/DDL node must NOT be taken out of autocommit —
     * its work would never commit.
     */
    fun enable(
        conn: Connection,
        dialect: Dialect,
        sourceFetchSize: Int,
    ): Boolean {
        if (sourceFetchSize == 0) return false
        if (dialect != Dialect.POSTGRES || !conn.autoCommit) return false
        conn.autoCommit = false
        return true
    }

    /**
     * The `fetchSize` for a source cursor on [dialect].
     *
     * MySQL is the exception every JDBC codebase carries: Connector/J streams only when the fetch
     * size is exactly `Integer.MIN_VALUE`, and treats any other value as "buffer everything". A
     * positive number there would be the opposite of what it says.
     *
     * @return null when `source-fetch-size` is 0 — the operator turned streaming off, and the
     *   statement is left exactly as pre-108 code left it.
     */
    fun fetchSizeFor(
        dialect: Dialect,
        sourceFetchSize: Int,
    ): Int? =
        when {
            sourceFetchSize == 0 -> null
            dialect == Dialect.MYSQL -> Int.MIN_VALUE
            else -> sourceFetchSize
        }
}

/**
 * The streaming commit's finalization (#336 D1; dag-executor §6.4.2).
 *
 * `datasourceQuery`'s finally commits unconditionally — the net effect the unconditional commit
 * restores is stated there. What this object owns is the COMMIT'S OWN REFUSAL, which the
 * `runCatching` it replaced discarded on every path:
 *
 * - **Finalizing a success** (no primary failure): the refusal becomes the node's failure with
 *   the catalogued `pipeline.node.commit_failed` — the net effect the multi-statement author SQL
 *   is promised did not happen, and a success that hides it would report a node whose durability
 *   is unknown as done.
 * - **Unwinding with a primary failure** (the query failed, or the node was cancelled): the
 *   refusal is `addSuppressed` to that failure and the primary stays the result. A bookkeeping
 *   refusal must never re-label the node's own verdict — §5.2's cancellation rule included.
 *
 * The failure record names the commit refusal by class and SQLState (`FailureShape`), never by a
 * message that could quote connection material; the envelope's `message` carries the bounded
 * driver text, exactly like its `query_execution_failed` sibling (rest-api §4.2's rule).
 */
internal object SourceCommit {
    /**
     * Commits [conn] when [tookOutOfAutocommit] says streaming switched it off, resolving a
     * refusal against [primary] — null when the query returned, the in-flight failure otherwise.
     *
     * @throws NodeFailedSignal on a refusal with no primary failure.
     */
    @Suppress("TooGenericExceptionCaught") // the primary may be ANY in-flight failure — cancellation included (§5.2)
    fun settle(
        conn: Connection,
        tookOutOfAutocommit: Boolean,
        primary: Throwable?,
    ) {
        if (!tookOutOfAutocommit) return
        val refusal = runCatching { conn.commit() }.exceptionOrNull() ?: return
        val inFlight = primary
        if (inFlight != null) {
            inFlight.addSuppressed(refusal)
        } else {
            throw commitFailedSignal(refusal)
        }
    }

    /**
     * The success-path refusal as the node's own failure: the catalogued code, the refusal as cause. Internal
     * for the read-only mode's restore failure after a returned query (#463), which fails the node the same way.
     */
    internal fun commitFailedSignal(refusal: Throwable): NodeFailedSignal =
        NodeFailedSignal(
            MappedError(
                code = PipelineErrorCodes.Node.COMMIT_FAILED,
                message = refusal.message?.take(ErrorCodeMapper.MAX_MESSAGE_CHARS) ?: PipelineErrorCodes.Node.COMMIT_FAILED,
                details =
                    mapOf(
                        "error" to FailureShape.cause(refusal),
                        "sql_state" to FailureShape.sqlState(refusal),
                    ),
            ),
            refusal,
        )
}

/**
 * Stamps [resolved]'s tier onto an escaping [NodeQueryTimeoutException] (156, #2) — the
 * cancellation handle that raises it knows only the statement's `queryTimeout`, never which
 * precedence tier resolved it; this call site does. Same "decorate only what is still null"
 * shape as `NodeRunner.decorateWithDialect`. A file-level function: the class and [DmlNodeRuns] both call it.
 */
internal suspend fun <T> withQueryTimeoutSource(
    resolved: ResolvedQueryTimeout,
    block: suspend () -> T,
): T =
    try {
        block()
    } catch (e: NodeQueryTimeoutException) {
        throw e.withSource(resolved.source)
    }
