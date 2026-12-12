package co.datapipelines.web.pipelines

import co.datapipelines.pipeline.DatasourceFacts
import co.datapipelines.pipeline.OrgContext
import co.datapipelines.pipeline.PipelineDeserializer
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineErrorCodes.Validation
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineValidationException
import co.datapipelines.pipeline.PipelineValidator
import co.datapipelines.pipeline.ResolvedPipeline
import co.datapipelines.pipeline.TemplateDryRenderer
import co.datapipelines.pipeline.TemplateLookup
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.pipeline.TemplateType
import co.datapipelines.pipeline.ValidationResult
import co.datapipelines.templates.TemplateDryRendererImpl
import co.datapipelines.templates.TemplateImport
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.templates.TemplateVersion
import co.datapipelines.templates.WorkspaceTemplateEngines
import co.datapipelines.typesystem.Dialect
import co.datapipelines.web.api.ApiException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/**
 * §13.2 `pipeline.import.context_key_missing` (calculators design §0.5) — the promotion refusal.
 *
 * The scenario is the one the code exists for: a pipeline authored on a deployment whose
 * `datapipelines.org.*` block defines `org_region`, promoted to one that does not. Nothing about
 * the body is malformed and the sender was right to save it; the receiver simply cannot supply a
 * value. Left to run, the bind would fail at 3am with `sql_parameter_missing` — or, worse in the
 * calculator case, a null would flow into a kind that has a sensible answer for null and the
 * numbers would come out plausible and wrong.
 *
 * Both routes into the Context are covered, because they are two different scans: a `$reference`
 * in a CALCULATOR node's `inputs`, and a `:bind` in a template body.
 *
 * The receiver's org tier is a **stub with a different key set**, which the design brief permits
 * in place of two Spring contexts. That is not a weaker test: the whole mechanism is "compare the
 * body's demands against THIS deployment's keys", and a stub is the only way to vary the second
 * half without booting a second application.
 */
class PipelineImportContextKeysTest {
    private val pipelines = mockk<PipelineRepository>(relaxed = true)

    init {
        every { pipelines.recordManagedLakeWrites(any(), any(), any(), any(), any()) } returns 1
    }

    private val validator =
        mockk<PipelineValidator>().also {
            every { it.writesManagedLake(any(), any()) } returns false
        }
    private val workspaceId: UUID = UUID.randomUUID()
    private val actorId: UUID = UUID.randomUUID()

    /** Standard organization keys plus one this deployment added. */
    private val sender = OrgContext.ofValues(OrgContext.DEFAULTS.values + ("org_region" to "EU"))

    /** The default deployment, with no optional currency code. */
    private val receiver = OrgContext.DEFAULTS

    init {
        every { validator.validate(any(), any()) } returns ValidationResult.VALID
        every { pipelines.insertStepVersion(any(), any(), any(), any(), any(), any(), any(), any()) } returns mockk(relaxed = true)
    }

    @Test
    fun `a calculator input referencing an org key the receiver lacks is refused with 409`() {
        val failure = shouldThrow<ApiException> { import(service(receiver), calculatorBody()) }

        failure.code shouldBe PipelineErrorCodes.Import.CONTEXT_KEY_MISSING
        failure.details["missing_context_keys"] shouldBe listOf("org_region")
        failure.message.shouldContain("datapipelines.org")
    }

    @Test
    fun `the SAME body imports cleanly on the deployment that defines the key`() {
        // The half that makes the refusal meaningful: nothing is wrong with the body.
        import(service(sender), calculatorBody())
    }

    @Test
    fun `a template binding an org key the receiver lacks is refused too - the other route in`() {
        val failure = shouldThrow<ApiException> { import(service(receiver, binds = listOf("org_region")), sqlBody()) }

        failure.code shouldBe PipelineErrorCodes.Import.CONTEXT_KEY_MISSING
        failure.details["missing_context_keys"] shouldBe listOf("org_region")
    }

    @Test
    fun `a template binding an org key the receiver DOES define is untouched`() {
        import(service(receiver, binds = listOf("org_currency_symbol")), sqlBody())
    }

    @Test
    fun `a bind that is not an org key is left to the validator and the executor`() {
        // The scan is scoped to `org_` on purpose: every other tier travels with the body or is
        // universal, so widening it would start refusing pipelines that import fine today.
        import(service(receiver, binds = listOf("start_date", "run_fiscal_quarter")), sqlBody())
    }

    @Test
    fun `every missing key is reported at once, sorted, with what the deployment DOES provide`() {
        val failure =
            shouldThrow<ApiException> {
                import(service(receiver, binds = listOf("org_zzz", "org_region")), sqlBody())
            }

        failure.details["missing_context_keys"] shouldBe listOf("org_region", "org_zzz")
        @Suppress("UNCHECKED_CAST")
        (failure.details["provided_context_keys"] as List<String>) shouldContainExactly OrgContext.DEFAULTS.keys.toList()
    }

