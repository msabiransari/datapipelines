package co.datapipelines.mcp

import io.modelcontextprotocol.common.McpTransportContext
import io.modelcontextprotocol.server.McpStatelessServerHandler
import io.modelcontextprotocol.spec.McpSchema
import reactor.core.publisher.Mono

/** Preserves the SDK parser and handler for ordinary traffic and takes ownership of the dashboard request lifetime. */
internal class DashboardMcpRequestHandler(
    private val delegate: McpStatelessServerHandler,
    private val cancellations: DashboardTestCancellationRegistry,
) : McpStatelessServerHandler {
    override fun handleRequest(
        context: McpTransportContext,
        request: McpSchema.JSONRPCRequest,
    ): Mono<McpSchema.JSONRPCResponse> {
        val name = (request.params() as? Map<*, *>)?.get("name")
        if (request.method() != McpSchema.METHOD_TOOLS_CALL || name !in DASHBOARD_CALLS) {
            return delegate.handleRequest(context, request)
        }
        val entered = System.nanoTime()
        val callContext =
            McpTransportContext { key ->
                when (key) {
                    McpTransportKeys.REQUEST_ID -> request.id()
                    McpTransportKeys.ENTRY_NANOS -> entered
                    else -> context.get(key)
                }
            }
        val connection = context.get(DashboardMcpConnection.ATTRIBUTE) as? DashboardMcpConnection
        if (connection == null) return delegate.handleRequest(callContext, request)
        connection.handOff {
            requireNotNull(
                delegate
                    .handleRequest(callContext, request)
                    .contextWrite { it.put(McpTransportContext.KEY, callContext) }
                    .block(),
            )
        }
        return Mono.empty()
    }

    override fun handleNotification(
        context: McpTransportContext,
        notification: McpSchema.JSONRPCNotification,
    ): Mono<Void> {
        val params = notification.params() as? Map<*, *>
        val requestId = params?.get("requestId")
        val reason = params?.get("reason")
        if (notification.method() != "notifications/cancelled" || !validCancellation(requestId, reason)) {
            return delegate.handleNotification(context, notification)
        }
        return Mono.fromRunnable { cancellations.cancel(context.toolContext(), requestId) }
    }

    private fun validCancellation(
        requestId: Any?,
        reason: Any?,
    ): Boolean = DashboardTestCancellationRegistry.isLegalId(requestId) && (reason == null || reason is String)

    companion object {
        val DASHBOARD_CALLS = setOf("dashboards_end_users_search", "dashboards_test_run")
    }
}
