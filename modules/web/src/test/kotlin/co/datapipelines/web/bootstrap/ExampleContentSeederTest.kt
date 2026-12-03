package co.datapipelines.web.bootstrap

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.persistence.FailureShape
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineNameGrammar
import co.datapipelines.pipeline.RequestLimits
import co.datapipelines.web.TestRepoFiles
import co.datapipelines.web.api.ApiException
import co.datapipelines.web.config.RequestLimitsProperties
import co.datapipelines.web.parameters.ParameterSetTransferService
import co.datapipelines.web.pipelines.PipelineImportService
import co.datapipelines.web.templates.TemplateImportService
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.writeText

/**
 * The D9 seeder (sample-data design §6.1): what it hands the import services, when it refuses at
 * startup, and what it does when there is nothing configured.
 *
 * The import services are mocked here — the *content* of an import is their own suites' subject;
 * what this suite pins is that the seeder reuses them at all, with the right bodies, in the right
 * order, and that a failure travels.
 */
class ExampleContentSeederTest {
    @TempDir
    lateinit var tempDir: Path

    private val pipelines = mockk<PipelineImportService>(relaxed = true)
    private val templates = mockk<TemplateImportService>(relaxed = true)
    private val parameterSets = mockk<ParameterSetTransferService>(relaxed = true)
    private val datasources = mockk<DatasourceRegistry>()
    private val mapper = ObjectMapper()

    private val workspaceId = UUID.randomUUID()
    private val userId = UUID.randomUUID()

    private fun file(json: String): String = tempDir.resolve("examples.json").also { it.writeText(json) }.toString()

    private fun seeder(
        examplesFile: String?,
        maxRequestBytes: Long = RequestLimitsProperties().maxRequestBytes,
    ) = ExampleContentSeeder(
        BootstrapProperties(examplesFile = examplesFile),
        pipelines,
        templates,
        parameterSets,
        datasources,
        RequestLimitsProperties(maxRequestBytes = maxRequestBytes),
    )

    /** The gate's answer per datasource name: these names are registered and visible, nothing else. */
    private fun visibleDatasources(vararg names: String) {
        every { datasources.getVisible(any(), workspaceId) } answers {
            if (firstArg<String>() in names) mockk() else null
        }
    }

    /** A file mixing a path name and a legacy flat one — the transparency fixture. */
    private val pathShapedExamples =
        """
        {
          "templates": [
            {"id": "nyc/mobility/revenue.sql", "dialect": "POSTGRES", "display_name": "Revenue", "description": "d", "body": "SELECT 1"}
          ],
          "pipelines": [
            {"schema_version": 1, "name": "nyc/mobility/revenue_by_borough", "display_name": "Revenue by borough", "nodes": []},
            {"schema_version": 1, "name": "legacy_flat_name", "display_name": "Legacy", "nodes": []}
          ]
        }
        """.trimIndent()

    private val examples =
        """
        {
          "templates": [
            {"id": "nyc_revenue.sql", "dialect": "POSTGRES", "display_name": "Revenue", "description": "d", "body": "SELECT 1"}
          ],
          "pipelines": [
            {"schema_version": 1, "name": "revenue_by_borough", "display_name": "Revenue by borough", "nodes": []},
            {"schema_version": 1, "name": "rainy_day_demand", "display_name": "Rainy-day demand", "nodes": []}
          ]
        }
        """.trimIndent()

