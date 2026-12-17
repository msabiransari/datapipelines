package co.datapipelines.templates

import co.datapipelines.pipeline.OrgContext
import co.datapipelines.pipeline.PipelineDeserializer
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineVersionDetail
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.ReadLens
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.templates.NodeSqlResolution.ParameterRejected
import co.datapipelines.typesystem.DatapipelinesException
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

/**
 * [NodeSqlResolver] — the six resolution states (032's contract, extracted), the E5 version
 * default (draft-if-exists, else current released), and the 042 `:name` bind gate. The web
 * controller test covers the SAME engine end-to-end through the partial's model states; this
 * suite owns the version rule and the bind translation, which the controller never exercised.
 */
class NodeSqlResolverTest {
    private val pipelines = mockk<PipelineRepository>()
    private val templates = mockk<TemplateRepository>()
    private val engines = mockk<WorkspaceTemplateEngines>()
    private val engine = mockk<TemplateEngine>()
    private val resolver = NodeSqlResolver(pipelines, templates, engines, OrgContext.DEFAULTS)
    private val mapper = ObjectMapper()

    private val workspaceId = UUID.randomUUID()
    private val pipelineId = UUID.randomUUID()

    /** v1 RELEASED (the pipeline's current_version), v2 DRAFT — the E5 shape. */
    private val released = detail(1, PipelineVersionStatus.RELEASED)
    private val draft = detail(2, PipelineVersionStatus.DRAFT)

    private val draftBody =
        """
        {
          "schema_version": 1,
          "name": "fixture",
          "display_name": "Fixture",
          "description": "",
          "settings": {"tempdb": {"engine": "H2"}},
          "parameters": {
            "start_date": {"type": "DATE", "required": true},
            "limit": {"type": "INTEGER", "required": false, "default": 100}
          },
          "nodes": [
            {"id": "fetch", "type": "DQL", "source": "sample-trips",
             "template": {"id": "test/fetch.sql", "version": 1}, "depends_on": []},
            {"id": "run_child", "type": "PIPELINE", "pipeline": {"name": "child_pipe", "version": 3}, "depends_on": []}
          ]
        }
        """.trimIndent()

    private val releasedBody =
        draftBody.replace("\"id\": \"fetch\"", "\"id\": \"fetch_v1_renamed\"")

    @BeforeEach
    fun wire() {
        every { pipelines.findCurrentVersionDetail(workspaceId, pipelineId) } returns released
        every { pipelines.findDraftDetail(workspaceId, pipelineId) } returns draft
        every { pipelines.findVersionBody(workspaceId, pipelineId, 1) } returns releasedBody
        every { pipelines.findVersionBody(workspaceId, pipelineId, 2) } returns draftBody
        every { engines.engineFor(workspaceId) } returns engine
        every { templates.lookupVersion(workspaceId, "test/fetch.sql", 1) } returns version("test/fetch.sql")
    }

    @Test
    fun `E5 - absent version prefers the DRAFT over the released current`() {
        every { engine.render(TemplateRef("test/fetch.sql", 1), any(), any()) } returns "SELECT 1"

        val outcome = resolver.resolve(workspaceId, pipelineId, "fetch", null, null, ReadLens.Everything, ReadLens.Everything)

        (outcome as NodeSqlResolution.Rendered).version shouldBe draft
    }

    @Test
    fun `E5 - with no draft the released current version resolves`() {
        every { pipelines.findDraftDetail(workspaceId, pipelineId) } returns null
        every { engine.render(TemplateRef("test/fetch.sql", 1), any(), any()) } returns "SELECT 1"

        val outcome = resolver.resolve(workspaceId, pipelineId, "fetch_v1_renamed", null, null, ReadLens.Everything, ReadLens.Everything)

        (outcome as NodeSqlResolution.Rendered).version shouldBe released
    }

