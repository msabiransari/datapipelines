package co.datapipelines.mcp

import co.datapipelines.pipeline.CreateLifecycle
import co.datapipelines.pipeline.NewPipeline
import co.datapipelines.pipeline.Pipeline
import co.datapipelines.pipeline.PipelineDraftService
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineValidationException
import co.datapipelines.pipeline.PipelineValidator
import co.datapipelines.pipeline.PipelineVersionDetail
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.ValidationFailure
import co.datapipelines.pipeline.ValidationResult
import co.datapipelines.pipeline.WriteSurface
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import java.util.UUID

class PipelineAuthoringToolsTest {
    private val pipelines = mockk<PipelineRepository>()
    private val validator =
        mockk<PipelineValidator>().also {
            every { it.writesManagedLake(any(), any()) } returns false
        }

    init {
        every { pipelines.recordManagedLakeWrites(any(), any(), any(), any(), any()) } returns 1
    }

    private val ctx = McpFixtures.ctx()

    private val args =
        McpArguments(
            mapOf(
                "name" to "monthly_revenue",
                "display_name" to "Monthly Revenue",
                "description" to "Revenue by customer.",
                "parameters" to emptyMap<String, Any?>(),
                "nodes" to
                    listOf(
                        mapOf(
                            "id" to "fetch",
                            "type" to "DQL",
                            "source" to "pg-prod",
                            "template" to mapOf("id" to "revenue.sql", "version" to 1),
                            "depends_on" to emptyList<String>(),
                        ),
                    ),
            ),
        )

    private val drafts = mockk<PipelineDraftService>()

    private val guard = co.datapipelines.pipeline.AuthoringGuard(true)

    private fun createTool() = PipelinesCreateTool(McpFixtures.pipelineService(pipelines, validator, guard), pipelines)

    private fun updateTool() = PipelinesUpdateTool(McpFixtures.pipelineService(pipelines, validator, guard, drafts = drafts))

    /** The §7 draft answer shape an update returns since the lifecycle round. */
    private fun draftDetail(version: Int = 2) =
        PipelineVersionDetail(
            pipelineId = McpFixtures.PIPELINE_ID,
            version = version,
            status = PipelineVersionStatus.DRAFT,
            bodyHash = "hash-v$version",
            createdAt = java.time.Instant.EPOCH,
            createdBy = McpFixtures.USER,
            updatedBy = McpFixtures.USER,
            updatedAt = java.time.Instant.EPOCH,
        )

    @Test
    fun `create validates before storing and returns v1 as a DRAFT with no released pointer`() {
        every { validator.validateOrThrow(any(), any(), allowDraftPipelineReferences = true) } answers { firstArg() }
        val stored = slot<String>()
        val row = slot<NewPipeline>()
        // D55: the lifecycle argument is part of the expectation, so a create that asked the
        // repository for a RELEASED v1 would not match this stub at all — the mock IS the guard.
        every {
            pipelines.create(any(), capture(row), capture(stored), McpFixtures.USER, CreateLifecycle.DRAFT, WriteSurface.MCP)
        } returns McpFixtures.pipelineRecord(version = null)
        every { pipelines.findDraftDetail(any(), McpFixtures.PIPELINE_ID) } returns draftDetail(version = 1)

        @Suppress("UNCHECKED_CAST")
        val payload = createTool().call(args, ctx) as Map<String, Any?>

        @Suppress("UNCHECKED_CAST")
        val draftPointer = payload["draft"] as Map<String, Any?>
        assertAll(
            { payload["id"] shouldBe McpFixtures.PIPELINE_ID.toString() },
            { payload["version"] shouldBe 1 },
            { payload["status"] shouldBe "DRAFT" },
            { payload["current_version"] shouldBe null },
            { draftPointer["version"] shouldBe 1 },
            { draftPointer["body_hash"] shouldBe "hash-v1" },
            { payload["body_hash"] shouldBe "hash-v1" },
            { payload["owner_id"] shouldBe McpFixtures.USER.toString() },
            { row.captured.ownerId shouldBe McpFixtures.USER },
            // The stored body is the canonical serialization, with the server-set schema_version.
            { stored.captured shouldContain "\"schema_version\":1" },
            { stored.captured shouldContain "\"name\":\"monthly_revenue\"" },
            { McpTools.readTree(payload["body"].toString())["nodes"].size() shouldBe 1 },
        )
    }