    /**
     * 067 §E — the SHIPPED demo content, read from the repo, not from a fixture.
     *
     * The two `content/examples.json` files are the files the artifact build COPIES, so this
     * is the build input that says "a fresh workspace seeds pipelines under folder roots".
     * It asserts the names the artifact will carry, the grammar the server will enforce on
     * them, and the one PIPELINE child reference that had to move with its child.
     */
    @Test
    fun `the shipped example files name every pipeline under a folder root`() {
        val families =
            mapOf(
                "scripts/sample-data/content/examples.json" to "nyc",
                "scripts/sample-data-trade/content/examples.json" to "trade",
                "scripts/sample-data/content/examples-lake.json" to "nyc",
            )

        val allNames =
            families.flatMap { (path, root) ->
                val names = mapper.readTree(TestRepoFiles.read(path)).get("pipelines").map { it.get("name").asText() }
                // Non-vacuity: an empty file would satisfy every assertion below by having
                // nothing to check.
                names.shouldNotBeEmpty()
                names.forEach { name ->
                    withClue(name) {
                        PipelineNameGrammar.matches(name) shouldBe true
                        name.substringBefore('/') shouldBe root
                        // A folder, not a flat name that happens to start with the root.
                        name.contains('/') shouldBe true
                    }
                }
                names
            }

        allNames shouldContainExactlyInAnyOrder
            listOf(
                "nyc/mobility/revenue_by_borough",
                "nyc/mobility/rainy_vs_dry_ridership",
                "nyc/mobility/borough_od_matrix",
                "nyc/mobility/airport_access_by_borough",
                "nyc/mobility/weather_sensitivity_by_borough",
                "nyc/mobility/mobility_briefing",
                "nyc/mobility/taxi_vs_rideshare",
                "trade/balance_by_partner",
                "trade/reconciliation",
                "trade/fx/imports_in_partner_currency",
            )
    }

    @Test
    fun `the PIPELINE child reference moved with its child`() {
        // The composition the demo ships: `mobility_briefing` invokes `borough_od_matrix`.
        // A rename that moved the child and not the reference would seed a workspace whose
        // briefing pipeline fails §12.9 `pipeline_not_found` at save — i.e. a login that 500s.
        val doc = mapper.readTree(TestRepoFiles.read("scripts/sample-data/content/examples.json"))
        val briefing = doc.get("pipelines").single { it.get("name").asText() == "nyc/mobility/mobility_briefing" }

        val refs = briefing.get("nodes").mapNotNull { it.get("pipeline")?.get("name")?.asText() }

        refs shouldBe listOf("nyc/mobility/borough_od_matrix")
    }

    @Test
    fun `seeding hands the import service path-shaped names verbatim - it neither rewrites nor namespaces them`() {
        // The other half of §E: an ALREADY-SEEDED workspace, holding the old flat names, is
        // left alone. Two facts make that true and neither is a guess — (1) provisioning runs
        // the seeder exactly once per new workspace and never again
        // (`PersonalWorkspaceSeedingTest.seeding does not re-run for a workspace a previous
        // login already provisioned`), and (2) the seeder is TRANSPARENT to names: it forwards
        // whatever the file says, so it has no code path that could rename anything. This
        // pins (2).
        val pipelineBodies = mutableListOf<String>()
        every { templates.import(any(), workspaceId, userId) } returns emptyList()
        every { pipelines.import(capture(pipelineBodies), workspaceId, userId) } returns mockk()

        seeder(file(pathShapedExamples)).seed(workspaceId, userId)

        pipelineBodies.map { mapper.readTree(it).get("name").asText() } shouldBe
            listOf("nyc/mobility/revenue_by_borough", "legacy_flat_name")
    }

    @Test
    fun `templates are imported as one import body, then each pipeline, into the new workspace`() {
        val templateBodies = mutableListOf<String>()
        val pipelineBodies = mutableListOf<String>()
        every { templates.import(capture(templateBodies), workspaceId, userId) } returns emptyList()
        every { pipelines.import(capture(pipelineBodies), workspaceId, userId) } returns mockk()

        seeder(file(examples)).seed(workspaceId, userId)

        // One templates call carrying the §8.8 `{"templates":[...]}` envelope...
        templateBodies shouldHaveSize 1
        mapper.readTree(templateBodies.single()).get("templates").size() shouldBe 1
        mapper
            .readTree(templateBodies.single())
            .get("templates")[0]
            .get("id")
            .asText() shouldBe "nyc_revenue.sql"

        // ...and one §5.8 call per pipeline, each body the bare pipeline JSON.
        pipelineBodies shouldHaveSize 2
        pipelineBodies.map { mapper.readTree(it).get("name").asText() } shouldBe listOf("revenue_by_borough", "rainy_day_demand")

        // Templates first: a pipeline node references a template version, and §12 validation
        // resolves it at save time — the reverse order would fail on a valid fixture.
        verify(ordering = io.mockk.Ordering.ORDERED) {
            templates.import(any(), workspaceId, userId)
            pipelines.import(any(), workspaceId, userId)
        }
    }

