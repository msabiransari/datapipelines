package co.datapipelines.mcp

import co.datapipelines.auth.ApiKeyKind
import co.datapipelines.auth.KeyRole
import co.datapipelines.auth.WorkspaceRole
import co.datapipelines.executor.AbortReason
import co.datapipelines.executor.ExecuteRequest
import co.datapipelines.executor.ExecutionAbortedException
import co.datapipelines.executor.ExecutionResult
import co.datapipelines.executor.ExecutionStatus
import co.datapipelines.executor.ExecutionTrigger
import co.datapipelines.executor.PipelineExecutionFailed
import co.datapipelines.executor.PipelineExecutor
import co.datapipelines.executor.ResultConfig
import co.datapipelines.executor.ResultReference
import co.datapipelines.executor.ResultStore
import co.datapipelines.executor.ResultUrlFactory
import co.datapipelines.executor.StoredResultView
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineExecutionSnapshot
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineValidator
import co.datapipelines.pipeline.PipelineVersionDetail
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.typesystem.ColumnSchema
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.LogicalType
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.modelcontextprotocol.spec.McpError
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import java.time.Instant
import java.util.UUID

class PipelineExecuteToolTest {
    private val pipelines = mockk<PipelineRepository>()
    private val executor = mockk<PipelineExecutor>()
    private val resultStore = mockk<ResultStore>()
    private val resultUrls = ResultUrlFactory { "https://dp.test/api/v1/executions/$it/result" }
    private val ctx = McpFixtures.ctx()

    private val executions = mockk<co.datapipelines.executor.ExecutionRepository>(relaxed = true)
    private val service = McpFixtures.pipelineService(pipelines)

    private val tool = PipelineExecuteTool(service, executor, executions, ownedResults(resultStore), resultUrls)

    private val args =
        McpArguments(
            mapOf(
                "id" to McpFixtures.PIPELINE_ID.toString(),
                "parameters" to mapOf("month" to "2026-07"),
            ),
        )

    private fun storedPipeline() {
        every { pipelines.findById(any(), McpFixtures.PIPELINE_ID) } returns McpFixtures.pipelineRecord()
        // D56: with no `version` argument the tool resolves the WORKING version, so it asks for a
        // draft first. This fixture is a released pipeline with none.
        every { pipelines.findDraftDetail(any(), McpFixtures.PIPELINE_ID) } returns null
        every { pipelines.findExecutionSnapshot(any(), McpFixtures.PIPELINE_ID, 1) } returns
            PipelineExecutionSnapshot(McpFixtures.pipelineBody(), "snapshot-hash", PipelineVersionStatus.RELEASED, false)
    }

    private fun lakeTool(): PipelineExecuteTool {
        val validator = mockk<PipelineValidator>()
        every { validator.writesManagedLake(any(), any()) } returns true
        return PipelineExecuteTool(
            McpFixtures.pipelineService(pipelines, validator),
            executor,
            executions,
            ownedResults(resultStore),
            resultUrls,
        )
    }

    @Test
    fun `a lake-writing execution uses the MCP key role even when its owner is a viewer`() {
        storedPipeline()
        val request = slot<ExecuteRequest>()
        coEvery { executor.execute(capture(request)) } returns result(resultRef = null)
        val principal =
            ctx.principal.copy(
                keyRole = KeyRole.AUTHOR,
                keyKind = ApiKeyKind.MCP,
                workspace = McpFixtures.WORKSPACE.copy(role = WorkspaceRole.VIEWER),
            )

        lakeTool().call(args, ctx.copy(principal = principal))

        val grant = requireNotNull(request.captured.lakeAppendGrant)
        grant.grantedBy shouldBe principal.userId
        grant.principalKind shouldBe "mcp"
    }

