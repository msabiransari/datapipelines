package co.datapipelines.mcp

import co.datapipelines.executor.ExecutionRepository
import co.datapipelines.executor.ExecutionResults
import co.datapipelines.executor.ExecutionStatus
import co.datapipelines.executor.ExecutionTrigger
import co.datapipelines.executor.ResultAccessPins
import co.datapipelines.executor.ResultAudience
import co.datapipelines.executor.ResultBindings
import co.datapipelines.executor.ResultConfig
import co.datapipelines.executor.ResultLocation
import co.datapipelines.executor.ResultRetentionPolicy
import co.datapipelines.executor.ResultSharingProvider
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import java.util.UUID

class ExecutionToolsTest {
    private val executions = mockk<ExecutionRepository>()
    private val ctx = McpFixtures.ctx()

    @Test
    fun `list returns the caller's own executions`() {
        every { executions.findVisible(any(), McpFixtures.USER, null, null, limit = 50, offset = 0) } returns
            listOf(McpFixtures.executionRecord())

        val hits = ExecutionsListTool(executions).call(McpArguments(emptyMap()), ctx) as List<*>

        (hits.first() as Map<*, *>)["execution_id"] shouldBe McpFixtures.EXECUTION_ID.toString()
    }

    @Test
    fun `list filters by status`() {
        // D11: the status filter is the repository's (SQL), like the REST listing's — the tool
        // passes it through rather than filtering a page after the fact.
        every { executions.findVisible(any(), McpFixtures.USER, null, ExecutionStatus.FAILED, limit = 50, offset = 0) } returns
            listOf(McpFixtures.executionRecord(executionId = UUID.randomUUID(), status = ExecutionStatus.FAILED))

        val failed = ExecutionsListTool(executions).call(McpArguments(mapOf("status" to "FAILED")), ctx) as List<*>

        failed.map { (it as Map<*, *>)["status"] } shouldContainExactly listOf("FAILED")
    }

    @Test
    fun `list by pipeline hides other users' executions from a non-admin`() {
        // D11: a non-admin's listing is `findVisible` in SQL — the other user's interactive run
        // never arrives; the in-memory `visibleTo` is the second line, not the first.
        every {
            executions.findVisible(any(), McpFixtures.USER, McpFixtures.PIPELINE_ID, null, limit = 50, offset = 0)
        } returns listOf(McpFixtures.executionRecord())

        val mine =
            ExecutionsListTool(executions).call(
                McpArguments(mapOf("pipeline_id" to McpFixtures.PIPELINE_ID.toString())),
                ctx,
            ) as List<*>

        assertAll(
            { mine.size shouldBe 1 },
            { (mine.first() as Map<*, *>)["executed_by"] shouldBe McpFixtures.USER.toString() },
        )
    }

    @Test
    fun `list carries the workspace's scheduled runs (#250 R3) and the page stays full`() {
        // The repository's `findVisible` already encodes R3 in SQL; a full page of scheduled
        // runs must survive the in-memory defence-in-depth filter INTACT — a page cut before
        // visibility would silently return fewer rows than `limit` asked for.
        val scheduled =
            (1..50)
                .map { McpFixtures.executionRecord(executionId = UUID.randomUUID(), executedBy = McpFixtures.OTHER_USER) }
                .map { it.copy(triggeredVia = ExecutionTrigger.SCHEDULE) }
        every { executions.findVisible(any(), McpFixtures.USER, null, null, limit = 50, offset = 0) } returns scheduled

        val hits = ExecutionsListTool(executions).call(McpArguments(mapOf("limit" to 50)), ctx) as List<*>

        hits.size shouldBe 50
        hits.map { (it as Map<*, *>)["triggered_via"] } shouldContainExactly List(50) { "SCHEDULE" }
    }

    @Test
    fun `the in-memory filter still drops a row that is neither own, scheduled, nor admin-visible`() {
        // Defence in depth, held to be able to fail: if a repository predicate ever widened
        // past R3, an interactive run of ANOTHER member that arrives anyway must be dropped
        // here, never listed.
        every { executions.findVisible(any(), McpFixtures.USER, null, null, limit = 50, offset = 0) } returns
            listOf(
                McpFixtures.executionRecord(executionId = UUID.randomUUID()),
                McpFixtures.executionRecord(executionId = UUID.randomUUID(), executedBy = McpFixtures.OTHER_USER),
            )

        val hits = ExecutionsListTool(executions).call(McpArguments(emptyMap()), ctx) as List<*>

        hits.map { (it as Map<*, *>)["executed_by"] } shouldContainExactly listOf(McpFixtures.USER.toString())
    }