    @Test
    fun `E5 - an explicit version wins over the draft, and an unknown one is NoSuchElement`() {
        every { pipelines.findVersionDetail(workspaceId, pipelineId, 1) } returns released
        every { pipelines.findVersionDetail(workspaceId, pipelineId, 9) } returns null
        every { engine.render(TemplateRef("test/fetch.sql", 1), any(), any()) } returns "SELECT 1"

        val explicit = resolver.resolve(workspaceId, pipelineId, "fetch_v1_renamed", 1, null, ReadLens.Everything, ReadLens.Everything)
        (explicit as NodeSqlResolution.Rendered).version shouldBe released

        shouldThrow<NoSuchElementException> {
            resolver.resolve(workspaceId, pipelineId, "fetch", 9, null, ReadLens.Everything, ReadLens.Everything)
        }
    }

    @Test
    fun `178b - under a narrowing pipeline lens the draft does not exist - the release renders, an explicit DRAFT is NoSuchElement`() {
        val narrowing = ReadLens.Only(setOf("fixture"))
        every { pipelines.findVersionDetail(workspaceId, pipelineId, 2) } returns draft
        every { pipelines.findVersionDetail(workspaceId, pipelineId, 1) } returns released
        every { engine.render(TemplateRef("test/fetch.sql", 1), any(), any()) } returns "SELECT 1"

        // The E5 default is the RELEASE, never the draft — `findDraftDetail` is not even asked.
        val outcome = resolver.resolve(workspaceId, pipelineId, "fetch_v1_renamed", null, null, narrowing, ReadLens.Everything)
        (outcome as NodeSqlResolution.Rendered).version shouldBe released
        io.mockk.verify(exactly = 0) { pipelines.findDraftDetail(workspaceId, pipelineId) }

        // An explicit DRAFT version is exactly an unknown one: the same exception, no status by number.
        shouldThrow<NoSuchElementException> { resolver.resolve(workspaceId, pipelineId, "fetch", 2, null, narrowing, ReadLens.Everything) }
        resolver.resolve(workspaceId, pipelineId, "fetch_v1_renamed", 1, null, narrowing, ReadLens.Everything)::class shouldBe
            NodeSqlResolution.Rendered::class
    }

    @Test
    fun `178b - under a narrowing template lens a hidden or DRAFT pinned template is TemplateMissing, never rendered`() {
        every { pipelines.findDraftDetail(workspaceId, pipelineId) } returns null
        every { engine.render(TemplateRef("test/fetch.sql", 1), any(), any()) } returns "SELECT 1"

        val hidden = resolver.resolve(workspaceId, pipelineId, "fetch_v1_renamed", null, null, ReadLens.Everything, ReadLens.NOTHING)
        hidden::class shouldBe NodeSqlResolution.TemplateMissing::class

        every { templates.lookupVersion(workspaceId, "test/fetch.sql", 1) } returns
            version("test/fetch.sql").copy(status = PipelineVersionStatus.DRAFT)
        val draftPin =
            resolver.resolve(
                workspaceId,
                pipelineId,
                "fetch_v1_renamed",
                null,
                null,
                ReadLens.Everything,
                ReadLens.Only(setOf("test/fetch.sql")),
            )
        draftPin::class shouldBe NodeSqlResolution.TemplateMissing::class
        io.mockk.verify(exactly = 0) { engine.render(any(), any(), any()) }
    }

    @Test
    fun `the rendered SQL carries both the name form and the positional bind translation`() {
        every { engine.render(TemplateRef("test/fetch.sql", 1), any(), any()) } returns
            "SELECT * FROM t WHERE d = :start_date AND n < :limit"

        val outcome =
            resolver.resolve(
                workspaceId,
                pipelineId,
                "fetch",
                null,
                mapOf(
                    "start_date" to mapper.readTree("\"2026-09-01\""),
                    "limit" to mapper.readTree("5"),
                ),
                ReadLens.Everything,
                ReadLens.Everything,
            ) as NodeSqlResolution.Rendered

        assertAll(
            { outcome.sql shouldBe "SELECT * FROM t WHERE d = :start_date AND n < :limit" },
            { outcome.positionalSql shouldBe "SELECT * FROM t WHERE d = ? AND n < ?" },
            { outcome.bindValues shouldBe listOf(java.time.LocalDate.parse("2026-09-01"), 5) },
            { outcome.sampledParameters shouldBe emptyList<String>() },
        )
    }

