package co.datapipelines.application.transition

import co.datapipelines.application.admission.WriteAdmissionRepository
import co.datapipelines.application.business.BusinessAssignmentHoldRecovery
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.EligibilityEvidence
import co.datapipelines.authorization.TransitionEligibility
import co.datapipelines.authorization.TransitionLifecycle
import org.springframework.transaction.TransactionStatus
import java.time.Clock
import java.time.Duration
import java.util.UUID

/** What one finalization attempt left behind. */
internal sealed interface FinalizeResult {
    /** The transition is terminal: completed, terminated or failed (by this attempt or an earlier one). */
    data class Finished(
        val row: TransitionRow,
    ) : FinalizeResult

    /** At least one recorded decision is still unsettled; nothing changed. */
    data class NotReady(
        val row: TransitionRow,
    ) : FinalizeResult

    /** Transient uncertainty; nothing changed, the next attempt rechecks afresh. */
    data class Deferred(
        val row: TransitionRow,
        val reason: String,
    ) : FinalizeResult

    data object Missing : FinalizeResult
}

/**
 * Finalizes a pending transition exactly once (#1286 §A.3). It reads bounded fresh eligibility evidence first, outside
 * any transaction; then, under the command's advisory lock, its fences in byte order, its row and its decisions in id
 * order, it requires every recorded decision terminal and every fence it advanced still closed by it at that epoch.
 * A later revocation that joined one of its fences fails it: a concurrent revocation is never cleared.
 */