    @Test
    fun `import and promotion receive use the target's currency setting`() {
        val uae = OrgContext.of("Dollar", "$", "01-01", "monday", "Asia/Dubai", locale = "ar-AE", currencyCode = "AED")
        val hard = listOf(sql("test/report.sql", "SELECT <#if org_currency_code == \"AED\">1<#else>2</#if> AS n"))
        val guarded = listOf(sql("test/report.sql", "SELECT <#if (org_currency_code!\"\") == \"AED\">1<#else>2</#if> AS n"))
        val bound = listOf(sql("test/report.sql", "SELECT :org_currency_code AS currency_code, :org_locale AS locale"))

        listOf(hard, bound).forEach { store ->
            landsOn(uae, sqlBody(), store)
            refusedKeys(receiver, sqlBody(), store) shouldBe listOf("org_currency_code")
        }
        landsOn(uae, sqlBody(), guarded)
        landsOn(receiver, sqlBody(), guarded)
    }

    // ------------------------------------------- #1245: every route in, on both import doors, over the real engine

    @Test
    fun `a bare directive on an org key the receiver lacks is refused with 409, and renders where it is defined`() {
        val store = listOf(sql("test/report.sql", "SELECT <#if org_region == \"EU\">1<#else>2</#if> AS n"))

        refusedKeys(receiver, sqlBody(), store) shouldBe listOf("org_region")
        landsOn(sender, sqlBody(), store)
    }

    @Test
    fun `a directive that guards the key renders without it, and imports`() {
        // Nothing is missing: the author wrote what the statement is when the deployment has no such key.
        landsOn(receiver, sqlBody(), listOf(sql("test/report.sql", "SELECT <#if (org_region!\"\") == \"EU\">1<#else>2</#if> AS n")))
    }

    @Test
    fun `a directive on an undeclared name outside the org tier stays the validator's 400`() {
        val store = listOf(sql("test/report.sql", "SELECT \${\"x\"} AS n <#if region == \"EU\">WHERE 1 = 1</#if>"))

        eachDoor(receiver, sqlBody(), store) { land ->
            shouldThrow<PipelineValidationException> { land() }.result.codes shouldContain Validation.TEMPLATE_PARAMETER_UNDECLARED
        }
    }

    @Test
    fun `a composition argument naming an org key the receiver lacks is refused with 409`() {
        refusedKeys(receiver, compositionBody(), emptyList()) shouldBe listOf("org_region")
        landsOn(sender, compositionBody(), emptyList())
    }

    @Test
    fun `a bind inside a transitively pinned import is refused with 409 - at the version pinned, and read once`() {
        fun store(pin: Int) =
            listOf(
                library("test/shared.sql", "<#macro r>1</#macro>", version = 1),
                library("test/shared.sql", "<#macro r>:org_region</#macro>", version = 2),
                library("test/middle.sql", "<#macro m><@s.r/></#macro>", imports = mapOf("s" to ("test/shared.sql" to pin))),
                sql(
                    "test/report.sql",
                    "SELECT <@m.m/> AS n",
                    imports = mapOf("m" to ("test/middle.sql" to 1), "s" to ("test/shared.sql" to pin)),
                ),
                sql("test/second.sql", "SELECT <@s.r/> AS n", imports = mapOf("s" to ("test/shared.sql" to pin))),
            )

        refusedKeys(receiver, twoReportsBody(), store(pin = 2)) shouldBe listOf("org_region")
        landsOn(sender, twoReportsBody(), store(pin = 2))
        landsOn(receiver, twoReportsBody(), store(pin = 1))
    }

    @Test
    fun `an unavailable pinned import is the validator's own refusal, never a missing context key`() {
        val store = listOf(sql("test/report.sql", "SELECT <@s.r/> AS n", imports = mapOf("s" to ("test/absent.sql" to 7))))

        eachDoor(receiver, sqlBody(), store) { land ->
            shouldThrow<PipelineValidationException> { land() }.result.codes shouldContain Validation.TEMPLATE_RENDER_FAILED
        }
    }

    @Test
    fun `the closure read is the importing workspace's own`() {
        // The same id and version in another workspace binds a key this deployment lacks: it must not be what is read.
        val here = sql("test/report.sql", "SELECT 1 AS n")
        val repository = repositoryOf(listOf(here))
        every { repository.lookupVersion(neq(workspaceId), any(), any()) } returns here.copy(body = "SELECT :org_region AS n")

        doorsOf(real(receiver, repository)).forEach { door -> door(sqlBody()) }
        shouldThrow<ApiException> { real(receiver, repository).import(sqlBody(), UUID.randomUUID(), actorId) }
            .code shouldBe PipelineErrorCodes.Import.CONTEXT_KEY_MISSING
    }

