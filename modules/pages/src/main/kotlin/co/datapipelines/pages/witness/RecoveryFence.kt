package co.datapipelines.pages.witness

import java.util.UUID

/** A deployment-wide recovery barrier covers every scope, including a workspace without a participant. */
internal data class RecoveryFence(
    val generation: UUID,
    val operator: String,
    val original: WitnessHead,
    val epoch: Long,
    val complete: Boolean,
) {
    init {
        require(operator.isNotBlank() && operator.length <= MAX_OPERATOR)
        require(epoch > original.fence)
    }

    fun encode(): ByteArray =
        WitnessCoordinates.encode(
            mapOf(
                "format" to 1L,
                "rebuild" to generation.toString(),
                "operator" to operator,
                "original_sequence" to original.sequence,
                "original_digest" to original.digest,
                "original_fence" to original.fence,
                "new_fence" to epoch,
                "complete" to complete,
            ),
        )

    fun validate(
        entry: WitnessEntry,
        earlier: WitnessEntry,
    ) {
        entry.requireEarlier(earlier)
        check(entry.head.fence == epoch)
        if (complete) {
            check(decode(earlier) == copy(complete = false))
        } else {
            check(earlier.head == original)
        }
    }

    companion object {
        private const val MAX_OPERATOR = 256

        fun decode(entry: WitnessEntry): RecoveryFence? {
            if (entry.kind != WitnessKind.HOLD) return null
            val fields = WitnessCoordinates.document(entry.payload)
            if ("rebuild" !in fields) return null
            val original =
                WitnessHead(
                    entry.head.identity,
                    requireNotNull(fields["original_sequence"] as? Long),
                    requireNotNull(fields["original_fence"] as? Long),
                    requireNotNull(fields["original_digest"] as? String),
                )
            val record =
                RecoveryFence(
                    UUID.fromString(requireNotNull(fields["rebuild"] as? String)),
                    requireNotNull(fields["operator"] as? String),
                    original,
                    requireNotNull(fields["new_fence"] as? Long),
                    requireNotNull(fields["complete"] as? Boolean),
                )
            require(entry.head.fence == record.epoch && record.encode().contentEquals(entry.payload))
            return record
        }
    }
}
