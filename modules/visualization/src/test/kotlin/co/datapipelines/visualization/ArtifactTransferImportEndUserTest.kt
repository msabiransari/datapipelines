package co.datapipelines.visualization

import co.datapipelines.pipeline.EndUserParameter
import co.datapipelines.pipeline.ReadLens
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.visualization.VisualizationTestDb.AUTHOR
import co.datapipelines.visualization.VisualizationTestDb.OTHER_WORKSPACE
import co.datapipelines.visualization.VisualizationTestDb.WORKSPACE
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * #1124 preactivation — an import carries a document saved elsewhere, possibly before the end user's rules existed.
 * The import judges it by today's rules: a source binding or an outgoing override on `end_user_id` is refused with the
 * validator's own reason and NOTHING lands (the import is one transaction); the same dashboard without them, over a
 * release that declares the name, round-trips and still reads the end user.
 */
class ArtifactTransferImportEndUserTest {
    private lateinit var h: LifecycleHarness
    private lateinit var transfer: ArtifactTransferService

    @BeforeEach
    fun reset() {
        VisualizationTestDb.reset()
        h =
            LifecycleHarness(
                lookupPreparation =
                    DashboardLookupPreparation { workspace, lookup, _ ->
                        require(workspace == WORKSPACE || workspace == OTHER_WORKSPACE)
                        require(lookup == LOOKUP)
                        LookupPreparation.Ready { null }
                    },
            )
        transfer =
            ArtifactTransferService(
                h.visualizations,
                h.dashboards,
                EmptyBundle,
                VisualizationReader(),
                DashboardReader(),
                transactions = h.transactions,
                releaseRules = h.importReleaseRules,
            )
        // The pinned release declares the reserved name beside its own two parameters.
        val pinned = h.fakes.pipelines.getValue(ValidatorFakes.PIPELINE_REF)
        h.fakes.pipelines[ValidatorFakes.PIPELINE_REF] =
            pinned.copy(parameters = pinned.parameters + PipelineParameterFact(EndUserParameter.NAME, required = true))
    }

    @Test
    fun `an envelope binding end_user_id is refused at the binding's path and nothing lands`() {
        val envelope = freshIds(exported())
        objectAt(source(envelope), "parameters").putObject(EndUserParameter.NAME).put("value", "someone")

        val refusal = shouldThrow<DatapipelinesException> { transfer.importDashboard(OTHER_WORKSPACE, envelope, AUTHOR) }

        withClue("${refusal.code} ${refusal.details}") {
            reasons(refusal) shouldBe listOf(DashboardValidator.REASON_END_USER_BOUND)
        }
        withClue("nothing may land") {
            count("dashboards", OTHER_WORKSPACE) shouldBe 0
            count("visualizations", OTHER_WORKSPACE) shouldBe 0
        }
    }

    @Test
    fun `an envelope overriding end_user_id is refused with its own reason and nothing lands`() {
        val envelope = freshIds(exported())
        val sourceName = source(envelope)["name"].asText()
        objectAt(dashboard(envelope), "outgoing_overrides")
            .putObject(sourceName)
            .putObject(EndUserParameter.NAME)
            .put("value", "someone")

        val refusal = shouldThrow<DatapipelinesException> { transfer.importDashboard(OTHER_WORKSPACE, envelope, AUTHOR) }

        withClue("${refusal.code} ${refusal.details}") {
            reasons(refusal) shouldBe listOf(DashboardValidator.REASON_END_USER_OVERRIDDEN)
        }
        count("dashboards", OTHER_WORKSPACE) shouldBe 0
    }

    @Test
    fun `a clean dashboard over a release that declares the name round-trips and still reads the end user`() {
        val envelope = freshIds(exported())

        val imported = transfer.importDashboard(OTHER_WORKSPACE, envelope, AUTHOR)

        count("dashboards", OTHER_WORKSPACE) shouldBe 1
        val landed =
            h.dashboards.findServed(OTHER_WORKSPACE, ReadLens.Everything, imported.dashboard.detail.artifactId)
                ?: error("the imported dashboard is not served in the other workspace")
        landed.body.endUserLookup shouldBe LOOKUP
        h.dashboards.readsEndUser(OTHER_WORKSPACE, DashboardDocument(landed.record.name, landed.body)) shouldBe true
    }

    /** A released visualization and a released dashboard pinning it, exported from [WORKSPACE]. */
    private fun exported(): ObjectNode {
        val visualization = h.createVisualization()
        val releasedViz = h.visualizations.release(WORKSPACE, visualization.record.id, visualization.detail.bodyHash, AUTHOR)
        val base = h.dashboardDocument(visualizationVersion = releasedViz.version.detail.version)
        val document = base.copy(body = base.body.copy(endUserLookup = LOOKUP))
        val dashboard = h.dashboards.create(WORKSPACE, document, AUTHOR, co.datapipelines.pipeline.WriteSurface.MCP)
        h.dashboards.release(WORKSPACE, dashboard.record.id, dashboard.detail.bodyHash, AUTHOR)
        return transfer.exportDashboard(WORKSPACE, dashboard.record.id)
    }

    /** New ids for the dashboard and its bundled visualization, so the other workspace receives them as new. */
    private fun freshIds(envelope: ObjectNode): ObjectNode {
        dashboard(envelope).put("id", UUID.randomUUID().toString())
        val bundled = (envelope.get("visualizations") as ArrayNode).get(0) as ObjectNode
        (bundled.get("visualization") as ObjectNode).put("id", UUID.randomUUID().toString())
        return envelope
    }

    /** [parent]'s object member [name], created when absent. */
    private fun objectAt(
        parent: ObjectNode,
        name: String,
    ): ObjectNode = parent.get(name) as? ObjectNode ?: parent.putObject(name)

    private fun dashboard(envelope: ObjectNode): ObjectNode = envelope.get("dashboard") as ObjectNode

    private fun source(envelope: ObjectNode): ObjectNode = (dashboard(envelope).get("sources") as ArrayNode).get(0) as ObjectNode

    /** Every failure's `details.reason`, whichever envelope the import's refusal carries them in. */
    private fun reasons(refusal: DatapipelinesException): List<String> {
        val failures = refusal.details["failures"] as? List<*> ?: listOf(refusal.details)
        return failures.mapNotNull { failure -> ((failure as? Map<*, *>)?.get("details") as? Map<*, *>)?.get("reason") as? String }
    }

    private fun count(
        table: String,
        workspace: UUID,
    ): Int = h.jdbc.queryForObject("SELECT count(*) FROM $table WHERE workspace_id = :ws", mapOf("ws" to workspace), Int::class.java) ?: 0

    private companion object {
        val LOOKUP = EndUserLookup(TemplateRef("acme/people/search.sql", 1), "people")
    }

    /** A TemplateBundle that records and answers nothing; these cases carry no templates. */
    private object EmptyBundle : TemplateBundle {
        override fun export(
            workspaceId: UUID,
            pins: List<TemplateRef>,
        ): List<JsonNode> = emptyList()

        override fun import(
            workspaceId: UUID,
            templates: List<JsonNode>,
            actor: UUID,
        ) = Unit
    }
}