    @Test
    fun `a key a node of the body writes is provided - a script's as a calculator's`() {
        val store = listOf(sql("test/report.sql", "SELECT :org_region AS n"), script("test/region.jsonata"))

        listOf(SCRIPT_WRITER, CALCULATOR_WRITER).forEach { writer ->
            landsOn(receiver, writtenBody(writer, ordered = true), store)
        }
    }

    @Test
    fun `a sole writer the reader does not depend on is the validator's 400, whether or not the deployment has the key`() {
        val store = listOf(sql("test/report.sql", "SELECT :org_region AS n"), script("test/region.jsonata"))

        listOf(receiver, sender).forEach { org ->
            listOf(SCRIPT_WRITER, CALCULATOR_WRITER).forEach { writer ->
                eachDoor(org, writtenBody(writer, ordered = false), store) { land ->
                    shouldThrow<PipelineValidationException> { land() }.result.codes shouldBe
                        setOf(Validation.CALCULATOR_INPUT_UNORDERED)
                }
            }
        }
    }

    @Test
    fun `a parameter of the key's name is provided, whatever its type`() {
        val store = listOf(sql("test/report.sql", "SELECT <#if org_region??>:org_region<#else>0</#if> AS n"))

        listOf("INTEGER" to "7", "STRING" to "\"EU\"").forEach { (type, default) ->
            val parameter = "\"org_region\":{\"type\":\"$type\",\"default\":$default}"
            val declared = sqlBody().replace("\"parameters\":{}", "\"parameters\":{$parameter}")
            landsOn(receiver, declared, store)
        }
    }

    // ------------------------------------------------------------------ fixture

    /** The keys BOTH doors refuse [body] for on [org], asserted equal. */
    private fun refusedKeys(
        org: OrgContext,
        body: String,
        store: List<TemplateVersion>,
    ): Any? {
        val answers = mutableListOf<Any?>()
        eachDoor(org, body, store) { land ->
            val failure = shouldThrow<ApiException> { land() }
            failure.code shouldBe PipelineErrorCodes.Import.CONTEXT_KEY_MISSING
            answers += failure.details["missing_context_keys"]
        }
        answers.distinct().size shouldBe 1
        return answers.first()
    }

    private fun landsOn(
        org: OrgContext,
        body: String,
        store: List<TemplateVersion>,
    ) = eachDoor(org, body, store) { land -> land() }

    private fun eachDoor(
        org: OrgContext,
        body: String,
        store: List<TemplateVersion>,
        judge: (land: () -> Unit) -> Unit,
    ) = doorsOf(real(org, repositoryOf(store))).forEach { door -> judge { door(body) } }

    /** The REST import and the promotion step's landing: one gate, two doors. */
    private fun doorsOf(service: PipelineImportService): List<(String) -> Unit> =
        listOf(
            { body -> service.import(body, workspaceId, actorId) },
            { body ->
                val release =
                    PipelineImportService.StepRelease(
                        id = UUID.randomUUID(),
                        version = 1,
                        bodyHash = "hash",
                        pipeline = PipelineDeserializer().readOrThrow(body),
                        canonical = body,
                        releasedAt = null,
                        callerOutputJson = null,
                    )
                service.landStepRelease(workspaceId, release, actorId)
            },
        )

    /** The service as a deployment wires it: the real validator and the real template engine over [repository]. */
    private fun real(
        org: OrgContext,
        repository: TemplateRepository,
    ): PipelineImportService {
        val renderer = TemplateDryRendererImpl(WorkspaceTemplateEngines(repository, 16, 5_000, 1_000_000))
        val child =
            PipelineDeserializer().readOrThrow(
                sqlBody().replace("\"parameters\":{}", "\"parameters\":{\"region\":{\"type\":\"STRING\",\"required\":true}}"),
            )
        return PipelineImportService(
            pipelines = pipelines,
            validator =
                PipelineValidator(
                    datasources = { _, _ -> DatasourceFacts(Dialect.POSTGRES) },
                    templates = renderer,
                    pipelines = { _, name, _ -> ResolvedPipeline(child, false).takeIf { name == "test/child" } },
                    pipelineNames = { _, _ -> true },
                    maxCompositionDepth = 5,
                    orgContext = org,
                ),
            orgContext = org,
            templates = renderer,
        )
    }

    private fun repositoryOf(versions: List<TemplateVersion>): TemplateRepository =
        mockk {
            every { lookupVersion(any(), any(), any()) } returns null
            every { existsId(any(), any()) } answers { versions.any { it.id == secondArg<String>() } }
            versions.forEach { every { lookupVersion(workspaceId, it.id, it.version) } returns it }
        }

