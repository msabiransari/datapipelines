package co.datapipelines.visualization

import co.datapipelines.pipeline.EndUserParameter
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.pipeline.TemplateType
import co.datapipelines.pipeline.ValidationFailure
import co.datapipelines.pipeline.WriteSurface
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
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * #1234 — a dashboard's end-user lookup travels with it: what the export carries, and the order in which a native import
 * judges, tries and lands. The template side is [FakeLookupBundle]; `LookupBundleIntegrationTest` (web) proves the real one.
 */
class ArtifactTransferLookupTest {
    private val prepared = mutableListOf<EndUserLookup>()
    private lateinit var h: LifecycleHarness
    private lateinit var bundle: FakeLookupBundle

    @BeforeEach
    fun reset() {
        VisualizationTestDb.reset()
        prepared.clear()
        h =
            LifecycleHarness(
                lookupPreparation =
                    DashboardLookupPreparation { _, lookup, _ ->
                        prepared += lookup
                        LookupPreparation.Ready { null }
                    },
            )
        bundle = FakeLookupBundle()
        val pinned = h.fakes.pipelines.getValue(ValidatorFakes.PIPELINE_REF)
        h.fakes.pipelines[ValidatorFakes.PIPELINE_REF] =
            pinned.copy(parameters = pinned.parameters + PipelineParameterFact(EndUserParameter.NAME, required = true))
    }

    private fun transfer(port: TemplateBundle = bundle) =
        ArtifactTransferService(
            h.visualizations,
            h.dashboards,
            port,
            VisualizationReader(),
            DashboardReader(),
            transactions = h.transactions,
            releaseRules = h.importReleaseRules,
            dashboardRules = { pins -> DashboardValidator(h.fakes.pipelineFacts, h.fakes.setFacts, pins) },
        )

    // ---- export -------------------------------------------------------------------------------------------

    @Test
    fun `an export carries the lookup's released closure, its pins and the datasource name`() {
        bundle.released = listOf(template(LOOKUP.template), template(LIBRARY))

        val envelope = transfer().exportDashboard(WORKSPACE, released())

        envelope.fieldNames().asSequence().toList() shouldBe listOf("dashboard", "visualizations", "templates", "manifest")
        envelope["templates"].map { it["id"].asText() to it["version"].asInt() } shouldBe
            listOf("acme/people/search.sql" to 1, "acme/people/filters.ftl" to 4)
        val manifest = envelope["manifest"]
        manifest["template_pins"].toString() shouldBe
            """[{"id":"acme/people/search.sql","version":1},{"id":"acme/people/filters.ftl","version":4}]"""
        manifest["datasource"].asText() shouldBe "people"
        bundle.events shouldBe listOf("exportReleased ${LOOKUP.template}")
        listOf("visualization_pins", "pipeline_pins", "parameter_set_pin").forEach { member ->
            withClue(member) { manifest.has(member) shouldBe true }
        }
    }

    @Test
    fun `an incomplete closure exports nothing`() {
        val id = released()
        bundle.released = null

        val refusal = shouldThrow<ArtifactValidationException> { transfer().exportDashboard(WORKSPACE, id) }

        refusal.code shouldBe DashboardErrorCodes.DEPENDENCY_NOT_FOUND
        refusal.result.failures
            .single()
            .path shouldBe "end_user_lookup.template"
        refusal.result.failures
            .single()
            .details shouldBe mapOf("kind" to "template", "name" to "acme/people/search.sql", "version" to 1)
    }

    @Test
    fun `an export without a lookup carries none of the three members`() {
        val envelope = transfer().exportDashboard(WORKSPACE, released(lookup = null))

        envelope.fieldNames().asSequence().toList() shouldBe listOf("dashboard", "visualizations", "manifest")
        envelope["manifest"].has("template_pins") shouldBe false
        envelope["manifest"].has("datasource") shouldBe false
        bundle.events shouldBe emptyList()
    }

