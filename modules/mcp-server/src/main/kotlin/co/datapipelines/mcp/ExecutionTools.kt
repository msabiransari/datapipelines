package co.datapipelines.mcp

import co.datapipelines.application.mcp.McpCallAudit
import co.datapipelines.auth.Permission
import co.datapipelines.executor.AbortReason
import co.datapipelines.executor.ExecutionCancellationService
import co.datapipelines.executor.ExecutionRecord
import co.datapipelines.executor.ExecutionRepository
import co.datapipelines.executor.ExecutionResults
import co.datapipelines.executor.ExecutionStatus
import co.datapipelines.executor.ExecutionTrigger
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import io.modelcontextprotocol.spec.McpError
import io.modelcontextprotocol.spec.McpSchema
import java.util.UUID

/**
 * Execution **ownership** (mcp-server.md §13 security checklist; D11): a key reads its issuer's
 * OWN runs, and another user's only when the issuer holds `execution.read_all` (#215 — the
 * workspace admin's and the super admin's) — or when the run is a SCHEDULE's (#9 R3, #250):
 * a scheduled run is nobody's own, it ran as the system identity, so every member whose role
 * reaches `execution.read` sees it, on the list and on the single reads. The key's OWN role
 * decides (keys v2): the matrix already refused the promoter this row before any record is
 * consulted. Visibility lifts, never ownership — cancelling one still needs `cancel_all`.
 *
 * A non-owned execution is reported as *not found* rather than *forbidden*: telling a caller that
 * an execution it may not read exists is an information disclosure, and §13.10 catalogues no
 * "not yours" code. The distinction is invisible to a legitimate caller and mirrors the
 * `result.execution_not_found` row of §6.2.15's error table.
 */
internal fun ExecutionRecord.visibleTo(
    ctx: McpToolContext,
    readPermission: Permission,
): Boolean =
    isOwnRunOf(ctx.principal.userId) ||
        ctx.principal.holds(Permission.EXECUTION_READ_ALL) ||
        (triggeredVia == ExecutionTrigger.SCHEDULE && ctx.principal.holds(readPermission))

/**
 * The catalogue row [tool] is admitted by (#293): what [visibleTo]'s scheduled branch asks of a
 * tool, read from [McpToolCatalog] rather than restated, so the code and the catalogue cannot
 * drift apart. A tool with no row is a wiring defect and fails loudly at construction.
 */
internal fun catalogueRowOf(tool: McpSchema.Tool): Permission =
    checkNotNull(McpToolCatalog.permissionOf(tool.name())) { "tool '${tool.name()}' has no McpToolCatalog row" }

/** [visibleTo]'s twin for the cancel verb: own runs, or any with `execution.cancel_all` (#215). */
internal fun ExecutionRecord.cancellableBy(ctx: McpToolContext): Boolean =
    isOwnRunOf(ctx.principal.userId) || ctx.principal.holds(Permission.EXECUTION_CANCEL_ALL)

/** The §6.2.14 execution projection — metadata only, never rows. */
internal fun ExecutionRecord.toMcpMetadata(): Map<String, Any?> =
    buildMap {
        put("execution_id", executionId.toString())
        put("pipeline_id", pipelineId.toString())
        put("pipeline_version", pipelineVersion)
        put("status", status.name)
        // D11 (2026-09-20): `executed_by` replaced `triggered_by` on the wire; the key kind says
        // whether a key ran it and which kind (null = a signed-in session).
        put("executed_by", executedBy.toString())
        put("executed_by_key_kind", executedByKeyKind?.wire)
        put("triggered_via", triggeredVia.name)
        put("correlation_id", correlationId?.toString())
        put("started_at", startedAt)
        put("completed_at", completedAt)
        put("duration_ms", durationMs)
        put("failed_node_id", failedNodeId)
        // 072: both of these now carry the calculator story, with no projection change here.
        // `parameters` is the FULLY RESOLVED Context after the run — org keys, platform keys,
        // parameters and every calculator output (§0.5) — and each CALCULATOR node's entry in
        // `node_stats` carries `context_key` / `context_value`, which is where an agent looks
        // when a computed value is not what it expected.
        put("parameters", McpTools.readTree(parametersJson))
        put("node_stats", nodeStatsJson?.let { McpTools.readTree(it) })
        put("error", errorJson?.let { McpTools.readTree(it) })
        put("result_row_count", resultRowCount)
        put("result_size_bytes", resultSizeBytes)
        // #1035: SUCCESS whose commit is confirmed but whose caller result was never delivered.
        put("result_unavailable", resultUnavailable)
    }

/**
 * `executions_list` (mcp-server.md §6.2.13). Permission: `execution.read` (D11).
 *
 * Own runs plus every SCHEDULED run of the workspace (#9 R3, #250), and every run of the
 * workspace when the key's role administers it (`findAll`): the same rule the REST listing
 * and the executions screen apply, read from one predicate (`findVisible` — the
 * `(OWN_RUN_PREDICATE OR SCHEDULED_RUN_PREDICATE)` read). The visibility is decided in SQL,
 * so the page is cut after it and `limit` stays honest; the in-memory `visibleTo` filter is
 * defence in depth, a no-op over what `findVisible` already returned. An endpoint-key run is
 * nobody's own and lists for admins only. The promoter is refused the tool by the matrix
 * before it runs.
 */
