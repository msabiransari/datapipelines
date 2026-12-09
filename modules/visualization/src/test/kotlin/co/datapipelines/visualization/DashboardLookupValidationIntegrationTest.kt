package co.datapipelines.visualization

import co.datapipelines.pipeline.EndUserParameter
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.pipeline.ValidationFailure
import co.datapipelines.pipeline.WriteSurface
import co.datapipelines.visualization.VisualizationTestDb.AUTHOR
import co.datapipelines.visualization.VisualizationTestDb.WORKSPACE
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID

class DashboardLookupValidationIntegrationTest {
    private val lookup = EndUserLookup(TemplateRef("people/search.sql", 2), "school")
    private val templateFailure =
        ValidationFailure(
            DashboardErrorCodes.BODY_INVALID,
            "end_user_lookup.template",
            "The lookup query must bind :search as its only parameter.",
            mapOf("reason" to "end_user_lookup_bind"),
        )
    private val datasourceFailure =
        ValidationFailure(DashboardErrorCodes.DEPENDENCY_NOT_FOUND, "end_user_lookup.datasource", "The lookup datasource is missing.")
    private val draftLookup = LookupCall(WORKSPACE, lookup, requireReleased = false)
    private val preparation = RefusingLookup()
    private lateinit var harness: LifecycleHarness
    private lateinit var document: DashboardDocument

    @BeforeEach
    fun reset() {
        VisualizationTestDb.reset()
        harness = LifecycleHarness(lookupPreparation = preparation)
        val pinned = harness.fakes.pipelines.getValue(ValidatorFakes.PIPELINE_REF)
        harness.fakes.pipelines[ValidatorFakes.PIPELINE_REF] =
            pinned.copy(parameters = pinned.parameters + PipelineParameterFact(EndUserParameter.NAME, required = true))
        val visualization = harness.createVisualization()
        val base = harness.dashboardDocument(visualization.detail.version)
        document = base.copy(body = base.body.copy(endUserLookup = lookup))
    }

    @Test
    fun `validate returns both trial failures in order for a valid dashboard shape`() {
        val invalid = harness.dashboards.validate(WORKSPACE, document).shouldBeInstanceOf<ArtifactValidation.Invalid>()

        invalid.result.failures shouldBe listOf(templateFailure, datasourceFailure)
        preparation.trials shouldBe listOf(draftLookup)
        preparation.diagnosticReads shouldBe emptyList()
    }

    @Test
    fun `validate appends lookup diagnostics to shape failures without running a trial`() {
        val invalidShape = document.copy(body = document.body.copy(displayName = ""))

        val invalid = harness.dashboards.validate(WORKSPACE, invalidShape).shouldBeInstanceOf<ArtifactValidation.Invalid>()

        invalid.result.failures shouldBe
            listOf(
                ValidationFailure(DashboardErrorCodes.BODY_INVALID, "display_name", "display_name is blank.", mapOf("reason" to "blank")),
                datasourceFailure,
            )
        preparation.diagnosticReads shouldBe listOf(draftLookup)
        preparation.trials shouldBe emptyList()
    }

    @Test
    fun `create refuses a failed lookup trial and leaves no dashboard in the repository`() {
        val refusal =
            shouldThrow<ArtifactValidationException> {
                harness.dashboards.create(WORKSPACE, document, AUTHOR, WriteSurface.MCP)
            }

        refusal.code shouldBe DashboardErrorCodes.BODY_INVALID
        refusal.result.failures shouldBe listOf(templateFailure, datasourceFailure)
        preparation.trials shouldBe listOf(draftLookup)
        harness.dashboardRepository.findRecordByName(WORKSPACE, document.name) shouldBe null
    }

    private data class LookupCall(
        val workspaceId: UUID,
        val lookup: EndUserLookup,
        val requireReleased: Boolean,
    )

    private inner class RefusingLookup : DashboardLookupPreparation {
        val trials = mutableListOf<LookupCall>()
        val diagnosticReads = mutableListOf<LookupCall>()

        override fun prepare(
            workspaceId: UUID,
            lookup: EndUserLookup,
            requireReleased: Boolean,
        ): LookupPreparation {
            trials += LookupCall(workspaceId, lookup, requireReleased)
            return LookupPreparation.Refused(templateFailure, additional = listOf(datasourceFailure))
        }

        override fun diagnostics(
            workspaceId: UUID,
            lookup: EndUserLookup,
            requireReleased: Boolean,
        ): List<ValidationFailure> {
            diagnosticReads += LookupCall(workspaceId, lookup, requireReleased)
            return listOf(datasourceFailure)
        }
    }
}