    // ---------------------------------------------------------------- #374: the parameter_sets key

    private val setDocument =
        """{"name":"nyc/parameters/geo_filters","display_name":"Geo filters","parameters":[""" +
            """{"name":"year","label":"Year","type":"INTEGER","kind":"INPUT","default_value":2024}]}"""

    private fun withSet(
        set: String = setDocument,
        otherFamilies: String = """"templates":[{"id":"t.sql","dialect":"H2","display_name":"T","description":"d","body":"SELECT 1"}],""",
    ) = file("""{$otherFamilies"parameter_sets":[$set],"pipelines":[{"schema_version":1,"name":"p","display_name":"P","nodes":[]}]}""")

    @Test
    fun `a parameter set is imported AFTER the templates it pins and BEFORE any pipeline, as the import route's body`() {
        val setBodies = mutableListOf<String>()
        every { parameterSets.import(capture(setBodies), workspaceId, userId) } returns mockk()

        seeder(withSet()).seed(workspaceId, userId)

        setBodies shouldHaveSize 1
        val payload = mapper.readTree(setBodies.single()).get("parameter_set")
        payload.get("name").asText() shouldBe "nyc/parameters/geo_filters"
        payload.get("display_name").asText() shouldBe "Geo filters"
        payload.get("parameters")[0].get("name").asText() shouldBe "year"
        // The seeder owns identity and hash: an id, a hash, and NO version (the version-less arm lands RELEASED at 1).
        UUID.fromString(payload.get("id").asText())
        payload.get("body_hash").asText().length shouldBe 64
        payload.has("version") shouldBe false
        verify(ordering = io.mockk.Ordering.ORDERED) {
            templates.import(any(), workspaceId, userId)
            parameterSets.import(any(), workspaceId, userId)
            pipelines.import(any(), workspaceId, userId)
        }
    }

    @Test
    fun `the set's id is unique per workspace and stable within one - a second personal workspace is never id_taken`() {
        val first = mutableListOf<String>()
        val other = UUID.randomUUID()
        val second = mutableListOf<String>()
        every { parameterSets.import(capture(first), workspaceId, userId) } returns mockk()
        every { parameterSets.import(capture(second), other, userId) } returns mockk()

        val seeder = seeder(withSet())
        seeder.seed(workspaceId, userId)
        seeder.seed(workspaceId, userId)
        seeder.seed(other, userId)

        val ids =
            (first + second).map {
                mapper
                    .readTree(it)
                    .get("parameter_set")
                    .get("id")
                    .asText()
            }
        ids[0] shouldBe ids[1]
        (ids[0] == ids[2]) shouldBe false
    }

    @Test
    fun `a file that carries an id, a version or a body_hash on a set is refused at startup - those are the seeder's`() {
        listOf("id" to "\"\"", "version" to "1", "body_hash" to "\"x\"").forEach { (key, value) ->
            val error =
                shouldThrow<ExampleContentFileException> {
                    seeder(withSet(setDocument.replaceFirst("{", "{\"$key\":$value,")))
                }
            error.message!!.shouldContain("must not carry '$key'")
        }
    }

    @Test
    fun `a set entry that is not an object or has no name is refused at startup`() {
        shouldThrow<ExampleContentFileException> { seeder(withSet("\"geo\"")) }.message!!.shouldContain("must be an object")
        shouldThrow<ExampleContentFileException> { seeder(withSet("""{"display_name":"x","parameters":[]}""")) }
            .message!!
            .shouldContain("non-blank string 'name'")
    }

    @Test
    fun `parameter_sets alone is a valid file, and a failing set import travels - provisioning fails loudly`() {
        every { parameterSets.import(any(), any(), any()) } throws IllegalStateException("parameter.import.missing_template")

        val alone = file("""{"parameter_sets":[$setDocument]}""")
        shouldThrow<IllegalStateException> { seeder(alone).seed(workspaceId, userId) }.message shouldBe "parameter.import.missing_template"
        verify(exactly = 0) { pipelines.import(any(), any(), any()) }
    }

