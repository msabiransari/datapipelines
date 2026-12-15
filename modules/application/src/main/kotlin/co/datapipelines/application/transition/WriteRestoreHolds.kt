package co.datapipelines.application.transition

import java.time.Instant
import java.util.UUID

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
    /** Closes the registration in this process. Called again whenever the hold is seen, so it must be idempotent. */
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
 * A hold is a row on the metadata primary, so it binds every replica and survives a restart. Each process closes its
 * own writer registration when it places the hold or first reads it, at the latest on its next recovery tick. A release
 * verifies the writer of the process that ran it; any other process keeps its registration closed until it verifies.
 */
class WriteRestoreHolds internal constructor(
    private val keyPinHex: String,
    private val listener: RestoreHoldListener,
    private val store: RestoreHoldStore,
) {
    /** Places the hold everywhere; this process closes its registration even when the primary does not answer. */
    fun hold(
        datasourceId: String,
        reason: String,
    ) {
        try {
            store.hold(datasourceId, reason)
        } finally {
            listener.onHold(datasourceId)
        }
    }

    /** Reads the primary; a hold another replica placed closes this process's registration too. */
    fun isHeld(datasourceId: String): Boolean = store.isHeld(datasourceId).also { if (it) listener.onHold(datasourceId) }

    /** Closes this process's registration of every held datasource, whether or not it owes that datasource anything. */
    fun observe() = store.heldDatasources().forEach(listener::onHold)

    /**
     * Releases a hold only with reconciled evidence. [outstanding] is every decision of [datasourceId] the caller knows
     * metadata still holds as admitted; the primary's own list is added to it.
     *
     * The writer is verified between two short transactions, never inside one. The second rechecks the evidence under
     * the hold's row lock; when it does not release the hold, this process closes its registration again.
     */
    fun reactivate(
        datasourceId: String,
        evidence: PairedCheckpointEvidence,
        outstanding: Set<UUID>,
    ): ReactivationOutcome {
        val refusal = { admitted: Set<UUID> -> refusalOf(evidence, outstanding + admitted) }
        val inspected =
            store.inspect(datasourceId) { hold, admitted -> hold to refusal(admitted) }
                ?: return ReactivationOutcome.Refused(REASON_NOT_HELD)
        val (hold, refused) = inspected
        return refused ?: verifyAndRelease(datasourceId, hold, evidence, refusal)
    }

    private fun verifyAndRelease(
        datasourceId: String,
        hold: ActiveHold,
        evidence: PairedCheckpointEvidence,
        refusal: (Set<UUID>) -> ReactivationOutcome.Refused?,
    ): ReactivationOutcome {
        var released = false
        try {
            if (!listener.onReactivate(datasourceId)) return ReactivationOutcome.Refused(REASON_VERIFICATION_FAILED)
            return store.release(datasourceId, hold, evidence, refusal).also { released = it is ReactivationOutcome.Reactivated }
        } finally {
            if (!released) listener.onHold(datasourceId)
        }
    }

    private fun refusalOf(
        evidence: PairedCheckpointEvidence,
        outstanding: Set<UUID>,
    ): ReactivationOutcome.Refused? {
        val unreconciled =
            outstanding.count {
                it !in evidence.metadataDecisionIds || (it !in evidence.writerReceiptDecisionIds && it !in evidence.reconciledAbsent)
            }
        val reason =
            when {
                evidence.keyPinHex != keyPinHex -> REASON_KEY_DISCONTINUITY
                evidence.writerCheckpointAt.isBefore(evidence.metadataCheckpointAt) -> REASON_WRITER_EARLIER
                unreconciled > 0 -> REASON_UNRECONCILED
                else -> null
            }
        return reason?.let { ReactivationOutcome.Refused(it, unreconciled) }
    }

    companion object {
        const val REASON_NOT_HELD = "not_held"
        const val REASON_KEY_DISCONTINUITY = "key_discontinuity"
        const val REASON_WRITER_EARLIER = "writer_checkpoint_earlier"
        const val REASON_UNRECONCILED = "unreconciled_decisions"
        const val REASON_VERIFICATION_FAILED = "writer_verification_failed"
        const val REASON_HOLD_CHANGED = "hold_changed"

        /** A process with no writer registration of its own to close or verify. */
        internal val NO_REGISTRATION =
            object : RestoreHoldListener {
                override fun onHold(datasourceId: String) = Unit

                override fun onReactivate(datasourceId: String): Boolean = true
            }

        /** No datasource held and nothing persisted; for unit tests without a metadata database. */
        fun none(keyPinHex: String): WriteRestoreHolds = WriteRestoreHolds(keyPinHex, NO_REGISTRATION, InMemoryRestoreHoldStore())
    }
}