class ExecutionsListTool(
    private val executions: ExecutionRepository,
    private val results: ExecutionResults? = null,
) : McpTool {
    override val definition: McpSchema.Tool =
        McpTools.tool(
            name = "executions_list",
            description =
                "List recent pipeline executions of the key's pinned workspace, optionally filtered by pipeline or status. " +
                    "The key acts as its own role: you see the runs you fired, and every run a schedule fired (a scheduled " +
                    "run is nobody's own — it ran as the system identity), plus every run of the workspace when the key's " +
                    "role holds execution.read_all (a workspace-admin-role key). Other members' own interactive runs are not listed.",
            schema =
                """
                {
                  "type": "object",
                  "properties": {
                    "pipeline_id": {"type": "string", "format": "uuid"},
                    "status": {"type": "string", "enum": ["RUNNING", "SUCCESS", "FAILED", "ABORTED", "OUTCOME_UNKNOWN"]},
                    "limit": {"type": "integer", "default": 50, "maximum": 200}
                  }
                }
                """.trimIndent(),
        )

    /** This tool's catalogue row — the permission [visibleTo]'s scheduled branch asks (#293). */
    private val readRow = catalogueRowOf(definition)

    override fun call(
        args: McpArguments,
        ctx: McpToolContext,
    ): Any {
        val workspaceId = ctx.principal.requireWorkspace().id
        val limit = args.int("limit", default = DEFAULT_LIMIT, min = 1, max = MAX_LIMIT)
        val status = args.enumString("status", ExecutionStatus.entries.map { it.name }.toSet())
        val pipelineId = args.uuid("pipeline_id")

        // D11 + #9 R3: own-or-scheduled-or-admin decided in SQL, like the REST listing — an
        // admin's key sees the workspace's runs (endpoint-key runs included), everyone else
        // their own plus every scheduled run.
        val wanted = status?.let { ExecutionStatus.valueOf(it) }
        val fetch: (Int, Int) -> List<ExecutionRecord> = { lim, off ->
            if (ctx.principal.holds(Permission.EXECUTION_READ_ALL)) {
                executions.findAll(workspaceId, pipelineId, wanted, limit = lim, offset = off)
            } else {
                executions.findVisible(workspaceId, ctx.principal.userId, pipelineId, wanted, limit = lim, offset = off)
            }
        }
        val candidates = results?.authorizedPage(ctx.resultReader(), 0, limit, fetch) ?: fetch(limit, 0)
        return candidates
            .filter { it.visibleTo(ctx, readRow) }
            .map { it.toMcpMetadata() }
    }

    private companion object {
        const val DEFAULT_LIMIT = 50
        const val MAX_LIMIT = 200
    }
}

/**
 * `executions_get` (mcp-server.md §6.2.14). Permission: `execution.read`, own runs unless
 * `execution.read_all` (D11).
 */
class ExecutionsGetTool(
    private val executions: ExecutionRepository,
    private val results: ExecutionResults? = null,
) : McpTool {
    override val definition: McpSchema.Tool =
        McpTools.tool(
            name = "executions_get",
            description =
                "Get metadata for a specific execution: status, timing, node_stats, parameters used. On a FAILED " +
                    "execution, error carries the full failure record: code, message, correlation_id, node context " +
                    "(datasource, dialect, pinned template), the rendered SQL (:name form, no bound values) and the " +
                    "exception chain with stack frames — read error.code first, then error.exception.caused_by (root " +
                    "cause LAST), then error.sql; quote error.correlation_id when escalating. To get the result " +
                    "rows, use executions_get_result. Visible for YOUR OWN runs (this key's own), every run a schedule " +
                    "fired, or any run of the workspace when the key's role holds execution.read_all; another member's " +
                    "own interactive execution is not found.",
            schema =
                """
                {
                  "type": "object",
                  "required": ["execution_id"],
                  "properties": {
                    "execution_id": {"type": "string", "format": "uuid"}
                  }
                }
                """.trimIndent(),
        )

    /** This tool's catalogue row — the permission [visibleTo]'s scheduled branch asks (#293). */
    private val readRow = catalogueRowOf(definition)

    override fun call(
        args: McpArguments,
        ctx: McpToolContext,
    ): Any {
        val workspaceId = ctx.principal.requireWorkspace().id
        val id = args.requiredUuid("execution_id")
        val record = executions.findById(workspaceId, id)?.takeIf { it.visibleTo(ctx, readRow) } ?: throw McpNotFound.execution(id)
        requireAuthorized(id, ctx)
        return record.toMcpMetadata()
    }

    private fun requireAuthorized(
        id: UUID,
        ctx: McpToolContext,
    ) {
        try {
            results?.requireAuthorized(id, ctx.resultReader())
        } catch (e: DatapipelinesException) {
            if (e.code == PipelineErrorCodes.Result.EXECUTION_NOT_FOUND) throw McpNotFound.execution(id)
            throw e
        }
    }
}

