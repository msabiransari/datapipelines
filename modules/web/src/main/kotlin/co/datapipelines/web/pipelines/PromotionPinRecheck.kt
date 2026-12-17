package co.datapipelines.web.pipelines

import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.pipeline.PipelineErrorCodes

/**
 * Whether each saved wire pin is still satisfied before a step is sent or sent again (#1291 R3-D2): by the target's fresh
 * inventory (eligible or staged) at the same content hash, or by a release this operation itself brings — acknowledged
 * already, in an earlier step still to send, or in the same step. A DIFFERENT hash stored at the pinned number is drift
 * whatever this operation brings: the target refuses that release.
 */
internal class PromotionPinRecheck(
    target: TargetInventoryProjection,
    acknowledged: Collection<PromotionWire.StepReceipt>,
) {
    private data class Release(
        val family: FamilyKey,
        val key: LogicalObjectKey,
        val version: Int,
    )

    private val stored: Map<Release, String> =
        target.families.values
            .flatMap { it.storedVersions }
            .associate { Release(it.family, it.key, it.version) to it.bodyHash }

    private val brought = HashMap<Release, String>()

    init {
        acknowledged.forEach { receipt ->
            receipt.objects.forEach { obj ->
                obj.outcomes.forEach { bring(receipt.family, obj.identity, it.version, it.bodyHash) }
            }
        }
    }

    /** The first pin of [step] nothing satisfies, as definitive drift; else null, and [step]'s releases count for later steps. */
    fun missingFrom(step: PromotionWire.PushStep): PromotionStepOutcome.SourceFailed? {
        step.entries.forEach { bring(step.family, it.identity, it.version, it.bodyHash) }
        return step.entries
            .asSequence()
            .flatMap { it.pins }
            .firstNotNullOfOrNull(::unsatisfied)
    }

    private fun bring(
        family: String,
        identity: List<String>,
        version: Int,
        bodyHash: String,
    ) {
        brought[Release(FamilyKey(family), LogicalObjectKey(identity), version)] = bodyHash
    }

    private fun unsatisfied(pin: PromotionWire.StepPin): PromotionStepOutcome.SourceFailed? {
        val release = Release(FamilyKey(pin.family), LogicalObjectKey(pin.identity), pin.version)
        val onTarget = stored[release]
        if ((onTarget ?: brought[release]) == pin.bodyHash) return null
        val id = PromotionIdentities.legacyIdOf(release.family, release.key)
        val state = if (onTarget == null) "no longer stores" else "stores other content for"
        return PromotionStepOutcome.SourceFailed(
            PipelineErrorCodes.Versioning.PROMOTION_TARGET_CHANGED,
            "The promotion target $state release ${pin.version} of ${pin.family} '$id', which this step pins.",
        )
    }
}
