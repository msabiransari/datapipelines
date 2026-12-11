package co.datapipelines.mcp

import co.datapipelines.executor.ExecutorJson
import co.datapipelines.parameters.ParameterErrorCodes
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.visualization.DashboardErrorCodes
import io.modelcontextprotocol.spec.McpSchema
import kotlinx.coroutines.runBlocking
import java.util.UUID

/** Dashboard runtime operations supplied by web. The MCP catalog can render without a runtime. */
interface DashboardMcpRuntime {
    suspend fun search(
        ctx: McpToolContext,
        id: UUID,
        term: String?,
    ): Any

    suspend fun testRun(
        ctx: McpToolContext,
        id: UUID,
        endUserId: Any?,
        selections: String?,
        cancellation: DashboardTestCancellationRegistry.Handle,
    ): Any
}

/**
 * `dashboards_end_users_search` finds ordered choices from the visible working dashboard's authorized lookup.
 * Permission: `dashboard.view_as`.
 */
internal class DashboardEndUsersSearchTool(
    private val runtime: () -> DashboardMcpRuntime?,
) : McpTool {
    override val definition: McpSchema.Tool =
        McpTools.tool(
            name = "dashboards_end_users_search",
            description =
                "Search the visible working version's end-user lookup. Returns up to 20 ordered choices and whether more matched.",
            schema =
                """
                {
                  "type": "object",
                  "required": ["id", "search"],
                  "properties": {
                    "id": {"type": "string", "format": "uuid"},
                    "search": {"type": "string", "description": "Search text, 2 to 100 Unicode code points."}
                  },
                  "additionalProperties": false
                }
                """.trimIndent(),
        )

    override fun call(
        args: McpArguments,
        ctx: McpToolContext,
    ): Any =
        runBlocking {
            val service = checkNotNull(runtime()) { "Dashboard MCP runtime is unavailable" }
            service.search(ctx, args.requiredUuid("id"), args.rawMap()["search"] as? String)
        }
}

/**
 * `dashboards_test_run` runs the visible working dashboard and reports validation or execution outcomes.
 * Permission: `dashboard.view_as`.
 */
internal class DashboardTestRunTool(
    private val runtime: () -> DashboardMcpRuntime?,
    private val cancellations: DashboardTestCancellationRegistry,
) : McpTool {
    override val definition: McpSchema.Tool =
        McpTools.tool(
            name = "dashboards_test_run",
            description =
                "Test the visible working version of a dashboard, optionally as an end user. Returns validation failures or " +
                    "the states and counts of the pickers and cards, without their values or rows.",
            schema =
                """
                {
                  "type": "object",
                  "required": ["id"],
                  "properties": {
                    "id": {"type": "string", "format": "uuid"},
                    "end_user_id": {"type": "string", "description": "The end user's opaque id, 1 to 256 visible ASCII characters."},
                    "selections": {"type": ["object", "null"]}
                  },
                  "additionalProperties": false
                }
                """.trimIndent(),
        )

    override fun call(
        args: McpArguments,
        ctx: McpToolContext,
    ): Any =
        cancellations.register(ctx, ctx.requestId).use { handle ->
            runBlocking {
                val service = checkNotNull(runtime()) { "Dashboard MCP runtime is unavailable" }
                val raw = args.rawMap()["selections"]
                val selections =
                    when (raw) {
                        null -> null
                        is Map<*, *> -> args.exactText("selections") ?: ExecutorJson.write(raw)
                        else -> ExecutorJson.write(raw)
                    }
                try {
                    service.testRun(ctx, args.requiredUuid("id"), args.rawMap()["end_user_id"], selections, handle)
                } catch (failure: DatapipelinesException) {
                    throw publicFailure(failure)
                }
            }
        }

    private fun publicFailure(failure: DatapipelinesException): DatapipelinesException =
        when (failure.code) {
            DashboardErrorCodes.REFRESH_SATURATED -> {
                val limits = setOf("retry_after_seconds", "reason", "invocations", "ceiling", "key")
                DatapipelinesException(
                    failure.code,
                    "Dashboard refresh capacity is unavailable.",
                    failure.details.filterKeys { it in limits },
                )
            }

            DashboardErrorCodes.END_USER_REFUSED -> {
                DatapipelinesException(failure.code, "The end user's id is invalid.", mapOf("reason" to failure.details["reason"]))
            }

            DashboardErrorCodes.BODY_INVALID -> {
                DatapipelinesException(
                    failure.code,
                    "The selections are not valid.",
                    failure.details.filterKeys { it in SELECTION_DETAILS },
                )
            }

            ParameterErrorCodes.EVALUATE_UNKNOWN_PARAMETER -> {
                DatapipelinesException(
                    failure.code,
                    "Selections must name dashboard parameters.",
                    failure.details.filterKeys { it == "count" },
                )
            }

            PipelineErrorCodes.Execution.ABORTED -> {
                DatapipelinesException(failure.code, "The dashboard test was cancelled.")
            }

            PipelineErrorCodes.Execution.TIMEOUT -> {
                DatapipelinesException(failure.code, "The dashboard test timed out.")
            }

            DashboardErrorCodes.END_USER_MISSING -> {
                DatapipelinesException(failure.code, "This dashboard requires an end user's id.")
            }

            else -> {
                DatapipelinesException(failure.code, "The dashboard test could not run.")
            }
        }

    private companion object {
        val SELECTION_DETAILS = setOf("path", "reason")
    }
}