    @Test
    fun `no examples file configured is a no-op, not a failure`() {
        seeder(null).seed(workspaceId, userId)
        seeder("   ").seed(workspaceId, userId)

        verify(exactly = 0) { templates.import(any(), any(), any()) }
        verify(exactly = 0) { pipelines.import(any(), any(), any()) }
    }

    @Test
    fun `either array alone is enough`() {
        every { templates.import(any(), any(), any()) } returns emptyList()
        seeder(file("""{"templates":[{"id":"a.sql","dialect":"H2","display_name":"A","description":"d","body":"SELECT 1"}]}""")).seed(
            workspaceId,
            userId,
        )
        verify(exactly = 1) { templates.import(any(), workspaceId, userId) }
        verify(exactly = 0) { pipelines.import(any(), any(), any()) }
    }

    @Test
    fun `a broken examples file is refused while the context is still building, not at first login`() {
        // Every one of these is thrown by the CONSTRUCTOR — i.e. at bean creation — so a mounted
        // file with a typo fails startup rather than the first user's login.
        val missing = shouldThrow<ExampleContentFileException> { seeder(tempDir.resolve("absent.json").toString()) }
        missing.message!!.shouldContain("could not be read")

        shouldThrow<ExampleContentFileException> { seeder(file("{oops")) }.message!!.shouldContain("not valid JSON")
        shouldThrow<ExampleContentFileException> { seeder(file("[]")) }.message!!.shouldContain("must be a JSON object")
        shouldThrow<ExampleContentFileException> { seeder(file("""{"templates":{}}""")) }.message!!.shouldContain("must be an array")
        shouldThrow<ExampleContentFileException> { seeder(file("""{"other":1}""")) }.message!!.shouldContain("declares none of")
    }

    @Test
    fun `a failing import is not swallowed - provisioning must fail loudly`() {
        every { templates.import(any(), any(), any()) } throws IllegalStateException("template.validation.body_invalid")

        val error = shouldThrow<IllegalStateException> { seeder(file(examples)).seed(workspaceId, userId) }

        error.message shouldBe "template.validation.body_invalid"
        verify(exactly = 0) { pipelines.import(any(), any(), any()) }
    }

    // ---------------------------------------------------------------- F7: declared-but-empty

    @Test
    fun `declared-but-empty arrays are valid input, not a malformed file`() {
        // Both arrays are optional (class KDoc), so an explicitly empty one is a deployment
        // saying "seed nothing of this kind" — never the "declares neither" refusal, which
        // exists for a file that mentions neither array at all.
        seeder(file("""{"templates":[],"pipelines":[]}""")).seed(workspaceId, userId)

        verify(exactly = 0) { templates.import(any(), any(), any()) }
        verify(exactly = 0) { pipelines.import(any(), any(), any()) }
    }

    @Test
    fun `an empty array beside a populated one seeds the populated one`() {
        every { pipelines.import(any(), any(), any()) } returns mockk()

        seeder(
            file("""{"templates":[],"pipelines":[{"schema_version":1,"name":"only_one","display_name":"One","nodes":[]}]}"""),
        ).seed(workspaceId, userId)

        verify(exactly = 0) { templates.import(any(), any(), any()) }
        verify(exactly = 1) { pipelines.import(any(), workspaceId, userId) }
    }

    // ---------------------------------------------------------------- A: the failure is legible

