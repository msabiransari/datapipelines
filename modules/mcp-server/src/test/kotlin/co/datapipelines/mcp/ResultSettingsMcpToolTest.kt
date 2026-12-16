package co.datapipelines.mcp

import co.datapipelines.application.ExecutionLauncher
import co.datapipelines.application.LaunchDecision
import co.datapipelines.auth.AuditEventSink
import co.datapipelines.executor.ExecuteRequest
import co.datapipelines.executor.ExecutionRecord
import co.datapipelines.executor.ExecutionRepository
import co.datapipelines.executor.ExecutionResult
import co.datapipelines.executor.ExecutionStatus
import co.datapipelines.executor.ExecutionTrigger
import co.datapipelines.executor.PipelineExecutor
import co.datapipelines.executor.ResultConfig
import co.datapipelines.executor.ResultReference
import co.datapipelines.executor.ResultRetentionPolicy
import co.datapipelines.executor.ResultStore
import co.datapipelines.executor.ResultUrlFactory
import co.datapipelines.executor.RetentionBinding
import co.datapipelines.executor.StoredResultView
import co.datapipelines.pipeline.PipelineDeserializer
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineRecord
import co.datapipelines.pipeline.PipelineService
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.ResultRetentionProfile
import co.datapipelines.typesystem.ColumnSchema
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.LogicalType
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.confirmVerified
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/**
 * MCP schema and execution tests for `settings.result` (#1287, A.4).
 */
class ResultSettingsMcpToolTest {
    private val mapper = ObjectMapper()
    private val workspaceId = McpFixtures.WORKSPACE_ID
    private val userId = McpFixtures.USER
    private val pipelineId = McpFixtures.PIPELINE_ID
    private val deserializer = PipelineDeserializer()

    @Test
    fun `pipelines_create and pipelines_update schemas advertise settings result cache and retention profiles`() {
        val createTool = PipelinesCreateTool(mockk(), mockk())
        val updateTool = PipelinesUpdateTool(mockk())

        listOf(createTool.definition, updateTool.definition).forEach { def ->
            val schema = mapper.readTree(mapper.writeValueAsString(def.inputSchema()))
            val settings = schema.path("properties").path("settings")
            settings.path("type").asText() shouldBe "object"
            val result = settings.path("properties").path("result")
            result.path("type").asText() shouldBe "object"
            result.path("additionalProperties").asBoolean() shouldBe false
            result
                .path("properties")
                .path("cache")
                .path("type")
                .asText() shouldBe "boolean"
            result
                .path("properties")
                .path("retention")
                .path("type")
                .asText() shouldBe "string"
            result
                .path("properties")
                .path("retention")
                .path("enum")
                .map { it.asText() } shouldContainExactly listOf("SHORT", "STANDARD", "LONG", "EXTENDED")
        }
    }

    @Test
    fun `the settings result description separates the cache refusals from explicit retention`() {
        listOf(PipelinesCreateTool(mockk(), mockk()).definition, PipelinesUpdateTool(mockk()).definition).forEach { def ->
            val description =
                mapper
                    .readTree(mapper.writeValueAsString(def.inputSchema()))
                    .at("/properties/settings/properties/result/description")
                    .asText()
            description shouldContain "Both cache: true and an explicit retention require a caller output node."
            description shouldContain
                "Only cache: true is refused with a local DML, DDL, datasource write-back, or managed delivery; " +
                "a pipeline without it may declare retention there."
        }
    }

    @Test
    fun `a replay after the policy was withdrawn returns the original execution and its stored ttl`() {
        val fixture = longExecuteFixture()
        every { fixture.launcher.decide(any()) } returnsMany
            listOf(LaunchDecision.Start(fixture.executionId), LaunchDecision.Attach(fixture.executionId))
        val ctx = McpFixtures.ctx(idempotencyKey = "k1")

        val initial = buildExecuteTool(fixture, approved(fixture)).callForMap(ctx)
        val replay = buildExecuteTool(fixture, ResultConfig()).callForMap(ctx)

        listOf(initial, replay).forEach { payload ->
            payload["execution_id"] shouldBe fixture.executionId.toString()
            payload["status"] shouldBe "SUCCESS"
            payload["ttl_seconds"] shouldBe 86_400L
            payload["expires_at"] shouldBe fixture.expiresAt
        }
        coVerify(exactly = 1) { fixture.executor.execute(any<ExecuteRequest>()) }
        verify(exactly = 0) { fixture.launcher.releaseNeverStarted(any(), any(), any()) }
    }

    @Test
    fun `a fresh start under a withdrawn policy is refused and its key released before any run or launch audit`() {
        val fixture = longExecuteFixture()
        every { fixture.launcher.decide(any()) } returns LaunchDecision.Start(fixture.executionId)
        val launchAudit = mockk<AuditEventSink>()

        val refused =
            shouldThrow<DatapipelinesException> {
                buildExecuteTool(fixture, ResultConfig(), launchAudit).call(arguments, McpFixtures.ctx(idempotencyKey = "k2"))
            }

        refused.code shouldBe PipelineErrorCodes.Result.POLICY_UNAVAILABLE
        verify(exactly = 1) { fixture.launcher.releaseNeverStarted(userId, "k2", fixture.executionId) }
        coVerify(exactly = 0) { fixture.executor.execute(any<ExecuteRequest>()) }
        confirmVerified(launchAudit)
    }