    // ---- import: the order ----------------------------------------------------------------------------------

    @Test
    fun `an import judges the bundle, tries the lookup once and lands the templates once`() {
        bundle.nestedExport = listOf(template(TRANSFORM))
        bundle.released = listOf(template(LOOKUP.template))
        val envelope = envelope()
        bundle.events.clear()
        prepared.clear()

        val imported = transfer().importDashboard(OTHER_WORKSPACE, envelope, AUTHOR)

        imported.dashboard.created shouldBe true
        bundle.events shouldBe listOf("open", "validate", "trial", "land")
        withClue("the stored-release trial is the promotion step's, not the native import's") { prepared shouldBe emptyList() }
        val opened = checkNotNull(bundle.opened)
        opened.lookup shouldBe LOOKUP.template
        opened.transforms shouldBe listOf(TRANSFORM)
        opened.topLevel.map { it["id"].asText() } shouldBe listOf("acme/people/search.sql")
        opened.nested.map { it["id"].asText() } shouldBe listOf("finance/scripts/revenue_bars")
    }

    @Test
    fun `a lookup-free import ignores a malformed templates member and lands its nested ones as before`() {
        val envelope = envelope(lookup = null)
        envelope.put("templates", "not an array")

        transfer().importDashboard(OTHER_WORKSPACE, envelope, AUTHOR).dashboard.created shouldBe true

        bundle.events shouldBe listOf("import")
    }

    @Test
    fun `an absent and a null templates member are both empty`() {
        listOf<(ObjectNode) -> Unit>({ it.remove("templates") }, { it.putNull("templates") }).forEach { edit ->
            val envelope = envelope().also(edit)
            bundle.missing = NO_TEMPLATE
            shouldThrow<ArtifactValidationException> { transfer().importDashboard(OTHER_WORKSPACE, envelope, AUTHOR) }
            checkNotNull(bundle.opened).topLevel shouldBe emptyList()
            VisualizationTestDb.reset()
        }
    }

    @Test
    fun `the first top-level template that is no exact pin is refused by its index before anything is opened`() {
        val malformed =
            mapOf<String, (ObjectNode) -> Unit>(
                "id" to { it.put("id", 7) },
                "no version" to { it.remove("version") },
                "text version" to { it.put("version", "1") },
                "zero version" to { it.put("version", 0) },
            )
        val envelope = envelope()
        malformed.forEach { (what, edit) ->
            withClue(what) {
                val templates = envelope.putArray("templates")
                templates.add(template(LOOKUP.template))
                templates.add(template(LIBRARY).also(edit))
                refusedAt(envelope) shouldBe "templates[1]"
            }
        }
        envelope.putArray("templates").add("not an object")
        refusedAt(envelope) shouldBe "templates[0]"
        bundle.opened shouldBe null
    }

    @Test
    fun `a template the lookup lacks is refused through the import lens before an unrelated one`() {
        val envelope = envelope()
        bundle.missing = NO_TEMPLATE
        bundle.firstUnrelated = 0

        val refusal = shouldThrow<ArtifactValidationException> { transfer().importDashboard(OTHER_WORKSPACE, envelope, AUTHOR) }

        refusal.code shouldBe DashboardErrorCodes.IMPORT_MISSING_DEPENDENCY
        refusal.result.failures
            .single()
            .path shouldBe "end_user_lookup.template"
        bundle.missing = null
        withClue("with the closure complete the unrelated one is next, before its content is judged") {
            refusedAt(envelope) shouldBe "templates[0]"
        }
        withClue("neither refusal validated, tried or landed anything") { bundle.events.toSet() shouldBe setOf("open") }
    }