    @Test
    fun `create stores the request_body declaration canonically - an empty or unknown-keyed one reads as optional`() {
        // #1100: the declaration reaches the SAVED body through the service's canonical serialization.
        every { validator.validateOrThrow(any(), any(), allowDraftPipelineReferences = true) } answers { firstArg() }
        every { pipelines.findDraftDetail(any(), McpFixtures.PIPELINE_ID) } returns draftDetail(version = 1)
        val cases =
            listOf(
                mapOf("required" to true) to """{"required":true}""",
                mapOf("required" to false) to """{"required":false}""",
                emptyMap<String, Any?>() to """{"required":false}""",
                mapOf("later_addition" to "x") to """{"required":false}""",
            )
        cases.forEach { (declaration, canonical) ->
            val stored = slot<String>()
            every {
                pipelines.create(any(), any(), capture(stored), McpFixtures.USER, CreateLifecycle.DRAFT, WriteSurface.MCP)
            } returns McpFixtures.pipelineRecord(version = null)

            createTool().call(McpArguments(args.rawMap() + mapOf("request_body" to declaration)), ctx)

            withClue("declaration $declaration") {
                McpTools.readTree(stored.captured)["request_body"] shouldBe McpTools.readTree(canonical)
            }
        }
    }

    @Test
    fun `an update without request_body stores a body without the member`() {
        every { validator.validateOrThrow(any(), any(), allowDraftPipelineReferences = true) } answers { firstArg() }
        val written = slot<Pipeline>()
        every { drafts.write(any(), McpFixtures.PIPELINE_ID, capture(written), any(), "h", McpFixtures.USER, WriteSurface.MCP) } throws
            co.datapipelines.typesystem.DatapipelinesException(PipelineErrorCodes.Execution.NOT_FOUND, "stop here", emptyMap())

        shouldThrow<co.datapipelines.typesystem.DatapipelinesException> {
            updateTool().call(
                McpArguments(args.rawMap() + mapOf("id" to McpFixtures.PIPELINE_ID.toString(), "expected_hash" to "h")),
                ctx,
            )
        }
        written.captured.requestBody shouldBe null

        shouldThrow<co.datapipelines.typesystem.DatapipelinesException> {
            updateTool().call(
                McpArguments(
                    args.rawMap() +
                        mapOf(
                            "id" to McpFixtures.PIPELINE_ID.toString(),
                            "expected_hash" to "h",
                            "request_body" to mapOf("required" to true),
                        ),
                ),
                ctx,
            )
        }
        written.captured.requestBody?.required shouldBe true
    }

    @Test
    fun `a validation failure is raised with its catalogued code and never reaches the repository`() {
        every { validator.validateOrThrow(any(), any(), allowDraftPipelineReferences = true) } throws
            PipelineValidationException(
                ValidationResult(
                    listOf(
                        ValidationFailure(
                            code = PipelineErrorCodes.Validation.UNKNOWN_DATASOURCE,
                            path = "nodes[0].source",
                            message = "Datasource 'pg-prod' is not registered.",
                        ),
                    ),
                ),
            )

        val error = shouldThrow<PipelineValidationException> { createTool().call(args, ctx) }

        error.code shouldBe PipelineErrorCodes.Validation.UNKNOWN_DATASOURCE
    }

    @Test
    fun `a body that is not even parseable is rejected before validation runs`() {
        val broken = McpArguments(args.rawMap() + mapOf("nodes" to listOf(mapOf("id" to "fetch", "type" to "SELECT"))))

        shouldThrow<PipelineValidationException> { createTool().call(broken, ctx) }
    }

    @Test
    fun `update writes the DRAFT and answers with its status, hash and pointer`() {
        every { validator.validateOrThrow(any(), any(), allowDraftPipelineReferences = true) } answers { firstArg() }
        every {
            drafts.write(any(), McpFixtures.PIPELINE_ID, any<Pipeline>(), any(), "hash-v1", McpFixtures.USER, WriteSurface.MCP)
        } returns
            PipelineDraftService.DraftWrite(
                McpFixtures.pipelineRecord(version = 1),
                draftDetail(version = 2),
                """{"schema_version":1}""",
            )

        @Suppress("UNCHECKED_CAST")
        val payload =
            updateTool().call(
                McpArguments(args.rawMap() + mapOf("id" to McpFixtures.PIPELINE_ID.toString(), "expected_hash" to "hash-v1")),
                ctx,
            ) as Map<String, Any?>

        assertAll(
            { payload["version"] shouldBe 2 },
            { payload["status"] shouldBe "DRAFT" },
            { payload["body_hash"] shouldBe "hash-v2" },
            // The agent must SEE that its work is a draft and carry this hash forward (§12).
            {
                @Suppress("UNCHECKED_CAST")
                (payload["draft"] as Map<String, Any?>)["version"] shouldBe 2
            },
            { payload["current_version"] shouldBe 1 },
        )
    }

