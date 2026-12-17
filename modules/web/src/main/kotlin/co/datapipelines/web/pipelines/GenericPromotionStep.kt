package co.datapipelines.web.pipelines

import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LogicalObjectKey

/**
 * One release of a promotion step, for any registered portable family (#1290 P01a A3). [payloadBytes] is the family
 * codec's strict document and nothing else; what the engine needs to place it ([key], [legacyId], [version], [bodyHash],
 * [pins]) is metadata beside it, which the receiver compares with what the document itself says.
 */
data class GenericStepEntry(
    val key: LogicalObjectKey,
    /** The engine's single-string identity of the object ([PromotionIdentities.legacyIdOf]). */
    val legacyId: String,
    val name: String,
    val version: Int,
    val formatVersion: Int,
    val bodyHash: String,
    val payloadBytes: ByteArray,
    val pins: List<PlannedPin>,
)

/** One family-keyed promotion step: one object, or the objects of one permitted group, of ONE registered family. */
data class GenericPromotionStep(
    val sourceEnv: String,
    val workspace: String,
    val runId: String,
    val family: FamilyKey,
    val formatVersion: Int,
    val entries: List<GenericStepEntry>,
    val lakeReferences: List<PromotionWire.LakeReference>? = null,
)
