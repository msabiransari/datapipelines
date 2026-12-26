package co.datapipelines.web.pipelines

import co.datapipelines.application.promotion.PromotionStagedVersionRepository
import co.datapipelines.application.promotion.StagedVersionRecord
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignPin
import co.datapipelines.pages.DesignResolver
import co.datapipelines.pages.ObjectReference
import co.datapipelines.pages.PipelineResolution
import co.datapipelines.pages.PortableDesign
import co.datapipelines.pages.ShapeResolution
import java.util.UUID

/** Consult only previously verified exact rows of this receiver. Never supply staged pins to a live read. */
internal class StagedDesignPins(
    private val workspace: UUID,
    private val staged: PromotionStagedVersionRepository,
) : DesignResolver {
    override fun shape(
        workspaceId: String,
        reference: ObjectReference,
    ): ShapeResolution {
        val row = exact(workspaceId, reference, RetainedExposure.SHAPE) ?: return ShapeResolution.NotFound
        val limits = PromotionWireLimits.CODEC
        val shape = PortableDesign.decode(DesignKind.SHAPE, row.portableBytes, row.formatVersion, limits.maxBytes, limits.maxDepth)
        require(shape.version == row.version && shape.name == reference.name && shape.digest == row.bodyHash)
        return ShapeResolution.Resolved(pin(row), shape.definition)
    }

    override fun pipeline(
        workspaceId: String,
        reference: ObjectReference,
    ): PipelineResolution {
        val row = exact(workspaceId, reference, FamilyKey.PIPELINE) ?: return PipelineResolution.NotFound
        return PipelineResolution.Resolved(pin(row))
    }

    private fun exact(
        workspaceId: String,
        reference: ObjectReference,
        family: FamilyKey,
    ): StagedVersionRecord? {
        if (workspaceId != workspace.toString()) return null
        return staged.findByName(workspace, family, reference.name).singleOrNull { it.version == reference.version }
    }

    private fun pin(row: StagedVersionRecord) = DesignPin(row.family.wire, row.logicalName, row.version, true, row.bodyHash)
}
