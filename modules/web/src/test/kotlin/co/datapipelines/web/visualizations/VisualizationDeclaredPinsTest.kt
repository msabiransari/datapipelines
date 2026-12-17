package co.datapipelines.web.visualizations

import co.datapipelines.application.promotion.FamilySaveHooks
import co.datapipelines.application.promotion.VisualizationPromotableFamily
import co.datapipelines.application.promotion.VisualizationReleasedDef
import co.datapipelines.dependencies.DeclaredPin
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.visualization.ArtifactRef
import co.datapipelines.visualization.RendererKind
import co.datapipelines.visualization.RendererSpec
import co.datapipelines.visualization.TransformBinding
import co.datapipelines.visualization.VisualizationBody
import co.datapipelines.visualization.VisualizationRepository
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import io.kotest.matchers.collections.shouldContainExactly
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/** Pure body-only `declaredPins` proof for a visualization with a script template pin (#1291 D1). */
class VisualizationDeclaredPinsTest {
    @Test
    fun `visualization declaredPins extracts script template pin with directKey and zero repository calls`() {
        val visualizations = mockk<VisualizationRepository>(relaxed = false)
        val templates = mockk<TemplateRepository>(relaxed = false)
        val family = VisualizationPromotableFamily(visualizations, templates, hooks = FamilySaveHooks.readOnlyForUnitTest())
        val ws = OwnerScope.Workspace(UUID.fromString("00000000-0000-0000-0000-000000000777"))
        val def =
            VisualizationReleasedDef(
                id = UUID.fromString("55555555-5555-5555-5555-555555555555"),
                name = "chart_one",
                displayName = "Chart One",
                version = 1,
                bodyHash = "5".repeat(64),
                releasedAt = Instant.EPOCH,
                body =
                    VisualizationBody(
                        displayName = "Chart One",
                        renderer = RendererSpec(RendererKind.TABLE, "1"),
                        inputs = emptyMap(),
                        transform = TransformBinding(ArtifactRef("acme/script", 3), emptyMap()),
                        config = JsonNodeFactory.instance.objectNode(),
                    ),
            )

        family.declaredPins(ws, def) shouldContainExactly
            listOf(DeclaredPin(FamilyKey.TEMPLATE, "acme/script", 3, directKey = LogicalObjectKey.of("acme/script")))
        verify(exactly = 0) { templates.findVersionDetail(any(), any(), any()) }
        verify(exactly = 0) { visualizations.findVersionDetail(any(), any(), any()) }
    }
}
