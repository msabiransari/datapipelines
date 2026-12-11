package co.datapipelines.visualization

import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.pipeline.ValidationFailure
import com.fasterxml.jackson.databind.JsonNode
import java.util.UUID

/** The template port of a fixture whose dashboards carry no lookup: asking it for one is the fixture's own mistake. */
internal interface LookupFreeBundle : TemplateBundle {
    override fun exportReleased(
        workspaceId: UUID,
        root: TemplateRef,
    ): List<JsonNode>? = error("this fixture exports no lookup")

    override fun open(
        workspaceId: UUID,
        templates: DashboardTemplates,
    ): IncomingTemplates = error("this fixture imports no lookup")
}

/** #1234 — a lookup's template port: the released closure an export gets, and what an import is told, as each case sets it. */
internal class FakeLookupBundle(
    private val trial: LookupPreparation = LookupPreparation.Ready { null },
) : TemplateBundle,
    IncomingTemplates {
    var released: List<JsonNode>? = emptyList()
    var nestedExport: List<JsonNode> = emptyList()
    var opened: DashboardTemplates? = null
    override var missing: ValidationFailure? = null
    override var firstUnrelated: Int? = null
    var validating: () -> Unit = {}
    val pins = mutableMapOf<TemplateRef, TemplatePin>()
    val arriving = mutableSetOf<TemplateRef>()

    /** Every act asked of the port, in order. */
    val events = mutableListOf<String>()

    override fun export(
        workspaceId: UUID,
        pins: List<TemplateRef>,
    ): List<JsonNode> = nestedExport

    override fun exportReleased(
        workspaceId: UUID,
        root: TemplateRef,
    ): List<JsonNode>? = released.also { events += "exportReleased $root" }

    override fun import(
        workspaceId: UUID,
        templates: List<JsonNode>,
        actor: UUID,
    ) {
        events += "import"
    }

    override fun open(
        workspaceId: UUID,
        templates: DashboardTemplates,
    ): IncomingTemplates {
        opened = templates
        events += "open"
        return this
    }

    override fun validate() {
        events += "validate"
        validating()
    }

    override fun pinOf(pin: TemplateRef): TemplatePin? = pins[pin]

    override fun mayBring(pin: TemplateRef): Boolean = pin in arriving

    override fun prepare(lookup: EndUserLookup): LookupPreparation {
        events += "trial"
        return trial
    }

    override fun land(actor: UUID) {
        events += "land"
    }
}