    @Test
    fun `a scheduled run is readable through executions_get without read_all (#250 R3)`() {
        val fired = McpFixtures.executionRecord(executedBy = McpFixtures.OTHER_USER).copy(triggeredVia = ExecutionTrigger.SCHEDULE)
        every { executions.findById(any(), McpFixtures.EXECUTION_ID) } returns fired

        @Suppress("UNCHECKED_CAST")
        val payload =
            ExecutionsGetTool(executions).call(
                McpArguments(mapOf("execution_id" to McpFixtures.EXECUTION_ID.toString())),
                ctx,
            ) as Map<String, Any?>

        payload["triggered_via"] shouldBe "SCHEDULE"
    }

    @Test
    fun `list by pipeline shows every user's executions to an admin`() {
        every { executions.findAll(any(), McpFixtures.PIPELINE_ID, null, limit = 50, offset = 0) } returns
            listOf(
                McpFixtures.executionRecord(),
                McpFixtures.executionRecord(executionId = UUID.randomUUID(), executedBy = McpFixtures.OTHER_USER),
            )

        val all =
            ExecutionsListTool(executions).call(
                McpArguments(mapOf("pipeline_id" to McpFixtures.PIPELINE_ID.toString())),
                McpFixtures.ctx(workspace = McpFixtures.WORKSPACE_ADMIN),
            ) as List<*>

        all.size shouldBe 2
    }

    @Test
    fun `get returns metadata with parsed parameters and node stats, and no rows`() {
        every { executions.findById(any(), McpFixtures.EXECUTION_ID) } returns McpFixtures.executionRecord()

        @Suppress("UNCHECKED_CAST")
        val payload =
            ExecutionsGetTool(executions).call(
                McpArguments(mapOf("execution_id" to McpFixtures.EXECUTION_ID.toString())),
                ctx,
            ) as Map<String, Any?>

        assertAll(
            { payload["status"] shouldBe "SUCCESS" },
            { payload["triggered_via"] shouldBe "MCP" },
            { payload["duration_ms"] shouldBe 2_000L },
            { McpTools.readTree(payload["parameters"].toString())["month"].asText() shouldBe "2026-07" },
            { McpTools.readTree(payload["node_stats"].toString())[0]["node_id"].asText() shouldBe "fetch" },
            { payload.containsKey("rows") shouldBe false },
        )
    }

    @Test
    fun `get on a FAILED execution returns the full failure record verbatim`() {
        // 057/T85: the error object an agent reads must be the one the run produced — node
        // context, rendered SQL and the exception chain — with the root cause at the END of
        // caused_by. Nothing is rebuilt or filtered on the way out.
        val errorJson =
            """
            {"code":"pipeline.node.datasource_connection_failed",
             "message":"Failed to initialize pool",
             "details":{"phase":"connect"},
             "correlation_id":"${McpFixtures.CORRELATION_ID}",
             "node":{"id":"stage_daily_trips","type":"DQL","datasource":"sample-trips","dialect":"POSTGRES",
                     "template":"sample_trips_daily.sql","template_version":1},
             "sql":"SELECT * FROM trips WHERE borough = :borough",
             "exception":{"class":"java.lang.RuntimeException","message":"Failed to initialize pool",
                          "frames":["Boom.f0(Boom.kt:1)"],
                          "caused_by":[{"class":"org.postgresql.util.PSQLException",
                                        "message":"FATAL: password authentication failed for user \"dp_demo_ro\""}]}}
            """.trimIndent()
        every { executions.findById(any(), McpFixtures.EXECUTION_ID) } returns
            McpFixtures.executionRecord(status = ExecutionStatus.FAILED).copy(
                failedNodeId = "stage_daily_trips",
                errorJson = errorJson,
                resultRowCount = null,
            )

        @Suppress("UNCHECKED_CAST")
        val payload =
            ExecutionsGetTool(executions).call(
                McpArguments(mapOf("execution_id" to McpFixtures.EXECUTION_ID.toString())),
                ctx,
            ) as Map<String, Any?>

        val error = McpTools.readTree(payload["error"].toString())
        assertAll(
            { error["code"].asText() shouldBe "pipeline.node.datasource_connection_failed" },
            { error["correlation_id"].asText() shouldBe McpFixtures.CORRELATION_ID.toString() },
            { error["node"]["datasource"].asText() shouldBe "sample-trips" },
            { error["sql"].asText() shouldBe "SELECT * FROM trips WHERE borough = :borough" },
            { error["exception"]["class"].asText() shouldBe "java.lang.RuntimeException" },
            { error["exception"]["caused_by"][0]["class"].asText() shouldBe "org.postgresql.util.PSQLException" },
        )
    }

