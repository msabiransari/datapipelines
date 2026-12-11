package co.datapipelines.web.dashboards

import co.datapipelines.application.lens.PromoterLens
import co.datapipelines.mcp.McpToolContext
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.visualization.DashboardService
import co.datapipelines.web.visualizations.ArtifactFamily
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import java.util.UUID

/** Selects the version admitted by the MCP surface and delegates to the shared lookup. */
internal class DashboardMcpSearch(
    private val dashboards: DashboardService,
    private val lens: PromoterLens,
    private val lookup: DashboardEndUserSearch,
) {
    suspend fun search(
        ctx: McpToolContext,
        id: UUID,
        term: String?,
    ): Any =
        coroutineScope {
            val principal = ctx.principal
            val workspaceId = principal.requireWorkspace().id
            val audit = lookup.tracking(workspaceId, id, principal.userId, principal.keyId)
            var count = 0
            val work =
                async(Dispatchers.IO) {
                    val served =
                        runInterruptible {
                            dashboards.findWorking(workspaceId, lens.viewFor(principal).dashboards, id)
                                ?: throw ArtifactFamily.DASHBOARD.notFound(id.toString())
                        }
                    audit.resolved(served.detail.version)
                    lookup.execute(workspaceId, served, term)
                }
            try {
                val answer =
                    select {
                        work.onAwait { it }
                        ctx.disconnected?.onAwait {
                            work.cancel()
                            throw DatapipelinesException(PipelineErrorCodes.Execution.ABORTED, "The request was cancelled.")
                        }
                    }
                count = answer.count
                answer.body
            } finally {
                val record = audit.claim(count)
                if (record != null) withContext(NonCancellable + Dispatchers.IO) { record() }
            }
        }
}