    @Test
    fun `a lake-writing execution refuses a promoter key despite the owners admin authority`() {
        storedPipeline()
        val principal =
            ctx.principal.copy(
                keyRole = KeyRole.PROMOTER,
                keyKind = ApiKeyKind.MCP,
                superAdmin = true,
                workspace = McpFixtures.WORKSPACE_ADMIN,
            )

        shouldThrow<DatapipelinesException> { lakeTool().call(args, ctx.copy(principal = principal)) }
            .code shouldBe PipelineErrorCodes.Lake.APPEND_FORBIDDEN
        coVerify(exactly = 0) { executor.execute(any()) }
    }

    private fun result(
        status: ExecutionStatus = ExecutionStatus.SUCCESS,
        resultRef: ResultReference? = ResultReference.ExecutionSpecific(McpFixtures.EXECUTION_ID),
    ) = ExecutionResult(
        executionId = McpFixtures.EXECUTION_ID,
        status = status,
        nodeStats = emptyList(),
        resultRef = resultRef,
        startedAt = Instant.parse("2026-08-09T12:00:00Z"),
        completedAt = Instant.parse("2026-08-09T12:00:03Z"),
        durationMs = 3_000,
    )

    private fun view() =
        StoredResultView(
            reference = ResultReference.ExecutionSpecific(McpFixtures.EXECUTION_ID),
            schema = listOf(ColumnSchema(name = "total", type = LogicalType.BIGDECIMAL, scale = 2, nullable = false)),
            firstPage = listOf(listOf("12345.67")),
            totalRows = 42,
            bytes = 1_024,
            expiresAt = Instant.parse("2026-08-09T12:05:00Z"),
        )

    @Test
    fun `the result mirrors data_ready - schema, first page, totals, url and expiry`() {
        storedPipeline()
        coEvery { executor.execute(any()) } returns result()
        every { resultStore.describe(ResultReference.ExecutionSpecific(McpFixtures.EXECUTION_ID)) } returns view()

        @Suppress("UNCHECKED_CAST")
        val payload = tool.call(args, ctx) as Map<String, Any?>

        assertAll(
            { payload["execution_id"] shouldBe McpFixtures.EXECUTION_ID.toString() },
            { payload["status"] shouldBe "SUCCESS" },
            { payload["duration_ms"] shouldBe 3_000L },
            { payload["total_rows"] shouldBe 42L },
            { payload["has_more"] shouldBe true },
            { payload["row_count"] shouldBe 1 },
            { payload["result_url"] shouldBe "https://dp.test/api/v1/executions/${McpFixtures.EXECUTION_ID}/result" },
            { payload["expires_at"] shouldBe Instant.parse("2026-08-09T12:05:00Z") },
        )
    }

    @Test
    fun `the executor is handed the pipeline snapshot, the caller and the correlation id`() {
        storedPipeline()
        val request = slot<ExecuteRequest>()
        coEvery { executor.execute(capture(request)) } returns result(resultRef = null)

        tool.call(args, ctx)

        assertAll(
            { request.captured.pipelineId shouldBe McpFixtures.PIPELINE_ID },
            { request.captured.pipelineVersion shouldBe 1 },
            { request.captured.userId shouldBe McpFixtures.USER },
            { request.captured.correlationId shouldBe McpFixtures.CORRELATION_ID },
            { request.captured.parameters["month"]?.asText() shouldBe "2026-07" },
            {
                request.captured.pipeline.nodes
                    .single()
                    .id shouldBe "fetch"
            },
        )
    }

    @Test
    fun `a pipeline with no caller node returns metadata and no schema - success, not an error`() {
        storedPipeline()
        coEvery { executor.execute(any()) } returns result(resultRef = null)

        @Suppress("UNCHECKED_CAST")
        val payload = tool.call(args, ctx) as Map<String, Any?>

        assertAll(
            { payload["status"] shouldBe "SUCCESS" },
            { payload.containsKey("schema") shouldBe false },
            { payload.containsKey("rows") shouldBe false },
            { payload.containsKey("node_stats") shouldBe true },
        )
    }