    @Test
    fun `a failing fixture is logged structured with its id and error code before the failure travels`() {
        // The shape T63 reported: seeding fails, the login 500s, and nothing in the logs says
        // which fixture or why. The refusal stands; only its legibility is under test.
        every { templates.import(any(), any(), any()) } returns emptyList()
        every { pipelines.import(any(), any(), any()) } throws
            ApiException(
                PipelineErrorCodes.Import.MISSING_DATASOURCE,
                "Imported pipeline 'revenue_by_borough' has unmet dependencies in this environment.",
                mapOf("missing_datasources" to listOf("nyc-open-data")),
            )

        val lines = capturingLogs { shouldThrow<ApiException> { seeder(file(examples)).seed(workspaceId, userId) } }

        val failure = lines.single { it.contains("event=workspace.examples_seed_failed") }
        failure.shouldContain("workspace_id=$workspaceId")
        failure.shouldContain("user_id=$userId")
        failure.shouldContain("fixture_kind=pipeline")
        failure.shouldContain("fixture=revenue_by_borough")
        failure.shouldContain("error_code=${PipelineErrorCodes.Import.MISSING_DATASOURCE}")
        // The success line must NOT be emitted for a seeding that failed.
        lines.none { it.contains("event=workspace.examples_seeded") } shouldBe true
    }

