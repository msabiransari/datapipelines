package co.datapipelines.visualization

import co.datapipelines.parameters.EndUserDatasources
import co.datapipelines.parameters.UnsupportedPicker
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.ReadLens
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.pipeline.WriteSurface
import co.datapipelines.typesystem.Dialect
import co.datapipelines.visualization.VisualizationTestDb.AUTHOR
import co.datapipelines.visualization.VisualizationTestDb.WORKSPACE
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** Tests for staging validation overlays, validator.over(), and additional validator/lifecycle rules (#1291 B a-d, f). */
class StagingValidationTest {
    @BeforeEach
    fun clean() {
        VisualizationTestDb.reset()
    }

    @Test
    fun `Ba DashboardService validateForStaging validates against overlays without modifying dashboard tables`() {
        val h = LifecycleHarness()
        val overlayFakes = ValidatorFakes.Fakes()
        h.fakes.pipelines.clear()
        h.fakes.sets.clear()

        val document = h.dashboardDocument(visualizationVersion = ValidatorFakes.VISUALIZATION_REF.version)
        val beforeDashboards = countRows(h, "dashboards")
        val beforeVersions = countRows(h, "dashboard_versions")

        h.dashboards.validateForStaging(
            WORKSPACE,
            document,
            overlayFakes.pipelineFacts,
            overlayFakes.setFacts,
            overlayFakes.visualizationPins,
        ) shouldBe document

        val importRefusal = shouldThrow<ArtifactValidationException> { h.dashboards.validateForImport(WORKSPACE, document) }
        importRefusal.result.failures.map { it.code } shouldContain DashboardErrorCodes.IMPORT_MISSING_DEPENDENCY

        val emptyOverlaysRefusal =
            shouldThrow<ArtifactValidationException> {
                h.dashboards.validateForStaging(
                    WORKSPACE,
                    document,
                    PipelineReleaseFacts { _, _ -> null },
                    ParameterSetFacts { _, _ -> null },
                    VisualizationPins { _, _ -> null },
                )
            }
        emptyOverlaysRefusal.result.failures.map { it.code } shouldContain DashboardErrorCodes.IMPORT_MISSING_DEPENDENCY

        countRows(h, "dashboards") shouldBe beforeDashboards
        countRows(h, "dashboard_versions") shouldBe beforeVersions
    }

    @Test
    fun `Bb prepareImportLookupForStaging handles absent lookup, refused overlays, and ready lookup with requireReleased`() {
        val preparedCalls = mutableListOf<Pair<EndUserLookup, Boolean>>()
        val readyResult = LookupPreparation.Ready { null }
        val h =
            LifecycleHarness(
                lookupPreparation = { _, lookup, requireReleased ->
                    preparedCalls += lookup to requireReleased
                    readyResult
                },
            )
        val overlayFakes = ValidatorFakes.Fakes()
        overlayFakes.sets[ValidatorFakes.SET_REF] =
            overlayFakes.sets.getValue(ValidatorFakes.SET_REF).copy(readsEndUser = true)
        h.fakes.pipelines.clear()
        h.fakes.sets.clear()

        val baseDoc = h.dashboardDocument(visualizationVersion = ValidatorFakes.VISUALIZATION_REF.version)
        val lookup = EndUserLookup(TemplateRef("finance/lookup/users.sql", 1), "pg")
        val withLookup = baseDoc.copy(body = baseDoc.body.copy(endUserLookup = lookup))

        h.dashboards
            .prepareImportLookupForStaging(
                WORKSPACE,
                baseDoc,
                overlayFakes.pipelineFacts,
                overlayFakes.setFacts,
                overlayFakes.visualizationPins,
            ).shouldBeNull()
        preparedCalls shouldBe emptyList()

        val refused =
            h.dashboards
                .prepareImportLookupForStaging(
                    WORKSPACE,
                    withLookup,
                    PipelineReleaseFacts { _, _ -> null },
                    overlayFakes.setFacts,
                    overlayFakes.visualizationPins,
                ).shouldBeInstanceOf<LookupPreparation.Refused>()
        refused.failure.code shouldBe DashboardErrorCodes.DEPENDENCY_NOT_FOUND
        preparedCalls shouldBe emptyList()

        val ready =
            h.dashboards.prepareImportLookupForStaging(
                WORKSPACE,
                withLookup,
                overlayFakes.pipelineFacts,
                overlayFakes.setFacts,
                overlayFakes.visualizationPins,
            )
        ready shouldBe readyResult
        preparedCalls shouldBe listOf(lookup to true)
    }

    @Test
    fun `Bc VisualizationService validateForStaging resolves transform pins from overlay while validateForImport refuses`() {
        val h = LifecycleHarness()
        val overlayFakes = ValidatorFakes.Fakes()
        h.fakes.templates.clear()
        val document = h.visualizationDocument()

        h.visualizations.validateForStaging(WORKSPACE, document, overlayFakes.templateFacts) shouldBe document

        val importRefusal = shouldThrow<ArtifactValidationException> { h.visualizations.validateForImport(WORKSPACE, document) }
        importRefusal.result.failures.map { it.code } shouldContain VisualizationErrorCodes.IMPORT_MISSING_TEMPLATE
    }

    @Test
    fun `Bd DashboardValidator over preserves caps over new dependency facts`() {
        val overlayFakes = ValidatorFakes.Fakes()
        val emptyDash =
            DashboardValidator(
                pipelines = PipelineReleaseFacts { _, _ -> null },
                sets = ParameterSetFacts { _, _ -> null },
                visualizations = VisualizationPins { _, _ -> null },
                maxRefreshSeconds = 60,
                maxExecutionsPerRefresh = 1,
            )
        val overCapDoc =
            ValidatorFakes.dashboardDocument(DocumentFixtures.dashboard()).let { doc ->
                doc.copy(
                    body =
                        doc.body.copy(
                            timeouts = DashboardTimeouts(refreshSeconds = 120),
                            visualizations = doc.body.visualizations.map { it.copy(timeoutSeconds = 30) },
                        ),
                )
            }
        val beforeCodes =
            emptyDash
                .validate(WORKSPACE, overCapDoc, requireReleasedSources = true)
                .shouldBeInstanceOf<ArtifactValidation.Invalid>()
                .result.failures
                .map { it.code }
        beforeCodes shouldContain DashboardErrorCodes.DEPENDENCY_NOT_FOUND
        beforeCodes shouldContain DashboardErrorCodes.BODY_INVALID

        val overlayDash = emptyDash.over(overlayFakes.pipelineFacts, overlayFakes.setFacts, overlayFakes.visualizationPins)
        val afterFailures =
            overlayDash
                .validate(WORKSPACE, overCapDoc, requireReleasedSources = true)
                .shouldBeInstanceOf<ArtifactValidation.Invalid>()
                .result.failures
        afterFailures.map { it.code } shouldBe listOf(DashboardErrorCodes.BODY_INVALID)
        afterFailures.single().path shouldBe "timeouts.refresh_seconds"
        afterFailures.single().details["max"] shouldBe 60

        val zeroExecOverlay =
            DashboardValidator(
                pipelines = PipelineReleaseFacts { _, _ -> null },
                sets = ParameterSetFacts { _, _ -> null },
                visualizations = VisualizationPins { _, _ -> null },
                maxRefreshSeconds = 900,
                maxExecutionsPerRefresh = 0,
            ).over(overlayFakes.pipelineFacts, overlayFakes.setFacts, overlayFakes.visualizationPins)
        val execFailures =
            zeroExecOverlay
                .validate(WORKSPACE, ValidatorFakes.dashboardDocument(DocumentFixtures.dashboard()), requireReleasedSources = true)
                .shouldBeInstanceOf<ArtifactValidation.Invalid>()
                .result.failures
        execFailures.map { it.code } shouldBe listOf(DashboardErrorCodes.TOO_MANY_INVOCATIONS)
        execFailures.single().details["max"] shouldBe 0
    }

    @Test
    fun `Bd VisualizationValidator over preserves planted chart rules over new template facts`() {
        val overlayFakes = ValidatorFakes.Fakes()
        val schemaJson =
            """{"${'$'}schema":"https://json-schema.org/draft/2020-12/schema",""" +
                """"type":"object","required":["planted_field"]}"""
        val plantedSchema = ChartSchemaValidator(resources = mapOf(ChartSchemas.ID_PREFIX + ChartSchemas.BAR to schemaJson))
        val plantedViz =
            VisualizationValidator(
                templates = TemplateContractFacts { _, _ -> TemplatePin.NotFound },
                charts = ChartDocumentRules(plantedSchema),
            )
        val vizDoc = ValidatorFakes.visualizationDocument(DocumentFixtures.visualization())
        val afterViz =
            plantedViz
                .over(overlayFakes.templateFacts)
                .validate(WORKSPACE, vizDoc)
                .shouldBeInstanceOf<ArtifactValidation.Invalid>()
                .result.failures
        afterViz shouldHaveSize 1
        afterViz.single().code shouldBe VisualizationErrorCodes.CONFIG_SCHEMA_INVALID
        afterViz.single().details["keyword"] shouldBe "required"
    }

    @Test
    fun `Bf DashboardValidator reports H2 unsupported end-user pickers on parameter set`() {
        val fakes = ValidatorFakes.Fakes()
        fakes.sets[ValidatorFakes.SET_REF] =
            fakes.sets.getValue(ValidatorFakes.SET_REF).copy(
                endUserUnsupported =
                    listOf(
                        UnsupportedPicker(
                            index = 0,
                            parameter = "year",
                            datasource = "h2_local",
                            dialect = Dialect.H2,
                            template = TemplateRef("finance/pickers/year.sql", 1),
                            reason = EndUserDatasources.REASON_READS,
                        ),
                        UnsupportedPicker(
                            index = 1,
                            parameter = "currency",
                            datasource = "h2_local",
                            dialect = Dialect.H2,
                            template = TemplateRef("finance/pickers/currency.sql", 1),
                            reason = EndUserDatasources.REASON_UNDECIDED,
                        ),
                    ),
            )
        val doc = ValidatorFakes.dashboardDocument(DocumentFixtures.dashboard())
        val failures =
            fakes
                .dashboardValidator()
                .validate(WORKSPACE, doc, requireReleasedSources = false)
                .shouldBeInstanceOf<ArtifactValidation.Invalid>()
                .result.failures
        failures shouldHaveSize 2
        failures[0].code shouldBe DashboardErrorCodes.BODY_INVALID
        failures[0].path shouldBe "parameter_set"
        failures[0].details shouldBe
            mapOf(
                "reason" to "end_user_unsupported",
                "parameter" to "year",
                "datasource" to "h2_local",
                "reading" to EndUserDatasources.REASON_READS,
            )
        failures[1].details["reading"] shouldBe EndUserDatasources.REASON_UNDECIDED
    }

    @Test
    fun `Bf VisualizationValidator reports table config schema problems with renderer details`() {
        val fakes = ValidatorFakes.Fakes()
        val badTable =
            DocumentFixtures.table().apply {
                (get("config") as com.fasterxml.jackson.databind.node.ObjectNode).put("page_size", 0)
            }
        val failures =
            fakes
                .visualizationValidator()
                .validate(WORKSPACE, ValidatorFakes.visualizationDocument(badTable))
                .shouldBeInstanceOf<ArtifactValidation.Invalid>()
                .result.failures
        failures shouldHaveSize 1
        failures.single().code shouldBe VisualizationErrorCodes.CONFIG_SCHEMA_INVALID
        failures.single().path shouldBe "config.page_size"
        failures.single().details shouldBe mapOf("reason" to "out_of_range", "renderer" to RendererKind.TABLE.wire)
    }

    @Test
    fun `Bf auditIdentity and auditVersionIdentity enforce ReadLens across draft, released and absent artifacts`() {
        val h = LifecycleHarness()
        val vizDraft = h.createVisualization()
        val vizId = vizDraft.record.id
        val vizName = vizDraft.record.name
        val narrowAdmitting = ReadLens.Only(setOf(vizName))
        val narrowBlocking = ReadLens.Only(setOf("other/name"))

        h.visualizations.auditIdentity(WORKSPACE, ReadLens.Everything, vizId) shouldBe (vizName to 1)
        h.visualizations.auditIdentity(WORKSPACE, narrowAdmitting, vizId).shouldBeNull()
        h.visualizations.auditIdentity(WORKSPACE, narrowBlocking, vizId).shouldBeNull()
        h.visualizations.auditVersionIdentity(WORKSPACE, ReadLens.Everything, vizId, 1) shouldBe (vizName to 1)
        h.visualizations.auditVersionIdentity(WORKSPACE, narrowAdmitting, vizId, 1).shouldBeNull()

        h.visualizations.release(WORKSPACE, vizId, vizDraft.detail.bodyHash, AUTHOR)
        h.visualizations.auditIdentity(WORKSPACE, ReadLens.Everything, vizId) shouldBe (vizName to 1)
        h.visualizations.auditIdentity(WORKSPACE, narrowAdmitting, vizId) shouldBe (vizName to 1)
        h.visualizations.auditIdentity(WORKSPACE, narrowBlocking, vizId).shouldBeNull()
        h.visualizations.auditVersionIdentity(WORKSPACE, narrowAdmitting, vizId, 1) shouldBe (vizName to 1)
        h.visualizations.auditVersionIdentity(WORKSPACE, narrowBlocking, vizId, 1).shouldBeNull()

        val dashDraft = h.dashboards.create(WORKSPACE, h.dashboardDocument(visualizationVersion = 1), AUTHOR, WriteSurface.MCP)
        val dashId = dashDraft.record.id
        val dashName = dashDraft.record.name
        h.dashboards.auditIdentity(WORKSPACE, ReadLens.Everything, dashId) shouldBe (dashName to 1)
        h.dashboards.auditIdentity(WORKSPACE, ReadLens.Only(setOf(dashName)), dashId).shouldBeNull()
        h.dashboards.auditVersionIdentity(WORKSPACE, ReadLens.Everything, dashId, 1) shouldBe (dashName to 1)

        h.dashboards.release(WORKSPACE, dashId, dashDraft.detail.bodyHash, AUTHOR)
        h.dashboards.auditIdentity(WORKSPACE, ReadLens.Only(setOf(dashName)), dashId) shouldBe (dashName to 1)
        h.dashboards.auditVersionIdentity(WORKSPACE, ReadLens.Only(setOf(dashName)), dashId, 1) shouldBe (dashName to 1)
        h.dashboards.auditIdentity(WORKSPACE, ReadLens.Everything, java.util.UUID.randomUUID()).shouldBeNull()
    }

    private fun countRows(
        h: LifecycleHarness,
        table: String,
    ): Int = checkNotNull(h.jdbc.queryForObject("SELECT COUNT(*) FROM $table", emptyMap<String, Any>(), Int::class.java))
}
