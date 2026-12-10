package co.datapipelines.web.visualizations

import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.pipeline.TemplateType
import co.datapipelines.pipeline.ValidationFailure
import co.datapipelines.templates.LibraryResolver
import co.datapipelines.templates.ScriptBlocks
import co.datapipelines.templates.TemplateImport
import co.datapipelines.templates.TemplateRegistry
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.templates.TemplateTypeRule
import co.datapipelines.templates.TemplateValidationFailure
import co.datapipelines.templates.TemplateVersion
import co.datapipelines.templates.view
import co.datapipelines.visualization.DashboardTemplates
import co.datapipelines.visualization.EndUserLookup
import co.datapipelines.visualization.IncomingTemplates
import co.datapipelines.visualization.LookupPreparation
import co.datapipelines.visualization.TemplatePin
import co.datapipelines.web.dashboards.LookupTrial
import co.datapipelines.web.dashboards.unavailableLookupTemplate
import co.datapipelines.web.templates.TemplateImportService
import com.fasterxml.jackson.databind.JsonNode
import java.util.UUID

/**
 * #1234 — the templates of one lookup-bearing dashboard import, read against [workspaceId].
 *
 * A pin is answered by the version stored here, else by the payload of that exact version, verified against its own hash;
 * as a [TemplateRegistry] this is what the import's rules and the lookup's trial both read. A payload that carries no
 * version answers no pin: its number is allocated only when it lands.
 *
 * Constructing one walks the closures of the lookup and of the bundled visualizations' scripts. Every copy of a pin on the
 * way is verified; a copy that is damaged, or that differs from another copy or from the stored release, is refused there
 * and then. Nothing is written before [land].
 */