    @Test
    fun `a failing template import names the templates envelope it was importing`() {
        every { templates.import(any(), any(), any()) } throws
            ApiException(PipelineErrorCodes.Template.SYNTAX_ERROR, "broken", emptyMap())

        val lines = capturingLogs { shouldThrow<ApiException> { seeder(file(examples)).seed(workspaceId, userId) } }

        val failure = lines.single { it.contains("event=workspace.examples_seed_failed") }
        failure.shouldContain("fixture_kind=templates")
        failure.shouldContain("fixture=nyc_revenue.sql")
        failure.shouldContain("error_code=${PipelineErrorCodes.Template.SYNTAX_ERROR}")
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `seeder import failure logs only its shape and rethrows with its error code`(sqlFailure: Boolean) {
        val marker = "synthetic_seed_row_329a"
        val failure =
            ApiException(
                PipelineErrorCodes.Template.SYNTAX_ERROR,
                "$marker wrapper",
                cause = if (sqlFailure) SQLException("$marker nested", "23514") else IllegalStateException("$marker nested"),
            )
        every { templates.import(any(), any(), any()) } throws failure
        val events =
            capturingLogEvents {
                shouldThrow<ApiException> { seeder(file(examples)).seed(workspaceId, userId) } shouldBe failure
            }
        verify(exactly = 1) { templates.import(any(), workspaceId, userId) }
        verify(exactly = 0) { pipelines.import(any(), any(), any()) }
        val event = events.single { it.formattedMessage.startsWith("event=workspace.examples_seed_failed ") }
        event.level shouldBe Level.ERROR
        event.formattedMessage shouldNotContain marker
        event.throwableProxy shouldBe null
        event.formattedMessage shouldContain "workspace_id=$workspaceId"
        event.formattedMessage shouldContain "user_id=$userId"
        event.formattedMessage shouldContain "fixture_kind=templates"
        event.formattedMessage shouldContain "fixture=nyc_revenue.sql"
        event.formattedMessage shouldContain "error_code=${PipelineErrorCodes.Template.SYNTAX_ERROR}"
        event.formattedMessage shouldContain "error=${FailureShape.cause(failure)}"
        event.formattedMessage shouldContain "sql_state=${FailureShape.sqlState(failure)}"
        FailureShape.sqlState(failure) shouldBe if (sqlFailure) "23514" else "none"
        events.none { it.formattedMessage.contains("event=workspace.examples_seeded") } shouldBe true
    }

    // ---------------------------------------------------------------- F10: family list semantics

    @Test
    fun `two families seed ALL templates before ANY pipeline, in file order`() {
        val fileA =
            tempDir
                .resolve("examples-nyc.json")
                .also {
                    it.writeText(
                        """{"templates":[{"id":"nyc_t.sql","dialect":"H2","display_name":"N","description":"d","body":"SELECT 1"}]""" +
                            ""","pipelines":[{"schema_version":1,"name":"nyc_p","display_name":"N","nodes":[]}]}""",
                    )
                }.toString()
        val fileB =
            tempDir
                .resolve("examples-trade.json")
                .also {
                    it.writeText(
                        """{"templates":[{"id":"trade_t.sql","dialect":"DUCKDB","display_name":"T",""" +
                            """"description":"d","body":"SELECT 2"}],""" +
                            """"pipelines":[{"schema_version":1,"name":"trade_p","display_name":"T","nodes":[]}]}""",
                    )
                }.toString()

        val templateBodies = mutableListOf<String>()
        val pipelineBodies = mutableListOf<String>()
        every { templates.import(capture(templateBodies), workspaceId, userId) } returns emptyList()
        every { pipelines.import(capture(pipelineBodies), workspaceId, userId) } returns mockk()

        seeder("$fileA, $fileB").seed(workspaceId, userId)

        templateBodies shouldHaveSize 2
        mapper
            .readTree(templateBodies[0])
            .get("templates")[0]
            .get("id")
            .asText() shouldBe "nyc_t.sql"
        mapper
            .readTree(templateBodies[1])
            .get("templates")[0]
            .get("id")
            .asText() shouldBe "trade_t.sql"

        pipelineBodies shouldHaveSize 2
        pipelineBodies.map { mapper.readTree(it).get("name").asText() } shouldBe listOf("nyc_p", "trade_p")

        // Both template imports precede BOTH pipeline imports.
        verify(ordering = io.mockk.Ordering.ORDERED) {
            templates.import(any(), workspaceId, userId)
            templates.import(any(), workspaceId, userId)
            pipelines.import(any(), workspaceId, userId)
            pipelines.import(any(), workspaceId, userId)
        }
    }

    @Test
    fun `empty entries in the family list are dropped`() {
        every { templates.import(any(), any(), any()) } returns emptyList()

        seeder(", ${file(examples)} ,").seed(workspaceId, userId)

        verify(exactly = 1) { templates.import(any(), workspaceId, userId) }
        verify(exactly = 2) { pipelines.import(any(), workspaceId, userId) }
    }

    // ---------------------------------------------------------------- 089 §E: the requires_datasources gate

    private val gatedExamples =
        """
        {
          "requires_datasources": ["sample-lake"],
          "templates": [
            {"id": "nyc_lake.sql", "dialect": "LAKE", "display_name": "L", "description": "d", "body": "SELECT 1"}
          ],
          "pipelines": [
            {"schema_version": 1, "name": "nyc/mobility/taxi_vs_rideshare", "display_name": "T", "nodes": []}
          ]
        }
        """.trimIndent()

    @Test
    fun `a gated file is skipped when its datasource is not registered - no import call, a logged reason`() {
        visibleDatasources("sample-trips") // sample-lake is NOT among them

        val lines = capturingLogs { seeder(file(gatedExamples)).seed(workspaceId, userId) }

        verify(exactly = 0) { templates.import(any(), any(), any()) }
        verify(exactly = 0) { pipelines.import(any(), any(), any()) }
        val skip = lines.single { it.contains("event=workspace.examples_gate_skipped") }
        skip.shouldContain("missing_datasources=sample-lake")
    }

    @Test
    fun `a gated file seeds when every named datasource is registered and visible`() {
        visibleDatasources("sample-lake")
        every { templates.import(any(), any(), any()) } returns emptyList()
        every { pipelines.import(any(), any(), any()) } returns mockk()

        seeder(file(gatedExamples)).seed(workspaceId, userId)

        verify(exactly = 1) { templates.import(any(), workspaceId, userId) }
        verify(exactly = 1) { pipelines.import(any(), workspaceId, userId) }
    }

    @Test
    fun `a file with no requires_datasources key seeds regardless - the pre-089 behaviour`() {
        // The registry mock is not relaxed: any visibility lookup for an UNGATED file fails the
        // test, pinning that the gate never consults datasources it was not given.
        every { templates.import(any(), any(), any()) } returns emptyList()
        every { pipelines.import(any(), any(), any()) } returns mockk()

        seeder(file(examples)).seed(workspaceId, userId)

        verify(exactly = 1) { templates.import(any(), workspaceId, userId) }
        verify(exactly = 0) { datasources.getVisible(any(), any()) }
    }

    @Test
    fun `a gate failing one of several names skips the file and names only the missing ones`() {
        visibleDatasources("sample-trips", "sample-reference")
        val multi =
            gatedExamples.replace(
                "\"requires_datasources\": [\"sample-lake\"]",
                "\"requires_datasources\": [\"sample-trips\", \"sample-reference\", \"sample-lake\", \"sample-weather\"]",
            )

        val lines = capturingLogs { seeder(file(multi)).seed(workspaceId, userId) }

        verify(exactly = 0) { templates.import(any(), any(), any()) }
        lines
            .single { it.contains("event=workspace.examples_gate_skipped") }
            .shouldContain("missing_datasources=sample-lake,sample-weather")
    }

    @Test
    fun `a malformed requires_datasources is a startup refusal, like any other broken field`() {
        shouldThrow<ExampleContentFileException> { seeder(file("""{"requires_datasources": "sample-lake", "templates": []}""")) }
            .message!!
            .shouldContain("must be an array")
        shouldThrow<ExampleContentFileException> {
            seeder(file("""{"requires_datasources": [1], "templates": []}"""))
        }.message!!.shouldContain("must be strings")
    }

    @Test
    fun `the SHIPPED lake examples file declares its gate - and the nyc and trade files stay ungated`() {
        val lake = mapper.readTree(TestRepoFiles.read("scripts/sample-data/content/examples-lake.json"))
        lake
            .get("requires_datasources")
            .map { it.asText() } shouldContainExactlyInAnyOrder
            listOf("sample-lake", "sample-trips", "sample-reference", "sample-weather")

        // The gate defaults to OFF: the two original families must keep seeding unconditionally.
        mapper.readTree(TestRepoFiles.read("scripts/sample-data/content/examples.json")).get("requires_datasources") shouldBe null
        mapper.readTree(TestRepoFiles.read("scripts/sample-data-trade/content/examples.json")).get("requires_datasources") shouldBe null
    }

    private fun capturingLogs(block: () -> Unit): List<String> = capturingLogEvents(block).map { it.formattedMessage }

    private fun capturingLogEvents(block: () -> Unit): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger(ExampleContentSeeder::class.java) as ch.qos.logback.classic.Logger
        val previousLevel = logger.level
        val appender =
            // raw-list-appender: synchronous — the seeder runs on the test thread over mocks
            ListAppender<ILoggingEvent>().apply {
                list = CopyOnWriteArrayList()
                start()
            }
        logger.level = Level.INFO
        logger.addAppender(appender)
        return try {
            block()
            appender.list.toList()
        } finally {
            logger.detachAppender(appender)
            logger.level = previousLevel
            appender.stop()
        }
    }

