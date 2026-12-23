package co.datapipelines.application.business

import co.datapipelines.auth.DirectoryWriteContext
import co.datapipelines.auth.business.BusinessConfiguredSetupResult
import co.datapipelines.auth.business.BusinessInstallationRepository
import co.datapipelines.auth.business.BusinessSetupConfirmRequest
import co.datapipelines.auth.business.BusinessSetupConfirmResult
import co.datapipelines.auth.business.BusinessSetupException
import co.datapipelines.auth.business.BusinessSetupIssueRequest
import co.datapipelines.auth.business.BusinessSetupIssueResult
import co.datapipelines.auth.business.BusinessSetupService
import co.datapipelines.auth.business.VerifiedConfiguredSetupIntent
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionException
import java.sql.SQLException
import java.util.UUID

/**
 * Operator façade exposing ONLY `application`, `auth`, and JDK types (zero `authorization` imports)
 * so `modules/web` (`BusinessWebConfiguration` and `DpAdminMain`) can wire and run Business bootstrap,
 * recovery, and confirmation without adding a module dependency on `authorization` (#1292).
 *
 * Each call is one metadata transaction. A refused call leaves one audit row, written after that transaction ended: who
 * asked, for whom and why it was refused, and never the proof or its digest.
 */
class BusinessOperatorFacade(
    private val setupService: BusinessSetupService,
    private val installationRepo: BusinessInstallationRepository,
    metadataTransactionManager: PlatformTransactionManager,
) {
    private val transactions = BusinessTransactions(metadataTransactionManager)

    private data class Attempt(
        val action: String,
        val correlationId: UUID,
        val targetPrincipalId: UUID,
        val operatorId: String?,
        val reviewerId: String? = null,
    )

    fun isEnabledAndInstalled(): Boolean = installationRepo.findInstallation()?.serviceState == "ENABLED"

    fun issueBootstrapProof(request: BusinessSetupIssueRequest): BusinessSetupIssueResult =
        audited(issueAttempt("business.bootstrap.issue", request)) { setupService.issueBootstrapProof(request) }

    fun issueRecoveryProof(request: BusinessSetupIssueRequest): BusinessSetupIssueResult =
        audited(issueAttempt("business.recovery.issue", request)) { setupService.issueRecoveryProof(request) }

    fun confirmProof(request: BusinessSetupConfirmRequest): BusinessSetupConfirmResult =
        audited(
            Attempt("business.setup.confirm", request.correlationId, request.targetPrincipalId, request.operatorId),
        ) { setupService.confirmProof(request) }

    fun <T : Any> reserveConfiguredSetup(
        verifiedSetupIntent: VerifiedConfiguredSetupIntent,
        targetUuid: UUID,
        declaredEmail: String,
        writeLoginlessSetup: (DirectoryWriteContext) -> T,
    ): BusinessConfiguredSetupResult<T> =
        audited(
            Attempt(
                "business.configured_setup.reserve",
                verifiedSetupIntent.correlationId,
                targetUuid,
                verifiedSetupIntent.operatorId,
            ),
        ) { setupService.reserveConfiguredSetup(verifiedSetupIntent, targetUuid, declaredEmail, writeLoginlessSetup) }

    private fun issueAttempt(
        action: String,
        request: BusinessSetupIssueRequest,
    ) = Attempt(action, request.correlationId, request.targetPrincipalId, request.operatorId, request.reviewerId)

    private fun <T : Any> audited(
        attempt: Attempt,
        block: () -> T,
    ): T =
        try {
            transactions.run { block() }
        } catch (refusal: BusinessSetupException) {
            recordRefusal(attempt, refusal)
            throw refusal
        }

    private fun recordRefusal(
        attempt: Attempt,
        refusal: BusinessSetupException,
    ) {
        try {
            transactions.run { append(attempt, refusal.code) }
        } catch (ex: DataAccessException) {
            // Without the schema there is no audit table either: the refusal is the operator's to read and nobody's to store.
            if (!isSchemaMissing(ex)) throw auditUnavailable(attempt, ex)
        } catch (ex: TransactionException) {
            throw auditUnavailable(attempt, ex)
        }
    }

    private fun isSchemaMissing(ex: DataAccessException): Boolean = (ex.rootCause as? SQLException)?.sqlState in SCHEMA_MISSING_STATES

    private fun append(
        attempt: Attempt,
        reason: String,
    ): UUID {
        val revision = installationRepo.findInstallation()?.authorizationRevision
        return installationRepo.appendAuditEvent(
            correlationId = attempt.correlationId,
            action = attempt.action,
            scope = "installation",
            outcome = if (reason == "service_disabled") AuditOutcome.IMPAIRED.name else AuditOutcome.DENIED.name,
            reasonCode = reason,
            subjectPrincipalId = attempt.targetPrincipalId,
            operatorId = label(attempt.operatorId) ?: installationRepo.findLatestSetupOperator(attempt.targetPrincipalId) ?: UNIDENTIFIED,
            reviewerId = label(attempt.reviewerId),
            beforeRevision = revision,
            afterRevision = null,
        )
    }

    /** An operator's own words are cut to the column, because an over-long one is itself a reason to refuse. */
    private fun label(raw: String?): String? = raw?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_LABEL)

    private fun auditUnavailable(
        attempt: Attempt,
        cause: RuntimeException,
    ): BusinessSetupException {
        log.error(
            "Business audit row not stored: action={} correlationId={} failure={}",
            attempt.action,
            attempt.correlationId,
            cause.javaClass.simpleName,
        )
        return BusinessSetupException(BusinessAuditTrail.AUDIT_UNAVAILABLE, "The refusal could not be recorded.", cause)
    }

    private companion object {
        const val MAX_LABEL = 128

        /** PostgreSQL: undefined table, and invalid schema name. */
        val SCHEMA_MISSING_STATES = setOf("42P01", "3F000")
        const val UNIDENTIFIED = "unidentified"
        val log = LoggerFactory.getLogger(BusinessOperatorFacade::class.java)
    }
}