    @Test
    fun `a vanished stored result fails loudly rather than returning an empty page`() {
        storedPipeline()
        coEvery { executor.execute(any()) } returns result()
        every { resultStore.describe(any()) } returns null

        shouldThrow<DatapipelinesException> { tool.call(args, ctx) }.code shouldBe PipelineErrorCodes.Result.EXPIRED
    }

    @Test
    fun `a node failure surfaces with the node's catalogued code and the full record`() {
        storedPipeline()
        // 057: the record the executor completed at the failure site rides the exception, so
        // the error envelope (McpErrorPayload.of) carries what executions_get would return —
        // the agent that just failed a run needs no second call to see the root cause.
        val record =
            co.datapipelines.executor.MappedError(
                code = PipelineErrorCodes.Node.QUERY_EXECUTION_FAILED,
                message = "boom",
                details = mapOf("sql_state" to "42P01"),
                node = co.datapipelines.executor.NodeErrorContext("fetch", "DQL", "trips", "POSTGRES", "t.sql", 2),
                sql = "SELECT 1",
                exception = co.datapipelines.executor.ExceptionDetail("java.sql.SQLException", "relation missing"),
            )
        coEvery { executor.execute(any()) } throws
            PipelineExecutionFailed("fetch", PipelineErrorCodes.Node.QUERY_EXECUTION_FAILED, mapOf("sql_state" to "42P01"), record)

        val error = shouldThrow<DatapipelinesException> { tool.call(args, ctx) }
        assertAll(
            { error.code shouldBe PipelineErrorCodes.Node.QUERY_EXECUTION_FAILED },
            { error.details["failed_node_id"] shouldBe "fetch" },
        )
        val envelope = McpErrorPayload.of(error).toMap()
        envelope["node"] shouldBe record.node
        envelope["sql"] shouldBe "SELECT 1"
        envelope["exception"] shouldBe record.exception
        // No record, no 057 fields — every other error's envelope stays exactly its old shape.
        val plain = McpErrorPayload.of(DatapipelinesException(code = error.code, message = "m")).toMap()
        plain.containsKey("node") shouldBe false
        plain.containsKey("sql") shouldBe false
        plain.containsKey("exception") shouldBe false
    }

    @Test
    fun `a cancelled execution is reported as aborted with its reason`() {
        storedPipeline()
        coEvery { executor.execute(any()) } throws ExecutionAbortedException(AbortReason.CANCELLED)

        val error = shouldThrow<DatapipelinesException> { tool.call(args, ctx) }
        assertAll(
            { error.code shouldBe PipelineErrorCodes.Execution.ABORTED },
            { error.details["reason"] shouldBe "cancelled" },
        )
    }

    @Test
    fun `a version below 1 is refused and the executor is never called`() {
        storedPipeline()

        assertAll(
            {
                shouldThrow<McpError> {
                    tool.call(McpArguments(args.rawMap() + mapOf("version" to 0)), ctx)
                }.jsonRpcError.code() shouldBe McpArguments.INVALID_PARAMS
            },
            {
                shouldThrow<McpError> {
                    tool.call(McpArguments(args.rawMap() + mapOf("version" to -3)), ctx)
                }.jsonRpcError.code() shouldBe McpArguments.INVALID_PARAMS
            },
        )
        // The whole point: `{version: 0}` must NOT silently execute version 1.
        coVerify(exactly = 0) { executor.execute(any()) }
    }