    /**
     * #523 D54 — one entry of each kind, sized to an exact number of import bytes as the seeder
     * serializes it: the pipeline's import body, the parameter set's envelope, the template's
     * element of the templates envelope. The padding carries [CONTENT_MARKER] so a refusal that
     * quoted the entry would be seen.
     */
    enum class EntryKind(
        val array: String,
        val word: String,
        val entryName: String,
    ) {
        TEMPLATE("templates", "template", "nyc/sized/entry.sql"),
        PARAMETER_SET("parameter_sets", "parameter_set", "nyc/sized/entry_set"),
        PIPELINE("pipelines", "pipeline", "nyc/sized/entry_pipeline"),
    }

    private fun entryJson(
        kind: EntryKind,
        pad: String,
    ): String =
        when (kind) {
            EntryKind.TEMPLATE -> {
                """{"id":"${kind.entryName}","dialect":"POSTGRES","display_name":"T","description":"$pad","body":"SELECT 1"}"""
            }

            EntryKind.PARAMETER_SET -> {
                """{"name":"${kind.entryName}","display_name":"S","description":"$pad","parameters":[]}"""
            }

            EntryKind.PIPELINE -> {
                """{"schema_version":1,"name":"${kind.entryName}","display_name":"$pad","nodes":[]}"""
            }
        }

