package co.datapipelines.mcp

import co.datapipelines.auth.AuditEventSink
import co.datapipelines.auth.ScopeMatrix
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.SearchQueryTooLongException
import co.datapipelines.typesystem.CauseChain
import co.datapipelines.typesystem.DatapipelinesException
import io.modelcontextprotocol.spec.McpError
import io.modelcontextprotocol.spec.McpSchema
import org.slf4j.LoggerFactory

/**
 * The single entry point for `tools/call` (mcp-server.md §6).
 *
 * Three things happen here and nowhere else:
 *
 * 1. **The per-tool authorization gate.** Each tool declares ONE catalog permission on its
 *    catalog entry ([McpToolCatalog.Entry.permission], #215) — held to the
 *    [auth.md §7.6 catalog](../../../../../../../docs/auth.md), which is authoritative on any
 *    conflict with §6.2's restated values — and judged on the MCP key's member role, capped at
 *    author (PK4). A tool that declares no permission is **refused**, never executed:
 *    fail-closed is the only safe reading of "no tool runs without its documented minimum".
 * 2. **The §6.3 result envelope**, including the `_meta.correlation_id` echo.
 * 3. **Error mapping** (§9.2): every catalogued domain failure becomes a tool result with
 *    `isError: true`; only protocol faults ([McpError]) travel as JSON-RPC errors (§9.1).
 *
 * Every call is written to the audit log — tool name, caller, target entity, outcome, correlation
 * id (§13 security checklist) — as `mcp.tool.called`. On top of that (052, ruling R4): every call
 * to a tool the catalog declares [mutating][McpToolCatalog.isMutating] writes ONE
 * `mcp.tool.write` event, node runs included — the trace that an author's key altered
 * stored definitions or customer data, which a node run otherwise leaves nowhere (§6.2.20's
 * no-history ratification covered executions, not traces). The write event is emitted HERE, at
 * the single dispatch choke point, after the tool returns on success and failure alike — a tool
 * that forgets is the failure mode, and a choke point cannot forget. A refused call (the §7.6
 * gate) never invoked the tool, so it writes the refusal into `mcp.tool.called` and no write
 * event: nothing happened to trace.
 */
