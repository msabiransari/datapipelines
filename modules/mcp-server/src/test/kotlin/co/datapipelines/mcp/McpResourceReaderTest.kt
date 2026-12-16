package co.datapipelines.mcp

import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.executor.ExecutionEventRecord
import co.datapipelines.executor.ExecutionEventRepository
import co.datapipelines.executor.ExecutionRepository
import co.datapipelines.executor.ExecutionResults
import co.datapipelines.executor.ResultAccessPins
import co.datapipelines.executor.ResultAudience
import co.datapipelines.executor.ResultBindings
import co.datapipelines.executor.ResultConfig
import co.datapipelines.executor.ResultLocation
import co.datapipelines.executor.ResultRetentionPolicy
import co.datapipelines.executor.ResultSharingProvider
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.templates.TemplateVersion
import co.datapipelines.typesystem.Dialect
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.modelcontextprotocol.spec.McpError
import io.modelcontextprotocol.spec.McpSchema
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class McpResourceReaderTest {
    private val pipelines = mockk<PipelineRepository>()
    private val templates = mockk<TemplateRepository>()
    private val datasources = mockk<DatasourceRegistry>()
    private val executions = mockk<ExecutionRepository>()
    private val events = mockk<ExecutionEventRepository>()
    private val ctx = McpFixtures.ctx()

    // 120 — a REAL in-memory sink, never a strict mock: the contract is "the read is
    // recorded", and a strict double is green precisely when the call is missing (MISTAKES).
    private val auditSink = RecordingAuditSink()

    private val reader =
        McpResourceReader(
            McpFixtures.pipelineService(pipelines),
            McpFixtures.templateService(templates),
            datasources,
            executions,
            events,
            auditSink,
            McpFixtures.EVERYTHING_LENS,
            DocSetTestSupport.renderedDocSet(),
        )

    private fun contents(uri: String): McpSchema.TextResourceContents =
        reader.read(uri, ctx).contents().single() as McpSchema.TextResourceContents

    @Test
    fun `a pipeline reads as its JSON body`() {
        every { pipelines.findById(any(), McpFixtures.PIPELINE_ID) } returns McpFixtures.pipelineRecord()
        // D56: no version in the URI ⇒ the WORKING version, so the reader asks for a draft first.
        every { pipelines.findDraftDetail(any(), McpFixtures.PIPELINE_ID) } returns null
        every { pipelines.findVersionBody(any(), McpFixtures.PIPELINE_ID, 1) } returns McpFixtures.pipelineBody()

        val contents = contents(McpResourceUri.pipeline(McpFixtures.PIPELINE_ID))

        assertAll(
            { contents.mimeType() shouldBe McpResourceCatalog.MIME_JSON },
            { McpTools.readTree(contents.text())["name"].asText() shouldBe "monthly_revenue" },
        )
    }

    @Test
    fun `the skill reads as the packaged Markdown, and so does each reference`() {
        val core = contents(McpResourceUri.skill())
        val reference = contents(McpResourceUri.skillReference("templates"))

        assertAll(
            { core.mimeType() shouldBe McpResourceCatalog.MIME_MARKDOWN },
            // The BYTES, not a rendering of them: the same rendered document the tools serve
            // and `GET /skill.md` returns.
            { core.text() shouldBe DocSetTestSupport.renderedDocSet().core.markdown },
            { core.text() shouldContain "# datapipelines" },
            { reference.mimeType() shouldBe McpResourceCatalog.MIME_MARKDOWN },
            { reference.text() shouldBe DocSetTestSupport.renderedDocSet().get("templates").markdown },
            // The `.md` form someone copies out of a URL works too, and an alias of the
            // previous delivery resolves to its successor.
            { contents(McpResourceUri.skillReference("templates.md")).text() shouldBe reference.text() },
            { contents(McpResourceUri.skillReference("skill")).text() shouldBe core.text() },
            // Reading the manual touches no repository — it is workspace-independent content.
            { verify(exactly = 0) { pipelines.findById(any(), any()) } },
        )
    }

    @Test
    fun `an unknown reference is not-found, in the same shape as an unknown entity`() {
        assertAll(
            { shouldThrow<McpError> { reader.read(McpResourceUri.skillReference("nope"), ctx) } },
            // A path is not a name: nothing here concatenates caller input into a file path.
            { shouldThrow<McpError> { reader.read("datapipelines://docs/skill/../../etc/passwd", ctx) } },
            { shouldThrow<McpError> { reader.read("datapipelines://docs/other", ctx) } },
        )
    }

    @Test
    fun `a read is audited as mcp_resource_read with the uri, outcome, timing and caller`() {
        auditSink.rows.clear()
        reader.read(McpResourceUri.skill(), ctx)

        val row = auditSink.rows.single { it.event == "mcp.resource.read" }
        assertAll(
            { row.userId shouldBe McpFixtures.USER },
            { row.keyId shouldBe McpFixtures.KEY_ID },
            { row.details["uri"] shouldBe McpResourceUri.skill() },
            { row.details["outcome"] shouldBe "success" },
            { row.details["correlation_id"] shouldBe McpFixtures.CORRELATION_ID.toString() },
            { (row.details["elapsed_ms"] is Number) shouldBe true },
        )
    }

    @Test
    fun `an unknown uri records the error with its code - and still throws as before`() {
        auditSink.rows.clear()

        shouldThrow<McpError> { reader.read("datapipelines://nope", ctx) }
        val malformed = auditSink.rows.single { it.event == "mcp.resource.read" }
        assertAll(
            { malformed.details["uri"] shouldBe "datapipelines://nope" },
            { malformed.details["outcome"] shouldBe "error" },
            { malformed.details["code"] shouldBe "resource_not_found" },
        )

        shouldThrow<McpError> { reader.read(McpResourceUri.skillReference("nope"), ctx) }
        val unknownReference = auditSink.rows.last { it.event == "mcp.resource.read" }
        assertAll(
            { unknownReference.details["outcome"] shouldBe "error" },
            { unknownReference.details["code"] shouldBe "resource_not_found" },
        )
    }

    @Test
    fun `a specific pipeline version reads that version`() {
        every { pipelines.findById(any(), McpFixtures.PIPELINE_ID) } returns McpFixtures.pipelineRecord(version = 5)
        every { pipelines.findVersionBody(any(), McpFixtures.PIPELINE_ID, 2) } returns McpFixtures.pipelineBody(name = "older")

        McpTools.readTree(contents("datapipelines://pipelines/${McpFixtures.PIPELINE_ID}/versions/2").text())["name"].asText() shouldBe
            "older"
    }

    @Test
    fun `the parameters resource carries only the parameter declarations`() {
        every { pipelines.findById(any(), McpFixtures.PIPELINE_ID) } returns McpFixtures.pipelineRecord()
        every { pipelines.findDraftDetail(any(), McpFixtures.PIPELINE_ID) } returns null
        every { pipelines.findVersionBody(any(), McpFixtures.PIPELINE_ID, 1) } returns McpFixtures.pipelineBody()

        val text = contents("datapipelines://pipelines/${McpFixtures.PIPELINE_ID}/parameters").text()

        assertAll(
            { text shouldNotContain "nodes" },
            { McpTools.readTree(text).isObject shouldBe true },
        )
    }

    @Test
    fun `a template reads as its Freemarker body`() {
        // D55: the version-less template resource serves the WORKING version, so that a template
        // nobody has released yet is readable at all (§7.1).
        every { templates.findWorking(any(), "test/revenue.sql") } returns McpFixtures.template()

        val contents = contents(McpResourceUri.template("test/revenue.sql"))

        assertAll(
            { contents.mimeType() shouldBe McpResourceCatalog.MIME_FREEMARKER_SQL },
            { contents.text() shouldBe "SELECT 1" },
        )
    }

    @Test
    fun `a datasource reads without its password`() {
        every { datasources.getVisible("pg-prod", McpFixtures.WORKSPACE_ID) } returns McpFixtures.datasource()

        val text = contents(McpResourceUri.datasource("pg-prod")).text()

        assertAll(
            { text shouldContain "jdbc:postgresql" },
            { text shouldNotContain "super-secret-password" },
            { text shouldNotContain "\"password\":" },
            // The FIELD, not the word: `"credential":{"kind":"password"}` legitimately names the
            // kind, and asserting on the bare quoted word made the kind's own value look like a
            // leak (087). What must never appear is a `"password":` KEY carrying a value.
            { text shouldNotContain "\"secret\":" },
        )
    }

    @Test
    fun `the datasource collection lists every datasource without credentials`() {
        every { datasources.listVisible(null, McpFixtures.WORKSPACE_ID) } returns listOf(McpFixtures.datasource())

        val text = contents(McpResourceUri.datasources()).text()

        assertAll(
            { McpTools.readTree(text).size() shouldBe 1 },
            { text shouldNotContain "super-secret-password" },
        )
    }

    @Test
    fun `an execution reads as its metadata`() {
        every { executions.findById(any(), McpFixtures.EXECUTION_ID) } returns McpFixtures.executionRecord()

        McpTools.readTree(contents(McpResourceUri.execution(McpFixtures.EXECUTION_ID)).text())["status"].asText() shouldBe "SUCCESS"
    }

    @Test
    fun `execution events replay in SSE framing`() {
        every { executions.findById(any(), McpFixtures.EXECUTION_ID) } returns McpFixtures.executionRecord()
        every { events.findByExecution(McpFixtures.EXECUTION_ID) } returns
            listOf(
                ExecutionEventRecord(McpFixtures.EXECUTION_ID, 1, "execution_started", Instant.parse("2026-08-09T12:00:00Z"), "{}"),
                ExecutionEventRecord(McpFixtures.EXECUTION_ID, 2, "pipeline_completed", Instant.parse("2026-08-09T12:00:02Z"), "{}"),
            )

        val contents = contents("datapipelines://executions/${McpFixtures.EXECUTION_ID}/events")

        assertAll(
            { contents.mimeType() shouldBe "text/event-stream" },
            { contents.text() shouldContain "id: 1\nevent: execution_started\ndata: {}" },
            { contents.text() shouldContain "event: pipeline_completed" },
        )
    }

    @Test
    fun `another user's execution and its events are not readable`() {
        every { executions.findById(any(), McpFixtures.EXECUTION_ID) } returns
            McpFixtures.executionRecord(executedBy = McpFixtures.OTHER_USER)

        assertAll(
            { shouldThrow<McpError> { reader.read(McpResourceUri.execution(McpFixtures.EXECUTION_ID), ctx) } },
            { shouldThrow<McpError> { reader.read("datapipelines://executions/${McpFixtures.EXECUTION_ID}/events", ctx) } },
        )
    }

    @Test
    fun `a specific template version reads that version's body`() {
        every { templates.lookupVersion(any(), "test/revenue.sql", 2) } returns
            TemplateVersion(
                id = "test/revenue.sql",
                version = 2,
                dialect = Dialect.POSTGRES,
                isLibrary = false,
                imports = emptyList(),
                body = "SELECT 2",
                createdAt = Instant.parse("2026-08-01T00:00:00Z"),
                createdBy = McpFixtures.USER,
            )

        val contents = contents("datapipelines://templates/test/revenue.sql/versions/2")

        assertAll(
            { contents.text() shouldBe "SELECT 2" },
            { contents.mimeType() shouldBe McpResourceCatalog.MIME_FREEMARKER_SQL },
        )
    }

    /**
     * F3, re-keyed by #215: the resource read path asserts the ROLE's read permission for the
     * family rather than assuming it. A promoter reads no executions (D5), so its key cannot read
     * one through the resource surface either — refused before the repository is asked.
     */
    @Test
    fun `a promoter's key cannot read an execution resource`() {
        val promoter =
            McpFixtures.principal(
                workspace =
                    co.datapipelines.auth.WorkspaceContext(
                        McpFixtures.WORKSPACE_ID,
                        "acme",
                        co.datapipelines.auth.WorkspaceRole.PROMOTER,
                    ),
            )
        val error =
            shouldThrow<McpError> {
                reader.read(McpResourceUri.execution(McpFixtures.EXECUTION_ID), McpToolContext(promoter, McpFixtures.CORRELATION_ID))
            }

        assertAll(
            { error.jsonRpcError.code() shouldBe McpArguments.FORBIDDEN },
            { error.jsonRpcError.message() shouldContain "auth.role_required" },
            { verify(exactly = 0) { executions.findById(any(), any()) } },
        )
    }

    @Test
    fun `an unknown uri is a resource-not-found protocol error`() {
        shouldThrow<McpError> { reader.read("datapipelines://users/1", ctx) }
    }

    @Test
    fun `an unknown entity is a resource-not-found protocol error`() {
        every { templates.findWorking(any(), "nope") } returns null

        shouldThrow<McpError> { reader.read(McpResourceUri.template("nope"), ctx) }
    }

    @Test
    fun `every advertised template uri parses and reads - listed is never unreadable`() {
        // A2 / 077: a template id is a PATH (mandatory folder since 077), so the catalog's
        // advertised URIs carry slashes — including the trap shape, a folder named `versions`.
        // The pre-077 parser answered every one of these with not-found. Paging the catalog
        // and reading back each URI through the production parser is what keeps "listed"
        // and "readable" from drifting apart again.
        val advertised =
            listOf(
                McpFixtures.template(id = "nyc/mobility/daily_by_zone.sql"),
                McpFixtures.template(id = "acme/versions/report.sql"),
                McpFixtures.template(id = "a/b/c/d/e/deep.sql"),
            )
        advertised.forEach { template -> every { templates.findWorking(any(), template.id) } returns template }
        every { templates.list(any(), any(), any(), any(), any(), any()) } returns advertised
        every { pipelines.findAll(any(), null) } returns emptyList()
        every { datasources.listVisible(null, McpFixtures.WORKSPACE_ID) } returns emptyList()
        every { executions.findVisible(any(), any(), any(), any(), any(), any(), any(), any()) } returns emptyList()

        val catalog =
            McpResourceCatalog(
                McpFixtures.pipelineService(pipelines),
                McpFixtures.templateService(templates),
                datasources,
                executions,
                McpFixtures.EVERYTHING_LENS,
                Clock.fixed(Instant.parse("2026-08-09T12:00:00Z"), ZoneOffset.UTC),
                docSet = DocSetTestSupport.minimalDocSet(),
            )
        val templateUris =
            catalog
                .list(ctx, null)
                .resources
                .map { it.uri() }
                .filter { it.startsWith("datapipelines://templates/") }

        templateUris.size shouldBe advertised.size
        templateUris.forEach { uri ->
            withClue(uri) {
                McpResourceUri.parse(uri).shouldNotBeNull()
                contents(uri).text() shouldBe "SELECT 1"
            }
        }
    }

    @Test
    fun `execution and events resources refuse runs denied by live result policy`() {
        val deniedId = java.util.UUID.randomUUID()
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
        val bindings = mockk<ResultBindings>()
        every { bindings.locate(deniedId) } returns ResultLocation.Admitted(deniedId, deniedPins, referenceRequired = true)
        every { executions.findById(any(), deniedId) } returns denied
        val results = ExecutionResults(mockk(), bindings, ResultRetentionPolicy(ResultConfig()), sharing = ResultSharingProvider.NONE)
        val filteredReader =
            McpResourceReader(
                McpFixtures.pipelineService(pipelines),
                McpFixtures.templateService(templates),
                datasources,
                executions,
                events,
                auditSink,
                McpFixtures.EVERYTHING_LENS,
                DocSetTestSupport.renderedDocSet(),
                results,
            )

        shouldThrow<McpError> { filteredReader.read(McpResourceUri.execution(deniedId), ctx) }
        shouldThrow<McpError> { filteredReader.read("${McpResourceUri.execution(deniedId)}/events", ctx) }
        verify(exactly = 0) { events.findByExecution(deniedId) }
    }
}

/** One audit row as the sink received it (120). */
private data class AuditRow(
    val event: String,
    val userId: java.util.UUID?,
    val keyId: String?,
    val details: Map<String, Any?>,
)

/** The in-memory [AuditEventSink] that records instead of mocking — the effect is the assertion. */
private class RecordingAuditSink : co.datapipelines.auth.AuditEventSink {
    val rows = mutableListOf<AuditRow>()

    override fun log(
        event: String,
        userId: java.util.UUID?,
        keyId: String?,
        sourceIp: String?,
        userAgent: String?,
        details: Map<String, Any?>,
    ) {
        rows += AuditRow(event, userId, keyId, details)
    }
}