    @Test
    fun `a rendered name the context does not declare fails loudly before anything executes`() {
        every { engine.render(TemplateRef("test/fetch.sql", 1), any(), any()) } returns
            "SELECT * FROM t WHERE d = :start_date AND x = :not_declared"

        val thrown =
            shouldThrow<DatapipelinesException> {
                resolver.resolve(
                    workspaceId,
                    pipelineId,
                    "fetch",
                    null,
                    mapOf("start_date" to mapper.readTree("\"2026-09-01\"")),
                    ReadLens.Everything,
                    ReadLens.Everything,
                )
            }

        thrown.code shouldBe co.datapipelines.pipeline.PipelineErrorCodes.Node.SQL_PARAMETER_MISSING
    }

    @Test
    fun `an unsupplied required parameter renders from the sample context and is labelled`() {
        every { engine.render(TemplateRef("test/fetch.sql", 1), any(), any()) } returns "SELECT 1"

        val outcome =
            resolver.resolve(
                workspaceId,
                pipelineId,
                "fetch",
                null,
                null,
                ReadLens.Everything,
                ReadLens.Everything,
            ) as NodeSqlResolution.Rendered

        outcome.sampledParameters shouldBe listOf("start_date")
    }

    @Test
    fun `a supplied override failing coercion rejects and renders nothing`() {
        val outcome =
            resolver.resolve(
                workspaceId,
                pipelineId,
                "fetch",
                null,
                mapOf("limit" to mapper.readTree("\"5\"")),
                ReadLens.Everything,
                ReadLens.Everything,
            ) as ParameterRejected

        outcome.failures.single().parameter shouldBe "limit"
        io.mockk.verify(exactly = 0) { engine.render(any(), any(), any()) }
    }

    @Test
    fun `the non-rendered states survive the extraction`() {
        resolver.resolve(workspaceId, pipelineId, "no_such_node", null, null, ReadLens.Everything, ReadLens.Everything)::class shouldBe
            NodeSqlResolution.NodeMissing::class

        val child =
            resolver.resolve(
                workspaceId,
                pipelineId,
                "run_child",
                null,
                null,
                ReadLens.Everything,
                ReadLens.Everything,
            ) as NodeSqlResolution.ChildPipeline
        child.childName shouldBe "child_pipe"
        child.childVersion shouldBe 3

        every { templates.lookupVersion(workspaceId, "test/fetch.sql", 1) } returns null
        resolver.resolve(workspaceId, pipelineId, "fetch", null, null, ReadLens.Everything, ReadLens.Everything)::class shouldBe
            NodeSqlResolution.TemplateMissing::class

        every { templates.lookupVersion(workspaceId, "test/fetch.sql", 1) } returns version("test/fetch.sql")
        every { engine.render(TemplateRef("test/fetch.sql", 1), any(), any()) } throws
            TemplateRenderException("undefined variable: nope", TemplateRef("test/fetch.sql", 1))
        val failed =
            resolver.resolve(
                workspaceId,
                pipelineId,
                "fetch",
                null,
                null,
                ReadLens.Everything,
                ReadLens.Everything,
            ) as NodeSqlResolution.RenderFailed
        failed.message shouldContain "undefined variable"
    }

    // ------------------------------------------------------------------ the deployment's values (#1245)

    @Test
    fun `an org key and a platform key bind with no declaration, from the deployment's own zone and one clock reading`() {
        // 23:30 UTC on the 14th is already the 15th in Auckland: a date taken from the host's clock or from UTC is wrong here.
        val clock = Clock.fixed(Instant.parse("2026-08-14T23:30:00Z"), ZoneOffset.UTC)
        every { engine.render(TemplateRef("test/fetch.sql", 1), any(), any()) } returns
            "SELECT * FROM t WHERE r = :org_region AND d = :current_date AND at <= :current_timestamp AND s >= :start_date"
        val aucklandDay = LocalDate.parse("2026-08-15")

        listOf(mapOf("start_date" to mapper.readTree("\"2026-09-01\"")), null).forEach { inputs ->
            val outcome = regional(clock = clock).rendered(inputs)

            outcome.bindValues.take(3) shouldBe listOf("EU", aucklandDay, clock.instant())
            outcome.sampledParameters shouldBe if (inputs == null) listOf("start_date") else emptyList()
        }
    }