internal class LookupBundle(
    private val workspaceId: UUID,
    private val templates: TemplateRepository,
    private val templateImport: TemplateImportService,
    private val trial: LookupTrial,
    supplied: DashboardTemplates,
) : IncomingTemplates,
    TemplateRegistry {
    private val topLevel = supplied.topLevel.map(::Payload)
    private val payloads = topLevel + supplied.nested.map(::Payload)
    private val copies: Map<TemplateRef, List<Payload>> =
        payloads.mapNotNull { payload -> payload.pin?.let { it to payload } }.groupBy({ it.first }, { it.second })
    private val versionless: Set<String> = payloads.mapNotNull { it.versionlessId }.toSet()

    /** What this workspace held at each pin read so far, null included: one answer per pin for the whole import. */
    private val stored = mutableMapOf<TemplateRef, TemplateVersion?>()
    private val reached = mutableSetOf<TemplateRef>()

    override val missing: ValidationFailure? = reach(supplied.lookup) ?: supplied.transforms.forEach(::reachScript).let { null }

    override val firstUnrelated: Int?
        get() = topLevel.indexOfFirst { it.pin !in reached }.takeIf { it >= 0 }

    /** Walks the lookup's closure; the first template it needs that is neither supplied nor RELEASED here. */
    private fun reach(root: TemplateRef): ValidationFailure? {
        val queue = ArrayDeque(listOf(root))
        while (queue.isNotEmpty()) {
            val ref = queue.removeFirst()
            if (!reached.add(ref)) continue
            val here = storedAt(ref)
            if (here != null && here.status != PipelineVersionStatus.RELEASED) return unavailable(ref, here.status)
            val version = agreed(ref, here) ?: return unavailable(ref, null)
            queue.addAll(version.imports.map { it.ref() })
        }
        return null
    }

    /** Walks a script's closure. What it lacks, and a stored version it may not pin, is the visualization's own refusal. */
    private fun reachScript(root: TemplateRef) {
        val queue = ArrayDeque(listOf(root))
        while (queue.isNotEmpty()) {
            val ref = queue.removeFirst()
            if (!reached.add(ref)) continue
            val here = storedAt(ref)
            val version = if (here != null && here.status != PipelineVersionStatus.RELEASED) here else agreed(ref, here)
            queue.addAll(version?.imports.orEmpty().map { it.ref() })
        }
    }

    /** The release at [ref]: stored, else supplied. Every copy of it is verified and must be that same release. */
    private fun agreed(
        ref: TemplateRef,
        here: TemplateVersion?,
    ): TemplateVersion? {
        val supplied = copies[ref].orEmpty()
        supplied.forEach { copy ->
            copy.agreesWith(supplied.first())
            here?.let { copy.agreesWithStored(it) }
        }
        return here ?: supplied.firstOrNull()?.release
    }

    override fun validate() {
        val types = mutableMapOf<String, TemplateType>()
        payloads.forEach { payload ->
            val draft = payload.entry.draft
            templateImport.checkBundleEntry(workspaceId, payload.entry, LibraryResolver { this }, ::mayCure)
            copies[payload.pin]?.first()?.let(payload::agreesWith)
            // One template has one type (046 §5.3), so two new versions of one id may not disagree either.
            val type = draft.type
            if (type != null) draft.id?.let { id -> TemplateTypeRule.forExisting(draft, types.getOrPut(id) { type }) }
        }
    }

    /** A library this import cannot resolve yet, whose id a versionless payload still lands a version of. */
    private fun mayCure(failure: TemplateValidationFailure): Boolean {
        val import = failure.details["import"] as? String
        return failure.code == PipelineErrorCodes.Template.IMPORT_NOT_FOUND && versionless.any { import?.startsWith("$it@") == true }
    }

    override fun pinOf(pin: TemplateRef): TemplatePin? {
        val release = if (storedAt(pin) == null) copies[pin]?.first()?.release else null
        return release?.let { version ->
            val contract = ScriptBlocks.readContract(version.contractJson)
            if (contract == null) TemplatePin.NotScript(version.type) else TemplatePin.Transform(version.status, contract.view())
        }
    }

    override fun mayBring(pin: TemplateRef): Boolean = storedAt(pin) == null && pin !in copies && pin.id in versionless

    override fun prepare(lookup: EndUserLookup): LookupPreparation =
        trial.prepareOver(workspaceId, lookup, this, reached.filterTo(mutableSetOf()) { storedAt(it) == null })

    /**
     * Among the payloads whose libraries are stored, or are supplied by none still waiting, the earliest supplied lands
     * next — asked again after every landing. When none is ready the earliest lands, for the import's own refusal.
     */
    override fun land(actor: UUID) {
        val waiting = payloads.toMutableList()
        val landed = mutableSetOf<TemplateRef>()
        while (waiting.isNotEmpty()) {
            val next = waiting.firstOrNull { it.isReady(waiting, landed) } ?: waiting.first()
            waiting.remove(next)
            val template = templateImport.landBundleEntry(workspaceId, next.entry, actor)
            landed += TemplateRef(template.id, template.version)
        }
    }

    private fun Payload.isReady(
        waiting: List<Payload>,
        landed: Set<TemplateRef>,
    ): Boolean =
        entry.draft.imports.map { it.ref() }.all { needed ->
            needed in landed || storedAt(needed) != null ||
                waiting.none { it !== this && (it.pin == needed || it.versionlessId == needed.id) }
        }

    override fun lookup(
        id: String,
        version: Int,
    ): TemplateVersion? = TemplateRef(id, version).let { storedAt(it) ?: copies[it]?.first()?.release }

    override fun existsId(id: String): Boolean = templates.existsId(workspaceId, id) || copies.keys.any { it.id == id }

    private fun storedAt(ref: TemplateRef): TemplateVersion? {
        if (ref !in stored) stored[ref] = templates.lookupVersion(workspaceId, ref.id, ref.version)
        return stored[ref]
    }

    private fun unavailable(
        ref: TemplateRef,
        status: PipelineVersionStatus?,
    ): ValidationFailure = unavailableLookupTemplate(ref, status, released = true)

    private fun TemplateImport.ref() = TemplateRef(id, version)

    /** One payload, bound by the import's own reader only when something asks for its content. */
    private inner class Payload(
        private val node: JsonNode,
    ) {
        private val id: String? = node.path("id").takeIf { it.isTextual }?.asText()

        /** The exact release this payload supplies; null when it carries no version, or none the import admits. */
        val pin: TemplateRef? =
            node.path("version").takeIf { it.isInt && it.asInt() > 0 }?.let { v ->
                id?.let { TemplateRef(it, v.asInt()) }
            }

        val versionlessId: String? = id.takeUnless { node.has("version") }

        val entry: TemplateImportService.BundleEntry by lazy {
            templateImport.readBundleEntry(TemplateBundleAdapter.importBody(listOf(node)))
        }

        val release: TemplateVersion by lazy { templateImport.bundleVersion(workspaceId, entry) }

        fun agreesWith(first: Payload) {
            if (release.bodyHash != first.release.bodyHash) throw templateImport.copiesDiffer(first.release, release)
            TemplateTypeRule.forExisting(entry.draft, first.release.type)
        }

        fun agreesWithStored(version: TemplateVersion) {
            templateImport.requireAgreement(workspaceId, release.id, checkNotNull(entry.preserved).copy(bodyHash = release.bodyHash))
            TemplateTypeRule.forExisting(entry.draft, version.type)
        }
    }
}