    @Test
    fun `the dashboard's own rules are judged before the trial`() {
        val envelope = envelope()
        bundle.events.clear()
        h.fakes.pipelines.remove(ValidatorFakes.PIPELINE_REF)

        val refusal = shouldThrow<ArtifactValidationException> { transfer().importDashboard(OTHER_WORKSPACE, envelope, AUTHOR) }

        refusal.code shouldBe DashboardErrorCodes.IMPORT_MISSING_DEPENDENCY
        bundle.events shouldBe listOf("open", "validate")
    }

    @Test
    fun `a refused trial lands nothing`() {
        val envelope = envelope()
        val failing = FakeLookupBundle(LookupPreparation.Refused(QUERY))

        val refusal = shouldThrow<ArtifactValidationException> { transfer(failing).importDashboard(OTHER_WORKSPACE, envelope, AUTHOR) }

        refusal.result.failures
            .single()
            .details shouldBe mapOf("reason" to "end_user_lookup_query")
        failing.events shouldBe listOf("open", "validate", "trial")
        landed() shouldBe 0
    }

    @Test
    fun `a dependency that changed after the trial rolls the whole import back`() {
        val envelope = envelope()
        var seen = -1
        val changed =
            FakeLookupBundle(
                LookupPreparation.Ready {
                    seen = landed("visualizations")
                    QUERY
                },
            )

        shouldThrow<ArtifactValidationException> { transfer(changed).importDashboard(OTHER_WORKSPACE, envelope, AUTHOR) }

        withClue("the recheck ran after the bundled visualization's insert") { seen shouldBe 1 }
        landed("visualizations") shouldBe 0
        landed() shouldBe 0
    }

    // ---- import: a bundled visualization, before the trial ----------------------------------------------------

    @Test
    fun `a bundled visualization is judged over the script the envelope brings`() {
        val envelope = envelope()
        bundle.events.clear()
        // Not stored here: only what the envelope brings can answer the pin before the landing.
        bundle.pins[TRANSFORM] = TemplatePin.NotScript(TemplateType.SQL)

        val refusal = shouldThrow<ArtifactValidationException> { transfer().importDashboard(OTHER_WORKSPACE, envelope, AUTHOR) }

        refusal.code shouldBe VisualizationErrorCodes.TRANSFORM_BINDING_INVALID
        bundle.events shouldBe listOf("open", "validate")
        bundle.pins[TRANSFORM] = TemplatePin.Transform(PipelineVersionStatus.RELEASED, CONTRACT)
        transfer()
            .importDashboard(OTHER_WORKSPACE, envelope, AUTHOR)
            .visualizations
            .single()
            .created shouldBe true
    }

    @Test
    fun `a script that is neither stored nor supplied is the visualization's own refusal`() {
        val envelope = envelope()
        bundle.events.clear()
        h.fakes.templates.remove(ValidatorFakes.TRANSFORM_REF)

        val refusal = shouldThrow<ArtifactValidationException> { transfer().importDashboard(OTHER_WORKSPACE, envelope, AUTHOR) }

        refusal.code shouldBe VisualizationErrorCodes.IMPORT_MISSING_TEMPLATE
        bundle.events shouldBe listOf("open", "validate")
        withClue("a versionless payload may still bring it: the landing decides, after the trial") {
            bundle.arriving += TRANSFORM
            shouldThrow<ArtifactValidationException> { transfer().importDashboard(OTHER_WORKSPACE, envelope, AUTHOR) }
            bundle.events shouldBe listOf("open", "validate", "open", "validate", "trial", "land")
            landed("visualizations") shouldBe 0
        }
    }

