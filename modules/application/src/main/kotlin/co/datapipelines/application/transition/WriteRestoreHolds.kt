package co.datapipelines.application.transition

import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Independent evidence an operator pairs after a restore (#1286 §A.2.4): the metadata and writer checkpoints, the
 * decision ids the metadata checkpoint holds, the decision ids the writer checkpoint holds receipts for, and the
 * admission key pin of the restored deployment.
 */
data class PairedCheckpointEvidence(
    val metadataCheckpointAt: Instant,
    val writerCheckpointAt: Instant,
    val metadataDecisionIds: Set<UUID>,
    val writerReceiptDecisionIds: Set<UUID>,
    val keyPinHex: String,
    /** Decisions the operator attests absent from the writer checkpoint; settled by the worker only after release. */
    val reconciledAbsent: Set<UUID> = emptySet(),
)

/** What an explicit reactivation request decided. */
sealed interface ReactivationOutcome {
    data object Reactivated : ReactivationOutcome

    data class Refused(
        val reason: String,
        val unreconciled: Int = 0,
    ) : ReactivationOutcome
}

/** The registration side of a hold: close the writer registration and prior sessions, reopen only on explicit request. */
interface RestoreHoldListener {
    fun onHold(datasourceId: String)

    /** Verifies the writer afresh; false keeps the registration closed. */
    fun onReactivate(datasourceId: String): Boolean
}

/**
 * Restore holds per writer datasource (#1286 §A.2.4). While a datasource is held the worker only looks receipts up:
 * an absent receipt is never turned into a cancellation, because a missing or earlier snapshot may hide a commit.
 * Reactivation is explicit and needs paired checkpoint evidence that is continuous in key, covers every outstanding
 * decision of the datasource in the metadata checkpoint and with a writer receipt, and whose writer checkpoint is not
 * earlier than the metadata one.
 *
 * Holds live in this process, like #1285's writer activation pins: a restarted instance has no pins, so its writers
 * stay refused until the operator verifies them again.
 */
class WriteRestoreHolds(
    private val keyPinHex: String,
    private val listener: RestoreHoldListener,
) {
    private val held = ConcurrentHashMap<String, String>()

    fun hold(
        datasourceId: String,
        reason: String,
    ) {
        held[datasourceId] = reason
        listener.onHold(datasourceId)
    }

    fun isHeld(datasourceId: String): Boolean = held.containsKey(datasourceId)

    /**
     * Releases a hold only with reconciled evidence. [outstanding] is every decision of [datasourceId] that metadata
     * still holds as admitted.
     */
    fun reactivate(
        datasourceId: String,
        evidence: PairedCheckpointEvidence,
        outstanding: Set<UUID>,
    ): ReactivationOutcome {
        if (!isHeld(datasourceId)) return ReactivationOutcome.Refused(REASON_NOT_HELD)
        val unreconciled =
            outstanding.count {
                it !in evidence.metadataDecisionIds || (it !in evidence.writerReceiptDecisionIds && it !in evidence.reconciledAbsent)
            }
        val refusal =
            when {
                evidence.keyPinHex != keyPinHex -> REASON_KEY_DISCONTINUITY
                evidence.writerCheckpointAt.isBefore(evidence.metadataCheckpointAt) -> REASON_WRITER_EARLIER
                unreconciled > 0 -> REASON_UNRECONCILED
                !listener.onReactivate(datasourceId) -> REASON_VERIFICATION_FAILED
                else -> null
            }
        if (refusal != null) return ReactivationOutcome.Refused(refusal, unreconciled)
        held.remove(datasourceId)
        return ReactivationOutcome.Reactivated
    }

    companion object {
        const val REASON_NOT_HELD = "not_held"
        const val REASON_KEY_DISCONTINUITY = "key_discontinuity"
        const val REASON_WRITER_EARLIER = "writer_checkpoint_earlier"
        const val REASON_UNRECONCILED = "unreconciled_decisions"
        const val REASON_VERIFICATION_FAILED = "writer_verification_failed"

        /** No datasource held; used when no restore procedure is configured. */
        fun none(keyPinHex: String): WriteRestoreHolds =
            WriteRestoreHolds(
                keyPinHex,
                object : RestoreHoldListener {
                    override fun onHold(datasourceId: String) = Unit

                    override fun onReactivate(datasourceId: String): Boolean = true
                },
            )
    }
}
