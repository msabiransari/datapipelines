package co.datapipelines.application.business

import co.datapipelines.application.admission.FenceReactivationOutcome
import co.datapipelines.application.authority.AuthorityFenceGate
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessAdminOutcome
import co.datapipelines.authorization.BusinessAdminProof
import co.datapipelines.authorization.BusinessAdministration
import co.datapipelines.authorization.BusinessClientAdmissionStatus
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.BusinessMembershipStatus
import co.datapipelines.authorization.BusinessPrincipalStatus
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.WriteFenceTargets
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.transaction.TransactionException
import org.springframework.transaction.TransactionStatus
import org.springframework.transaction.support.TransactionSynchronizationManager

/**
 * The only entry of Business administration (#1292 §A.3). A command that ends one authority runs through the transition
 * service; every other command is one metadata transaction. Each attempt leaves exactly one audit row of its own, and an
 * attempt whose row cannot be stored is answered as impaired.
 */
internal class BusinessAdminExecutor(
    private val core: BusinessAdminCore,
    private val reductions: BusinessReductions,
    private val audit: BusinessAuditTrail,
    private val transactions: BusinessTransactions,
    private val fences: AuthorityFenceGate,
    private val assignmentRecovery: BusinessAssignmentRecoveryConsumer,
) : BusinessAdministration {
    override fun apply(
        command: BusinessAdminCommand,
        expectedRevision: Long,
        proof: BusinessAdminProof,
    ): BusinessAdminOutcome {
        // A refusal is audited after its transaction ended, and a fence is locked before any Business row.
        check(!TransactionSynchronizationManager.isActualTransactionActive()) { "Business administration runs outside a transaction" }
        val attempt = CommandAttempt(command, expectedRevision, proof)
        val answer = answerOf(attempt)
        return when {
            answer.audit == null || audit.appendAfterwards(attempt, answer.audit) -> answer.outcome
            else -> BusinessAdminOutcome.Rejected(BusinessError.IMPAIRED, BusinessAuditTrail.AUDIT_UNAVAILABLE, proof.correlationId)
        }
    }

    private fun answerOf(attempt: CommandAttempt): Answer =
        try {
            val first = execute(attempt)
            val refusal = first.outcome as? BusinessAdminOutcome.Rejected
            if (attempt.command is BusinessAdminCommand.GrantAssignment && refusal?.reason == BusinessAdminCore.LOCK_SET_DRIFT) {
                execute(attempt)
            } else {
                first
            }
        } catch (ex: BusinessDirectoryRefusal) {
            failed(attempt, ex.failure, ex)
        } catch (ex: DataIntegrityViolationException) {
            failed(attempt, OpResult.Fail(BusinessError.CONFLICT, "constraint_conflict"), ex)
        } catch (ex: DataAccessException) {
            failed(attempt, OpResult.Fail(BusinessError.IMPAIRED, METADATA_UNAVAILABLE), ex)
        } catch (ex: TransactionException) {
            failed(attempt, OpResult.Fail(BusinessError.IMPAIRED, METADATA_UNAVAILABLE), ex)
        }

    private fun execute(attempt: CommandAttempt): Answer {
        if (assignmentRecovery.needsOutsideEvidence(attempt.command)) {
            val preflight = core.inspect(attempt) as? Inspected.Refused
            if (preflight != null) return refused(attempt, preflight.prepared.failure, preflight.prepared.revision)
        }
        return assignmentRecovery.discover(attempt.command).use { discovered ->
            val prepared = if (discovered == null) attempt else attempt.copy(assignmentRecovery = discovered)
            if (BusinessAdminPolicy.isAuthorityReducing(attempt.command)) {
                reductions.apply(prepared)
            } else {
                transactions.run { status -> applyDirect(prepared, status) }
            }
        }
    }

    private fun applyDirect(
        attempt: CommandAttempt,
        status: TransactionStatus,
    ): Answer {
        lockPotentialReactivationFences(attempt.command)
        if (attempt.command is BusinessAdminCommand.GrantAssignment) assignmentRecovery.lockDiscovered(attempt.assignmentRecovery)
        return when (val prepared = core.prepare(attempt)) {
            is Prepared.Ready -> {
                val reactivationFailure = reactivateSettledFences(prepared.change.reactivateFences)
                if (reactivationFailure != null) {
                    status.setRollbackOnly()
                    refused(attempt, reactivationFailure, prepared.facts.installation.authorizationRevision)
                } else {
                    applied(prepared)
                }
            }

            is Prepared.Refused -> {
                status.setRollbackOnly()
                refused(attempt, prepared.failure, prepared.revision)
            }

            is Prepared.Repeated -> {
                status.setRollbackOnly()
                Answer(
                    BusinessReceipts.answer(prepared.receipt, replayed = true, attempt.proof.correlationId),
                    BusinessAuditTrail.repeated(prepared.revision),
                )
            }
        }
    }

    private fun lockPotentialReactivationFences(command: BusinessAdminCommand) {
        val targets = potentialReactivationTargets(command)
        if (targets.isNotEmpty()) fences.lock(targets)
    }

    private fun potentialReactivationTargets(command: BusinessAdminCommand): Set<FenceTarget> {
        val ns = BusinessReductions.BUSINESS_NAMESPACE
        return when (command) {
            is BusinessAdminCommand.SetPrincipalStatus -> {
                if (command.status ==
                    BusinessPrincipalStatus.ACTIVE
                ) {
                    setOf(WriteFenceTargets.principal(ns, command.principalId.toString()))
                } else {
                    emptySet()
                }
            }

            is BusinessAdminCommand.SetClientEnabled -> {
                if (command.enabled) setOf(WriteFenceTargets.client(ns, command.clientId.toString())) else emptySet()
            }

            is BusinessAdminCommand.UpsertMembership -> {
                if (command.status ==
                    BusinessMembershipStatus.ACTIVE
                ) {
                    setOf(WriteFenceTargets.membership(ns, command.principalId, command.tenantId))
                } else {
                    emptySet()
                }
            }

            is BusinessAdminCommand.UpsertClientAdmission -> {
                if (command.status == BusinessClientAdmissionStatus.ACTIVE) {
                    setOf(WriteFenceTargets.clientAdmission(ns, command.clientId, command.principalId, command.audience.trim()))
                } else {
                    emptySet()
                }
            }

            else -> {
                emptySet()
            }
        }
    }

    private fun reactivateSettledFences(targets: Set<FenceTarget>): OpResult.Fail? {
        if (targets.isEmpty()) return null
        return when (val outcome = fences.reopen(targets)) {
            is FenceReactivationOutcome.Reactivated -> null
            is FenceReactivationOutcome.PendingSettlement -> OpResult.Fail(BusinessError.CONFLICT, "settlement_pending")
            is FenceReactivationOutcome.Unavailable -> OpResult.Fail(BusinessError.IMPAIRED, outcome.reason)
        }
    }

    private fun applied(ready: Prepared.Ready): Answer {
        val attempt = ready.facts.attempt
        val receipt = core.commit(ready, transitionId = null)
        audit.append(
            attempt,
            AuditEntry(
                outcome = AuditOutcome.ALLOWED,
                reason = attempt.command.commandKind,
                beforeRevision = ready.facts.installation.authorizationRevision,
                afterRevision = receipt.resultRevision,
                subjectPrincipalId = ready.change.subjectPrincipalId,
            ),
        )
        return Answer(BusinessReceipts.answer(receipt, replayed = false, attempt.proof.correlationId), audit = null)
    }

    private fun failed(
        attempt: CommandAttempt,
        failure: OpResult.Fail,
        cause: RuntimeException,
    ): Answer {
        // The database's own message may quote the row, so only its type is logged.
        log.warn(
            "Business command not applied: command={} correlationId={} reason={} failure={}",
            attempt.command.commandKind,
            attempt.proof.correlationId,
            failure.reason,
            cause.javaClass.simpleName,
        )
        return refused(attempt, failure, revision = null)
    }

    private fun refused(
        attempt: CommandAttempt,
        failure: OpResult.Fail,
        revision: Long?,
    ) = Answer(
        BusinessAdminOutcome.Rejected(failure.error, failure.reason, attempt.proof.correlationId),
        BusinessAuditTrail.refusal(failure, revision),
    )

    private companion object {
        const val METADATA_UNAVAILABLE = "metadata_unavailable"
        val log = LoggerFactory.getLogger(BusinessAdminExecutor::class.java)
    }
}