    @Test
    fun `a budget store outage keeps its catalogued code and releases the key`() {
        val fixture = longExecuteFixture()
        every { fixture.launcher.decide(any()) } returns LaunchDecision.Start(fixture.executionId)
        val outage = DatapipelinesException(PipelineErrorCodes.Result.STORAGE_UNAVAILABLE, "Result storage is unavailable.")
        coEvery { fixture.executor.execute(any<ExecuteRequest>()) } throws outage

        shouldThrow<DatapipelinesException> {
            buildExecuteTool(fixture, approved(fixture)).call(arguments, McpFixtures.ctx(idempotencyKey = "k3"))
        } shouldBe outage

        verify(exactly = 1) { fixture.launcher.releaseNeverStarted(userId, "k3", fixture.executionId) }
    }

    private val arguments = McpArguments(mapOf("id" to pipelineId.toString(), "parameters" to emptyMap<String, Any?>()))

    @Suppress("UNCHECKED_CAST")
    private fun PipelineExecuteTool.callForMap(ctx: McpToolContext): Map<String, Any?> = call(arguments, ctx) as Map<String, Any?>

    private fun approved(fixture: ExecuteFixture) =
        ResultConfig(
            retentionBindings =
                mapOf(workspaceId to mapOf(fixture.pipelineName to RetentionBinding("approved", setOf(ResultRetentionProfile.LONG)))),
        )

    private data class ExecuteFixture(
        val pipelineName: String,
        val executionId: UUID,
        val expiresAt: Instant,
        val pipelineService: PipelineService,
        val executor: PipelineExecutor,
        val executions: ExecutionRepository,
        val resultStore: ResultStore,
        val launcher: ExecutionLauncher,
    )

    private fun buildExecuteTool(
        fixture: ExecuteFixture,
        config: ResultConfig,
        launchAudit: AuditEventSink? = null,
    ): PipelineExecuteTool =
        PipelineExecuteTool(
            pipelines = fixture.pipelineService,
            executor = fixture.executor,
            executions = fixture.executions,
            results = ownedResults(fixture.resultStore),
            resultUrls = ResultUrlFactory.RELATIVE,
            launcher = fixture.launcher,
            resultConfig = config,
            resultRetentionPolicy = ResultRetentionPolicy(config),
            launchAudit = launchAudit,
        )

    private fun longExecuteFixture(): ExecuteFixture {
        val longBody =
            """{"schema_version":1,"name":"finance/long_mcp","display_name":"Long MCP","description":"d","parameters":{},""" +
                """"settings":{"tempdb":{"engine":"H2"},"result":{"retention":"LONG"}},""" +
                """"nodes":[{"id":"q","description":"query","type":"DQL","source":"warehouse",""" +
                """"template":{"id":"t/q.sql","version":1},"depends_on":[]}]}"""
        val parsed = deserializer.readOrThrow(longBody)
        val record = PipelineRecord(pipelineId, parsed.name, "Long MCP", "d", userId, 1, Instant.EPOCH, Instant.EPOCH)
        val executable =
            PipelineService.ExecutablePipeline(
                record = record,
                version = 1,
                pipeline = parsed,
                bodyJson = longBody,
                bodyHash = "sha256:longhash",
                status = PipelineVersionStatus.RELEASED,
                writesManagedLake = false,
            )
        val pipelineService = mockk<PipelineService>()
        val executor = mockk<PipelineExecutor>()
        val executions = mockk<ExecutionRepository>()
        val resultStore = mockk<ResultStore>()
        val launcher = mockk<ExecutionLauncher>()
        every { pipelineService.findRecord(workspaceId, any(), pipelineId) } returns record
        every { pipelineService.workingVersion(workspaceId, any(), record) } returns 1
        every { pipelineService.findExecutable(workspaceId, any(), record, 1) } returns executable
        every { pipelineService.findDraft(workspaceId, any(), pipelineId) } returns null

        val execId = UUID.randomUUID()
        val expiresAt = Instant.parse("2026-12-16T12:00:00Z")
        val view = storedView(execId, expiresAt)
        every { resultStore.describe(ResultReference.ExecutionSpecific(execId)) } returns view
        every { launcher.releaseNeverStarted(any(), any(), any()) } just Runs
        coEvery { executor.execute(any<ExecuteRequest>()) } returns
            ExecutionResult(
                execId,
                ExecutionStatus.SUCCESS,
                emptyList(),
                ResultReference.ExecutionSpecific(execId),
                Instant.EPOCH,
                Instant.EPOCH,
                5L,
            )
        every { executions.findById(workspaceId, execId) } returns executionRecord(execId)
        return ExecuteFixture(parsed.name, execId, expiresAt, pipelineService, executor, executions, resultStore, launcher)
    }

    private fun storedView(
        execId: UUID,
        expiresAt: Instant,
    ): StoredResultView =
        StoredResultView(
            reference = ResultReference.ExecutionSpecific(execId),
            schema = listOf(ColumnSchema("n", LogicalType.INTEGER)),
            firstPage = listOf(listOf(1)),
            totalRows = 1L,
            warnings = emptyList(),
            bytes = 12L,
            expiresAt = expiresAt,
            ttlSeconds = 86_400L,
        )

    private fun executionRecord(execId: UUID): ExecutionRecord =
        ExecutionRecord(
            executionId = execId,
            pipelineId = pipelineId,
            pipelineVersion = 1,
            status = ExecutionStatus.SUCCESS,
            triggeredVia = ExecutionTrigger.MCP,
            executedBy = userId,
            parametersJson = "{}",
            startedAt = Instant.EPOCH,
            completedAt = Instant.EPOCH,
            durationMs = 5L,
            resultRowCount = 1L,
            resultSizeBytes = 12L,
        )
}
