package co.datapipelines.integration

import co.datapipelines.application.business.BusinessAssignmentCloseEvidence
import co.datapipelines.application.business.BusinessAssignmentContinuationEvidence
import co.datapipelines.application.business.BusinessAssignmentDecisionPin
import co.datapipelines.application.business.BusinessAssignmentEvidenceObservation
import co.datapipelines.application.business.BusinessAssignmentEvidenceProvider
import co.datapipelines.application.business.BusinessAssignmentPredecessor
import co.datapipelines.application.business.BusinessAssignmentRecoveryActivation
import co.datapipelines.application.business.BusinessAssignmentRecoveryScope
import co.datapipelines.application.business.BusinessAssignmentScopeAdmission
import co.datapipelines.application.business.BusinessAssignmentScopeObservation
import co.datapipelines.application.business.BusinessAssignmentScopeObserver
import co.datapipelines.application.business.BusinessAssignmentSettlementEvidence
import co.datapipelines.application.business.BusinessAssignmentTerminalWrite
import co.datapipelines.application.business.BusinessAssignmentWriteOutcome
import co.datapipelines.auth.business.BusinessAssignmentRow
import co.datapipelines.authorization.BusinessAdminReceipt
import co.datapipelines.authorization.ValidityInterval
import co.datapipelines.authorization.WriteAdmissionRecord
import co.datapipelines.authorization.WriterLookupOutcome
import co.datapipelines.authorization.WriterSettlementOutcome
import io.kotest.matchers.types.shouldBeInstanceOf
import java.time.Instant
import java.util.UUID

/** Test verifier boundary. Each observation captures the exact projection and history version at acquisition. */
internal class BusinessRestoreEvidence :
    BusinessAssignmentScopeObserver,
    BusinessAssignmentEvidenceProvider {
    @Volatile
    var admission: BusinessAssignmentScopeAdmission = BusinessAssignmentScopeAdmission.Continuous

    @Volatile
    var history = History()

    @Volatile
    var unavailable = false

    data class History(
        val continuations: List<BusinessAssignmentContinuationEvidence> = emptyList(),
        val settlements: List<BusinessAssignmentSettlementEvidence> = emptyList(),
    )

    override fun observe(scope: BusinessAssignmentRecoveryScope): BusinessAssignmentScopeObservation {
        check(!unavailable) { "Scope observer unavailable in the contract fixture" }
        val pinned = admission
        return object : BusinessAssignmentScopeObservation {
            override val admission = pinned

            override fun isCurrent() = this@BusinessRestoreEvidence.admission === pinned

            override fun close() = Unit
        }
    }

    override fun observe(
        scope: BusinessAssignmentRecoveryScope,
        deadline: Instant,
    ): BusinessAssignmentEvidenceObservation {
        val pinned = history
        return object : BusinessAssignmentEvidenceObservation {
            override val continuations = pinned.continuations
            override val settlements = pinned.settlements

            override fun isCurrent() = history === pinned

            override fun close() = Unit
        }
    }

    fun stageIdentity(
        activation: BusinessAssignmentRecoveryActivation,
        row: BusinessAssignmentPredecessor,
    ) {
        history =
            History(
                continuations =
                    listOf(
                        BusinessAssignmentContinuationEvidence(
                            allocationId = activation.allocationId,
                            boundaryReceiptId = checkNotNull(activation.boundaryReceiptId),
                            recoveryEpochId = activation.epochId,
                            restoreEpoch = activation.restoreEpoch,
                            predecessor = row,
                            historyReference = activation.historyEnd,
                        ),
                    ),
            )
    }
}

internal fun BusinessAssignmentRow.restorePin(): BusinessAssignmentPredecessor =
    BusinessAssignmentPredecessor(
        id,
        principalId,
        checkNotNull(tenantId),
        status,
        sourceRevision,
        grantRevision,
        ValidityInterval(validFrom, validUntil),
        provenance,
    )

internal fun WriteAdmissionRecord.originalDecisionPin(): BusinessAssignmentDecisionPin =
    BusinessAssignmentDecisionPin(decisionId, authority.datasourceId, commandDigest)

internal fun BusinessContractReplica.writerEvidence(decision: WriteAdmissionRecord): BusinessAssignmentTerminalWrite {
    val outcome =
        checkNotNull(originalWriter)
            .settlement
            .lookup(decision.decisionId, decision.commandDigest, decision.authority.datasourceId)
            .shouldBeInstanceOf<WriterLookupOutcome.Found>()
            .outcome
    val (state, reference) =
        when (outcome) {
            is WriterSettlementOutcome.Committed -> BusinessAssignmentWriteOutcome.COMMITTED to outcome.receiptRef
            is WriterSettlementOutcome.Refused -> BusinessAssignmentWriteOutcome.REFUSED to outcome.receiptRef
            WriterSettlementOutcome.Cancelled -> BusinessAssignmentWriteOutcome.CANCELLED to decision.decisionId
            else -> error("The original writer did not supply a terminal result")
        }
    return BusinessAssignmentTerminalWrite(
        decision.decisionId,
        decision.authority.datasourceId,
        decision.commandDigest,
        reference.toString(),
        state,
    )
}

internal fun BusinessContractReplica.closeEvidence(
    receipt: BusinessAdminReceipt,
    predecessor: BusinessAssignmentPredecessor,
    decisions: Set<BusinessAssignmentDecisionPin>,
    outcomes: Set<BusinessAssignmentTerminalWrite>,
): BusinessAssignmentCloseEvidence {
    val transition = checkNotNull(receipt.transitionId)
    val close =
        repositories.grants.assignmentCloses
            .closesOf(predecessor.assignmentId)
            .single { it.transitionId == transition }
    val binding = checkNotNull(repositories.installation.findCommandReceiptByTransition(transition))
    return BusinessAssignmentCloseEvidence(
        receipt.receiptId,
        binding.commandIdentityKey,
        binding.requestDigest,
        receipt.resultingRevision,
        transition,
        predecessor,
        checkNotNull(close.epoch),
        decisions,
        outcomes,
    )
}
