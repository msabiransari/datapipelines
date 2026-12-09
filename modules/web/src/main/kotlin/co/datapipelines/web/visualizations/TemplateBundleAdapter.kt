package co.datapipelines.web.visualizations

import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.templates.ScriptBlocks
import co.datapipelines.templates.Template
import co.datapipelines.templates.TemplateJson
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.visualization.TemplateBundle
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.templates.TemplateImportService
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import java.util.UUID

/**
 * The [TemplateBundle] port's web half (the L1c wiring): the template export and import services are `web`'s
 * (`TemplateImportService`), so the visualization module's transfer lives behind the port and this adapter composes
 * them — the parameter-set transfer's composition ([co.datapipelines.web.parameters.ParameterSetTransferService]),
 * lifted behind the port so the transfer SERVICE could land in `modules/visualization`.
 *
 * ## Export
 * The pinned versions and their transitive `imports` closure, deduplicated, each built FIELD BY FIELD rather than
 * serialized wholesale — the sender payload builder's reasons ([co.datapipelines.web.pipelines.PromotionService]
 * `templatePayloadOf`): `created_at` is an `Instant` no wire mapper here binds, and the source deployment's stamps
 * mean nothing on a target. The import reads exactly the fields below (a `TemplateDraft` plus §9.2's preserved
 * fields), so sending exactly those is correct and honest about what crosses.
 *
 * ## Import
 * The `{"templates": [...]}` envelope [TemplateImportService] reads — the envelope root the §21.4/§12 import
 * convention puts them at — on behalf of [actor], idempotent for versions already present.
 */
internal class TemplateBundleAdapter(
    private val templates: TemplateRepository,
    private val templateImport: TemplateImportService,
) : TemplateBundle {
    /**
     * The pins are the artifact's PINNED dependencies and ride with it whatever the template lens says (#344, the
     * owner's ruling of 2026-10-02) — the same rule the push closure follows — so only the root is lensed, by the
     * transfer controllers.
     */
    override fun export(
        workspaceId: UUID,
        pins: List<TemplateRef>,
    ): List<JsonNode> {
        val seen = mutableSetOf<String>()
        val queue = ArrayDeque(pins)
        val found = mutableListOf<Template>()
        while (queue.isNotEmpty()) {
            val ref = queue.removeFirst()
            if (seen.add(ref.key)) visit(workspaceId, ref, queue, found)
        }
        return found.map(::payloadOf)
    }

    override fun exportReleasedClosure(workspaceId: UUID, root: TemplateRef): List<JsonNode>? {
        val seen = mutableSetOf<TemplateRef>()
        val queue = ArrayDeque(listOf(root))
        val payloads = mutableListOf<JsonNode>()
        while (queue.isNotEmpty()) {
            val pin = queue.removeFirst()
            if (!seen.add(pin)) continue
            val version = templates.findVersion(workspaceId, pin.id, pin.version) ?: return null
            if (version.status != PipelineVersionStatus.RELEASED) return null
            payloads.add(payloadOf(version))
            version.imports.forEach { queue.addLast(TemplateRef(it.id, it.version)) }
        }
        return payloads
    }

    override fun dashboardBundlePins(workspaceId: UUID, roots: List<TemplateRef>, incoming: List<JsonNode>): Set<TemplateRef> {
        val supplied = incoming.filterIsInstance<ObjectNode>().filter { it.path("version").isInt && it.path("id").isTextual }
            .associateBy { TemplateRef(it.path("id").textValue(), it.path("version").intValue()) }
        val seen = mutableSetOf<TemplateRef>()
        val queue = ArrayDeque(roots)
        while (queue.isNotEmpty()) {
            val pin = queue.removeFirst()
            if (!seen.add(pin)) continue
            val local = templates.lookupVersion(workspaceId, pin.id, pin.version)
            if (local != null) {
                local.imports.forEach { queue.addLast(TemplateRef(it.id, it.version)) }
            } else {
                val payload = supplied[pin] ?: continue
                templateImport.readStepEntry(payload).draft.imports.forEach { queue.addLast(TemplateRef(it.id, it.version)) }
            }
        }
        return seen
    }

    override fun import(
        workspaceId: UUID,
        templates: List<JsonNode>,
        actor: UUID,
    ) {
        if (templates.isEmpty()) return
        val root: ObjectNode = MAPPER.createObjectNode()
        root.set<JsonNode>("templates", MAPPER.createArrayNode().addAll(templates))
        templateImport.import(MAPPER.writeValueAsString(root), workspaceId, actor)
    }

    override fun importDependenciesFirst(workspaceId: UUID, templates: List<JsonNode>, actor: UUID) {
        val remaining = templates.groupBy(::pinOf).toMutableMap()
        val ordered = mutableListOf<JsonNode>()
        while (remaining.isNotEmpty()) {
            val ready =
                remaining.filterValues { entries ->
                    entries.none { entry -> entry.path("imports").any { import -> pinOf(import) in remaining } }
                }
            if (ready.isEmpty()) {
                throw DatapipelinesException(PipelineErrorCodes.Template.IMPORT_CYCLE, "The incoming template bundle contains an import cycle.")
            }
            ready.forEach { (pin, entries) ->
                ordered.addAll(entries)
                remaining.remove(pin)
            }
        }
        import(workspaceId, ordered, actor)
    }

    private fun pinOf(entry: JsonNode): Pair<String, Int> = entry.path("id").asText() to entry.path("version").asInt()

    private fun visit(
        workspaceId: UUID,
        ref: TemplateRef,
        queue: ArrayDeque<TemplateRef>,
        found: MutableList<Template>,
    ) {
        val version = templates.lookupVersion(workspaceId, ref.id, ref.version) ?: return
        templates.findVersion(workspaceId, ref.id, ref.version)?.let(found::add)
        version.imports.forEach { queue.addLast(TemplateRef(it.id, it.version)) }
    }

    /** One template version, FIELD BY FIELD — the promotion payload builder's shape and reasons. */
    private fun payloadOf(stored: Template): JsonNode {
        val node = MAPPER.createObjectNode()
        node.put("schema_version", stored.schemaVersion)
        node.put("id", stored.id)
        node.put("engine", stored.engine)
        node.put("type", stored.type.wire)
        stored.dialect?.let { node.put("dialect", it.wire) }
        node.put("display_name", stored.displayName)
        node.put("description", stored.description)
        node.put("body", stored.body)
        node.put("is_library", stored.isLibrary)
        // The script blocks are version content (inside the hash the receiver recomputes), so the payload
        // carries them exactly when the type is a script.
        stored.contract?.let { node.set<JsonNode>("contract", ScriptBlocks.mapper.valueToTree<JsonNode>(it)) }
        stored.invariants?.let { node.set<JsonNode>("invariants", ScriptBlocks.mapper.valueToTree<JsonNode>(it)) }
        stored.tests?.let { node.set<JsonNode>("tests", TemplateJson.testsNode(it)) }
        // The cited facts ride OUTSIDE the hash (transform-nodes §2.3); the import keeps the ids that resolve
        // there and drops the rest (owner ruling 2026-09-25) — TemplateImportService's own lenient half.
        stored.implements?.let { ids -> node.putArray("implements").apply { ids.forEach { add(it) } } }
        node.put("version", stored.version)
        node.put("body_hash", stored.bodyHash)
        val imports = node.putArray("imports")
        stored.imports.forEach { imported ->
            imports
                .addObject()
                .put("id", imported.id)
                .put("version", imported.version)
                .put("alias", imported.alias)
        }
        return node
    }

    private companion object {
        private val MAPPER = co.datapipelines.visualization.ArtifactJson.mapper
    }
}
