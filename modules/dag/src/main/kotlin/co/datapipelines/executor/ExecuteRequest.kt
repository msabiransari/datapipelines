package co.datapipelines.executor

import co.datapipelines.datasources.IdentityBind
import co.datapipelines.pipeline.Pipeline
import co.datapipelines.typesystem.TypeMappingWarning
import co.datapipelines.typesystem.body.StructuredBody
import com.fasterxml.jackson.databind.JsonNode
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

/**
 * The frozen reference time a run executes against (#9 slice 3, A13) — the schedule's logical
 * occurrence time and its captured IANA timezone, minted by the scheduler at admission and
 * FROZEN on the run row (design revision §5.1). It is the clock keyword bindings (TODAY,
 * YESTERDAY) are resolved against, and nothing else: `$current_date` stays the org-zone date at
 * the ACTUAL start (§7.2 — this carrier does not change the Context), and authoritative
 * occurrence metadata never enters overridable SQL Context, so this travels on the request, not
 * in [RunContext]. A PIPELINE node's child request inherits it verbatim, so a whole composition
 * family resolves its bindings against one logical time.
 *
 * Null everywhere except a scheduled/catch-up/Run-now launch: a direct execution has no logical
 * occurrence time, and every interactive surface leaves it that way.
 */
data class ExecutionReference(
    val at: Instant,
    val timezone: ZoneId,
)

/**
 * The whole-pipeline outcome (enums.md §10, authored by rest-api; see [SseEventType] for the layering note).
 *
 * [OUTCOME_UNKNOWN] (#1035, write-transactions §4) is terminal: the family's shared commit was
 * attempted and its acknowledgement lost, so the customer database may or may not hold the
 * writes. It is neither success nor failure and nothing replays the writes to find out.
 */
@Suppress("KDocUnresolvedReference")
enum class ExecutionStatus {
    RUNNING,
    SUCCESS,
    FAILED,
    ABORTED,
    OUTCOME_UNKNOWN,
}

/**
 * One execution request (dag-executor.md §5.1 step 1).
 *
 * The [pipeline] body is a **snapshot** taken by the caller: deleting or editing the pipeline
 * mid-execution does not affect the run (§12.1). [pipelineId] and [pipelineVersion] identify that
 * snapshot for the events and for `pipeline_executions`; they are not on the `Pipeline` body,
 * which deliberately carries no server-assigned fields.
 *
 * The executor is handed an **already-authenticated** principal — [userId] — and never consults
 * `auth` (module-structure §4.2); authorization happened at the surface that built this request.
 *
 * @param parameters the raw request `parameters` object; binding, defaults and coercion are
 *   `ParameterBinder`'s job (pipeline-contract §7.1), run at execution start.
 * @param resultTtlSeconds the client's `DP-Result-TTL-Seconds`, clamped by [ResultConfig].
 * @param triggeredVia how the surface that built this request was reached — `UI` for the editor's
 *   Run button, `REST` for a programmatic API call, `MCP` for an agent's tool invocation
 *   (enums.md §18). Only the surface can know this, so only the surface may set it; it is carried
 *   here purely so the execution recorder can write `pipeline_executions.triggered_via`
 *   ([ExecutionRecord.triggeredVia], metadata-db §4.6) without a second channel. The executor
 *   itself never branches on it, and it is **not** part of the `execution_started` wire payload
 *   (rest-api §6.4.1 does not carry it).
 *
 *   The default is [ExecutionTrigger.REST] — the catalogued value for a direct programmatic call,
 *   which is what an in-process construction is. It exists so callers predating this field still
 *   compile, not as a value a surface should rely on: `web` and `mcp-server` pass theirs.
 * @param directSink the `direct` delivery target (design §4.2) — set on a CHILD execution
 *   spawned by a PIPELINE node through the internal execution service, and (#10 L2) on a ROOT execution
 *   a dashboard refresh starts as its source: the second caller. When present, the caller
 *   node's result streams here and never reaches the [ResultStore]. Null for every other root execution.
 * @param parentExecutionId the execution whose PIPELINE node spawned this one; null for roots
 *   (metadata-db §4.6, design §5).
 * @param parentNodeId the PIPELINE node id in the parent that spawned this execution.
 * @param rootExecutionId the family's top ancestor. Non-null marks this request as a child: it
 *   takes no concurrency slot (design §4.4 correction) and honours the root's cancellation flag
 *   in addition to its own (design §4.3, D8).
 * @param compositionDepth how many PIPELINE-node hops sit above this execution; the runtime
 *   depth backstop refuses beyond `datapipelines.pipelines.max-composition-depth`.
 */