    @Test
    fun `the dashboard's inputs are judged over the bundled visualization before the trial`() {
        val envelope = envelope()
        bundle.events.clear()
        val dashboard = dashboard(envelope)
        // Versionless, so its declared hash is not what refuses the edit.
        dashboard.remove("version")
        val occurrence = dashboard["visualizations"][0] as ObjectNode
        val inputs = occurrence["inputs"] as ObjectNode
        inputs.set<JsonNode>("unknown", inputs.remove("revenue"))

        val refusal = shouldThrow<ArtifactValidationException> { transfer().importDashboard(OTHER_WORKSPACE, envelope, AUTHOR) }

        refusal.result.failures
            .map { it.code }
            .toSet() shouldBe setOf(DashboardErrorCodes.INPUT_UNBOUND)
        bundle.events shouldBe listOf("open", "validate")
        withClue("a versionless visualization has no version to pin yet: its landing decides") {
            (envelope["visualizations"][0]["visualization"] as ObjectNode).remove("version")
            bundle.events.clear()
            shouldThrow<ArtifactValidationException> { transfer().importDashboard(OTHER_WORKSPACE, envelope, AUTHOR) }
            bundle.events shouldBe listOf("open", "validate", "trial", "land")
            landed("visualizations") shouldBe 0
        }
    }

    @Test
    fun `a hash, a name and a version the landing would refuse are refused before the trial`() {
        val cases =
            mapOf<String, (ObjectNode) -> Unit>(
                "hash" to { it.put("body_hash", "0".repeat(HASH_CHARS)) },
                "name" to { it.put("name", "finance/dashboards/other_name") },
            )
        cases.forEach { (what, edit) ->
            VisualizationTestDb.reset()
            val envelope = envelope()
            transfer().importDashboard(OTHER_WORKSPACE, envelope, AUTHOR)
            bundle.events.clear()
            edit(dashboard(envelope))
            withClue(what) {
                shouldThrow<DatapipelinesException> { transfer().importDashboard(OTHER_WORKSPACE, envelope, AUTHOR) }
                bundle.events shouldBe listOf("open", "validate")
            }
        }
        VisualizationTestDb.reset()
        val envelope = envelope()
        val first = transfer().importDashboard(OTHER_WORKSPACE, envelope, AUTHOR).dashboard.detail
        bundle.events.clear()
        withClue("an equal replay is validated, tried and unchanged") {
            transfer().importDashboard(OTHER_WORKSPACE, envelope, AUTHOR).dashboard.unchanged shouldBe true
            bundle.events shouldBe listOf("open", "validate", "trial", "land")
        }
        bundle.events.clear()
        h.jdbc.update(
            "UPDATE dashboard_versions SET body_hash = :hash WHERE dashboard_id = :id",
            mapOf("id" to first.artifactId, "hash" to "0".repeat(HASH_CHARS)),
        )
        val conflict = shouldThrow<DatapipelinesException> { transfer().importDashboard(OTHER_WORKSPACE, envelope, AUTHOR) }
        conflict.code shouldBe DashboardErrorCodes.VERSION_CONFLICT
        conflict.details["reason"] shouldBe "version_taken"
        bundle.events shouldBe listOf("open", "validate")
    }

    // ---- the promotion step's preparation ---------------------------------------------------------------------

    @Test
    fun `a promotion step's lookup is tried over the stored releases, unless the dashboard itself is refused`() {
        val visualization = releasedVisualization()
        val document = document(visualization, LOOKUP)
        val refusedBefore = document.copy(body = document.body.copy(sources = emptyList()))

        h.dashboards.prepareImportLookup(WORKSPACE, document.copy(body = document.body.copy(endUserLookup = null))) shouldBe null
        prepared shouldBe emptyList()
        val refused = h.dashboards.prepareImportLookup(WORKSPACE, refusedBefore)
        (refused is LookupPreparation.Refused) shouldBe true
        prepared shouldBe emptyList()
        val ready = h.dashboards.prepareImportLookup(WORKSPACE, document)
        (ready is LookupPreparation.Ready) shouldBe true
        prepared shouldBe listOf(LOOKUP)
        h.dashboards.validateForImport(WORKSPACE, document, ready) shouldBe document
        withClue("a step that prepared nothing is refused, not trusted") {
            shouldThrow<ArtifactValidationException> { h.dashboards.validateForImport(WORKSPACE, document) }
                .result.failures
                .single()
                .path shouldBe "end_user_lookup.template"
        }
    }