    @Test
    fun `a directive reads the same values the binds do`() {
        val real = WorkspaceTemplateEngines(templates, 16, 5_000, 1_000_000)
        every { templates.lookupVersion(workspaceId, "test/fetch.sql", 1) } returns
            version("test/fetch.sql").copy(body = "<#if org_region == \"EU\">SELECT :org_region<#else>SELECT 0</#if>")

        val outcome = regional(engines = real).rendered(null)

        outcome.sql shouldBe "SELECT :org_region"
        outcome.bindValues shouldBe listOf("EU")
        // The deployment without the key cannot render it, and says so rather than answering another deployment's value.
        NodeSqlResolver(pipelines, templates, real, OrgContext.DEFAULTS)
            .resolve(workspaceId, pipelineId, "fetch", null, null, ReadLens.Everything, ReadLens.Everything)::class shouldBe
            NodeSqlResolution.RenderFailed::class
    }

    @Test
    fun `a declared parameter shadows the org key - supplied, defaulted or sampled`() {
        every { engine.render(TemplateRef("test/fetch.sql", 1), any(), any()) } returns "SELECT :org_region"
        declare("\"org_region\": {\"type\": \"INTEGER\", \"required\": false, \"default\": 7}")

        regional().rendered(mapOf("start_date" to mapper.readTree("\"2026-09-01\""))).bindValues shouldBe listOf(7)
        regional()
            .rendered(mapOf("start_date" to mapper.readTree("\"2026-09-01\""), "org_region" to mapper.readTree("9")))
            .bindValues shouldBe listOf(9)
        // start_date unsupplied: the sample context, where the declared default still beats the deployment's value.
        regional().rendered(null).bindValues shouldBe listOf(7)
    }

    @Test
    fun `a key a node of the pipeline writes is never answered with the deployment's value`() {
        // The run reads the writer's value there; a single-node preview has not run it, so the key stays missing.
        every { engine.render(TemplateRef("test/fetch.sql", 1), any(), any()) } returns "SELECT :org_region"
        every { pipelines.findVersionBody(workspaceId, pipelineId, 2) } returns
            draftBody.replace(
                "\"nodes\": [",
                "\"nodes\": [{\"id\": \"w\", \"type\": \"CALCULATOR\", \"kind\": \"if_null\", \"context_key\": \"org_region\"," +
                    " \"inputs\": {\"value\": \"a\", \"default\": \"b\"}, \"depends_on\": []},",
            )

        val thrown =
            shouldThrow<DatapipelinesException> {
                regional().rendered(mapOf("start_date" to mapper.readTree("\"2026-09-01\"")))
            }

        thrown.code shouldBe co.datapipelines.pipeline.PipelineErrorCodes.Node.SQL_PARAMETER_MISSING
    }

    @Test
    fun `#1291 an unstored pipeline renders over the caller's registry and engine - no pipeline or template row is read`() {
        val staged = version("test/fetch.sql").copy(body = "SELECT :start_date, :limit, :org_region")
        val overlay =
            object : TemplateRegistry {
                override fun lookup(
                    id: String,
                    version: Int,
                ) = staged.takeIf { id == it.id && version == it.version }

                override fun existsId(id: String) = id == staged.id
            }
        val noRows = mockk<PipelineRepository>()
        val noTemplates = mockk<TemplateRepository>()
        val noEngines = mockk<WorkspaceTemplateEngines>()
        val deployment = OrgContext.ofValues(OrgContext.DEFAULTS.values + ("org_region" to "EU"))

        val outcome =
            WorkspaceTemplateEngines(noTemplates, 16, 5_000, 1_000_000).engineOver(overlay).use { engine ->
                NodeSqlResolver(noRows, noTemplates, noEngines, deployment)
                    .resolveUnstored(released, PipelineDeserializer().readOrThrow(draftBody), "fetch", overlay, engine)
            } as NodeSqlResolution.Rendered

        outcome.positionalSql shouldBe "SELECT ?, ?, ?"
        outcome.sampledParameters shouldBe listOf("start_date")
        outcome.bindValues.drop(1) shouldBe listOf(100, "EU")
        NodeSqlResolver(noRows, noTemplates, noEngines, deployment)
            .resolveUnstored(
                released,
                PipelineDeserializer().readOrThrow(draftBody.replace("test/fetch.sql", "test/gone.sql")),
                "fetch",
                overlay,
                engine,
            )::class shouldBe NodeSqlResolution.TemplateMissing::class
    }

