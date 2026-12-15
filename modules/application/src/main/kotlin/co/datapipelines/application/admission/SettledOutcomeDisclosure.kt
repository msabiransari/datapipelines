package co.datapipelines.application.admission

import co.datapipelines.authorization.LiveAuthorityVerdict
import co.datapipelines.authorization.LiveWriteAuthority
import co.datapipelines.authorization.WriteAdmissionRecord
import co.datapipelines.authorization.WriteAdmissionState
import co.datapipelines.authorization.WriteAuthorityContext
import co.datapipelines.authorization.WriterSettlementOutcome
import java.time.Clock
import java.time.Duration
import java.util.UUID

/**
 * Records a proven writer outcome in metadata and decides what the caller may learn (#1285 §A.3).
 *
 * The writer's answer is already durable when this runs, so nothing here may claim a rollback. A receipt is
 * disclosed only after metadata agreed with it AND live authority allowed it at that moment.
 */
internal class SettledOutcomeDisclosure(
    private val admissionStore: WriteAdmissionStore,
    private val liveAuthority: LiveWriteAuthority,
    private val lateAuditor: LateCompletionAuditor,
    private val clock: Clock,
) {
    /**
     * Live access at this instant, or the outcome that refuses it. An authority that throws, or does not answer
     * within [budget], is unavailable.
     */
    fun accessRefusal(
        authority: WriteAuthorityContext,
        decisionId: UUID,
        budget: OperationBudget,
    ): SettledWriteExecutionOutcome? = refusalOf(readAuthority(authority, decisionId, budget), decisionId, late = false)

    private fun readAuthority(
        authority: WriteAuthorityContext,
        decisionId: UUID,
        budget: OperationBudget,
        failure: String = "live_authority_failed",
    ): LiveAuthorityVerdict =
        WriterOperationSupervisor.run(
            budget = budget,
            onExpired = { LiveAuthorityVerdict.Unavailable("deadline_exceeded") },
            onFailure = { LiveAuthorityVerdict.Unavailable(failure) },
        ) { liveAuthority.requireDisclosureAllowed(authority, decisionId) }

    /** Disclosing a settled outcome is not part of the write, so the write's own deadline does not bound it. */
    private fun disclosureBudget(): OperationBudget = OperationBudget.ofDuration(clock, DISCLOSURE_TIMEOUT)

    /** Replays a terminal admission: no writer lease, no writer SQL, no callback. */
    fun replayTerminal(
        record: WriteAdmissionRecord,
        authority: WriteAuthorityContext,
    ): SettledWriteExecutionOutcome =
        accessRefusal(authority, record.decisionId, disclosureBudget())
            ?: disclosed(record.decisionId, record.state, record.receiptRef, replayed = true)

    /**
     * Records [outcome] for [record] and discloses it under [authority].
     *
     * @param onWithheld runs when the outcome is durable on the writer but cannot be delivered.
     */
    fun recordAndDisclose(
        record: WriteAdmissionRecord,
        outcome: WriterSettlementOutcome,
        authority: WriteAuthorityContext,
        replayed: Boolean,
        onWithheld: () -> Unit = {},
    ): SettledWriteExecutionOutcome {
        val (state, receiptRef) =
            when (outcome) {
                is WriterSettlementOutcome.Committed -> {
                    WriteAdmissionState.COMMITTED to outcome.receiptRef
                }

                is WriterSettlementOutcome.Refused -> {
                    WriteAdmissionState.REFUSED to outcome.receiptRef
                }

                WriterSettlementOutcome.Cancelled -> {
                    WriteAdmissionState.CANCELLED to null
                }

                is WriterSettlementOutcome.Quarantined -> {
                    return SettledWriteExecutionOutcome.Quarantined(record.decisionId, outcome.reason)
                }

                is WriterSettlementOutcome.WriterUnavailable -> {
                    return SettledWriteExecutionOutcome.OutcomeUnknown(record.decisionId, outcome.reason)
                }
            }
        val problem = recordingProblem(record, outcome, state, receiptRef)
        if (problem != null) {
            onWithheld()
            auditSuppressed(record.decisionId, state)
            return problem
        }
        return discloseRecorded(record.decisionId, state, receiptRef, authority, replayed)
    }

    private fun recordingProblem(
        record: WriteAdmissionRecord,
        outcome: WriterSettlementOutcome,
        state: WriteAdmissionState,
        receiptRef: UUID?,
    ): SettledWriteExecutionOutcome? {
        val recorded =
            try {
                admissionStore.recordTerminalOutcome(record.decisionId, record.commandDigest, outcome)
            } catch (
                @Suppress("TooGenericExceptionCaught") _: RuntimeException,
            ) {
                TerminalRecordOutcome.StillPending("metadata_failed")
            }

        fun conflictUnlessMatching(stored: WriteAdmissionRecord): SettledWriteExecutionOutcome? {
            val matches =
                stored.commandDigest == record.commandDigest && stored.state == state && stored.receiptRef == receiptRef
            return if (matches) null else SettledWriteExecutionOutcome.Quarantined(record.decisionId, "terminal_outcome_conflict")
        }
        return when (recorded) {
            is TerminalRecordOutcome.Settled -> {
                conflictUnlessMatching(recorded.record)
            }

            is TerminalRecordOutcome.AlreadySettled -> {
                conflictUnlessMatching(recorded.record)
            }

            is TerminalRecordOutcome.Quarantined -> {
                SettledWriteExecutionOutcome.Quarantined(record.decisionId, recorded.reason)
            }

            is TerminalRecordOutcome.StillPending -> {
                SettledWriteExecutionOutcome.Unavailable(record.decisionId, reason = "post_commit_${recorded.reason}")
            }
        }
    }

    private fun discloseRecorded(
        decisionId: UUID,
        state: WriteAdmissionState,
        receiptRef: UUID?,
        authority: WriteAuthorityContext,
        replayed: Boolean,
    ): SettledWriteExecutionOutcome {
        val verdict = readAuthority(authority, decisionId, disclosureBudget(), failure = "post_commit_disclosure_failed")
        val refusal = refusalOf(verdict, decisionId, late = true) ?: return disclosed(decisionId, state, receiptRef, replayed)
        val audited = auditSuppressed(decisionId, state)
        return if (refusal is SettledWriteExecutionOutcome.Denied) refusal.copy(lateCompletionRecorded = audited) else refusal
    }

    /** Best effort: a failing auditor may not change an outcome that is already durable. */
    private fun auditSuppressed(
        decisionId: UUID,
        state: WriteAdmissionState,
    ): Boolean = runCatching { lateAuditor.recordLateCompletion(decisionId, state, disclosureSuppressed = true) }.isSuccess

    private fun refusalOf(
        verdict: LiveAuthorityVerdict,
        decisionId: UUID,
        late: Boolean,
    ): SettledWriteExecutionOutcome? =
        when (verdict) {
            is LiveAuthorityVerdict.Current -> {
                null
            }

            is LiveAuthorityVerdict.Stale -> {
                SettledWriteExecutionOutcome.Denied(decisionId, "application.context_changed", verdict.reason, late)
            }

            is LiveAuthorityVerdict.Denied -> {
                SettledWriteExecutionOutcome.Denied(decisionId, "application.not_allowed", verdict.reason, late)
            }

            is LiveAuthorityVerdict.Unavailable -> {
                SettledWriteExecutionOutcome.Unavailable(decisionId, reason = verdict.reason)
            }
        }

    private fun disclosed(
        decisionId: UUID,
        state: WriteAdmissionState,
        receiptRef: UUID?,
        replayed: Boolean,
    ): SettledWriteExecutionOutcome =
        when (state) {
            WriteAdmissionState.CANCELLED -> {
                SettledWriteExecutionOutcome.Cancelled(decisionId)
            }

            WriteAdmissionState.COMMITTED -> {
                receiptRef?.let { SettledWriteExecutionOutcome.Committed(decisionId, it, replayed) }
                    ?: SettledWriteExecutionOutcome.Quarantined(decisionId, "missing_receipt_ref")
            }

            WriteAdmissionState.REFUSED -> {
                receiptRef?.let { SettledWriteExecutionOutcome.Refused(decisionId, it, replayed) }
                    ?: SettledWriteExecutionOutcome.Quarantined(decisionId, "missing_receipt_ref")
            }

            WriteAdmissionState.ADMITTED -> {
                SettledWriteExecutionOutcome.Quarantined(decisionId, "unexpected_terminal_state")
            }
        }

    private companion object {
        val DISCLOSURE_TIMEOUT: Duration = Duration.ofMillis(OperationBudget.MAX_STATEMENT_TIMEOUT_MS)
    }
}