    @Test
    fun `an explicit version executes that version's stored snapshot`() {
        every { pipelines.findById(any(), McpFixtures.PIPELINE_ID) } returns McpFixtures.pipelineRecord(version = 7)
        every { pipelines.findDraftDetail(any(), McpFixtures.PIPELINE_ID) } returns null
        every { pipelines.findExecutionSnapshot(any(), McpFixtures.PIPELINE_ID, 3) } returns
            PipelineExecutionSnapshot(
                McpFixtures.pipelineBody(name = "v3_snapshot"),
                "snapshot-hash",
                PipelineVersionStatus.RELEASED,
                false,
            )
        val request = slot<ExecuteRequest>()
        coEvery { executor.execute(capture(request)) } returns result(resultRef = null)

        @Suppress("UNCHECKED_CAST")
        val payload = tool.call(McpArguments(args.rawMap() + mapOf("version" to 3)), ctx) as Map<String, Any?>

        assertAll(
            { request.captured.pipelineVersion shouldBe 3 },
            { request.captured.pipeline.name shouldBe "v3_snapshot" },
            { payload["pipeline_version"] shouldBe 3 },
        )
    }

    @Test
    fun `with no version, a pipeline with a draft runs the DRAFT, not the release`() {
        // "We always run the LAST version if no version is specified" (D56). Release v1, draft v2:
        // the draft is what the pipeline currently IS, so it is what runs. Before 099 this ran v1
        // and an agent testing its own edit silently exercised the old body.
        every { pipelines.findById(any(), McpFixtures.PIPELINE_ID) } returns McpFixtures.pipelineRecord(version = 1)
        every { pipelines.findDraftDetail(any(), McpFixtures.PIPELINE_ID) } returns
            PipelineVersionDetail(
                pipelineId = McpFixtures.PIPELINE_ID,
                version = 2,
                status = PipelineVersionStatus.DRAFT,
                bodyHash = "hash-v2",
                createdAt = Instant.EPOCH,
                createdBy = McpFixtures.USER,
            )
        every { pipelines.findExecutionSnapshot(any(), McpFixtures.PIPELINE_ID, 2) } returns
            PipelineExecutionSnapshot(McpFixtures.pipelineBody(name = "draft_body"), "snapshot-hash", PipelineVersionStatus.DRAFT, false)
        val request = slot<ExecuteRequest>()
        coEvery { executor.execute(capture(request)) } returns result(resultRef = null)

        @Suppress("UNCHECKED_CAST")
        val payload = tool.call(args, ctx) as Map<String, Any?>

        assertAll(
            { request.captured.pipelineVersion shouldBe 2 },
            { request.captured.pipeline.name shouldBe "draft_body" },
            { payload["pipeline_version"] shouldBe 2 },
        )
    }

    @Test
    fun `with no version, a freshly created pipeline runs its v1 DRAFT`() {
        // The D55 shape: `current_version` is null and version 1 is a draft. There is no released
        // version to fall back on, and "nothing to run" would be the wrong answer.
        every { pipelines.findById(any(), McpFixtures.PIPELINE_ID) } returns McpFixtures.pipelineRecord(version = null)
        every { pipelines.findDraftDetail(any(), McpFixtures.PIPELINE_ID) } returns
            PipelineVersionDetail(
                pipelineId = McpFixtures.PIPELINE_ID,
                version = 1,
                status = PipelineVersionStatus.DRAFT,
                bodyHash = "hash-v1",
                createdAt = Instant.EPOCH,
                createdBy = McpFixtures.USER,
            )
        every { pipelines.findExecutionSnapshot(any(), McpFixtures.PIPELINE_ID, 1) } returns
            PipelineExecutionSnapshot(McpFixtures.pipelineBody(), "snapshot-hash", PipelineVersionStatus.DRAFT, false)
        val request = slot<ExecuteRequest>()
        coEvery { executor.execute(capture(request)) } returns result(resultRef = null)

        @Suppress("UNCHECKED_CAST")
        val payload = tool.call(args, ctx) as Map<String, Any?>

        request.captured.pipelineVersion shouldBe 1
        payload["pipeline_version"] shouldBe 1
    }

