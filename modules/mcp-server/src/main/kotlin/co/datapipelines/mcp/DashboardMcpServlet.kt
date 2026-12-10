package co.datapipelines.mcp

import io.modelcontextprotocol.server.transport.HttpServletStatelessServerTransport
import io.modelcontextprotocol.spec.McpSchema
import io.modelcontextprotocol.spec.McpStatelessServerTransport
import jakarta.servlet.AsyncEvent
import jakarta.servlet.AsyncListener
import jakarta.servlet.ServletConfig
import jakarta.servlet.http.HttpServlet
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import jakarta.servlet.http.HttpServletResponseWrapper
import kotlinx.coroutines.CompletableDeferred
import java.io.PrintWriter
import java.io.Writer

/**
 * Gives the typed dashboard handlers a servlet lifecycle. The SDK retains ownership of request parsing,
 * header refusals and ordinary responses; only an admitted dashboard call hands off its response.
 */
class DashboardMcpServlet(
    private val transport: HttpServletStatelessServerTransport,
) : HttpServlet(),
    McpStatelessServerTransport by transport {
    override fun init(config: ServletConfig) {
        super.init(config)
        transport.init(config)
    }

    override fun service(
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        val connection = DashboardMcpConnection(request, response)
        request.setAttribute(DashboardMcpConnection.ATTRIBUTE, connection)
        transport.service(request, connection.sdkResponse)
    }

    override fun destroy() = transport.destroy()
}

internal class DashboardMcpConnection(
    private val request: HttpServletRequest,
    private val response: HttpServletResponse,
) {
    val disconnected = CompletableDeferred<Long>()
    private var handedOff = false

    // The SDK will complete its synchronous path with an empty result after handoff.
    val sdkResponse: HttpServletResponse =
        object : HttpServletResponseWrapper(response) {
            override fun setStatus(status: Int) {
                if (!handedOff) super.setStatus(status)
            }

            override fun setContentType(type: String?) {
                if (!handedOff) super.setContentType(type)
            }

            override fun setCharacterEncoding(charset: String?) {
                if (!handedOff) super.setCharacterEncoding(charset)
            }

            override fun getWriter(): PrintWriter = if (handedOff) PrintWriter(Writer.nullWriter()) else super.getWriter()
        }

    fun handOff(call: () -> McpSchema.JSONRPCResponse) {
        val async = request.startAsync(request, response)
        async.timeout = 0
        async.addListener(
            object : AsyncListener {
                override fun onError(event: AsyncEvent) {
                    disconnected.complete(System.nanoTime())
                }

                override fun onTimeout(event: AsyncEvent) {
                    disconnected.complete(System.nanoTime())
                }

                override fun onComplete(event: AsyncEvent) {
                    disconnected.complete(System.nanoTime())
                }

                override fun onStartAsync(event: AsyncEvent) = Unit
            },
        )
        handedOff = true
        async.start {
            try {
                val result = call()
                if (!disconnected.isCompleted) {
                    response.status = HttpServletResponse.SC_OK
                    response.contentType = HttpServletStatelessServerTransport.APPLICATION_JSON
                    response.characterEncoding = Charsets.UTF_8.name()
                    response.writer.write(MAPPER.writeValueAsString(result))
                }
            } finally {
                async.complete()
            }
        }
    }

    companion object {
        const val ATTRIBUTE = "co.datapipelines.mcp.dashboard_connection"
        private val MAPPER = McpServerFactory.transportMapper()
    }
}
