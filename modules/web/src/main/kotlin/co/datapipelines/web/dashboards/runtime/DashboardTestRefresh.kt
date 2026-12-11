package co.datapipelines.web.dashboards.runtime

import co.datapipelines.application.dashboards.DashboardTransformer
import co.datapipelines.mcp.McpToolContext
import co.datapipelines.parameters.SetPreflight
import org.springframework.transaction.support.TransactionOperations

/** The context produced by test validation, before the shared runtime admits the refresh. */
internal class DashboardTestRefresh(
    val ctx: McpToolContext,
    val resolved: ResolvedDashboard,
    val request: RefreshRequest,
    val preflight: SetPreflight?,
    val pins: DashboardTestPins.Captured,
    val transformer: DashboardTransformer,
    val endUserArgument: Any?,
    val lifetime: DashboardTestLifetime,
    val transactions: TransactionOperations,
)
