package co.datapipelines.application.transition

import co.datapipelines.application.admission.WriteAdmissionHook
import co.datapipelines.application.admission.WriteAdmissionRepository
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.WriteAdmissionRecord
import co.datapipelines.authorization.WriteAdmissionState
import co.datapipelines.authorization.WriterSettlementOutcome
import java.time.Instant
import java.util.UUID

/** An admission as the worker reads it before writer I/O. */
internal data class RecoveryProgress(
    val record: WriteAdmissionRecord,
    val anyFenceClosed: Boolean,
    val databaseNow: Instant,
)

/** What the terminal comparison did. */
internal sealed interface TerminalApply {
    /** The single compare-and-set moved the admission to [state] and the work row is gone. */
    data class Settled(
        val state: WriteAdmissionState,
    ) : TerminalApply

    /** The admission already held this exact outcome; the work row is gone. */
    data object AlreadySettled : TerminalApply

    /** Another worker took the lease over; nothing was written. */
    data object LeaseLost : TerminalApply

    /** The evidence disagrees with metadata; nothing was written. */
    data class Conflict(
        val reason: String,
    ) : TerminalApply
}

/** One page of the missing-work repair. */
internal data class RepairPage(
    val enqueued: Int,
    val next: AdmissionCursor?,
)

/**
 * The worker's short primary transactions (#1286 §A.2): claim, read, back off, and the terminal comparison. None of
 * them spans writer I/O; each is bounded by [MetadataTransactions].
 */
internal class WriteRecoveryStore(
    private val transactions: MetadataTransactions,
    private val work: RecoveryWorkRepository,
    private val admissions: WriteAdmissionRepository,
) {
    fun repair(
        cursor: AdmissionCursor?,
        limit: Int,
    ): RepairPage =
        transactions.run {
            val missing = work.missingAfter(cursor, limit)
            val enqueued = missing.sumOf { work.enqueue(it.decisionId, it.datasourceId, it.deadlineAt) }
            RepairPage(enqueued, if (missing.size < limit) null else missing.last().cursor)
        }

    fun dueSourcesAfter(
        cursor: String?,
        limit: Int,
    ): List<String> = transactions.run { work.dueSourcesAfter(cursor, limit) }

    fun claim(
        datasourceId: String,
        limit: Int,
        leaseSeconds: Long,
    ): List<ClaimedWork> = transactions.run { work.claim(datasourceId, limit, UUID.randomUUID(), leaseSeconds) }

    fun progress(decisionId: UUID): RecoveryProgress? =
        transactions.run {
            admissions.findByDecisionId(decisionId)?.let { record ->
                RecoveryProgress(record, admissions.hasAnyClosedFence(decisionId), admissions.currentDatabaseTime())
            }
        }

    fun defer(
        claimed: ClaimedWork,
        delaySeconds: Long,
    ): Boolean = transactions.run { work.defer(claimed, delaySeconds) == 1 }

    fun deferToDeadline(claimed: ClaimedWork): Boolean = transactions.run { work.deferToDeadline(claimed) == 1 }

    fun release(claimed: ClaimedWork): Boolean = transactions.run { work.release(claimed) == 1 }

    /**
     * Locks the admission, then its work row; requires the claim's lease, the command digest and terminal evidence;
     * applies #1285's single terminal compare-and-set and clears the work in the same transaction.
     */
    fun applyTerminal(
        claimed: ClaimedWork,
        commandDigest: Digest32,
        outcome: WriterSettlementOutcome,
    ): TerminalApply =
        transactions.run { status ->
            val (state, receiptRef) = terminalOf(outcome)
            val admission = work.lockAdmission(claimed.decisionId)
            val lease = work.lockLease(claimed.decisionId)
            val decided =
                when {
                    admission == null -> TerminalApply.Conflict(REASON_ADMISSION_MISSING)
                    lease?.leaseId != claimed.leaseId -> TerminalApply.LeaseLost
                    admission.commandDigest != commandDigest -> TerminalApply.Conflict(REASON_DIGEST_MISMATCH)
                    admission.state == WriteAdmissionState.ADMITTED -> settle(claimed, commandDigest, state, receiptRef)
                    admission.state == state && admission.receiptRef == receiptRef -> already(claimed)
                    else -> TerminalApply.Conflict(REASON_TERMINAL_CONFLICT)
                }
            if (decided is TerminalApply.Conflict || decided == TerminalApply.LeaseLost) status.setRollbackOnly()
            decided
        }

    fun oldestPendingAgeMs(): Long? = transactions.run { work.oldestPendingAgeMs() }

    private fun settle(
        claimed: ClaimedWork,
        commandDigest: Digest32,
        state: WriteAdmissionState,
        receiptRef: UUID?,
    ): TerminalApply {
        check(admissions.settleAdmission(claimed.decisionId, commandDigest, state, receiptRef) == 1) { "locked admission changed" }
        check(work.complete(claimed) == 1) { "locked work row changed" }
        return TerminalApply.Settled(state)
    }

    private fun already(claimed: ClaimedWork): TerminalApply {
        check(work.complete(claimed) == 1) { "locked work row changed" }
        return TerminalApply.AlreadySettled
    }

    companion object {
        const val REASON_ADMISSION_MISSING = "admission_missing"
        const val REASON_DIGEST_MISMATCH = "digest_mismatch"
        const val REASON_TERMINAL_CONFLICT = "terminal_outcome_conflict"

        /** The terminal state and receipt a proven writer outcome means; anything else is not terminal evidence. */
        fun terminalOf(outcome: WriterSettlementOutcome): Pair<WriteAdmissionState, UUID?> =
            when (outcome) {
                is WriterSettlementOutcome.Committed -> WriteAdmissionState.COMMITTED to outcome.receiptRef
                is WriterSettlementOutcome.Refused -> WriteAdmissionState.REFUSED to outcome.receiptRef
                WriterSettlementOutcome.Cancelled -> WriteAdmissionState.CANCELLED to null
                else -> throw IllegalArgumentException("not terminal evidence")
            }

        /** The outcome a terminal admission already records. */
        fun outcomeOf(record: WriteAdmissionRecord): WriterSettlementOutcome =
            when (record.state) {
                WriteAdmissionState.COMMITTED -> WriterSettlementOutcome.Committed(requireNotNull(record.receiptRef))
                WriteAdmissionState.REFUSED -> WriterSettlementOutcome.Refused(requireNotNull(record.receiptRef))
                WriteAdmissionState.CANCELLED -> WriterSettlementOutcome.Cancelled
                WriteAdmissionState.ADMITTED -> throw IllegalArgumentException("admitted is not terminal")
            }
    }
}

/** Enqueues recovery work inside #1285's admission transaction, on the admission's own connection. */
internal class RecoveryWorkEnqueueHook(
    private val work: RecoveryWorkRepository,
) : WriteAdmissionHook {
    override fun onAdmitted(record: WriteAdmissionRecord) {
        work.enqueue(record.decisionId, record.authority.datasourceId, record.deadlineAt)
    }
}