    @Test
    fun `a no-op update answers with the RELEASED state and carries no draft pointer`() {
        every { validator.validateOrThrow(any(), any(), allowDraftPipelineReferences = true) } answers { firstArg() }
        every {
            drafts.write(any(), McpFixtures.PIPELINE_ID, any<Pipeline>(), any(), "hash-v1", McpFixtures.USER, WriteSurface.MCP)
        } returns
            PipelineDraftService.DraftWrite(
                McpFixtures.pipelineRecord(version = 1),
                draftDetail(version = 1).copy(status = PipelineVersionStatus.RELEASED, updatedBy = null, updatedAt = null),
                """{"schema_version":1}""",
            )

        @Suppress("UNCHECKED_CAST")
        val payload =
            updateTool().call(
                McpArguments(args.rawMap() + mapOf("id" to McpFixtures.PIPELINE_ID.toString(), "expected_hash" to "hash-v1")),
                ctx,
            ) as Map<String, Any?>

        // versioning §5.1: the body already equals the released one — the agent must SEE
        // status RELEASED and no draft, so it knows nothing was opened or burned.
        assertAll(
            { payload["version"] shouldBe 1 },
            { payload["status"] shouldBe "RELEASED" },
            { payload["body_hash"] shouldBe "hash-v1" },
            { payload.containsKey("draft") shouldBe false },
            { payload["current_version"] shouldBe 1 },
        )
    }

    @Test
    fun `create refuses with the catalogued code when authoring is disabled`() {
        // versioning §5.5: the MCP surface shares the guard — a promotion receiver's
        // agent gets the same catalogued refusal, not a silent success.
        val tool =
            PipelinesCreateTool(
                McpFixtures.pipelineService(pipelines, validator, co.datapipelines.pipeline.AuthoringGuard(false)),
                pipelines,
            )

        val error =
            shouldThrow<co.datapipelines.typesystem.DatapipelinesException> { tool.call(args, ctx) }
        error.code shouldBe PipelineErrorCodes.Versioning.AUTHORING_DISABLED
        error.details["config_key"] shouldBe "datapipelines.deployment.authoring-enabled"
    }

    @Test
    fun `update without expected_hash is refused by the input schema`() {
        // additionalProperties=false and required=["id","expected_hash",…] — the argument
        // reader throws for a missing required key before any repository call.
        shouldThrow<Throwable> {
            updateTool().call(McpArguments(args.rawMap() + mapOf("id" to McpFixtures.PIPELINE_ID.toString())), ctx)
        }
    }

    @Test
    fun `update of an unknown pipeline is a catalogued not-found`() {
        val id = UUID.randomUUID()
        every { validator.validateOrThrow(any(), any(), allowDraftPipelineReferences = true) } answers { firstArg() }
        every { drafts.write(any(), id, any<Pipeline>(), any(), any(), McpFixtures.USER, WriteSurface.MCP) } throws
            co.datapipelines.typesystem.DatapipelinesException(
                PipelineErrorCodes.Execution.NOT_FOUND,
                "Pipeline '$id' not found.",
                emptyMap(),
            )

        val error =
            shouldThrow<co.datapipelines.typesystem.DatapipelinesException> {
                updateTool().call(
                    McpArguments(args.rawMap() + mapOf("id" to id.toString(), "expected_hash" to "h")),
                    ctx,
                )
            }
        error.code shouldBe PipelineErrorCodes.Execution.NOT_FOUND
    }

    @Test
    fun `1158 case 5b - pipelines_update with a body that names another name is refused as immutable by the real draft write`() {
        // The REAL draft service (McpFixtures' default), not this class's mocked one: a stubbed refusal would prove the
        // envelope and not the rule.
        val realDrafts = PipelinesUpdateTool(McpFixtures.pipelineService(pipelines, validator, guard))
        every { validator.validateOrThrow(any(), any(), allowDraftPipelineReferences = true) } answers { firstArg() }
        every { pipelines.findById(any(), McpFixtures.PIPELINE_ID) } returns McpFixtures.pipelineRecord(name = "test/stored_name")

        val thrown =
            shouldThrow<PipelineValidationException> {
                realDrafts.call(
                    McpArguments(args.rawMap() + mapOf("id" to McpFixtures.PIPELINE_ID.toString(), "expected_hash" to "hash-v1")),
                    ctx,
                )
            }
        val payload = McpErrorPayload.of(thrown)

        payload.code shouldBe PipelineErrorCodes.Validation.NAME_INVALID
        payload.details.keys shouldBe setOf("failures")
        @Suppress("UNCHECKED_CAST")
        val failures = payload.details["failures"] as List<Map<String, Any?>>
        failures.size shouldBe 1
        failures.single()["code"] shouldBe PipelineErrorCodes.Validation.NAME_INVALID
        failures.single()["path"] shouldBe "name"
        failures.single()["details"] shouldBe mapOf("value" to "monthly_revenue", "reason" to "immutable")
    }
}
