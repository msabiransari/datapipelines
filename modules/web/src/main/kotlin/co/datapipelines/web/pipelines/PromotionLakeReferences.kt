package co.datapipelines.web.pipelines

import co.datapipelines.application.lake.LakeReferenceIndexRepository
import co.datapipelines.application.lake.ScannedVersion
import co.datapipelines.pipeline.release.ReleaseFamily
import com.fasterxml.jackson.databind.JsonNode
import java.util.UUID

/**
 * #791 §B — the SENDER's reader of its own lake reference index: the batch's `lake_references`, one row per resolved
 * position of the `pipelines` and `parameter_sets` entries AS EMITTED.
 *
 * Each entry names its object itself — `id`, `name` and `version` are read from the payload, never re-derived — so a
 * pipeline the target already holds (absent from the arm) contributes nothing, and a pinned child contributes its PINNED
 * version, not its current one. Rows come in arm order (pipelines, then parameter sets), then the index's order, distinct
 * on every member; an unresolved position writes no row (it has no identity to compare). No cap: the list is whole —
 * the route's byte cap bounds the request.
 *
 * Reads go through the existing parameterised, workspace-scoped [LakeReferenceIndexRepository.references]; [workspaceId]
 * is the promoting workspace, so a payload can only ever name this workspace's own rows.
 * A release stored only as staged has no runtime index rows to send. When that leaves a receiver position uncovered,
 * the onward receipt reports `compared: false`.
 */
class PromotionLakeReferences(
    private val index: LakeReferenceIndexRepository,
) {
    fun rowsFor(
        workspaceId: UUID,
        pipelines: List<JsonNode>,
        parameterSets: List<JsonNode>,
    ): List<PromotionWire.LakeReference> =
        (
            pipelines.flatMap { rowsOf(workspaceId, ReleaseFamily.PIPELINE, it) } +
                parameterSets.flatMap { rowsOf(workspaceId, ReleaseFamily.PARAMETER_SET, it) }
        ).distinct()

    private fun rowsOf(
        workspaceId: UUID,
        family: ReleaseFamily,
        payload: JsonNode,
    ): List<PromotionWire.LakeReference> {
        val id = UUID.fromString(payload.path("id").asText())
        val name = payload.path("name").asText()
        val version = payload.path("version").asInt()
        return index.references(ScannedVersion(workspaceId, family, id, version)).mapNotNull { reference ->
            reference.resolved?.let { resolved ->
                PromotionWire.LakeReference(
                    family = family.wire,
                    name = name,
                    version = version,
                    nodeId = reference.nodeId,
                    selector = reference.selector,
                    datasource = reference.datasourceName,
                    written = PromotionWire.LakeWrittenName(reference.writtenCatalog, reference.writtenSchema, reference.writtenTable),
                    resolved = PromotionWire.LakeIdentity(resolved.namespace, resolved.table),
                )
            }
        }
    }
}
