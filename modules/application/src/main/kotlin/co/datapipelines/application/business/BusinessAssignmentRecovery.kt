package co.datapipelines.application.business

import co.datapipelines.auth.business.BusinessAssignmentHoldActivation
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.ValidityInterval
import java.time.Instant
import java.util.UUID

/** One Business pair and the interval whose negative set must be verified. Null covers the entire held pair. */
data class BusinessAssignmentRecoveryScope(
    val installationId: UUID,
    val principalId: UUID,
    val tenantId: UUID,
    val interval: ValidityInterval?,
)

/** Exact activation shared by the independent fence and the primary Business projection. */
data class BusinessAssignmentRecoveryActivation(
    val allocationId: UUID,
    val epochId: UUID,
    val restoreEpoch: Long,
    val boundaryReceiptId: UUID?,
    val releaseRevision: Long,
    val releaseReceiptId: UUID,
    val historyEnd: String,
) {
    internal fun holdPin() = BusinessAssignmentHoldActivation(releaseRevision, releaseReceiptId, allocationId, epochId, historyEnd)
}

/** Scope admission is independent of evidence about an individual assignment or write decision. */
sealed interface BusinessAssignmentScopeAdmission {
    data object Unknown : BusinessAssignmentScopeAdmission

    data object Held : BusinessAssignmentScopeAdmission

    /** The independent writer verified continuous history, including relevant shared parents. */
    data object Continuous : BusinessAssignmentScopeAdmission

    /** Complete negative sets and shared-parent eligibility through the independently proven end. */
    data class Reconciled(
        val scope: BusinessAssignmentRecoveryScope,
        val activation: BusinessAssignmentRecoveryActivation,
        val missingEndedAssignments: Set<BusinessAssignmentPredecessor>,
        val eligibleHeldSurvivors: Set<BusinessAssignmentPredecessor> = emptySet(),
    ) : BusinessAssignmentScopeAdmission
}

/**
 * An installed observer must return Unknown when it cannot establish the independent fence or the primary projection.
 * One that throws instead is taken as unavailable, and the command it was asked for is refused.
 */
interface BusinessAssignmentScopeObserver {
    /** Acquires the independent use fence before reading the primary. Called outside metadata locks. */
    fun observe(scope: BusinessAssignmentRecoveryScope): BusinessAssignmentScopeObservation
}

/** Holds the independent admission fence through commit. Check its matching primary projection in the caller's transaction. */
interface BusinessAssignmentScopeObservation : AutoCloseable {
    val admission: BusinessAssignmentScopeAdmission

    /** Read under the installation lock using the caller's transaction. Never make an external call here. */
    fun isCurrent(): Boolean
}

/** The independently attributable assignment identity and stored values at its pinned revision. */
data class BusinessAssignmentPredecessor(
    val assignmentId: UUID,
    val principalId: UUID,
    val tenantId: UUID,
    val status: String,
    val sourceRevision: Long,
    val grantRevision: Long,
    val interval: ValidityInterval,
    val provenance: String,
)

/** Reference from the original writer, bound to the decision and the command it committed or permanently cancelled. */
data class BusinessAssignmentTerminalWrite(
    val decisionId: UUID,
    val writerId: String,
    val commandDigest: Digest32,
    val terminalReference: String,
    val outcome: BusinessAssignmentWriteOutcome,
)

/** The original writer either committed a receipt-bearing outcome or made execution permanently impossible. */
enum class BusinessAssignmentWriteOutcome { COMMITTED, REFUSED, CANCELLED }

/** Original request, row pin, fence and independently complete set of decisions for one grant.remove. */
data class BusinessAssignmentCloseEvidence(
    val receiptId: UUID,
    val commandIdentity: String,
    val requestDigest: String,
    val resultingRevision: Long,
    val transitionId: UUID,
    val row: BusinessAssignmentPredecessor,
    val advancedEpoch: Long,
    val affectedDecisions: Set<BusinessAssignmentDecisionPin>,
    val outcomes: Set<BusinessAssignmentTerminalWrite>,
)

/** The original writer and command digest pinned by the independently captured admission. */
data class BusinessAssignmentDecisionPin(
    val decisionId: UUID,
    val writerId: String,
    val commandDigest: Digest32,
)

/** One historical assignment with a current close and the full, uninterrupted chain of prior claims on its fence. */
data class BusinessAssignmentSettlementEvidence(
    val activation: BusinessAssignmentRecoveryActivation,
    val predecessor: BusinessAssignmentPredecessor,
    val fenceKey: Digest32,
    val currentClose: BusinessAssignmentCloseEvidence,
    val priorCloses: List<BusinessAssignmentCloseEvidence>,
    val fenceOwnerTransitionId: UUID,
)

/** A predecessor's identity may be verified for protective close before its lost writer decisions can be settled. */
data class BusinessAssignmentContinuationEvidence(
    val allocationId: UUID,
    val boundaryReceiptId: UUID?,
    val recoveryEpochId: UUID,
    val restoreEpoch: Long,
    val predecessor: BusinessAssignmentPredecessor,
    val historyReference: String,
)

/**
 * Trusted Business adapter to the later independent verifier. The shipping default has no evidence adapter. One that
 * throws is taken as unavailable, and the command it was asked for is refused.
 */
interface BusinessAssignmentEvidenceProvider {
    /** Gather and pin the independently verified history and original writer receipts outside Business locks. */
    fun observe(
        scope: BusinessAssignmentRecoveryScope,
        deadline: Instant,
    ): BusinessAssignmentEvidenceObservation?
}

/** The facts in this observation are tied to a live independent verification fence until close. */
interface BusinessAssignmentEvidenceObservation : AutoCloseable {
    val continuations: List<BusinessAssignmentContinuationEvidence>

    val settlements: List<BusinessAssignmentSettlementEvidence>

    /** Verify the locked primary pins in the caller's transaction. Never make an external call here. */
    fun isCurrent(): Boolean
}