data class ExecuteRequest(
    val pipelineId: UUID,
    val pipelineVersion: Int,
    val pipeline: Pipeline,
    val userId: UUID,
    /**
     * The workspace the pipeline belongs to — the execution runs IN it (design §5.3, 025
     * A5). Supplied by the surface that resolved the pipeline (its workspace IS the
     * execution's workspace) and carried onto [NodeExecutionContext.workspaceId], where
     * runtime datasource resolution is scoped by it: a datasource the workspace cannot see
     * is `datasource_not_found` at execution time, exactly as it would be at save time —
     * closing the gap where a pipeline saved while a datasource was global kept executing
     * against it after a re-bound. A PIPELINE node's child request carries it verbatim:
     * composition inherits the parent's workspace.
     */
    val workspaceId: UUID,
    val parameters: Map<String, JsonNode> = emptyMap(),
    val idempotencyKey: String? = null,
    val resultTtlSeconds: Long? = null,
    /**
     * The client's `DP-Result-Page-Rows` (ruling R-EP4) — how many rows `data_ready` carries
     * inline. Null means the configured page size, which is every pre-074 caller.
     */
    val resultPageRows: Int? = null,
    val correlationId: UUID? = null,
    val triggeredVia: ExecutionTrigger = ExecutionTrigger.REST,
    val executionId: UUID? = null,
    val directSink: DirectResultSink? = null,
    val parentExecutionId: UUID? = null,
    val parentNodeId: String? = null,
    val rootExecutionId: UUID? = null,
    /**
     * #1289 — true for a child of a shared computation: the root's cancellation ends the root alone, and reaches this
     * run only when nobody waits for the computation any more.
     */
    val sharedComputation: Boolean = false,
    val compositionDepth: Int = 0,
    /**
     * D11 (V30): the KIND of credential behind [userId] when a key started the run — null for a
     * signed-in session. Recorded on the execution row so the own-runs filter can tell a
     * person's run from a published endpoint's run that merely shares the key owner. A child
     * request (a PIPELINE node) inherits its parent's.
     */
    val executedByKeyKind: ExecutedByKeyKind? = null,
    /**
     * #9 R4: the slot pair the caller already holds ([ExecutionSlots.acquire]) — the scheduler takes
     * capacity BEFORE it claims a run's start, and the execution runs under exactly that lease
     * instead of taking a second pair. Null (every other caller): the executor acquires as before.
     * Released when the execution ends, however it ends.
     */
    val slotLease: SlotLease? = null,
    /**
     * The run's frozen logical time ([ExecutionReference], #9 slice 3 / A13) — set only by the
     * scheduler's launch path; null (every interactive surface, every direct call) means the
     * execution has no reference time and keyword bindings are unavailable to it. A PIPELINE
     * node's child request inherits it, so the family resolves bindings on one clock.
     */
    val reference: ExecutionReference? = null,
    /** Stored body/hash/status from the same entry-point snapshot, for an immutable append recipe. */
    val lakeExecutionMetadata: co.datapipelines.pipeline.LakeExecutionMetadata? = null,
    /** Composed inputs also contribute to the parent's recipe; they retain their own execution collector. */
    val inheritedLakeLineage: co.datapipelines.pipeline.LakeExecutionLineage? = null,
    /** Established by the execute entry point from effective authority; never supplied by a caller payload. */
    val lakeAppendGrant: co.datapipelines.pipeline.LakeAppendGrant? = null,
    /**
     * #463: this run promised to read only — a dashboard source (refresh or draft preview) or a
     * published GET endpoint, and every child either composes. Each DQL node's datasource
     * statements then run inside `ReadOnlyConnectionMode.within` (dag-executor §8.2's per-dialect
     * table): refused BY THE DATABASE where the dialect measures `DATABASE`. False for every
     * writable surface (UI/REST, the scheduler, MCP `pipelines_execute`). A PIPELINE node's child
     * request inherits it.
     */
    val readOnly: Boolean = false,
    /** Internal admission check inherited by children and applied to their exact loaded bodies. */
    val pipelineAdmission: ((Pipeline, UUID, Int) -> Unit)? = null,
    /**
     * (write-transactions §3.3) The execution FAMILY's local write transaction — non-null only
     * on a CHILD request, which inherits the root's so every participant in the family (the
     * root's nodes, pinned children, write-back) shares one connection and one settle point.
     * The ROOT request leaves it null; the root executor plans, creates and settles the
     * transaction itself. Inherited by a PIPELINE node's child request like [readOnly].
     */
    val localWriteTransaction: LocalWriteTransaction? = null,
    /**
     * #1038 (pipeline-contract §3.4): the execution's structured request body, decoded by the
     * surface's bounded decoder — [StructuredBody.Absent] when none was supplied. Admitted by
     * `RequestBodyAdmission` before any node runs and read only by the SCRIPT inputs that bind
     * `@request_body`; never a parameter, a Context key or part of `parameters_json`. A PIPELINE
     * node's child request does NOT inherit it: a child receives no body.
     */
    val requestBody: StructuredBody = StructuredBody.Absent,
    /**
     * #1038 (published-mutation requirement §4, §6): true on a child request whose parent is a body
     * execution, so the whole family reports failures in the bounded form. Set only by a PIPELINE
     * node's child request, from [NodeExecutionContext.boundedDiagnostics]; a root request leaves it
     * false and [boundedDiagnostics] derives the policy from its body.
     */
    val inheritedBoundedDiagnostics: Boolean = false,
    /**
     * #1039 (published-mutation requirement §4, §6): true on the ROOT request of a published POST, PUT or DELETE, so a
     * mutation reports its failures in the bounded form even when it carries no body (a bodyless DELETE). Children
     * inherit the policy through [NodeExecutionContext.boundedDiagnostics] like a body execution's.
     */
    val boundedDiagnosticsRequired: Boolean = false,
    /**
     * #1043 (published-mutation-apis §6, §7 "Runtime capture"): true on a published POST, PUT or DELETE and every child it
     * composes. Such a run's ordinary history — the node stats' `context_value`/`context_values`, the lifecycle events
     * and the terminal Context snapshot in `parameters_json` — keeps no value a node computed: status, codes, timing,
     * counts and the declared keys stay, while the values themselves are only ever retained by an administrator's
     * capture ([valueCapture]). The run's own inputs (org config, platform keys, typed parameters) stay in the snapshot.
     * Every other surface leaves it false and keeps its history contract unchanged.
     */
    val privateNodeValues: Boolean = false,
    /**
     * #1043: the capture an administrator's session decided at this execution's admission, or null (every run that was
     * not captured — the default). Root only: a PIPELINE node's child request does not inherit it.
     */
    val valueCapture: NodeValueCapture? = null,
    /** Relay identity actually supplied to this execution's inputs, including a resolved child input under another name. */
    val endUserIdentity: IdentityBind? = null,
    /** The caller's captured template versions and eligibility checks, inherited by every composed execution. */
    val templatePins: ExecutionTemplatePins? = null,
    /** Checks a child version's exact loaded row before it can run. */
    val requirePinnedBodyHash: ((UUID, Int, String) -> Unit)? = null,
    /** Registers a physical worker for an authoring test. */
    val physicalWorker: (() -> AutoCloseable)? = null,
    /**
     * #1287: trusted server-resolved retention outcome for a root execution (separate from caller
     * input [resultTtlSeconds]). Null on child executions and directSink dashboard runs, or when
     * the executor resolves local policy directly from [pipeline].
     */
    val resolvedResultRetention: ResolvedResultRetention? = null,
    /**
     * #1288: the caller, actor, audience, route and operation the surface authorized this run under, bound to its result
     * for every later read. Null on a run started inside the workspace, whose pins are its own pipeline
     * ([ResultAccessPins.workspaceRun]).
     */
    val resultAccess: ResultAccessPins? = null,
    /**
     * #1288: true on every child of a run that computes a reusable result: its scripts get no clock either. The root's own
     * clock is withheld by the executor, so no surface sets this.
     */
    val withoutClock: Boolean = false,
) {
    /**
     * #1038: whether this execution reports a failure as a bounded code and metadata only ([BoundedFailure]):
     * every execution that carries a structured request body, every published mutation (#1039), and every child of
     * either. Engine
     * messages, driver text, author free text and rendered SQL then reach no event, stored error,
     * stats row, replay or log; the legacy form is unchanged for every other execution.
     */
    val boundedDiagnostics: Boolean get() = requestBody.present || inheritedBoundedDiagnostics || boundedDiagnosticsRequired
}