    // --------------------------------------------------------- writer-key sampling opt-in (#1256)

    @Test
    fun `opted in with no required parameters, writer keys render and bind samples while optional parameters stay null`() {
        val real = WorkspaceTemplateEngines(templates, 16, 5_000, 1_000_000)
        every { templates.lookupVersion(workspaceId, "test/fetch.sql", 1) } returns
            version("test/fetch.sql").copy(
                body = "<#assign q = run_fiscal_quarter><#assign s = script_out>SELECT :run_fiscal_quarter, :script_out, :opt_label",
            )
        every { pipelines.findVersionBody(workspaceId, pipelineId, 2) } returns writerDraftBody()

        val outcome =
            NodeSqlResolver(pipelines, templates, real, OrgContext.DEFAULTS)
                .resolve(workspaceId, pipelineId, "fetch", null, null, ReadLens.Everything, ReadLens.Everything, sampleWriterKeys = true)
                as NodeSqlResolution.Rendered

        assertAll(
            { outcome.bindValues shouldBe listOf(1, "sample", null) },
            { outcome.contextValues["run_fiscal_quarter"] shouldBe 1 },
            { outcome.contextValues["script_out"] shouldBe "sample" },
            { outcome.contextValues.containsKey("opt_label") shouldBe true },
            { outcome.contextValues["opt_label"] shouldBe null },
            { outcome.sampledParameters shouldBe emptyList<String>() },
        )
    }

    @Test
    fun `opted in, a writer key named like an active org key binds the writer sample and never the org value`() {
        every { engine.render(TemplateRef("test/fetch.sql", 1), any(), any()) } returns "SELECT :org_locale, :org_currency_code"
        every { pipelines.findVersionBody(workspaceId, pipelineId, 2) } returns
            writerDraftBody(calculatorKey = OrgContext.LOCALE, scriptKey = OrgContext.CURRENCY_CODE)

        val configured =
            OrgContext.ofValues(
                OrgContext.DEFAULTS.values + mapOf(OrgContext.LOCALE to "ar-AE", OrgContext.CURRENCY_CODE to "AED"),
            )
        val absent =
            OrgContext.ofValues(
                OrgContext.DEFAULTS.values + mapOf(OrgContext.LOCALE to "ar-AE"),
            )

        listOf(configured, absent).forEach { org ->
            val outcome =
                NodeSqlResolver(pipelines, templates, engines, org)
                    .resolve(
                        workspaceId,
                        pipelineId,
                        "fetch",
                        null,
                        null,
                        ReadLens.Everything,
                        ReadLens.Everything,
                        sampleWriterKeys = true,
                    ) as NodeSqlResolution.Rendered

            assertAll(
                { outcome.bindValues shouldBe listOf(1, "sample") },
                { outcome.contextValues[OrgContext.LOCALE] shouldBe 1 },
                { outcome.contextValues[OrgContext.CURRENCY_CODE] shouldBe "sample" },
                { outcome.sampledParameters shouldBe emptyList<String>() },
            )
        }
    }

    @Test
    fun `opted in, a supplied writer key value wins over its sample`() {
        every { engine.render(TemplateRef("test/fetch.sql", 1), any(), any()) } returns "SELECT :run_fiscal_quarter, :script_out"
        every { pipelines.findVersionBody(workspaceId, pipelineId, 2) } returns writerDraftBody()

        val outcome =
            resolver.resolve(
                workspaceId,
                pipelineId,
                "fetch",
                null,
                mapOf(
                    "run_fiscal_quarter" to mapper.readTree("4"),
                    "script_out" to mapper.readTree("\"override\""),
                ),
                ReadLens.Everything,
                ReadLens.Everything,
                sampleWriterKeys = true,
            ) as NodeSqlResolution.Rendered

        outcome.bindValues shouldBe listOf(4, "override")
        outcome.sampledParameters shouldBe emptyList<String>()
    }

