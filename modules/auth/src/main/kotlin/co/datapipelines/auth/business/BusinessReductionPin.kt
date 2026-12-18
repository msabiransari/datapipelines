package co.datapipelines.auth.business

import java.util.UUID

/** The exact target row version written by a reduction, stored as its receipt's result reference. */
data class BusinessReductionPin(
    val target: BusinessReductionTarget,
    val id: UUID,
    val state: String,
    val revision: Long,
) {
    init {
        require(state.isNotBlank() && ':' !in state)
        require(revision > 0)
    }

    val resultRef: String get() = "${target.wire}:$id:$state:$revision"

    companion object {
        private const val SEGMENTS = 4

        /** An incomplete or malformed reference carries no pin and cannot authorize finalization. */
        fun parse(reference: String?): BusinessReductionPin? {
            val segments = reference?.split(':', limit = SEGMENTS + 1) ?: return null
            if (segments.size != SEGMENTS) return null
            val target = BusinessReductionTarget.fromWireOrNull(segments[0]) ?: return null
            val rawId = segments[1]
            val id = runCatching { UUID.fromString(rawId) }.getOrNull()?.takeIf { it.toString().equals(rawId, ignoreCase = true) }
            val state = segments[2]
            val revision = segments.last().toLongOrNull()?.takeIf { it > 0 }
            return if (id == null || state.isBlank() || revision == null) null else BusinessReductionPin(target, id, state, revision)
        }
    }
}