    // ---- fixtures ---------------------------------------------------------------------------------------------

    private fun refusedAt(envelope: ObjectNode): Any? {
        val refusal = shouldThrow<DatapipelinesException> { transfer().importDashboard(OTHER_WORKSPACE, envelope, AUTHOR) }
        refusal.code shouldBe DashboardErrorCodes.BODY_INVALID
        refusal.details["reason"] shouldBe "malformed_envelope"
        return refusal.details["path"]
    }

    private fun releasedVisualization(): Int {
        val visualization = h.createVisualization()
        return h.visualizations
            .release(WORKSPACE, visualization.record.id, visualization.detail.bodyHash, AUTHOR)
            .version.detail.version
    }

    private fun document(
        visualization: Int,
        lookup: EndUserLookup?,
    ): DashboardDocument {
        val base = h.dashboardDocument(visualizationVersion = visualization)
        if (lookup == null) {
            val pinned = h.fakes.pipelines.getValue(ValidatorFakes.PIPELINE_REF)
            h.fakes.pipelines[ValidatorFakes.PIPELINE_REF] =
                pinned.copy(parameters = pinned.parameters.filterNot { it.name == EndUserParameter.NAME })
        }
        return base.copy(body = base.body.copy(endUserLookup = lookup))
    }

    /** A released dashboard of [WORKSPACE] over a released visualization. */
    private fun released(lookup: EndUserLookup? = LOOKUP): UUID {
        val created = h.dashboards.create(WORKSPACE, document(releasedVisualization(), lookup), AUTHOR, WriteSurface.MCP)
        h.dashboards.release(WORKSPACE, created.record.id, created.detail.bodyHash, AUTHOR)
        return created.record.id
    }

    /** Its export, under ids another workspace of this server can take (C29). */
    private fun envelope(lookup: EndUserLookup? = LOOKUP): ObjectNode {
        if (lookup != null && bundle.released.isNullOrEmpty()) bundle.released = listOf(template(lookup.template))
        val envelope = transfer().exportDashboard(WORKSPACE, released(lookup))
        bundle.events.clear()
        dashboard(envelope).put("id", UUID.randomUUID().toString())
        ((envelope["visualizations"] as ArrayNode)[0]["visualization"] as ObjectNode).put("id", UUID.randomUUID().toString())
        return envelope
    }

    private fun dashboard(envelope: ObjectNode): ObjectNode = envelope["dashboard"] as ObjectNode

    private fun template(ref: TemplateRef): ObjectNode =
        ArtifactJson.mapper
            .createObjectNode()
            .put("id", ref.id)
            .put("version", ref.version)

    private fun landed(table: String = "dashboards"): Int =
        h.jdbc.queryForObject("SELECT count(*) FROM $table WHERE workspace_id = :ws", mapOf("ws" to OTHER_WORKSPACE), Int::class.java) ?: 0

    private companion object {
        const val HASH_CHARS = 64
        val LOOKUP = EndUserLookup(TemplateRef("acme/people/search.sql", 1), "people")
        val LIBRARY = TemplateRef("acme/people/filters.ftl", 4)
        val TRANSFORM = TemplateRef(ValidatorFakes.TRANSFORM_REF.name, ValidatorFakes.TRANSFORM_REF.version)
        val CONTRACT = (ValidatorFakes.Fakes().templates.getValue(ValidatorFakes.TRANSFORM_REF) as TemplatePin.Transform).contract
        val NO_TEMPLATE =
            ValidationFailure(DashboardErrorCodes.DEPENDENCY_NOT_FOUND, "end_user_lookup.template", "missing", mapOf("kind" to "template"))
        val QUERY =
            ValidationFailure(
                DashboardErrorCodes.BODY_INVALID,
                "end_user_lookup.template",
                "The read-only lookup query could not be verified.",
                mapOf("reason" to "end_user_lookup_query"),
            )
    }
}
