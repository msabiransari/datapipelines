package co.datapipelines.application.business

import co.datapipelines.auth.business.BusinessInstallationRepository
import co.datapipelines.authorization.BusinessError
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.transaction.TransactionException
import java.util.UUID

/** What an attempt came to, as `audit_events.outcome` stores it. */
internal enum class AuditOutcome {
    ALLOWED,
    DENIED,
    IMPAIRED,
    REPEATED,
    PENDING,
}

/** One audit row of an administration attempt: safe codes and revisions only. */
internal data class AuditEntry(
    val outcome: AuditOutcome,
    val reason: String,
    val beforeRevision: Long? = null,
    val afterRevision: Long? = null,
    val subjectPrincipalId: UUID? = null,
)

/**
 * Writes the audit row of every administration attempt (#1292 §A.3). The row of an applied change belongs to that
 * change's transaction; every other row is written in a short transaction of its own once the attempt's has ended, so a
 * refusal leaves its trace although everything it touched was rolled back.
 */
internal class BusinessAuditTrail(
    private val installationRepo: BusinessInstallationRepository,
    private val transactions: BusinessTransactions,
) {
    /** Appends in the calling transaction. */
    fun append(
        attempt: CommandAttempt,
        entry: AuditEntry,
    ) {
        val command = attempt.command
        installationRepo.appendAuditEvent(
            correlationId = attempt.proof.correlationId,
            action = command.commandKind,
            scope = command.scope.kind.wire,
            outcome = entry.outcome.name,
            reasonCode = entry.reason,
            callerId = attempt.proof.callerPrincipalId.toString(),
            subjectPrincipalId = entry.subjectPrincipalId,
            actorPrincipalId = attempt.proof.actorPrincipalId,
            tenantId = command.scope.tenantId,
            beforeRevision = entry.beforeRevision,
            afterRevision = entry.afterRevision,
        )
    }

    /** Appends after the attempt ended; false when the row could not be stored, which the caller must report. */
    fun appendAfterwards(
        attempt: CommandAttempt,
        entry: AuditEntry,
    ): Boolean =
        try {
            transactions.run { append(attempt, entry) }
            true
        } catch (ex: DataAccessException) {
            logFailure(attempt, ex)
        } catch (ex: TransactionException) {
            logFailure(attempt, ex)
        }

    private fun logFailure(
        attempt: CommandAttempt,
        cause: RuntimeException,
    ): Boolean {
        // The database's own message may quote the row, so only its type is logged.
        log.error(
            "Business audit row not stored: command={} correlationId={} failure={}",
            attempt.command.commandKind,
            attempt.proof.correlationId,
            cause.javaClass.simpleName,
        )
        return false
    }

    companion object {
        const val AUDIT_UNAVAILABLE = "audit_unavailable"
        private val log = LoggerFactory.getLogger(BusinessAuditTrail::class.java)

        fun refusal(
            failure: OpResult.Fail,
            revision: Long?,
        ): AuditEntry =
            AuditEntry(
                outcome = if (failure.error == BusinessError.IMPAIRED) AuditOutcome.IMPAIRED else AuditOutcome.DENIED,
                reason = failure.reason,
                beforeRevision = revision,
            )

        fun repeated(revision: Long?): AuditEntry = AuditEntry(AuditOutcome.REPEATED, "replayed", beforeRevision = revision)
    }
}
