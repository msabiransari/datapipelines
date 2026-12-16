package co.datapipelines.mcp

import co.datapipelines.application.ExecutionLaunch
import co.datapipelines.application.ExecutionLauncher
import co.datapipelines.application.LaunchDecision
import co.datapipelines.application.mcp.McpCallAudit
import co.datapipelines.auth.AuditEventSink
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.executor.ExecuteRequest
import co.datapipelines.executor.ExecutedByKeyKind
import co.datapipelines.executor.ExecutionAbortedException
import co.datapipelines.executor.ExecutionRecord
import co.datapipelines.executor.ExecutionRepository
import co.datapipelines.executor.ExecutionResult
import co.datapipelines.executor.ExecutionResults
import co.datapipelines.executor.ExecutionStatus
import co.datapipelines.executor.ExecutionTrigger
import co.datapipelines.executor.ExecutorJson
import co.datapipelines.executor.PipelineExecutor
import co.datapipelines.executor.ResultConfig
import co.datapipelines.executor.ResultUrlFactory
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineService
import co.datapipelines.pipeline.ReadLens
import co.datapipelines.pipeline.RequestBodyAdmission
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.body.StructuredBody
import co.datapipelines.typesystem.body.StructuredBodyDecoder
import co.datapipelines.typesystem.body.StructuredBodyDecoding
import com.fasterxml.jackson.databind.JsonNode
import io.modelcontextprotocol.spec.McpSchema
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import java.util.UUID

/** §6.2.3 — the `parameters` description, kept off the schema line for length. */
private const val PARAMETERS_DESC =
    "Object whose keys match the pipeline's declared parameters. Values must match the declared types (BIGINTEGER " +
        "and BIGDECIMAL as strings, others as JSON native types)."

/** §6.2.3 / #1038 — the `request_body` description. */
private const val REQUEST_BODY_DESC =
    "The pipeline's structured request body (pipeline-contract §3.4): one JSON object or array of objects, delivered " +
        "unchanged to the SCRIPT transformer that binds @request_body. Only for a pipeline that declares request_body; " +
        "never part of parameters. A member repeated anywhere inside it is refused, and every number keeps its exact value."

/**
 * `pipelines_execute` (mcp-server.md §6.2.3). Permission: `pipeline.execute`.
 *
 * ## A single blocking call
 *
 * §6.2.3 is explicit: the tool call returns when the execution reaches a terminal state or when
 * `datapipelines.executor.execution-timeout-seconds` elapses. The servlet thread therefore waits
 * inside [runBlocking] — the executor is a coroutine engine and this is the one place in the MCP
 * surface that bridges into it. MCP progress notifications are deliberately not implemented in v1
 * (§6.2.3); progress is the final `node_stats`, and the execution-status resources (§7) are the
 * v1 stand-in.
 *
 * ## The result shape
 *
 * "The result shape mirrors the REST `data_ready` event exactly" (§6.2.3) — schema, inline first
 * page, `total_rows`, `has_more`, `result_url`, `expires_at` — read back from the **stored**
 * result, never from a live ResultSet. A pipeline with no caller node (pipeline-contract §9)
 * returns metadata and `node_stats` with no `schema`/`rows`: success, not an error.
 *
 * ## Deviations reported to the orchestrator
 *
 * - **Abandoned-call cancellation** (§6.2.3's `disconnect-grace-seconds` path) is an SSE-stream
 *   concept the servlet MCP transport gives no hook for: a blocking `POST /mcp` cannot observe
 *   the client going away. Out-of-band cancellation (`DELETE /api/v1/executions/{id}`) still
 *   works and lands here as an abort; the execution timeout remains the backstop.
 *
 * ## Idempotency (056/D6)
 *
 * Until 056 this tool had **no idempotency support at all** while `POST /pipelines/{id}/execute`
 * did — the one behavioural divergence in the audit's eight-item drift list, and the reason the
 * service-layer work started with the pipeline aggregate. Both surfaces now go through
 * [ExecutionLauncher]: the key is claimed with `SET NX` before anything runs, and a retry
 * carrying the same key returns the ORIGINAL execution instead of running a second one.
 *
 * The key rides the `Idempotency-Key` HTTP header of the `POST /mcp` request — the same header
 * REST uses — so the **tool schema is unchanged** and the wire surface
 * `McpToolSurfaceSpecDriftTest` freezes stays byte-identical. A retry's payload is rebuilt from
 * the stored execution row and its stored result, which is the closest a blocking call can come
 * to REST's "follow the original's event log": same execution id, same status, same result.
 *
 * ## Recording (P7)
 * Executions launched here carry `triggered_via = MCP` and are recorded
 * (`pipeline_executions` + `execution_events` + the 1h Redis log) when the assembling layer has
 * supplied an [McpExecutionRunner] — `web` does, through a per-run emitter with no SSE stream.
 * Without one (module slice tests) the shared executor bean runs the request and records
 * nothing; the tool result is unaffected either way.
 */