    @Test
    fun `the result carries ttl_seconds so an agent knows its paging window`() {
        storedPipeline()
        coEvery { executor.execute(any()) } returns result()
        every { resultStore.describe(any()) } returns view()

        @Suppress("UNCHECKED_CAST")
        val payload =
            PipelineExecuteTool(
                service,
                executor,
                executions,
                ownedResults(resultStore),
                resultUrls,
                resultConfig = ResultConfig(ttlDefaultSeconds = 900),
            ).call(args, ctx) as Map<String, Any?>

        payload["ttl_seconds"] shouldBe 900L
    }

    @Test
    fun `an unknown pipeline never reaches the executor`() {
        every { pipelines.findById(any(), any()) } returns null

        shouldThrow<DatapipelinesException> {
            tool.call(McpArguments(mapOf("id" to UUID.randomUUID().toString(), "parameters" to emptyMap<String, Any?>())), ctx)
        }.code shouldBe PipelineErrorCodes.Execution.NOT_FOUND
    }

    @Test
    fun `the request is stamped triggered via MCP`() {
        storedPipeline()
        val request = slot<ExecuteRequest>()
        coEvery { executor.execute(capture(request)) } returns result(resultRef = null)

        tool.call(args, ctx)

        request.captured.triggeredVia shouldBe ExecutionTrigger.MCP
    }

    @Test
    fun `a supplied execution runner takes the call and the shared executor is not used`() {
        // P7: in the assembled application `web` supplies the runner that records the
        // execution (triggered_via = MCP); the NONE-emitter executor bean must stay unused.
        storedPipeline()
        val runner = mockk<McpExecutionRunner>()
        val request = slot<ExecuteRequest>()
        coEvery { runner.run(capture(request), any()) } returns result(resultRef = null)
        val withRunner =
            PipelineExecuteTool(service, executor, executions, ownedResults(resultStore), resultUrls, executionRunner = runner)

        @Suppress("UNCHECKED_CAST")
        val payload = withRunner.call(args, ctx) as Map<String, Any?>

        assertAll(
            { payload["status"] shouldBe "SUCCESS" },
            { request.captured.triggeredVia shouldBe ExecutionTrigger.MCP },
            { request.captured.pipelineId shouldBe McpFixtures.PIPELINE_ID },
        )
        coVerify(exactly = 0) { executor.execute(any()) }
    }

    @Test
    fun `a launch is audited with the key id and correlation id BEFORE the blocking run`() {
        // 107: executions_cancel joins key x correlation against the audit log, and the
        // dispatcher's mcp.tool.called row exists only when this blocking call ENDS — too late
        // to cancel an in-flight run. The launch row is what the cancel rule reads.
        storedPipeline()
        coEvery { executor.execute(any()) } returns result(resultRef = null)
        val sink = mockk<co.datapipelines.auth.AuditEventSink>(relaxed = true)
        val withAudit =
            PipelineExecuteTool(service, executor, executions, ownedResults(resultStore), resultUrls, launchAudit = sink)

        withAudit.call(args, ctx)

        val details = slot<Map<String, Any?>>()
        io.mockk.verify {
            sink.log(
                event = "mcp.execution.launched",
                userId = ctx.principal.userId,
                keyId = ctx.principal.keyId,
                details = capture(details),
            )
        }
        details.captured["correlation_id"] shouldBe ctx.correlationId.toString()
    }

    @Test
    fun `a launch-audit failure does not stop the launch`() {
        storedPipeline()
        coEvery { executor.execute(any()) } returns result(resultRef = null)
        val sink = mockk<co.datapipelines.auth.AuditEventSink>()
        every { sink.log(any(), any(), any(), any(), any(), any()) } throws RuntimeException("audit store down")
        val withAudit =
            PipelineExecuteTool(service, executor, executions, ownedResults(resultStore), resultUrls, launchAudit = sink)

        @Suppress("UNCHECKED_CAST")
        val payload = withAudit.call(args, ctx) as Map<String, Any?>

        payload["status"] shouldBe "SUCCESS"
    }
}
