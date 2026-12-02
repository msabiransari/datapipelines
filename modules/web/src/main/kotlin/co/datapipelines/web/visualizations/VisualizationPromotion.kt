package co.datapipelines.web.visualizations

import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.visualization.ArtifactExport
import co.datapipelines.visualization.ArtifactImportReleaseRules
import co.datapipelines.visualization.ArtifactImported
import co.datapipelines.visualization.ArtifactTransferService
import co.datapipelines.visualization.DashboardBody
import co.datapipelines.visualization.DashboardErrorCodes
import co.datapipelines.visualization.DashboardRepository
import co.datapipelines.visualization.DashboardService
import co.datapipelines.visualization.VisualizationBody
import co.datapipelines.visualization.VisualizationErrorCodes
import co.datapipelines.visualization.VisualizationRepository
import co.datapipelines.visualization.VisualizationService
import co.datapipelines.web.api.ApiErrors
import co.datapipelines.web.api.ApiException
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import java.util.UUID

/** The batch entry's one shape precondition the reader cannot state: it must be a JSON object at all. */
private const val NOT_AN_OBJECT = "The batch entry is not a JSON object."

/**
 * The transfer families' half of promotion (the implementation spec's §12, D61; the
 * [co.datapipelines.web.parameters.ParameterSetPromotion] mould) — the SENDER's payload builder and
 * the RECEIVER's bind-and-landing act for both families, so both ends of the channel use one spelling
 * of the rules.
 *
 * ## The payload
 * A step entry is the version's payload (the body with its lifecycle fields — the wire's
 * `visualization`/`dashboard` NODE, never the §22 export envelope) at the exact RELEASED version the plan sends
 * ([VisualizationPromotion.entryAt]; #523): the id is KEPT (P24), the hash travels, and every object it uses travels
 * in an earlier step of its own (promotion-tree-walk R3), named by the entry's `pins` rows.
 *
 * ## The receive's act (D61's order, inside the transaction)
 * Unlike the parameter-set half (#302), NOTHING here opens a customer datasource — the validators' template facts
 * render dry and the pipeline facts take only a resolver — so bind AND land run INSIDE the receive's one
 * transaction, AFTER the batch's templates, sets, pipelines and endpoints have landed and the just-landed rows are
 * visible to the production ports. A refusal anywhere rolls the WHOLE batch back (C36's shape).
 */
class VisualizationPromotion(
    private val repository: VisualizationRepository,
    private val visualizations: VisualizationService,
    /** The ONE entry bind — the readers, so the document bounds hold on receive as on save (the L1c HIGH item). */
    private val transfer: ArtifactTransferService,
    /** O2: a receive lands RELEASED — the RELEASE rules judge the pins before the landing, both surfaces' one judge. */
    private val releaseRules: ArtifactImportReleaseRules,
) {
    /** #523 (§C) — the step entry of visualization [id] at the exact RELEASED [version]; null when there is none. */
    fun entryAt(
        workspaceId: UUID,
        id: UUID,
        version: Int,
    ): JsonNode? =
        repository
            .findVersion(workspaceId, id, version)
            ?.takeIf { it.detail.status == PipelineVersionStatus.RELEASED }
            ?.let(ArtifactTransferService::payloadOf)

    /**
     * The receiver's BIND of one batch entry: the ONE entry bind through the family READER (the document bounds,
     * the key tables, the strict types) — a miss is the family's `body_invalid` with the reader's failure list.
     * Runs inside the transaction; a refusal rolls the batch back whole.
     */
    fun bind(entry: JsonNode): ArtifactExport<VisualizationBody> = transfer.visualizationEntry(objectOrRefuse(entry))

    /**
     * The receiver's LANDING of one bound entry — the transaction body's act (C36): the kept id, the hash check
     * and the §9.2 version rules through the service's `import`, whose `validateForImport` judges the transform
     * pin against the rows the SAME transaction has just landed. The RELEASE rules judge first (O2): the entry
     * lands RELEASED, so its pin must be RELEASED here — the batch's own templates landed before this family,
     * and their just-landed RELEASED rows are what the judge reads. Not an authoring write: the promotion
     * receiver accepts it.
     */
    fun land(
        bound: ArtifactExport<VisualizationBody>,
        workspaceId: UUID,
        actor: UUID,
    ): ArtifactImported {
        releaseRules.judgeVisualization(workspaceId, bound.body)
        return visualizations.import(workspaceId, bound, actor)
    }

    private fun objectOrRefuse(entry: JsonNode): ObjectNode =
        entry as? ObjectNode
            ?: throw ApiException(VisualizationErrorCodes.BODY_INVALID, NOT_AN_OBJECT, mapOf("reason" to ApiErrors.REASON_WRONG_TYPE))

}

/**
 * The dashboard twin of [VisualizationPromotion]. The visualizations a dashboard pins travel in earlier steps of their
 * own (#523), so the dashboard's validation sees every pin RELEASED on the target.
 */
class DashboardPromotion(
    private val repository: DashboardRepository,
    private val dashboards: DashboardService,
    private val transfer: ArtifactTransferService,
    /** O2: a receive lands RELEASED — the RELEASE rules judge the pins before the landing, both surfaces' one judge. */
    private val releaseRules: ArtifactImportReleaseRules,
) {
    /** #523 (§C) — the step entry of dashboard [id] at the exact RELEASED [version]; null when there is none. */
    fun entryAt(
        workspaceId: UUID,
        id: UUID,
        version: Int,
    ): JsonNode? =
        repository
            .findVersion(workspaceId, id, version)
            ?.takeIf { it.detail.status == PipelineVersionStatus.RELEASED }
            ?.let(ArtifactTransferService::payloadOf)

    /** The receiver's BIND of one dashboard entry — the ONE entry bind through the dashboard READER. */
    fun bind(entry: JsonNode): ArtifactExport<DashboardBody> =
        transfer.dashboardEntry(
            entry as? ObjectNode
                ?: throw ApiException(DashboardErrorCodes.BODY_INVALID, NOT_AN_OBJECT, mapOf("reason" to ApiErrors.REASON_WRONG_TYPE)),
        )

    /**
     * The receiver's LANDING of one bound dashboard — inside the transaction, after every visualization it pins:
     * `validateForImport` judges the pinned set's, pipelines' and visualizations' statuses against the rows the
     * SAME transaction has just landed, and any refusal rolls the whole batch back. The RELEASE rules judge
     * first (O2): the dashboard lands RELEASED, so its pinned set and visualizations must be RELEASED here —
     * the batch's own visualizations landed before this family, and the judge reads their just-landed rows.
     */
    fun land(
        bound: ArtifactExport<DashboardBody>,
        workspaceId: UUID,
        actor: UUID,
    ): ArtifactImported {
        releaseRules.judgeDashboard(workspaceId, bound.body)
        return dashboards.import(workspaceId, bound, actor)
    }
}