internal class TransitionFinalizer(
    private val transactions: MetadataTransactions,
    private val repository: TransitionRepository,
    private val admissionRepository: WriteAdmissionRepository,
    private val digests: TransitionDigests,
    private val revalidator: TransitionRevalidator,
    private val eligibility: TransitionEligibility,
    private val clock: Clock = Clock.systemUTC(),
    private val businessRecovery: () -> BusinessAssignmentHoldRecovery? = { null },
) : TransitionCompletions {
    override fun readyAfter(
        cursor: PendingCursor?,
        limit: Int,
    ): List<PendingCursor> = transactions.run { repository.readyAfter(cursor, limit) }

    override fun oldestPendingAgeMs(): Long? = transactions.run { repository.oldestPendingAgeMs() }

    override fun finalize(transitionId: UUID): FinalizeResult {
        val snapshot = transactions.run { repository.findById(transitionId) } ?: return FinalizeResult.Missing
        if (snapshot.state != TransitionLifecycle.PENDING) return FinalizeResult.Finished(snapshot)
        val evidence = gatherEvidence(snapshot)
        val business = businessRecovery()
        return business?.observeFinalization(snapshot.view, transactions).use { scope ->
            fun settle(): FinalizeResult = transactions.run { status -> finalizeLocked(status, snapshot, evidence) }
            if (business == null) settle() else business.duringFinalization(scope, ::settle)
        }
    }

    @Suppress("TooGenericExceptionCaught") // An adapter failure is uncertainty, never eligibility.
    private fun gatherEvidence(snapshot: TransitionRow): EligibilityEvidence =
        try {
            eligibility.gather(snapshot.view, clock.instant().plus(EVIDENCE_BOUND))
        } catch (_: RuntimeException) {
            EligibilityEvidence.Unavailable(REASON_EVIDENCE_FAILED)
        }

    private fun finalizeLocked(
        status: TransactionStatus,
        snapshot: TransitionRow,
        evidence: EligibilityEvidence,
    ): FinalizeResult {
        val id = snapshot.transitionId
        repository.lockCommand(digests.advisoryKey(snapshot.commandId))
        val fences = repository.fencesOf(id).sortedBy { it.fenceKey }
        val locked = admissionRepository.lockFencesForUpdate(fences.map { it.fenceKey }).associateBy { it.fenceKey }
        val row = requireNotNull(repository.findById(id, forUpdate = true))
        if (row.state != TransitionLifecycle.PENDING) return FinalizeResult.Finished(row)
        val decisions = repository.decisionsOf(id)
        val states = repository.lockAdmissionStates(decisions)
        if (states.size != decisions.size || states.values.any { !it.isTerminal }) {
            status.setRollbackOnly()
            return FinalizeResult.NotReady(row)
        }
        val own = fences.filter { locked[it.fenceKey]?.transitionId == id }
        val allClosed = fences.all { fence -> locked[fence.fenceKey]?.let { it.closed && it.epoch >= fence.advancedEpoch } == true }
        val intact = allClosed && own.all { fence -> locked.getValue(fence.fenceKey).epoch == fence.advancedEpoch }
        val refusal =
            when {
                !intact -> REASON_FENCE_MISMATCH
                repository.hasLaterClaim(id, own.map { it.fenceKey }) -> REASON_SUPERSEDED
                else -> null
            }
        if (refusal != null) return fail(row, refusal)
        val finalizing = FinalizingTransition(row.view, evidence, own, admissionRepository.currentDatabaseTime())
        return decide(status, row, finalizing, locked.mapValues { it.value.epoch })
    }

    /**
     * Runs the adapters behind a savepoint: a transition that ends failed commits only its own failure, with nothing the
     * adapters wrote; an uncertain one rolls back entirely.
     */
    private fun decide(
        status: TransactionStatus,
        row: TransitionRow,
        finalizing: FinalizingTransition,
        lockedEpochs: Map<Digest32, Long>,
    ): FinalizeResult {
        val beforeAdapters = status.createSavepoint()
        val decided = revalidator.checkAndApply(finalizing, lockedEpochs)
        val settled =
            if (decided is Revalidation.Apply && decided.provision?.let(admissionRepository::insertFence) == false) {
                // The acting session must be new: an existing fence, open or closed, belongs to somebody else.
                Revalidation.Fail(TransitionRevalidator.REASON_PROVISION_REFUSED)
            } else {
                decided
            }
        return when (settled) {
            is Revalidation.Retry -> {
                status.setRollbackOnly()
                FinalizeResult.Deferred(row, settled.reason)
            }

            is Revalidation.Fail -> {
                status.rollbackToSavepoint(beforeAdapters)
                fail(row, settled.reason)
            }

            is Revalidation.Apply -> {
                apply(status, row, settled)
            }
        }
    }

    private fun apply(
        status: TransactionStatus,
        row: TransitionRow,
        decided: Revalidation.Apply,
    ): FinalizeResult {
        if (decided.reopen.any { repository.reopenFence(row.transitionId, it) != 1 }) {
            status.setRollbackOnly()
            return FinalizeResult.Deferred(row, REASON_REOPEN_CONFLICT)
        }
        val terminal = if (row.view.action.terminates) TransitionLifecycle.TERMINATED else TransitionLifecycle.COMPLETED
        check(repository.finish(row.transitionId, terminal, decided.provision) == 1) { "pending transition changed under its lock" }
        return FinalizeResult.Finished(requireNotNull(repository.findById(row.transitionId)))
    }

    /** Commits failed: the active revision stays, every fence stays closed and the prior context stays selected. */
    private fun fail(
        row: TransitionRow,
        reason: String,
    ): FinalizeResult {
        check(repository.finish(row.transitionId, TransitionLifecycle.FAILED) == 1) { "pending transition changed under its lock" }
        lastFailureReason = reason
        return FinalizeResult.Finished(requireNotNull(repository.findById(row.transitionId)))
    }

    /** The reason of the most recent failure this instance committed, for the bounded failure metric and tests. */
    @Volatile
    var lastFailureReason: String? = null
        private set

    companion object {
        /** Eligibility evidence is read within two seconds, immediately before the final transaction. */
        val EVIDENCE_BOUND: Duration = Duration.ofSeconds(2)
        const val REASON_FENCE_MISMATCH = "fence_mismatch"
        const val REASON_SUPERSEDED = "superseded_by_revocation"
        const val REASON_REOPEN_CONFLICT = "reopen_conflict"
        const val REASON_EVIDENCE_FAILED = "eligibility_failed"
    }
}
