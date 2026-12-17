package co.datapipelines.web.pipelines

import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.typesystem.DatapipelinesException

/**
 * A family's conflict answer over a STAGED row (#1291). The family reads its own runtime tables, where a staged release is
 * not stored, so its `details` would report an absent target. This names the row that is in the way: the family's hash
 * member carries the staged `body_hash`, its status member `RELEASED` (a staged version is a released definition), and one
 * added member says where the row is. A conflict with an eligible row never comes here, so its members do not change.
 */
internal object StagedConflict {
    private const val BODY_HASH = "body_hash"
    private const val STATUS = "status"
    private const val VISIBILITY = "visibility"
    private const val TARGET = "target"
    private val PREFIXES = listOf(TARGET, "current")

    fun over(
        conflict: RuntimeException,
        stagedBodyHash: String,
    ): RuntimeException {
        if (conflict !is DatapipelinesException) return conflict
        val details = LinkedHashMap(conflict.details)
        val prefix = PREFIXES.firstOrNull { "${it}_$BODY_HASH" in details }
        if (prefix != null) {
            details["${prefix}_$BODY_HASH"] = stagedBodyHash
            details["${prefix}_$STATUS"] = PipelineVersionStatus.RELEASED.name
        }
        details["${prefix ?: TARGET}_$VISIBILITY"] = PromotionWire.VISIBILITY_STAGED
        return DatapipelinesException(conflict.code, conflict.message.orEmpty(), details, conflict)
    }
}