    private fun sql(
        id: String,
        body: String,
        imports: Map<String, Pair<String, Int>> = emptyMap(),
    ) = TemplateVersion(
        id = id,
        version = 1,
        dialect = Dialect.POSTGRES,
        isLibrary = false,
        imports = imports.map { (alias, pin) -> TemplateImport(pin.first, pin.second, alias) },
        body = body,
        createdAt = Instant.EPOCH,
        createdBy = actorId,
        bodyHash = "$id $body",
    )

    private fun library(
        id: String,
        body: String,
        version: Int = 1,
        imports: Map<String, Pair<String, Int>> = emptyMap(),
    ) = sql(id, body, imports).copy(version = version, isLibrary = true)

    /** A value-mode script writing a STRING, reading nothing. */
    private fun script(id: String) =
        sql(id, "\"EU\"").copy(
            type = TemplateType.JSONATA,
            dialect = null,
            contractJson = """{"mode":"value","inputs":{},"output":{"kind":"value","type":"STRING"}}""",
        )

    private fun writtenBody(
        writer: String,
        ordered: Boolean,
    ): String {
        val edge = if (ordered) "\"writer\"" else ""
        return body("$writer, ${report("report", "test/report.sql", edge)}")
    }

    private fun compositionBody(): String =
        body(
            """{"id":"run_child","description":"child","type":"PIPELINE","pipeline":{"name":"test/child","version":1},
                "parameters":{"region":"${'$'}{org_region}"},"depends_on":[]}""",
        )

    private fun twoReportsBody(): String {
        val staged = "\"output\":{\"target\":\"tempdb\",\"table\":\"stg\"}"
        val first = report("first", "test/second.sql").replace("\"depends_on\"", "$staged,\"depends_on\"")
        return body(first + ", " + report("report", "test/report.sql"))
    }

    private fun report(
        id: String,
        template: String,
        edge: String = "",
    ) = """{"id":"$id","description":"report","type":"DQL","source":"warehouse",
            "template":{"id":"$template","version":1},"depends_on":[$edge]}"""

    private fun body(nodes: String): String =
        """
        {"schema_version":1,"name":"test/regional","display_name":"Regional","description":"d",
         "parameters":{},"settings":{"tempdb":{"engine":"H2"}},"nodes":[$nodes]}
        """.trimIndent()

    private fun import(
        service: PipelineImportService,
        body: String,
    ) = service.import(body, workspaceId, actorId)

    private fun service(
        org: OrgContext,
        binds: List<String> = emptyList(),
    ): PipelineImportService =
        PipelineImportService(
            pipelines = pipelines,
            validator = validator,
            orgContext = org,
            templates = stubTemplates(binds),
        )

    private fun stubTemplates(binds: List<String>): TemplateDryRenderer =
        object : TemplateDryRenderer {
            override fun lookup(
                workspaceId: UUID,
                ref: TemplateRef,
            ): TemplateLookup = TemplateLookup.Found(co.datapipelines.typesystem.Dialect.POSTGRES)

            override fun dryRender(
                workspaceId: UUID,
                ref: TemplateRef,
                context: Map<String, Any?>,
            ) = co.datapipelines.pipeline.DryRenderOutcome.Success

            override fun interpolatedParameters(
                workspaceId: UUID,
                ref: TemplateRef,
                declared: Set<String>,
                guarded: Set<String>,
            ): List<String> = emptyList()

            override fun boundParameters(
                workspaceId: UUID,
                ref: TemplateRef,
            ): List<String> = binds
        }

    private fun calculatorBody(): String =
        """
        {"schema_version":1,"name":"regional","display_name":"Regional","description":"d",
         "parameters":{},"settings":{"tempdb":{"engine":"H2"}},
         "nodes":[{"id":"region","description":"the run's region","type":"CALCULATOR",
                   "kind":"if_null","inputs":{"value":"${'$'}org_region","default":"GLOBAL"},
                   "context_key":"run_region","depends_on":[]}]}
        """.trimIndent()

    private fun sqlBody(): String =
        """
        {"schema_version":1,"name":"test/regional","display_name":"Regional","description":"d",
         "parameters":{},"settings":{"tempdb":{"engine":"H2"}},
         "nodes":[{"id":"report","description":"report","type":"DQL","source":"warehouse",
                   "template":{"id":"test/report.sql","version":1},"depends_on":[]}]}
        """.trimIndent()

    private companion object {
        const val SCRIPT_WRITER =
            """{"id":"writer","description":"the run's region","type":"SCRIPT","template":{"id":"test/region.jsonata","version":1},
                "inputs":{},"context_key":"org_region","depends_on":[]}"""
        const val CALCULATOR_WRITER =
            """{"id":"writer","description":"the run's region","type":"CALCULATOR","kind":"if_null",
                "inputs":{"value":"EU","default":"US"},"context_key":"org_region","depends_on":[]}"""
    }
}
