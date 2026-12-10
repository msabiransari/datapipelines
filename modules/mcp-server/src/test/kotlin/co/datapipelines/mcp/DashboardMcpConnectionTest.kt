package co.datapipelines.mcp

import co.datapipelines.auth.ApiKeyKind
import co.datapipelines.auth.KeyRole
import co.datapipelines.executor.ExecutorJson
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.modelcontextprotocol.common.McpTransportContext
import io.modelcontextprotocol.server.McpStatelessServerHandler
import io.modelcontextprotocol.spec.McpSchema
import jakarta.servlet.AsyncContext
import jakarta.servlet.AsyncEvent
import jakarta.servlet.AsyncListener
import jakarta.servlet.http.HttpServlet
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.apache.catalina.startup.Tomcat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import reactor.core.publisher.Mono
import java.io.IOException
import java.io.PrintWriter
import java.io.StringWriter
import java.net.Socket
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class DashboardMcpConnectionTest {
    @Test
    fun `Tomcat delivers observed socket loss to the dashboard connection`(
        @TempDir directory: Path,
    ) {
        val probe = SocketLossProbe()
        val server =
            Tomcat().apply {
                setBaseDir(directory.toString())
                setPort(0)
                connector.setProperty("address", "127.0.0.1")
                val context = addContext("", directory.toString())
                Tomcat.addServlet(context, "dashboard", probe).apply {
                    isAsyncSupported = true
                    addMapping("/mcp")
                }
            }
        try {
            server.start()
            val before = System.nanoTime()
            Socket("127.0.0.1", server.connector.localPort).use { socket ->
                socket.setSoLinger(true, 0)
                socket
                    .getOutputStream()
                    .write("GET /mcp HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray(Charsets.US_ASCII))
                probe.entered.await(WAIT_SECONDS, TimeUnit.SECONDS) shouldBe true
            }
            probe.clientClosed.countDown()
            probe.writeFailed.await(WAIT_SECONDS, TimeUnit.SECONDS) shouldBe true
            (probe.disconnected.get(WAIT_SECONDS, TimeUnit.SECONDS) - before >= 0) shouldBe true
        } finally {
            probe.clientClosed.countDown()
            server.stop()
            server.destroy()
        }
    }

    @Test
    fun `an error from the servlet lifecycle signals loss and skips the response`() {
        val call = ServletCall()
        call.connection.handOff { McpSchema.JSONRPCResponse.result("test", emptyMap<String, Any>()) }
        val failure = AsyncEvent(call.async, IOException("fixture connection closed"))
        call.listener.captured.onError(failure)
        call.connection.disconnected.isCompleted shouldBe true
        call.listener.captured.onComplete(AsyncEvent(call.async))
        call.worker.captured.run()
        verify(exactly = 0) { call.response.writer }
        verify(exactly = 1) { call.async.complete() }
    }

    @Test
    fun `dashboard calls hand off only the typed request and keep the authenticated context`() {
        val call = ServletCall()
        val sdk = mockk<McpStatelessServerHandler>()
        val handler = DashboardMcpRequestHandler(sdk, DashboardTestCancellationRegistry())
        val context = transportContext(call)
        val request = McpSchema.JSONRPCRequest("2.0", "tools/call", 42, mapOf("name" to "dashboards_test_run"))
        every { sdk.handleRequest(any(), request) } answers {
            val delivered = firstArg<McpTransportContext>().toolContext()
            delivered.principal shouldBe principal
            delivered.correlationId shouldBe McpFixtures.CORRELATION_ID
            delivered.requestId shouldBe 42
            delivered.entryNanos shouldNotBe null
            delivered.disconnected shouldBe call.connection.disconnected
            Mono.just(McpSchema.JSONRPCResponse.result(request.id(), mapOf("accepted" to true)))
        }
        handler.handleRequest(context, request).block() shouldBe null
        verify(exactly = 0) { sdk.handleRequest(any(), request) }
        call.connection.sdkResponse.status = 204
        call.connection.sdkResponse.writer
            .write("discarded SDK placeholder")
        call.worker.captured.run()
        val answer = ExecutorJson.mapper.readTree(call.body.toString())
        answer.path("id").asInt() shouldBe 42
        answer.path("result").path("accepted").asBoolean() shouldBe true
        verify(exactly = 1) { call.response.status = 200 }
        verify(exactly = 0) { call.response.status = 204 }
    }

    @Test
    fun `well formed cancellation stays local and malformed notification keeps the SDK path`() {
        val sdk = mockk<McpStatelessServerHandler>()
        val registry = DashboardTestCancellationRegistry()
        val handler = DashboardMcpRequestHandler(sdk, registry)
        val context = transportContext()
        val id = "12e29d2c-9270-4321-b6f3-84ac4c32a531"
        val valid = McpSchema.JSONRPCNotification("2.0", "notifications/cancelled", mapOf("requestId" to id))
        val malformed = McpSchema.JSONRPCNotification("2.0", "notifications/cancelled", mapOf("requestId" to false))
        every { sdk.handleNotification(context, malformed) } returns Mono.empty()
        registry.register(context.toolContext(), id).use { handle ->
            handler.handleNotification(context, malformed).block()
            handle.cancelled.isCompleted shouldBe false
            handler.handleNotification(context, valid).block()
            handle.cancelled.isCompleted shouldBe true
        }
        verify(exactly = 1) { sdk.handleNotification(context, malformed) }
        verify(exactly = 0) { sdk.handleNotification(context, valid) }
    }

    private fun transportContext(call: ServletCall? = null): McpTransportContext =
        McpTransportContext { key ->
            when (key) {
                McpTransportKeys.PRINCIPAL -> principal
                McpTransportKeys.CORRELATION_ID -> McpFixtures.CORRELATION_ID
                DashboardMcpConnection.ATTRIBUTE -> call?.connection
                else -> null
            }
        }

    private class ServletCall {
        val listener = slot<AsyncListener>()
        val worker = slot<Runnable>()
        val async = mockk<AsyncContext>(relaxUnitFun = true)
        val request = mockk<HttpServletRequest>()
        val response = mockk<HttpServletResponse>(relaxUnitFun = true)
        val connection = DashboardMcpConnection(request, response)
        val body = StringWriter()

        init {
            every { async.addListener(capture(listener)) } returns Unit
            every { async.start(capture(worker)) } returns Unit
            every { request.startAsync(request, response) } returns async
            every { response.writer } returns PrintWriter(body)
        }
    }

    private class SocketLossProbe : HttpServlet() {
        val entered = CountDownLatch(1)
        val clientClosed = CountDownLatch(1)
        val writeFailed = CountDownLatch(1)
        val disconnected = CompletableFuture<Long>()

        override fun doGet(
            request: HttpServletRequest,
            response: HttpServletResponse,
        ) {
            val connection = DashboardMcpConnection(request, response)
            connection.handOff {
                entered.countDown()
                val signal = runBlocking { withTimeout(TimeUnit.SECONDS.toMillis(WAIT_SECONDS)) { connection.disconnected.await() } }
                disconnected.complete(signal)
                McpSchema.JSONRPCResponse.result("test", emptyMap<String, Any>())
            }
            request.asyncContext.start {
                check(clientClosed.await(WAIT_SECONDS, TimeUnit.SECONDS))
                try {
                    // Force socket I/O so the container can observe the closed peer while the call waits.
                    response.outputStream.write(ByteArray(64 * 1024))
                    response.outputStream.flush()
                } catch (failure: IOException) {
                    writeFailed.countDown()
                    throw failure
                }
            }
        }
    }

    private companion object {
        const val WAIT_SECONDS = 8L
        val principal = McpFixtures.principal().copy(keyKind = ApiKeyKind.MCP, keyRole = KeyRole.AUTHOR)
    }
}