class McpToolDispatcher(
    tools: List<McpTool>,
    private val auditSink: AuditEventSink,
) {
    private val log = LoggerFactory.getLogger(McpToolDispatcher::class.java)
    private val byName: Map<String, McpTool> = tools.associateBy { it.name }

    init {
        require(byName.size == tools.size) { "Duplicate MCP tool names: ${tools.map { it.name }.sorted()}" }
    }

    /** The registered tools' definitions, in `tools/list` order (§6.1). */
    fun definitions(): List<McpSchema.Tool> = byName.values.map { it.definition }

    /** The registered tool names — the surface [McpToolCatalog] must cover exactly. */
    fun toolNames(): Set<String> = byName.keys

    /**
     * Authorizes and runs one tool call.
     *
     * @throws McpError for protocol-level faults only (unknown tool, malformed arguments) — §9.1.
     */
    fun call(
        request: McpSchema.CallToolRequest,
        ctx: McpToolContext,
    ): McpSchema.CallToolResult {
        val tool = byName[request.name()] ?: throw McpArguments.invalidParams("Unknown tool '${request.name()}'.")
        val startedAt = System.nanoTime()
        val refusal = scopeRefusal(tool.name, ctx)
        if (refusal != null) {
            audit(tool.name, request, ctx, outcome = "permission_refused", code = refusal.code, startedAt = startedAt, invoked = false)
            return McpToolResults.error(refusal, ctx.correlationId)
        }
        return runTool(tool, request, ctx, startedAt)
    }

    @Suppress("TooGenericExceptionCaught", "SwallowedException")
    private fun runTool(
        tool: McpTool,
        request: McpSchema.CallToolRequest,
        ctx: McpToolContext,
        startedAt: Long,
    ): McpSchema.CallToolResult =
        try {
            val payload = tool.call(McpArguments(request.arguments() ?: emptyMap(), exactArguments(request)), ctx)
            audit(tool.name, request, ctx, outcome = "success", startedAt = startedAt, invoked = true)
            McpToolResults.success(payload, ctx.correlationId)
        } catch (e: SearchQueryTooLongException) {
            // An over-long `q` is an argument to FIX, not content (#504b) — the same route a
            // non-string `q` already takes (§9.1). One translation here covers every list tool;
            // the message names the limit, the length and the shared code, never the term.
            // SwallowedException: the exception carries nothing beyond the fields this message
            // already quotes (code, limit, length) — there is no cause chain to preserve.
            audit(tool.name, request, ctx, outcome = "invalid_params", code = e.code, startedAt = startedAt, invoked = true)
            throw McpArguments.invalidParams(
                "Argument 'q' is ${e.length} characters after trimming; at most ${e.limit} are searched (${e.code}).",
            )
        } catch (e: DatapipelinesException) {
            // A catalogued domain failure is CONTENT, not a protocol error (§9.2).
            audit(tool.name, request, ctx, outcome = "error", code = e.code, startedAt = startedAt, invoked = true)
            // The cause chain (driver text) goes to the LOG only; the envelope stays static.
            log.info(
                "MCP tool {} failed code={} correlation_id={}{}",
                tool.name,
                e.code,
                ctx.correlationId,
                CauseChain.summarize(e),
            )
            McpToolResults.error(McpErrorPayload.of(e), ctx.correlationId)
        } catch (e: McpError) {
            audit(tool.name, request, ctx, outcome = "invalid_params", startedAt = startedAt, invoked = true)
            throw e
        } catch (e: Exception) {
            throw internalError(tool.name, request, ctx, e, startedAt)
        }

    /** The transport's exact text of the call's authored-fixture arguments ([ExactRequestBodyJsonMapper.EXACT_ARGUMENTS]). */
    private fun exactArguments(request: McpSchema.CallToolRequest): Map<String, String> {
        val entry = request.meta()?.get(ExactRequestBodyJsonMapper.EXACT_ARGUMENTS) as? Map<*, *> ?: return emptyMap()
        return buildMap {
            entry.forEach { (name, text) -> if (name is String && text is String) put(name, text) }
        }
    }

    /**
     * The catch-all an uncatalogued fault lands in — a Redis outage, a metadata-DB connection
     * failure, a driver `RuntimeException`.
     *
     * Without it the SDK maps the throwable to JSON-RPC `-32603` carrying `getMessage()`
     * **verbatim**, which puts strings like `…redis-master.internal:6379` straight into an agent's
     * LLM context: §13 forbids internal network topology in error messages, and that path also
     * wrote no audit row. So the real cause is logged **server-side** with the correlation id, an
     * audit row records `internal_error`, and the agent gets the §9.1 internal-error code with a
     * message that carries nothing but the correlation id to quote.
     *
     * It is the protocol channel rather than an `isError` content result deliberately: §9.2's
     * content shape is the REST §4.2 error object, whose `code` must come from the
     * [pipeline-contract §13](../../../../../../../docs/pipeline-contract.md) catalog — and §13 has
     * no generic server-fault code. Minting one here would put an uncatalogued code on the wire.
     */
    private fun internalError(
        toolName: String,
        request: McpSchema.CallToolRequest,
        ctx: McpToolContext,
        cause: Exception,
        startedAt: Long,
    ): McpError {
        audit(toolName, request, ctx, outcome = "internal_error", startedAt = startedAt, invoked = true)
        log.error("MCP tool {} failed with an uncatalogued fault correlation_id={}", toolName, ctx.correlationId, cause)
        return McpError
            .builder(McpArguments.INTERNAL_ERROR)
            .message("Internal error. Quote correlation id ${ctx.correlationId} to an operator.")
            .build()
    }

    /**
     * The §7.6 gate. Returns the refusal payload when the principal may not call [toolName], or
     * null when it may.
     *
     * The tool's permission is its catalog entry's ([McpToolCatalog.permissionOf]); the judgement
     * is [ScopeMatrix.allowedTool]'s alone — the member's current role in the pinned workspace
     * (capped at author for the MCP key), the unreachable-workspace 404 and the fail-closed "this
     * tool declares no permission" branch are all decided there, so this surface and the REST
     * interceptor cannot answer the same question two ways.
     */
    private fun scopeRefusal(
        toolName: String,
        ctx: McpToolContext,
    ): McpErrorPayload? =
        when (
            val decision =
                ScopeMatrix.allowedTool(ctx.principal, toolName, McpToolCatalog.permissionOf(toolName), ctx.principal.workspace)
        ) {
            is ScopeMatrix.Decision.Allowed -> {
                null
            }

            is ScopeMatrix.Decision.Refused -> {
                McpErrorPayload(
                    code = decision.code,
                    message = decision.message,
                    userMessage = decision.userMessage,
                    details = decision.details + mapOf("tool" to toolName),
                )
            }
        }

    /**
     * The single audit choke point. Every call site flows through here, so no outcome can
     * dodge its row — and the `mcp.tool.write` emission rides the same choke point, which
     * is what makes "a tool that forgets" impossible (052/A).
     *
     * Emission is AFTER the tool returned, on success and failure alike, and a sink
     * failure is logged and swallowed: the customer's call must not change outcome because
     * bookkeeping did. The [AuditEventSink]'s own boundary already swallows DB failures;
     * this catch is the belt for anything else the sink might throw.
     *
     * [invoked] distinguishes "the tool ran and this is its verdict" from the §7.6
     * refusal, which never touched the tool: the write event records exercised write
     * paths, and a refusal exercised none.
     */
    @Suppress("TooGenericExceptionCaught")
    private fun audit(
        toolName: String,
        request: McpSchema.CallToolRequest,
        ctx: McpToolContext,
        outcome: String,
        code: String? = null,
        startedAt: Long,
        invoked: Boolean,
    ) {
        val details =
            buildMap {
                put("tool", toolName)
                put("outcome", outcome)
                put("correlation_id", ctx.correlationId.toString())
                targetOf(request)?.let { put("target", it) }
                if (toolName !in DashboardMcpRequestHandler.DASHBOARD_CALLS) identifierExtras(toolName, request)
                code?.let { put("code", it) }
                put("elapsed_ms", (System.nanoTime() - startedAt) / NANOS_PER_MILLI)
                // D-R8 (112 merge review): a super admin's key acting in a workspace where they
                // hold no explicit membership is marked here exactly as the REST interceptor
                // marks a session — the audit promise covers both surfaces or it is not a promise.
                if (ctx.principal.workspace?.actingViaSuperAdmin == true) put("acting_via", "super_admin")
            }
        try {
            auditSink.log(
                event = AUDIT_EVENT,
                userId = ctx.principal.userId,
                keyId = ctx.principal.keyId,
                details = details,
            )
            if (invoked && McpToolCatalog.isMutating(toolName)) {
                auditSink.log(
                    event = WRITE_EVENT,
                    userId = ctx.principal.userId,
                    keyId = ctx.principal.keyId,
                    details = details,
                )
            }
        } catch (e: Exception) {
            log.warn("MCP audit emission failed tool={} correlation_id={}", toolName, ctx.correlationId, e)
        }
    }

    /**
     * The entity a call targeted, for the audit row. Only identifier-shaped arguments are
     * recorded — never the whole argument map, which can carry a pipeline body or a render
     * context (Observability §redaction: audit rows are not a copy of the request).
     */
    private fun targetOf(request: McpSchema.CallToolRequest): String? {
        val args = request.arguments() ?: return null
        if (request.name() in DashboardMcpRequestHandler.DASHBOARD_CALLS) {
            return (args["id"] as? String)?.let {
                runCatching {
                    java.util.UUID
                        .fromString(it)
                        .toString()
                }.getOrNull()
            }
        }
        return TARGET_KEYS.firstNotNullOfOrNull { key -> (args[key] as? String)?.takeIf { it.isNotBlank() } }
    }

    /**
     * The rest of the ruling's target discipline (052): the version a version-aware tool
     * was pointed at, and the node id for node runs — identifiers, never values. The
     * `parameters` map is deliberately NOT read: parameter values are customer data.
     *
     * 107: an argument named `sql` is recorded as `sql_sha256` + `sql_length`, NEVER verbatim —
     * a probe statement is customer-authored text with the same transcript-hazard profile as a
     * credential, and the hash is what an operator needs to pair an audit row with a reported
     * statement without the log ever holding the text.
     *
     * 139: the table-level identifiers the entry-point checks learn from. A
     * `datasources_get_columns` / `_get_tables` / `_get_table_stats` row carries `table` (and
     * `namespace` when the caller passed one) beside the `target` datasource, so
     * `pipeline.validation.table_not_learned` can ask "did THIS key read THIS table's
     * columns" without a second data model; a `templates_render` row carries `template` so
     * `pipeline.execution.template_unrendered` can compare the draft's `updated_at` against
     * the key's last render. Rows written before 139 carry neither key and simply do not
     * count (a fresh key learns fresh).
     */
    private fun MutableMap<String, Any?>.identifierExtras(
        toolName: String,
        request: McpSchema.CallToolRequest,
    ) {
        val args = request.arguments() ?: return
        (args["node_id"] as? String)?.takeIf { it.isNotBlank() }?.let { put("node_id", it) }
        (args["version"] as? Number)?.toInt()?.let { put("version", it) }
        (args["sql"] as? String)?.let {
            put("sql_sha256", sha256Hex(it))
            put("sql_length", it.length)
        }
        (args["table"] as? String)?.takeIf { it.isNotBlank() }?.let { put("table", it) }
        (args["namespace"] as? List<*>)
            ?.filterIsInstance<String>()
            ?.flatMap { it.split('.') }
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.takeIf { it.isNotEmpty() }
            ?.let { put("namespace", it) }
        if (toolName == "templates_render" || toolName == "templates_evaluate") {
            // Both rows carry `template`: 139's render check (7b A.7) reads either tool's row
            // as "the key rendered/evaluated this template after its last draft write".
            (args["id"] as? String)?.takeIf { it.isNotBlank() }?.let { put("template", it) }
        }
    }

    private companion object {
        const val AUDIT_EVENT = "mcp.tool.called"
        const val WRITE_EVENT = "mcp.tool.write"
        const val NANOS_PER_MILLI = 1_000_000L
        val TARGET_KEYS = listOf("execution_id", "pipeline_id", "id", "name")

        /** Lowercase hex SHA-256 of the UTF-8 text — the audit-safe stand-in for SQL text. */
        fun sha256Hex(text: String): String =
            java.security.MessageDigest
                .getInstance("SHA-256")
                .digest(text.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
    }
}