/**
 * What one execution produced (§5.2).
 *
 * [resultRef] is the typed [ResultReference] of the stored caller result, or null for a pipeline with no
 * caller node — never data, never a cursor.
 *
 * [warnings] carries the non-fatal type-mapping warnings drained out of every `StageResult`
 * (staging §8.2) and out of the caller result's schema mapping. They never fail an execution.
 *
 * [resultUnavailable] (#1035) is true only on a SUCCESS whose commit is confirmed but whose caller
 * result could not be delivered: [resultRef] then names a result no reader can fetch, and a surface
 * reports the result unavailable — never an empty result that reads as a zero-caller run.
 */
data class ExecutionResult(
    val executionId: UUID,
    val status: ExecutionStatus,
    val nodeStats: List<NodeStats>,
    val resultRef: ResultReference?,
    val startedAt: Instant,
    val completedAt: Instant,
    val durationMs: Long,
    val warnings: List<TypeMappingWarning> = emptyList(),
    val resultUnavailable: Boolean = false,
)

/**
 * Builds the `result_url` that `data_ready` carries (rest-api §6.4.7).
 *
 * The executor has no idea what host it is reachable on — and must not guess from a request
 * header (the same rule `datapipelines.auth.base-url` exists for). So the URL is injected: `web`
 * supplies an absolute builder from its configured base URL, and the default here is the path
 * alone, which is correct, safe, and obviously relative.
 *
 * (An addition to §5.2's constructor list: the spec's `DataReady.from(...)` sketch does not say
 * where the host comes from. Reported to the orchestrator.)
 */
fun interface ResultUrlFactory {
    /** The `result_url` for [executionId]. */
    fun urlFor(executionId: UUID): String

    companion object {
        /** `/api/v1/executions/{id}/result` — the path rest-api §7.2 defines, without a host. */
        val RELATIVE = ResultUrlFactory { "/api/v1/executions/$it/result" }
    }
}