class PipelineExecuteTool(
    private val pipelines: PipelineService,
    private val executor: PipelineExecutor,
    private val executions: ExecutionRepository,
    private val results: ExecutionResults,
    private val resultUrls: ResultUrlFactory,
    /**
     * The shared launch decision (056/D6): binds the parameters, then settles the idempotency
     * reservation. Null only outside the assembled application — a module-slice context has no
     * reservation store — where the tool behaves exactly as it did before 056 and every call
     * runs. `web` publishes the bean the assembled application injects.
     */
    private val launcher: ExecutionLauncher? = null,
    /**
     * Only for `ttl_seconds` (§6.2.3 mirrors `data_ready`, rest-api §6.4.7). MCP has no
     * `DP-Result-TTL-Seconds` carrier — that header is a REST execute-call concept — so the
     * effective TTL is always the configured default, resolved through the same clamp the executor
     * used when it wrote the result.
     */
    private val resultConfig: ResultConfig = ResultConfig(),
    /**
     * The recording path (P7). Null outside the assembled application; see [McpExecutionRunner]
     * for what an implementation guarantees.
     */
    private val executionRunner: McpExecutionRunner? = null,
    /**
     * The launch-time audit row (107). `executions_cancel`'s same-credential rule joins key id x
     * correlation id against the audit log, and the dispatcher's `mcp.tool.called` row exists
     * only when a call ENDS — for this blocking tool that is after the execution it started is
     * already terminal, so an in-flight execution could never be cancelled by its own key
     * (measured live, 107). This row is emitted BEFORE the blocking run begins; [McpCallAudit]
     * reads both event names. Null only outside the assembled application.
     */
    private val launchAudit: AuditEventSink? = null,
    /**
     * 139 §B — the render-freshness check: a DRAFT version whose pinned DRAFT template was
     * written after this key's last render of it refuses at the entry point. Null only
     * outside the assembled application.
     */
    private val renderFreshness: TemplateRenderFreshness? = null,
    /**
     * #1038 — the shared bounded decoder the `request_body` argument is re-read with, so its
     * shape, depth, size and duplicate rules are framework execute's and the published codec's.
     */
    private val bodyDecoder: StructuredBodyDecoder = StructuredBodyDecoder(),
    /** #1287 — local result retention policy evaluated before MCP launch. */
    private val resultRetentionPolicy: co.datapipelines.executor.ResultRetentionPolicy =
        co.datapipelines.executor.ResultRetentionPolicy(resultConfig),
    private val executorMetrics: co.datapipelines.executor.ExecutorMetrics? = null,
) : McpTool {
    override val definition: McpSchema.Tool =
        McpTools.tool(
            name = "pipelines_execute",
            description =
                "Execute a pipeline with the given input parameters. Returns execution events (node start/complete/fail) " +
                    "and the final result data. The result's schema describes column types; BIGINTEGER and BIGDECIMAL " +
                    "columns serialize as JSON strings — preserve them as strings when displaying or persisting to avoid " +
                    "precision loss. When the execution FAILS, the error result carries the full failure record " +
                    "(node context, rendered SQL, exception chain with the root cause last in caused_by) — the same " +
                    "object executions_get returns; quote its correlation_id when escalating. The server checks the " +
                    "loop: a DRAFT whose pinned draft template was updated after this key's last templates_render of " +
                    "it is refused pipeline.execution.template_unrendered — render, then run.",
            schema =
                """
                {
                  "type": "object",
                  "required": ["id", "parameters"],
                  "properties": {
                    "id": {"type": "string", "format": "uuid"},
                    "version": {"type": "integer", "description": "Specific version to run. Defaults to the WORKING version: the draft when one exists, else the latest released. Never clamped — an unknown version is refused, not rounded to the latest."},
                    "parameters": {
                      "type": "object",
                      "description": "$PARAMETERS_DESC",
                      "additionalProperties": true
                    },
                    "request_body": {
                      "description": "$REQUEST_BODY_DESC",
                      "anyOf": [{"type": "object"}, {"type": "array", "items": {"type": "object"}}]
                    }
                  }
                }
                """.trimIndent(),
        )

    override fun call(
        args: McpArguments,
        ctx: McpToolContext,
    ): Any {
        val workspace = ctx.principal.requireWorkspace()
        val id = args.requiredUuid("id")
        val record = pipelines.findRecord(workspace.id, ReadLens.Everything, id) ?: throw McpNotFound.pipeline(id)
        // B1: never clamped — `{version: 0}` is refused, not silently run as version 1.
        // D55: the default is the WORKING version (the draft when one exists, else the latest
        // release), resolved by the aggregate — never `current_version` directly.
        val version =
            args.version()
                ?: pipelines.workingVersion(workspace.id, ReadLens.Everything, record)
                ?: throw McpNotFound.pipelineVersion(id, 1)
        // D6: the version resolution is the aggregate's, shared with the REST execute path.
        val executable =
            pipelines.findExecutable(workspace.id, ReadLens.Everything, record, version) ?: throw McpNotFound.pipelineVersion(id, version)
        // 139 §B — render before you run, at the entry point: only a DRAFT version is
        // checked (RELEASED pins cannot change), and only when THIS is the version being
        // run — the working version when no version argument was given, so an agent
        // executing its own draft is exactly the caller the check addresses.
        pipelines.findDraft(workspace.id, ReadLens.Everything, id)?.takeIf { it.version == version }?.let { draft ->
            renderFreshness?.require(workspace.id, ctx.principal.keyId, draft, executable.pipeline.nodes)
        }

        val parameters = parameters(args)
        val requestBody = requestBody(args)
        val request =
            ExecuteRequest(
                pipelineId = id,
                pipelineVersion = version,
                pipeline = executable.pipeline,
                lakeExecutionMetadata =
                    co.datapipelines.pipeline.LakeExecutionMetadata
                        .from(executable),
                lakeAppendGrant =
                    co.datapipelines.application.LakeAppendAuthorization.grant(
                        ctx.principal,
                        executable.writesManagedLake,
                        java.time.Instant.now(),
                    ),
                userId = ctx.principal.userId,
                // The key's pinned workspace — the record was resolved in it two lines up
                // (025 A5): the execution runs where the pipeline lives.
                workspaceId = workspace.id,
                parameters = parameters,
                idempotencyKey = ctx.idempotencyKey,
                correlationId = ctx.correlationId,
                triggeredVia = ExecutionTrigger.MCP,
                // D11: an MCP run is the key owner's own — `/mcp` authenticates with a user key only.
                executedByKeyKind = ExecutedByKeyKind.USER,
                requestBody = requestBody,
            )
        return when (val decision = decide(request, parameters, ctx)) {
            is LaunchDecision.Attach -> {
                attachedPayload(request, workspace, decision.executionId, ctx)
            }

            is LaunchDecision.Start -> {
                val retention = releasingOnRefusal(ctx, decision.executionId) { resolveRetention(workspace.id, record.name, executable) }
                val started = request.copy(executionId = decision.executionId, resolvedResultRetention = retention)
                auditLaunch(ctx, id, decision.executionId)
                payload(started, launch(started, workspace, ctx), ctx)
            }
        }
    }

    /**
     * The shared decision, or an unconditional [LaunchDecision.Start] where no launcher is wired
     * (a module-slice context — see the constructor).
     */
    private fun decide(
        request: ExecuteRequest,
        parameters: Map<String, JsonNode>,
        ctx: McpToolContext,
    ): LaunchDecision =
        launcher?.decide(
            ExecutionLaunch(
                pipelineId = request.pipelineId,
                pipelineVersion = request.pipelineVersion,
                pipeline = request.pipeline,
                userId = request.userId,
                parameters = parameters,
                parametersJson = ExecutorJson.write(parameters),
                idempotencyKey = ctx.idempotencyKey,
                requestBody = request.requestBody,
            ),
        ) ?: LaunchDecision.Start(null)

    /**
     * Runs [step] for a fresh start; when it throws, the key reserved for an execution that never started is
     * released before the refusal leaves, so the same key can be retried (#1287).
     */
    private inline fun <T> releasingOnRefusal(
        ctx: McpToolContext,
        executionId: UUID?,
        step: () -> T,
    ): T =
        try {
            step()
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Throwable,
        ) {
            launcher?.releaseNeverStarted(ctx.principal.userId, ctx.idempotencyKey, executionId)
            throw e
        }

    /**
     * Executes a started request. The recording runner releases the key of a run that emitted nothing itself;
     * without one nothing is ever recorded, so a failed run's key could only attach to a missing execution.
     */
    private fun launch(
        request: ExecuteRequest,
        workspace: WorkspaceContext,
        ctx: McpToolContext,
    ): ExecutionResult =
        if (executionRunner != null) {
            execute(request, workspace)
        } else {
            releasingOnRefusal(ctx, request.executionId) { execute(request, workspace) }
        }

    /**
     * A retry that resolved to an existing reservation (§3.5): the ORIGINAL execution's payload,
     * rebuilt from its stored row and stored result rather than by running anything.
     *
     * `node_stats` comes out of `pipeline_executions.node_stats_json`, which the emitter wrote on
     * the terminal event, so the shape matches a fresh call's. An original that is still RUNNING
     * reports its live status with no result block — the honest answer for a blocking call that
     * must not start a second execution, and the execution-status resources (§7) are how an agent
     * follows it from there.
     */
    private fun attachedPayload(
        request: ExecuteRequest,
        workspace: WorkspaceContext,
        executionId: UUID,
        ctx: McpToolContext,
    ): Map<String, Any?> {
        val record =
            executions.findById(workspace.id, executionId)
                ?: throw DatapipelinesException(
                    code = PipelineErrorCodes.Result.EXECUTION_NOT_FOUND,
                    message = "The execution this idempotency key reserved ($executionId) is no longer recorded.",
                    details = mapOf("execution_id" to executionId.toString()),
                )
        // #1288: the original run's own access pins, before anything of it is told — a replay is a read like any other.
        results.requireAuthorized(executionId, ctx.resultReader())
        return buildMap {
            put("execution_id", record.executionId.toString())
            put("pipeline_id", request.pipelineId.toString())
            put("pipeline_version", record.pipelineVersion)
            put("status", record.status.name)
            put("started_at", record.startedAt)
            put("completed_at", record.completedAt)
            put("duration_ms", record.durationMs)
            put("node_stats", record.nodeStatsJson?.let(McpTools::readTree) ?: emptyList<Any?>())
            put("warnings", emptyList<Any?>())
            putAll(storedResult(record, ctx))
        }
    }

    /**
     * The `data_ready`-shaped half of an attached payload, read back from the stored result. #1035: a
     * confirmed SUCCESS whose result was never delivered says so (`result_unavailable: true`) instead
     * of attaching nothing, which would read as a zero-caller run.
     */
    private fun storedResult(
        record: ExecutionRecord,
        ctx: McpToolContext,
    ): Map<String, Any?> {
        if (record.status == ExecutionStatus.SUCCESS && record.resultUnavailable) return RESULT_UNAVAILABLE_BLOCK
        if (record.resultRowCount == null) return emptyMap()
        val view = results.describe(record.executionId, ctx.resultReader()) ?: return emptyMap()
        return mapOf(
            "schema" to view.schema,
            "rows" to view.firstPage,
            "row_count" to view.firstPage.size,
            "total_rows" to view.totalRows,
            "has_more" to view.hasMore,
            "result_url" to resultUrls.urlFor(record.executionId),
            "expires_at" to view.expiresAt,
            "ttl_seconds" to (view.ttlSeconds ?: resultConfig.effectiveTtlSeconds(null)),
        )
    }

    private fun resolveRetention(
        workspaceId: UUID,
        pipelineName: String,
        executable: PipelineService.ExecutablePipeline,
    ): co.datapipelines.executor.ResolvedResultRetention =
        try {
            resultRetentionPolicy.resolveForExecution(
                workspaceId = workspaceId,
                pipelineName = pipelineName,
                bodyHash = executable.bodyHash,
                resultSettings = executable.pipeline.settings.result,
                callerRequestedTtlSeconds = null,
            )
        } catch (e: DatapipelinesException) {
            if (e.code == PipelineErrorCodes.Result.POLICY_UNAVAILABLE) {
                executorMetrics?.resultPolicyRefused(
                    e.details["reason"]?.toString() ?: co.datapipelines.executor.ResultPolicyReasons.DATA_CLASS,
                )
            }
            throw e
        }

    /**
     * The `mcp.execution.launched` row — see [launchAudit]. A failure here must not stop the
     * launch: the dispatcher's end-of-call row remains, and the worst case is the cancel verb
     * refusing a key it should have accepted.
     */
    @Suppress("TooGenericExceptionCaught") // audit emission must never stop a launch
    private fun auditLaunch(
        ctx: McpToolContext,
        pipelineId: UUID,
        executionId: UUID?,
    ) {
        if (launchAudit == null) return
        try {
            launchAudit.log(
                event = McpCallAudit.LAUNCH_EVENT,
                userId = ctx.principal.userId,
                keyId = ctx.principal.keyId,
                details =
                    buildMap {
                        put("correlation_id", ctx.correlationId.toString())
                        put("pipeline_id", pipelineId.toString())
                        executionId?.let { put("execution_id", it.toString()) }
                    },
            )
        } catch (e: Exception) {
            log.warn("MCP launch audit emission failed correlation_id={}", ctx.correlationId, e)
        }
    }

    /** Runs the execution, translating the one cancellation path that is not a [DatapipelinesException]. */
    private fun execute(
        request: ExecuteRequest,
        workspace: WorkspaceContext,
    ): ExecutionResult =
        try {
            runBlocking { executionRunner?.run(request, workspace) ?: executor.execute(request) }
        } catch (e: ExecutionAbortedException) {
            // §8.1: abortion extends CancellationException and maps to no executor error code, so
            // the dispatcher's DatapipelinesException path cannot see it. The agent still has to
            // learn the run ended ABORTED and why, and §13.4 catalogues exactly that code.
            throw DatapipelinesException(
                code = PipelineErrorCodes.Execution.ABORTED,
                message = "Execution aborted: ${e.reason.wire}",
                details = mapOf("reason" to e.reason.wire, "pipeline_id" to request.pipelineId.toString()),
                cause = e,
            )
        }

    /** Each declared parameter value as a `JsonNode`, which is what [ExecuteRequest] binds from. */
    private fun parameters(args: McpArguments): Map<String, JsonNode> =
        args.requiredObject("parameters").mapValues { (_, value) -> ExecutorJson.mapper.valueToTree(value) }

    /**
     * The optional `request_body` argument (#1038), re-serialized and decoded by [bodyDecoder] as a
     * fixture ([StructuredBodyDecoder.decodeFixture]): the byte budget is counted over the decoded
     * value's canonical form, exactly as framework execute counts the fixture embedded in its
     * request and the authored runner counts a body fixture — never over this re-serialization's
     * spelling, which can differ from the canonical one (`1.000…0` against `1`). A member that is
     * present is decoded even when it is JSON `null` — `null` is an invalid root, never absence,
     * exactly as on framework execute.
     *
     * The JSON-RPC transport has already parsed the arguments, but [ExactRequestBodyJsonMapper]
     * refused a repeated member and rebuilt the value with exact fractions first, so what arrives
     * here is the client's value. It is written back with a mapper that keeps a `BigDecimal` in
     * its short form: [ExecutorJson]'s plain form would expand `1e999999999` into a gigabyte string
     * before the decoder could refuse it as out of range.
     */
    private fun requestBody(args: McpArguments): StructuredBody {
        val raw = args.rawMap()
        if (!raw.containsKey(REQUEST_BODY_ARG)) return StructuredBody.Absent
        return when (val decoded = bodyDecoder.decodeFixture(bodyWriter.writeValueAsString(raw[REQUEST_BODY_ARG]))) {
            is StructuredBodyDecoding.Decoded -> decoded.body
            is StructuredBodyDecoding.Refused -> throw RequestBodyAdmission.decodeRefused(decoded.refusal)
        }
    }

    private fun payload(
        request: ExecuteRequest,
        result: ExecutionResult,
        ctx: McpToolContext,
    ): Map<String, Any?> =
        buildMap {
            put("execution_id", result.executionId.toString())
            put("pipeline_id", request.pipelineId.toString())
            put("pipeline_version", request.pipelineVersion)
            put("status", result.status.name)
            put("started_at", result.startedAt)
            put("completed_at", result.completedAt)
            put("duration_ms", result.durationMs)
            put("node_stats", result.nodeStats)
            put("warnings", result.warnings)
            putAll(callerResult(result, ctx))
        }

    /**
     * The `data_ready`-shaped half of the payload, or nothing at all for a pipeline with no caller
     * node (§6.2.3). A stored result that has vanished between the executor resolving it and this
     * read is reported as `result.expired` rather than silently dropped — an empty `rows` on a
     * pipeline that returns data is the failure mode D9 exists to prevent.
     *
     * #1035: a confirmed commit whose caller result could not be delivered is SUCCESS with
     * `result_unavailable: true` — the writes are durable, so this is neither an error (an agent must
     * not re-run it) nor an empty result.
     */
    private fun callerResult(
        result: ExecutionResult,
        ctx: McpToolContext,
    ): Map<String, Any?> {
        if (result.resultUnavailable) return RESULT_UNAVAILABLE_BLOCK
        if (result.resultRef == null) return emptyMap()
        val view =
            results.describe(result.executionId, ctx.resultReader())
                ?: throw DatapipelinesException(
                    code = PipelineErrorCodes.Result.EXPIRED,
                    message = "The result of execution ${result.executionId} is no longer available.",
                    details = mapOf("execution_id" to result.executionId.toString()),
                )
        return mapOf(
            "schema" to view.schema,
            "rows" to view.firstPage,
            "row_count" to view.firstPage.size,
            "total_rows" to view.totalRows,
            "has_more" to view.hasMore,
            "result_url" to resultUrls.urlFor(result.executionId),
            "expires_at" to view.expiresAt,
            "ttl_seconds" to (view.ttlSeconds ?: resultConfig.effectiveTtlSeconds(null)),
        )
    }

    private companion object {
        val log: org.slf4j.Logger = LoggerFactory.getLogger(PipelineExecuteTool::class.java)

        /** #1035: the result half of a confirmed SUCCESS whose caller result was never delivered. */
        val RESULT_UNAVAILABLE_BLOCK: Map<String, Any?> = mapOf("result_unavailable" to true)

        /** The structured request-body argument (#1038). */
        const val REQUEST_BODY_ARG = "request_body"

        /** Writes the argument back as JSON text: `BigDecimal` in its short form, never the plain expansion. */
        val bodyWriter: com.fasterxml.jackson.databind.ObjectMapper =
            com.fasterxml.jackson.databind
                .ObjectMapper()
    }
}