    @Test
    fun `another user's execution is invisible, reported as not found`() {
        every { executions.findById(any(), McpFixtures.EXECUTION_ID) } returns
            McpFixtures.executionRecord(executedBy = McpFixtures.OTHER_USER)

        shouldThrow<DatapipelinesException> {
            ExecutionsGetTool(executions).call(McpArguments(mapOf("execution_id" to McpFixtures.EXECUTION_ID.toString())), ctx)
        }.code shouldBe PipelineErrorCodes.Result.EXECUTION_NOT_FOUND
    }

    @Test
    fun `an admin may read another user's execution`() {
        every { executions.findById(any(), McpFixtures.EXECUTION_ID) } returns
            McpFixtures.executionRecord(executedBy = McpFixtures.OTHER_USER)

        @Suppress("UNCHECKED_CAST")
        val payload =
            ExecutionsGetTool(executions).call(
                McpArguments(mapOf("execution_id" to McpFixtures.EXECUTION_ID.toString())),
                McpFixtures.ctx(workspace = McpFixtures.WORKSPACE_ADMIN),
            ) as Map<String, Any?>

        payload["executed_by"] shouldBe McpFixtures.OTHER_USER.toString()
    }

    @Test
    fun `list omits and get refuses executions denied by live result policy`() {
        val deniedId = UUID.randomUUID()
        val allowedId = UUID.randomUUID()
        val deniedPins =
            ResultAccessPins(
                McpFixtures.USER,
                McpFixtures.USER,
                McpFixtures.WORKSPACE_ID,
                ResultAudience.WORKSPACE,
                "MCP",
                "/pipelines/{id}/execute",
                "op",
                1,
                policyGranted = true,
            )
        val denied = McpFixtures.executionRecord(executionId = deniedId).copy(resultAccess = deniedPins, resultReferenceRequired = true)
        val allowed = McpFixtures.executionRecord(executionId = allowedId)
        val bindings = mockk<ResultBindings>()
        every { bindings.locate(deniedId) } returns ResultLocation.Admitted(deniedId, deniedPins, referenceRequired = true)
        val denyingSharing =
            object : ResultSharingProvider {
                override fun grant(
                    request: co.datapipelines.executor.ExecuteRequest,
                    values: Map<String, Any?>,
                ): co.datapipelines.executor.ResultSharingGrant? = null

                override fun currentGenerations(grant: co.datapipelines.executor.ResultSharingGrant): Map<String, Long> = emptyMap()

                override fun authorize(
                    binding: co.datapipelines.executor.ExecutionResultBinding,
                    reader: co.datapipelines.executor.ResultReader,
                ) = co.datapipelines.executor.ResultAccessDecision.DENIED

                override fun authorize(
                    executionId: UUID,
                    pins: ResultAccessPins,
                    reader: co.datapipelines.executor.ResultReader,
                ) = co.datapipelines.executor.ResultAccessDecision.DENIED
            }
        val results = ExecutionResults(mockk(), bindings, ResultRetentionPolicy(ResultConfig()), sharing = denyingSharing)
        every { executions.findVisible(any(), McpFixtures.USER, null, null, limit = any(), offset = 0) } returns listOf(denied, allowed)
        every { executions.findById(any(), deniedId) } returns denied

        val listed = ExecutionsListTool(executions, results).call(McpArguments(mapOf("limit" to 1)), ctx) as List<*>
        listed.map { (it as Map<*, *>)["execution_id"] } shouldContainExactly listOf(allowedId.toString())

        shouldThrow<DatapipelinesException> {
            ExecutionsGetTool(executions, results).call(McpArguments(mapOf("execution_id" to deniedId.toString())), ctx)
        }.code shouldBe PipelineErrorCodes.Result.EXECUTION_NOT_FOUND
    }
}
