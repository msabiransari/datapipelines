package co.datapipelines.mcp

import co.datapipelines.auth.AuditEventSink
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.modelcontextprotocol.spec.McpError
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.UUID

class DashboardMcpToolsTest {
    @Test
    fun `the tool keeps exact object selections and passes null as an empty selection`() {
        val runtime = mockk<DashboardMcpRuntime>()
        coEvery { runtime.testRun(any(), any(), any(), any(), any()) } returns emptyMap<String, Any>()
        val tool = DashboardTestRunTool({ runtime }, DashboardTestCancellationRegistry())
        val id = UUID.randomUUID()
        val ctx = McpFixtures.ctx()
        val text = """{"amount":0.1234567890123456789}"""
        val exact = mapOf("selections" to text)
        tool.call(McpArguments(mapOf("id" to id.toString(), "selections" to mapOf("amount" to 0.123)), exact), ctx)
        tool.call(McpArguments(mapOf("id" to id.toString(), "selections" to null), exact), ctx)
        coVerify(exactly = 1) { runtime.testRun(ctx, id, null, text, any()) }
        coVerify(exactly = 1) { runtime.testRun(ctx, id, null, null, any()) }
    }

    @Test
    fun `both dashboard tools stay listed without a runtime and answer a correlation only internal error`() {
        val tools =
            listOf(
                DashboardEndUsersSearchTool { null },
                DashboardTestRunTool({ null }, DashboardTestCancellationRegistry()),
            )
        val dispatcher = McpToolDispatcher(tools, mockk<AuditEventSink>(relaxed = true))
        dispatcher.definitions().map { it.name() } shouldBe tools.map { it.name }
        tools.forEach { tool ->
            val request = McpFixtures.request(tool.name, mapOf("id" to UUID.randomUUID().toString(), "search" to "An"))
            val refusal = assertThrows<McpError> { dispatcher.call(request, McpFixtures.ctx()) }
            refusal.jsonRpcError.code() shouldBe -32603
            refusal.jsonRpcError.message() shouldBe "Internal error. Quote correlation id ${McpFixtures.CORRELATION_ID} to an operator."
        }
    }

    @Test
    fun `the early stop uses the safe error envelope even if a runtime returned a value in its exception`() {
        val runtime =
            object : DashboardMcpRuntime {
                override suspend fun search(
                    ctx: McpToolContext,
                    id: UUID,
                    term: String?,
                ): Any = error("unexpected")

                override suspend fun testRun(
                    ctx: McpToolContext,
                    id: UUID,
                    endUserId: Any?,
                    selections: String?,
                    cancellation: DashboardTestCancellationRegistry.Handle,
                ): Any =
                    throw DatapipelinesException(
                        PipelineErrorCodes.Execution.ABORTED,
                        "fixture-identity",
                        mapOf("field" to "fixture-identity"),
                    )
            }
        val tool = DashboardTestRunTool({ runtime }, DashboardTestCancellationRegistry())
        val result =
            McpToolDispatcher(listOf(tool), mockk<AuditEventSink>(relaxed = true))
                .call(McpFixtures.request(tool.name, mapOf("id" to UUID.randomUUID().toString())), McpFixtures.ctx())
        result.isError() shouldBe true
        result.meta()[McpToolResults.META_CORRELATION_ID] shouldBe McpFixtures.CORRELATION_ID.toString()
        val error = McpFixtures.payloadOf(result).path("error")
        error.fieldNames().asSequence().toSet() shouldBe setOf("code", "message", "details", "doc_url")
        error.path("code").asText() shouldBe PipelineErrorCodes.Execution.ABORTED
        error.path("details").size() shouldBe 0
        error.toString() shouldNotContain "fixture-identity"
    }
}
