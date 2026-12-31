package co.datapipelines.application.business

import co.datapipelines.application.authority.AuthorityFenceGate
import co.datapipelines.auth.business.BusinessAssignmentClose
import co.datapipelines.auth.business.BusinessAssignmentCloseDecision
import co.datapipelines.auth.business.BusinessAssignmentClosedFence
import co.datapipelines.auth.business.BusinessAssignmentDischargeRow
import co.datapipelines.auth.business.BusinessCommandReceiptRow
import co.datapipelines.authorization.BusinessError
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper

/** Checks the verifier's complete sets against the fence, locked Business receipts and current row pins. */
internal class BusinessAssignmentSettlements(
    private val repos: BusinessRepositories,
    private val fences: AuthorityFenceGate,
) {
    private val closes = repos.grants.assignmentCloses

    fun hasLiveOrCompletedClose(row: BusinessAssignmentPredecessor): Boolean =
        closes.closesOf(row.assignmentId).any { close ->
            close.state == PENDING || (close.state == COMPLETED && completedForRow(row, close))
        }

    private fun completedForRow(
        row: BusinessAssignmentPredecessor,
        close: BusinessAssignmentClose,
    ): Boolean {
        val key = fences.keyOf(BusinessAssignmentRecoveryConsumer.grantFence(row.assignmentId)).bytes()
        val receipt = repos.installation.findCommandReceiptByTransition(close.transitionId) ?: return false
        return close.key.contentEquals(key) && close.epoch == closes.fence(key)?.epoch &&
            (close.sourceRevision == null || close.sourceRevision == row.sourceRevision) && receipt.appliedTo(row)
    }

    /** Called only after current authorization and admission. Any refusal rolls back tentative discharge writes. */
    fun complete(
        activation: BusinessAssignmentRecoveryActivation,
        evidence: List<BusinessAssignmentSettlementEvidence>,
        rows: List<BusinessAssignmentPredecessor>,
    ): Boolean {
        val discharges =
            rows.flatMap { row ->
                val proof = evidence.singleOrNull { it.activation == activation && it.predecessor == row } ?: return false
                plan(proof) ?: return false
            }
        return discharges.all(::discharge)
    }

    private fun plan(proof: BusinessAssignmentSettlementEvidence): List<Discharge>? {
        val (fence, local, key) = lineage(proof) ?: return null
        val current = local.singleOrNull { it.transitionId == proof.currentClose.transitionId && it.state == COMPLETED } ?: return null
        val currentReceipt = checkClose(proof.currentClose, current, key) ?: return null
        return if (currentReceipt.appliedTo(proof.predecessor)) priorDischarges(proof, local, fence.epoch, key) else null
    }

    private fun lineage(proof: BusinessAssignmentSettlementEvidence): Lineage? {
        val row = proof.predecessor
        val key = fences.keyOf(BusinessAssignmentRecoveryConsumer.grantFence(row.assignmentId))
        if (proof.fenceKey != key || proof.currentClose.row != row) return null
        val fence = closes.fence(key.bytes()) ?: return null
        val local = closes.closesOf(row.assignmentId)
        val ids = (proof.priorCloses + proof.currentClose).map { it.transitionId }.toSet()
        val owner = local.singleOrNull { it.transitionId == fence.owner && it.state in TERMINAL_CLAIMS }
        val intact =
            fence.owner == proof.fenceOwnerTransitionId && fence.epoch == proof.currentClose.advancedEpoch &&
                owner?.epoch == fence.epoch && local.size == ids.size && local.map { it.transitionId }.toSet() == ids
        return if (intact) Lineage(fence, local, key.bytes()) else null
    }

    private data class Lineage(
        val fence: BusinessAssignmentClosedFence,
        val local: List<BusinessAssignmentClose>,
        val key: ByteArray,
    )

    private fun priorDischarges(
        proof: BusinessAssignmentSettlementEvidence,
        local: List<BusinessAssignmentClose>,
        epoch: Long,
        key: ByteArray,
    ): List<Discharge>? {
        return proof.priorCloses.mapNotNull { previous ->
            val close = local.single { it.transitionId == previous.transitionId }
            val receipt = checkClose(previous, close, key) ?: return null
            if (close.state == COMPLETED && receipt.appliedTo(previous.row) && close.epoch == epoch) {
                null
            } else {
                if (close.state != FAILED || !isDischargeable(proof, previous, close, receipt)) return null
                Discharge(proof, previous, receipt)
            }
        }
    }

    private fun checkClose(
        verified: BusinessAssignmentCloseEvidence,
        close: BusinessAssignmentClose,
        key: ByteArray,
    ): BusinessCommandReceiptRow? {
        val receipt = repos.installation.findCommandReceiptByTransitionForUpdate(close.transitionId) ?: return null
        val kind = receipt.commandKind
        val sameReceipt = receipt.id == verified.receiptId && receipt.id == close.receiptId && receipt.tenantId == verified.row.tenantId
        val identityMatches =
            sameReceipt && receipt.scope == "tenant" && kind in REDUCTION_KINDS &&
                receipt.commandIdentityKey == verified.commandIdentity &&
                receipt.requestDigest == verified.requestDigest && close.targetRef == "business:$kind:${receipt.commandIdentityKey}"
        return receipt.takeIf { identityMatches && exactClosePins(verified, close, receipt, key) && terminalWrites(verified) }
    }

    private fun exactClosePins(
        verified: BusinessAssignmentCloseEvidence,
        close: BusinessAssignmentClose,
        receipt: BusinessCommandReceiptRow,
        key: ByteArray,
    ): Boolean =
        receipt.resultRevision == verified.resultingRevision && receipt.resultRevision == close.pendingRevision &&
            close.epoch == verified.advancedEpoch && close.key.contentEquals(key) &&
            (close.sourceRevision == null || close.sourceRevision == verified.row.sourceRevision) &&
            (close.originalPin == null || close.originalPin == verified.row.pin())

    private fun terminalWrites(close: BusinessAssignmentCloseEvidence): Boolean {
        val byDecision = close.outcomes.associateBy { it.decisionId }
        val observedPins = close.outcomes.map { BusinessAssignmentDecisionPin(it.decisionId, it.writerId, it.commandDigest) }.toSet()
        return observedPins == close.affectedDecisions && byDecision.size == close.outcomes.size &&
            close.outcomes.all { it.writerId.isNotBlank() && it.terminalReference.isNotBlank() } &&
            closes.decisionsOf(close.transitionId).all { decision -> byDecision[decision.decisionId]?.matches(decision) == true }
    }

    private fun BusinessAssignmentTerminalWrite.matches(decision: BusinessAssignmentCloseDecision): Boolean =
        decision.datasourceId == writerId && decision.commandDigest.contentEquals(commandDigest.bytes()) &&
            decision.state == outcome.name.lowercase() && (
                outcome == BusinessAssignmentWriteOutcome.CANCELLED ||
                    decision.receiptRef?.toString() == terminalReference
            )

    private fun isDischargeable(
        lineage: BusinessAssignmentSettlementEvidence,
        previous: BusinessAssignmentCloseEvidence,
        close: BusinessAssignmentClose,
        receipt: BusinessCommandReceiptRow,
    ): Boolean {
        val row = lineage.predecessor
        if (!previous.row.sameAssignment(row) || previous.row.sourceRevision > row.sourceRevision) return false
        if (previous.advancedEpoch > lineage.currentClose.advancedEpoch ||
            previous.resultingRevision >= lineage.currentClose.resultingRevision
        ) {
            return false
        }
        return when (receipt.state) {
            BusinessReceipts.PENDING -> receipt.resultRef == previous.row.pin()
            BusinessReceipts.REJECTED -> receipt.resultRef == REJECTED && (close.originalPin ?: previous.row.pin()) == previous.row.pin()
            else -> false
        }
    }

    private fun BusinessAssignmentPredecessor.sameAssignment(row: BusinessAssignmentPredecessor): Boolean =
        assignmentId == row.assignmentId && principalId == row.principalId && tenantId == row.tenantId &&
            grantRevision <= row.grantRevision && interval == row.interval && provenance == row.provenance

    private fun discharge(decision: Discharge): Boolean {
        val (proof, previous, receipt) = decision
        val row = previous.row
        closes.preserveReductionPin(receipt.id, previous.transitionId, row.assignmentId, row.pin(), row.sourceRevision)
        if (receipt.state == BusinessReceipts.PENDING) {
            check(repos.installation.settleCommandReceipt(receipt.id, BusinessReceipts.REJECTED, REJECTED, receipt.resultRevision) == 1)
        }
        return closes.recordDischarge(decision.row())
    }

    private data class Discharge(
        val proof: BusinessAssignmentSettlementEvidence,
        val previous: BusinessAssignmentCloseEvidence,
        val receipt: BusinessCommandReceiptRow,
    ) {
        fun row(): BusinessAssignmentDischargeRow {
            val activation = proof.activation
            return BusinessAssignmentDischargeRow(
                releaseReceiptId = activation.releaseReceiptId,
                assignmentId = previous.row.assignmentId,
                failedTransitionId = previous.transitionId,
                completedTransitionId = proof.currentClose.transitionId,
                failedReceiptId = receipt.id,
                completedReceiptId = proof.currentClose.receiptId,
                fenceKey = proof.fenceKey.bytes(),
                failedEpoch = previous.advancedEpoch,
                completedEpoch = proof.currentClose.advancedEpoch,
                allocationId = activation.allocationId,
                recoveryEpochId = activation.epochId,
                restoreEpoch = activation.restoreEpoch,
                boundaryReceiptId = activation.boundaryReceiptId,
                releaseRevision = activation.releaseRevision,
                historyEnd = activation.historyEnd,
                originalPin = previous.row.pin(),
                originalSourceRevision = previous.row.sourceRevision,
                terminalWrites =
                    mapper.writeValueAsString(
                        previous.outcomes.sortedBy { it.decisionId }.map {
                            mapOf(
                                "decision_id" to it.decisionId,
                                "writer_id" to it.writerId,
                                "outcome" to it.outcome.name,
                                "reference" to it.terminalReference,
                                "digest" to it.commandDigest.hex(),
                            )
                        },
                    ),
            )
        }
    }

    private companion object {
        const val COMPLETED = "completed"
        const val FAILED = "failed"
        const val PENDING = "pending"
        val TERMINAL_CLAIMS = setOf(COMPLETED, FAILED)
        val REDUCTION_KINDS = setOf("assignment.revoke", "assignment.disable")
        val REJECTED = BusinessReceipts.rejectionRef(OpResult.Fail(BusinessError.CONTEXT_CHANGED, "transition_failed"))
        val mapper = jacksonObjectMapper()

        fun BusinessAssignmentPredecessor.pin() = "assignment:$assignmentId:$status:$grantRevision"

        fun BusinessCommandReceiptRow.appliedTo(row: BusinessAssignmentPredecessor) =
            state == BusinessReceipts.APPLIED && resultRef == row.pin()
    }
}
