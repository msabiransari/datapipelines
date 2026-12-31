package co.datapipelines.application.registry

import co.datapipelines.application.registry.RegistryCommandEngine.Companion.TRANSITION_FAILED
import co.datapipelines.authorization.TransitionOutcome

/** Receipt states give the same answer on both sides of the registry. */
internal object RegistryReceiptAnswers {
    private const val HTTP_CONFLICT = 409

    fun failed(
        ledger: RegistryLedger,
        receipt: StoredReceipt,
    ): RegistryCommandOutcome.Rejected =
        ledger.errors.conflict(receipt.rejectionReason ?: TRANSITION_FAILED).copy(transitionId = receipt.transitionId)

    fun repeated(
        ledger: RegistryLedger,
        command: RegistryCommand<*>,
        receipt: StoredReceipt,
        anchor: Long,
        commit: Boolean = false,
    ): RegistryStep.Done<Nothing> {
        val pending = if (receipt.state == StoredReceipt.PENDING) pending(ledger, command, receipt) else null
        val status =
            when (receipt.state) {
                StoredReceipt.APPLIED -> command.successStatus
                StoredReceipt.PENDING -> RegistryCommandOutcome.HTTP_ACCEPTED
                else -> HTTP_CONFLICT
            }
        val answer =
            RegistryCommandOutcome.Replayed(
                receipt.state,
                status,
                receipt.transitionId,
                receipt.result,
                reason = if (receipt.state == StoredReceipt.REJECTED) receipt.rejectionReason ?: TRANSITION_FAILED else null,
                pending = pending,
            )
        return RegistryStep.Done(answer, LateAudit(RegistryAuditOutcome.REPEATED, command.kind, anchor), commit)
    }

    /** Runs only after the second live caller check. The UPDATE preserves already settled receipts and their pins. */
    fun settleRepeat(
        ledger: RegistryLedger,
        command: RegistryCommand<*>,
        anchor: Long,
        identity: String,
        receipt: StoredReceipt,
        transition: TransitionOutcome,
    ): RegistryStep.Done<Nothing> {
        val state = terminalState(transition)
        if (receipt.state != StoredReceipt.PENDING || state == null) return repeated(ledger, command, receipt, anchor)
        val failureRef = if (state == StoredReceipt.REJECTED) StoredReceipt.REJECTED_PREFIX + TRANSITION_FAILED else null
        val settled = ledger.settleReceipt(receipt.id, state, failureRef) > 0
        if (settled && failureRef != null) {
            ledger.audit(
                command.kind,
                command.targetUuid,
                RegistryAuditOutcome.CONFLICT,
                TRANSITION_FAILED,
                anchor,
                null,
                command.auditApprovalId,
            )
        }
        val stored = requireNotNull(ledger.findReceipt(identity)) { "Registry receipt vanished during settlement" }
        return repeated(ledger, command, stored, anchor, commit = settled)
    }

    private fun terminalState(transition: TransitionOutcome): String? =
        when (transition) {
            is TransitionOutcome.Completed -> StoredReceipt.APPLIED
            is TransitionOutcome.Terminated -> StoredReceipt.REJECTED
            is TransitionOutcome.Rejected -> StoredReceipt.REJECTED.takeIf { transition.reason == TRANSITION_FAILED }
            is TransitionOutcome.Pending, is TransitionOutcome.Unchanged -> null
        }

    private fun pending(
        ledger: RegistryLedger,
        command: RegistryCommand<*>,
        receipt: StoredReceipt,
    ): RegistryCommandOutcome.Pending {
        val transitionId = requireNotNull(receipt.transitionId) { "Pending receipt has no transition" }
        return RegistryCommandOutcome.Pending(
            transitionId,
            command.expectedRevision,
            TransitionOutcome.RETRY_AFTER_SECONDS,
            ledger.audience.statusUrl(transitionId),
            proof = null,
        )
    }
}
