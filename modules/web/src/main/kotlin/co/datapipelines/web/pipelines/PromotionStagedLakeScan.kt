package co.datapipelines.web.pipelines

import co.datapipelines.application.lake.LakePromotionCheck
import co.datapipelines.application.lake.LakeReferenceScanService
import co.datapipelines.application.lake.LakeScanTemplates
import co.datapipelines.application.lake.LakeTableReference
import co.datapipelines.application.promotion.ParameterSetReleasedDef
import co.datapipelines.application.promotion.PipelineReleasedDef
import co.datapipelines.dependencies.PromotableFamilyRegistry
import java.util.UUID

/**
 * Which lake tables a release that landed STAGED reads (#1291 R3-D3). The runtime index describes runtime versions only, so
 * the rows are computed for this one judgement and kept nowhere.
 */
fun interface PromotionStagedLakeScan {
    /** The table positions [definition], the decoded release [landed] names, reads on this deployment. */
    fun referencesOf(
        workspaceId: UUID,
        registry: PromotableFamilyRegistry,
        landed: LakePromotionCheck.Landed,
        definition: Any,
    ): List<LakeTableReference>
}

/** The same scanner an eligible release goes through, its templates resolved by [PromotionStagingValidation]'s overlay. */
class OverlayStagedLakeScan(
    private val scanner: LakeReferenceScanService,
    private val staging: PromotionStagingValidation,
) : PromotionStagedLakeScan {
    override fun referencesOf(
        workspaceId: UUID,
        registry: PromotableFamilyRegistry,
        landed: LakePromotionCheck.Landed,
        definition: Any,
    ): List<LakeTableReference> =
        staging.withTemplateView(workspaceId, registry) { templates, engine ->
            val overlay = LakeScanTemplates(templates, engine)
            when (definition) {
                is PipelineReleasedDef -> scanner.scanUnstoredPipeline(landed.version, landed.name, definition.bodyJson, overlay)
                is ParameterSetReleasedDef -> scanner.scanUnstoredParameterSet(landed.version, landed.name, definition.body, overlay)
                else -> error("the lake scan reads no ${definition::class.simpleName}")
            }.references
        }
}