/**
 * `executions_cancel` (107). Permission: `execution.cancel`. Mutating.
 *
 * The MCP twin of `DELETE /api/v1/executions/{id}` (rest-api §10.4) with one rule REST does not
 * have: **the same-credential rule**. A key cancels only an execution its OWN MCP calls started
 * — `triggered_via = MCP`, `executed_by` = the key's owner, and an `mcp.tool.called` audit row
 * pairing THIS key id with the execution's correlation id ([McpCallAudit]; the audit row is the
 * join because `pipeline_executions` carries the owner USER id, never the key id). An execution
 * started over REST, the UI, a PIPELINE node or a published endpoint — or by a DIFFERENT key of
 * the same user — is refused with a static message naming why; an execution the caller may not
 * see is the same not-found every read path answers.
 *
 * The cancellation itself is [ExecutionCancellationService]'s, untouched: 086's Redis-flag-first,
 * local-registry-second semantics (the flag reaches the executing instance within about one poll
 * interval; the common same-instance case cancels immediately) come from the service, and this
 * tool deliberately does not reimplement them.
 */
class ExecutionsCancelTool(
    private val executions: ExecutionRepository,
    private val cancellation: ExecutionCancellationService,
    private val mcpCalls: McpCallAudit,
) : McpTool {
    override val definition: McpSchema.Tool =
        McpTools.tool(
            name = "executions_cancel",
            description =
                "Request cancellation of a RUNNING execution. This key can cancel ONLY an execution its own MCP " +
                    "calls started: the execution must have been triggered via MCP by this key's user, and an " +
                    "audit row must pair this key with the execution's correlation id — an execution started over " +
                    "REST, the UI, a pipeline node, a published endpoint, or another key of the same user is " +
                    "refused, and the refusal names which rule fired. A non-RUNNING execution is refused with its " +
                    "current status. Cancellation is requested, not awaited: the flag reaches the executing " +
                    "instance within about one poll interval (immediately when same-instance); poll " +
                    "executions_get for the terminal ABORTED status. Mutating.",
            schema =
                """
                {
                  "type": "object",
                  "required": ["execution_id"],
                  "additionalProperties": false,
                  "properties": {
                    "execution_id": {"type": "string", "format": "uuid"}
                  }
                }
                """.trimIndent(),
        )

    override fun call(
        args: McpArguments,
        ctx: McpToolContext,
    ): Any {
        val workspaceId = ctx.principal.requireWorkspace().id
        val id = args.requiredUuid("execution_id")
        // Ownership was checked before anything else, exactly as the REST verb's guard order:
        // a non-owned execution is not-found, never a disclosure (§10.2/§10.4).
        val record = executions.findById(workspaceId, id)?.takeIf { it.cancellableBy(ctx) } ?: throw McpNotFound.execution(id)
        if (record.status != ExecutionStatus.RUNNING) {
            throw DatapipelinesException(
                code = PipelineErrorCodes.Execution.NOT_RUNNING,
                message = "Execution '$id' is already ${record.status.name}.",
                details = mapOf("execution_id" to id.toString(), "status" to record.status.name),
            )
        }
        if (record.triggeredVia != ExecutionTrigger.MCP) {
            throw sameCredentialRefusal(
                id,
                "started_outside_mcp",
                "Execution '$id' was started outside MCP; a key cancels only executions its own MCP calls started.",
                ctx,
            )
        }
        val keyId = ctx.principal.keyId
        val correlationId = record.correlationId
        val auditProvesThisKey =
            keyId != null && correlationId != null &&
                mcpCalls.calledByKey(keyId, correlationId)
        if (record.executedBy != ctx.principal.userId || !auditProvesThisKey) {
            throw sameCredentialRefusal(
                id,
                "different_credential",
                "Execution '$id' was started by a different credential; a key cancels only executions its own MCP calls started.",
                ctx,
            )
        }
        cancellation.cancel(id, AbortReason.CANCELLED)
        return mapOf("execution_id" to id.toString(), "status" to "cancellation_requested")
    }

    /**
     * The same-credential refusals: ownership, not permission — carried by `auth.role_required`,
     * the ONE authorization refusal (#215, owner ruling 2026-09-24), with `details.reason` naming
     * which rule fired and `required`/`held` what the role was judged as. The messages are static
     * and leak nothing beyond what the caller's own visibility already established.
     */
    private fun sameCredentialRefusal(
        id: UUID,
        reason: String,
        message: String,
        ctx: McpToolContext,
    ): DatapipelinesException =
        DatapipelinesException(
            code = PipelineErrorCodes.Auth.ROLE_REQUIRED,
            message = message,
            details =
                mapOf(
                    "execution_id" to id.toString(),
                    "reason" to reason,
                    "required" to Permission.EXECUTION_CANCEL.wire,
                    "held" to ctx.principal.heldRole,
                ),
        )
}
