package co.datapipelines.mcp

import co.datapipelines.executor.ExecuteRequest
import co.datapipelines.executor.ExecutionResult
import co.datapipelines.executor.ExecutionStatus
import co.datapipelines.executor.PipelineExecutor
import co.datapipelines.executor.ResultUrlFactory
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineExecutionSnapshot
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import java.time.Instant

/**
 * #1291 A4 — MCP explicit-version execution isolation:
 * an eligible release version executes under its usual rules, while requesting a staged-only
 * version (absent from ordinary `pipeline_versions`) is refused with `pipeline.version.not_found`
 * and never reaches the executor.
 */
class PipelineExecuteStagedVersionRefusalTest {
    private val pipelines = mockk<PipelineRepository>()
    private val executor = mockk<PipelineExecutor>()
    private val tool =
        PipelineExecuteTool(
            McpFixtures.pipelineService(pipelines),
            executor,
            mockk(relaxed = true),
            ownedResults(mockk()),
            ResultUrlFactory { "https://dp.test/api/v1/executions/$it/result" },
        )
    private val ctx = McpFixtures.ctx()

    @Test
    fun `explicit eligible version executes while staged-only version is refused without executing`() {
        every { pipelines.findById(any(), McpFixtures.PIPELINE_ID) } returns McpFixtures.pipelineRecord()
        every { pipelines.findDraftDetail(any(), McpFixtures.PIPELINE_ID) } returns null
        every { pipelines.findExecutionSnapshot(any(), McpFixtures.PIPELINE_ID, 1) } returns
            PipelineExecutionSnapshot(McpFixtures.pipelineBody(), "v1-hash", PipelineVersionStatus.RELEASED, false)
        // Version 2 exists only in promotion_staged_version and never appears in pipeline_versions.
        every { pipelines.findExecutionSnapshot(any(), McpFixtures.PIPELINE_ID, 2) } returns null
        coEvery { executor.execute(any<ExecuteRequest>()) } returns
            ExecutionResult(
                executionId = McpFixtures.EXECUTION_ID,
                status = ExecutionStatus.SUCCESS,
                nodeStats = emptyList(),
                resultRef = null,
                startedAt = Instant.EPOCH,
                completedAt = Instant.EPOCH,
                durationMs = 0,
            )

        val eligibleArgs =
            McpArguments(
                mapOf(
                    "id" to McpFixtures.PIPELINE_ID.toString(),
                    "version" to 1,
                    "parameters" to mapOf("month" to "2026-07"),
                ),
            )
        val result = tool.call(eligibleArgs, ctx) as Map<*, *>
        result["execution_id"] shouldBe McpFixtures.EXECUTION_ID.toString()

        val stagedOnlyArgs =
            McpArguments(
                mapOf(
                    "id" to McpFixtures.PIPELINE_ID.toString(),
                    "version" to 2,
                    "parameters" to mapOf("month" to "2026-07"),
                ),
            )
        val refused = shouldThrow<DatapipelinesException> { tool.call(stagedOnlyArgs, ctx) }
        refused.code shouldBe PipelineErrorCodes.Execution.NOT_FOUND
        coVerify(exactly = 1) { executor.execute(any<ExecuteRequest>()) }
    }
}
