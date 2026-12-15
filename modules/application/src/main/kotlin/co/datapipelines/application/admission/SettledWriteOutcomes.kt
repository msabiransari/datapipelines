package co.datapipelines.application.admission

import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteAdmissionRecord
import co.datapipelines.authorization.WriteAdmissionState
import java.sql.Connection
import java.util.UUID

/** Outcome of the domain predicate + effect + domain audit step inside one writer transaction span. */
sealed interface DomainWriteStep {
    data class Applied(
        val receiptRef: UUID,
    ) : DomainWriteStep

    data class Refused(
        val receiptRef: UUID,
    ) : DomainWriteStep
}

/** Domain callback executed inside `LocalWriteTransaction.withParticipant` on the single writer connection. */
fun interface SettledDomainOperation {
    fun execute(
        connection: Connection,
        admission: WriteAdmissionRecord,
    ): DomainWriteStep
}

/** An admission as metadata holds it now, and whether any of its fences was closed since. */
data class AdmissionProgress(
    val record: WriteAdmissionRecord,
    val anyFenceClosed: Boolean,
)

/** Safe audit callback for late completions (including when access revocation suppresses disclosure). */
fun interface LateCompletionAuditor {
    fun recordLateCompletion(
        decisionId: UUID,
        state: WriteAdmissionState,
        disclosureSuppressed: Boolean,
    )

    companion object {
        val NOOP = LateCompletionAuditor { _, _, _ -> }
    }
}

/** Result of executing one admitted write through the settled PostgreSQL `LocalWriteTransaction` wrapper. */
sealed interface SettledWriteExecutionOutcome {
    data class Committed(
        val decisionId: UUID,
        val receiptRef: UUID,
        val replayed: Boolean,
    ) : SettledWriteExecutionOutcome

    data class Refused(
        val decisionId: UUID,
        val receiptRef: UUID,
        val replayed: Boolean,
    ) : SettledWriteExecutionOutcome

    data class Cancelled(
        val decisionId: UUID,
    ) : SettledWriteExecutionOutcome

    data class Denied(
        val decisionId: UUID,
        val code: String = "application.not_allowed",
        val reason: String,
        val lateCompletionRecorded: Boolean = false,
    ) : SettledWriteExecutionOutcome

    data class OutcomeUnknown(
        val decisionId: UUID,
        val reason: String,
    ) : SettledWriteExecutionOutcome

    data class FailedRolledBack(
        val decisionId: UUID,
        val reason: String,
    ) : SettledWriteExecutionOutcome

    data class Quarantined(
        val decisionId: UUID,
        val reason: String,
    ) : SettledWriteExecutionOutcome

    data class Unavailable(
        val decisionId: UUID,
        val code: String = "application.unavailable",
        val reason: String,
    ) : SettledWriteExecutionOutcome
}

/** Result of admitting a command and, when it was admitted, executing it. */
sealed interface AdmittedWriteResult {
    data class Executed(
        val outcome: SettledWriteExecutionOutcome,
    ) : AdmittedWriteResult

    /** Admission was refused, so no decision exists and no writer work was attempted. */
    data class NotAdmitted(
        val outcome: WriteAdmissionOutcome,
    ) : AdmittedWriteResult
}