    /** The import bytes of one entry, measured the way the seeder serializes it — independently of the seeder's own code. */
    private fun importBytes(
        kind: EntryKind,
        entry: String,
    ): Int {
        val node = mapper.readTree(entry)
        val body =
            when (kind) {
                EntryKind.PARAMETER_SET -> ParameterSetFixture.parse(node, 0, tempDir).envelope(UUID.randomUUID(), mapper)
                EntryKind.TEMPLATE, EntryKind.PIPELINE -> mapper.writeValueAsString(node)
            }
        return body.toByteArray(Charsets.UTF_8).size
    }

    /** An entry of exactly [bytes] import bytes: the marker, then ASCII padding to the size. */
    private fun sizedEntry(
        kind: EntryKind,
        bytes: Int,
    ): String {
        val base = importBytes(kind, entryJson(kind, CONTENT_MARKER))
        val entry = entryJson(kind, CONTENT_MARKER + "Q".repeat(bytes - base))
        importBytes(kind, entry) shouldBe bytes
        return entry
    }

    private fun sizedFile(
        kind: EntryKind,
        bytes: Int,
    ): String = file("""{"${kind.array}":[${sizedEntry(kind, bytes)}]}""")

    private fun verifyImports(
        kind: EntryKind?,
        times: Int,
    ) {
        verify(exactly = if (kind == EntryKind.TEMPLATE) times else 0) { templates.import(any(), any(), any()) }
        verify(exactly = if (kind == EntryKind.PARAMETER_SET) times else 0) { parameterSets.import(any(), any(), any()) }
        verify(exactly = if (kind == EntryKind.PIPELINE) times else 0) { pipelines.import(any(), any(), any()) }
    }

    @ParameterizedTest
    @EnumSource(EntryKind::class)
    fun `an entry of exactly the request cap seeds - the cap passes, as on REST`(kind: EntryKind) {
        every { templates.import(any(), any(), any()) } returns emptyList()

        seeder(sizedFile(kind, MIN_CAP.toInt()), maxRequestBytes = MIN_CAP).seed(workspaceId, userId)

        verifyImports(kind, times = 1)
    }

    @ParameterizedTest
    @EnumSource(EntryKind::class)
    fun `an entry one byte over the request cap is refused at construction - no import runs, and the refusal quotes no content`(
        kind: EntryKind,
    ) {
        val over = MIN_CAP.toInt() + 1
        val path = sizedFile(kind, over)

        val error = shouldThrow<ExampleContentFileException> { seeder(path, maxRequestBytes = MIN_CAP) }

        verifyImports(null, times = 0)
        val message = requireNotNull(error.message)
        message.shouldContain("'$path'")
        message.shouldContain("${kind.word} '${kind.entryName}'")
        message.shouldContain("is $over bytes")
        message.shouldContain("limit of $MIN_CAP bytes")
        message.shouldContain("datapipelines.web.max-request-bytes")
        message.shouldNotContain(CONTENT_MARKER)
        message.shouldNotContain("QQQQ")
    }

    @Test
    fun `the cap is the configured bean's value - the same entry passes a larger cap`() {
        val path = sizedFile(EntryKind.PIPELINE, MIN_CAP.toInt() + 1)

        seeder(path, maxRequestBytes = MIN_CAP + 1).seed(workspaceId, userId)

        verifyImports(EntryKind.PIPELINE, times = 1)
    }

    @Test
    fun `the three shipped example files load under the request cap's minimum`() {
        val shipped =
            listOf(
                "scripts/sample-data/content/examples.json",
                "scripts/sample-data/content/examples-lake.json",
                "scripts/sample-data-trade/content/examples.json",
            ).joinToString(",") { relative ->
                tempDir.resolve(relative.replace('/', '_')).also { it.writeText(TestRepoFiles.read(relative)) }.toString()
            }

        visibleDatasources()

        seeder(shipped, maxRequestBytes = MIN_CAP).seedablePipelines(workspaceId).shouldNotBeEmpty()
    }

    private companion object {
        /** The cap's legal minimum: the strictest a deployment can set. */
        const val MIN_CAP: Long = RequestLimits.MIN_REQUEST_BYTES

        /** Planted in every sized entry: a refusal message that quoted the entry would carry it. */
        const val CONTENT_MARKER = "ENTRYCONTENTMARKER"
    }
}