    @Test
    fun `without opt-in, an unsupplied calculator or script key still fails sql_parameter_missing`() {
        every { engine.render(TemplateRef("test/fetch.sql", 1), any(), any()) } returns "SELECT :run_fiscal_quarter, :script_out"
        every { pipelines.findVersionBody(workspaceId, pipelineId, 2) } returns writerDraftBody()

        val thrown =
            shouldThrow<DatapipelinesException> {
                resolver.resolve(workspaceId, pipelineId, "fetch", null, null, ReadLens.Everything, ReadLens.Everything)
            }

        thrown.code shouldBe co.datapipelines.pipeline.PipelineErrorCodes.Node.SQL_PARAMETER_MISSING
    }

    private fun writerDraftBody(
        calculatorKey: String = "run_fiscal_quarter",
        scriptKey: String = "script_out",
    ): String =
        """
        {
          "schema_version": 1,
          "name": "fixture_writers",
          "display_name": "Fixture Writers",
          "description": "",
          "settings": {"tempdb": {"engine": "H2"}},
          "parameters": {
            "opt_label": {"type": "STRING", "required": false}
          },
          "nodes": [
            {"id": "quarter", "type": "CALCULATOR", "kind": "fiscal_quarter", "context_key": "$calculatorKey",
             "inputs": {"date": "2026-12-11", "fiscal_start": "09-15"}, "depends_on": []},
            {"id": "script", "type": "SCRIPT", "template": {"id": "test/tx.jsonata", "version": 1},
             "context_key": "$scriptKey", "depends_on": []},
            {"id": "fetch", "type": "DQL", "source": "sample-trips",
             "template": {"id": "test/fetch.sql", "version": 1}, "depends_on": ["quarter", "script"]}
          ]
        }
        """.trimIndent()

    /** A resolver of a deployment that defines one org key beyond the shipped ones, in a zone a day ahead of UTC's evening. */
    private fun regional(
        clock: Clock = Clock.systemUTC(),
        engines: WorkspaceTemplateEngines = this.engines,
    ) = NodeSqlResolver(
        pipelines,
        templates,
        engines,
        OrgContext.ofValues(OrgContext.DEFAULTS.values + mapOf("org_region" to "EU", OrgContext.TIMEZONE to "Pacific/Auckland")),
        clock,
    )

    private fun NodeSqlResolver.rendered(inputs: Map<String, com.fasterxml.jackson.databind.JsonNode>?) =
        resolve(workspaceId, pipelineId, "fetch", null, inputs, ReadLens.Everything, ReadLens.Everything) as NodeSqlResolution.Rendered

    private fun declare(parameter: String) {
        every { pipelines.findVersionBody(workspaceId, pipelineId, 2) } returns
            draftBody.replace("\"parameters\": {", "\"parameters\": {$parameter,")
    }

    private fun version(id: String) =
        TemplateVersion(
            id = id,
            version = 1,
            dialect = co.datapipelines.typesystem.Dialect.POSTGRES,
            isLibrary = false,
            imports = emptyList(),
            body = "SELECT 1",
            createdAt = Instant.parse("2026-08-01T00:00:00Z"),
            createdBy = UUID.randomUUID(),
        )

    private fun detail(
        version: Int,
        status: PipelineVersionStatus,
    ) = PipelineVersionDetail(
        pipelineId = pipelineId,
        version = version,
        status = status,
        bodyHash = "hash-$version",
        createdAt = Instant.parse("2026-08-01T00:00:00Z"),
        createdBy = UUID.randomUUID(),
        releasedAt = if (status == PipelineVersionStatus.RELEASED) Instant.parse("2026-08-01T00:00:00Z") else null,
    )
}
