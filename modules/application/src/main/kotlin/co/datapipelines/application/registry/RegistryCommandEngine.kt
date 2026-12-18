package co.datapipelines.application.registry

import co.datapipelines.application.admission.FenceReactivationOutcome
import co.datapipelines.application.authority.AuthorityFenceGate
import co.datapipelines.application.authority.AuthorityTransitionRuntime
import co.datapipelines.application.authority.AuthorityTransitions
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.TransitionLifecycle
import co.datapipelines.authorization.TransitionOutcome
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionException
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

/** An audit row written after the command's own transaction ended (a refusal or a repeat). */
internal data class LateAudit(
    val outcome: RegistryAuditOutcome,
    val reason: String,
    val beforeRevision: Long?,
)

/** A transaction's answer, or the side's answer to the database failure that ended it. */
internal sealed interface Guarded<out R> {
    data class Ok<R>(
        val value: R,
    ) : Guarded<R>

    data class Failed(
        val rejection: RegistryCommandOutcome.Rejected,
    ) : Guarded<Nothing>
}

/** What one locked attempt decided. */
internal sealed interface RegistryStep<out T> {
    class Done<out T>(
        val outcome: RegistryCommandOutcome<T>,
        val late: LateAudit?,
        val commit: Boolean,
    ) : RegistryStep<T>

    /** The locked rows now end an authority the unlocked read did not see: the command goes through the transition service. */
    data class Reroute(
        val closure: RegistryClosure,
    ) : RegistryStep<Nothing>
}

/**
 * Runs every registry command of both sides (#1293 round 2, R2-D2, R2-D3, R2-D9). The lock order is always: the transition
 * command lock and the fences (when the command ends or restores an authority), the registry singleton or the installation
 * row, the caller's rows, then the registry rows by id.
 *
 * A command that ends an authority goes through `TransitionService.begin` of the one façade, and its stored change is
 * written by the registry's target resolver under the fence locks. Every other command is one metadata transaction. A
 * refusal and a repeat leave exactly one audit row, written after their transaction ended.
 */
internal class RegistryCommandEngine(
    transactionManager: PlatformTransactionManager,
    private val authority: AuthorityTransitionRuntime,
) {
    private val transactions = TransactionTemplate(transactionManager)
    private val reductions = RegistryReductions(this, authority)

    fun <T> run(
        ledger: RegistryLedger,
        command: RegistryCommand<T>,
    ): RegistryCommandOutcome<T> {
        check(!TransactionSynchronizationManager.isActualTransactionActive()) { "A registry command runs outside a transaction" }
        val routed =
            when (val route = guarded(ledger, command) { transactions.execute { command.plan(false) } }) {
                is Guarded.Failed -> return refusedLate(ledger, command, route.rejection, null)
                is Guarded.Ok -> route.value as? RegistryPlan.Write<T>
            }
        val closure = routed?.closure
        return if (closure != null && authority.isActive) {
            reductions.reduce(ledger, command, closure)
        } else {
            direct(ledger, command, routed?.reopen.orEmpty())
        }
    }

    /** One metadata transaction; [reopenHint] is locked first, before the anchor, so a restore keeps the lock order. */
    fun <T> direct(
        ledger: RegistryLedger,
        command: RegistryCommand<T>,
        reopenHint: Set<FenceTarget>,
    ): RegistryCommandOutcome<T> {
        val stepped =
            guarded(ledger, command) {
                transactions.execute { status ->
                    decide(ledger, command, reopenHint).also { step ->
                        if (step !is RegistryStep.Done || !step.commit) status.setRollbackOnly()
                    }
                }
            }
        return when (stepped) {
            is Guarded.Failed -> {
                refusedLate(ledger, command, stepped.rejection, null)
            }

            is Guarded.Ok -> {
                when (val step = stepped.value) {
                    is RegistryStep.Reroute -> reductions.reduce(ledger, command, step.closure)
                    is RegistryStep.Done -> finish(ledger, command, step)
                }
            }
        }
    }

    private fun <T> decide(
        ledger: RegistryLedger,
        command: RegistryCommand<T>,
        reopenHint: Set<FenceTarget>,
    ): RegistryStep<T> {
        if (reopenHint.isNotEmpty()) authority.fences.lock(reopenHint)
        val checked = RegistryReceiptCheck.underLock(ledger, command)
        if (checked is RegistryReceiptCheck.Refused) return refuse(checked.rejection, checked.anchor)
        check(checked is RegistryReceiptCheck.Authorized)
        val anchor = checked.anchor
        checked.receipt?.let { return replay(ledger, command, it, anchor) }
        return when (val plan = command.plan(true)) {
            is RegistryPlan.Refuse -> refuse(plan.rejection, anchor)
            is RegistryPlan.Unchanged -> RegistryStep.Done(RegistryCommandOutcome.Applied(plan.value), late = null, commit = true)
            is RegistryPlan.Write -> write(ledger, command, plan, Locked(anchor, checked.identity, reopenHint))
        }
    }

    /** When begin answered before the joined write, recheck authority and the receipt without entering the plan. */
    fun <T> afterBegin(
        ledger: RegistryLedger,
        command: RegistryCommand<T>,
        missing: RegistryCommandOutcome.Rejected,
    ): RegistryCommandOutcome<T> {
        val stepped =
            guarded(ledger, command) {
                transactions.execute { status ->
                    val step =
                        when (val check = RegistryReceiptCheck.underLock(ledger, command)) {
                            is RegistryReceiptCheck.Refused -> refuse(check.rejection, check.anchor)
                            is RegistryReceiptCheck.Authorized -> {
                                check.receipt?.let { replay(ledger, command, it, check.anchor) } ?: refuse(missing, check.anchor)
                            }
                        }
                    if (!step.commit) status.setRollbackOnly()
                    step
                }
            }
        return when (stepped) {
            is Guarded.Failed -> refusedLate(ledger, command, stepped.rejection, null)
            is Guarded.Ok -> finish(ledger, command, stepped.value)
        }
    }

    private data class Locked(
        val anchor: Long,
        val identity: String?,
        val reopenHint: Set<FenceTarget>,
    )

    private fun <T> write(
        ledger: RegistryLedger,
        command: RegistryCommand<T>,
        plan: RegistryPlan.Write<T>,
        locked: Locked,
    ): RegistryStep<T> {
        val closure = plan.closure
        if (closure != null) {
            return if (authority.isActive) {
                RegistryStep.Reroute(closure)
            } else {
                refuse(ledger.errors.unavailable(AuthorityFenceGate.RUNTIME_UNAVAILABLE), locked.anchor)
            }
        }
        reopenRefusal(ledger, plan.reopen, locked.reopenHint)?.let { return refuse(it, locked.anchor) }
        val written = plan.apply()
        val after = ledger.advanceRevision()
        locked.identity?.let {
            ledger.insertReceipt(
                it,
                command.kind,
                command.requestDigest,
                StoredReceipt.APPLIED,
                transitionId = null,
                pin = written.pin,
                correlationId = command.correlationId,
            )
        }
        ledger.audit(command.kind, written.pin.id, RegistryAuditOutcome.ALLOWED, command.kind, locked.anchor, after)
        return RegistryStep.Done(RegistryCommandOutcome.Applied(written.value, command.successStatus), late = null, commit = true)
    }

    /** A restore reopens exactly the fences it locked first, and only once each closing transition settled (R2-D6). */
    private fun reopenRefusal(
        ledger: RegistryLedger,
        reopen: Set<FenceTarget>,
        hint: Set<FenceTarget>,
    ): RegistryCommandOutcome.Rejected? {
        if (reopen.isEmpty()) return null
        if (reopen != hint) return ledger.errors.conflict(LOCK_SET_DRIFT)
        return when (val outcome = authority.fences.reopen(reopen)) {
            is FenceReactivationOutcome.Reactivated -> null
            is FenceReactivationOutcome.PendingSettlement -> ledger.errors.conflict(SETTLEMENT_PENDING)
            is FenceReactivationOutcome.Unavailable -> ledger.errors.unavailable(outcome.reason)
        }
    }

    /** A repeat is answered from its receipt alone (R2-D9); a pending one also reads its transition's state. */
    private fun <T> replay(
        ledger: RegistryLedger,
        command: RegistryCommand<T>,
        receipt: StoredReceipt,
        anchor: Long,
    ): RegistryStep.Done<T> {
        val repeated = LateAudit(RegistryAuditOutcome.REPEATED, command.kind, anchor)
        val answer =
            when (receipt.state) {
                StoredReceipt.APPLIED -> replayed(receipt, command.successStatus)
                StoredReceipt.PENDING -> return pendingReplay(ledger, command, receipt, repeated)
                else -> rejectedReplay(receipt, receipt.rejectionReason ?: TRANSITION_FAILED)
            }
        return RegistryStep.Done(answer, repeated, commit = false)
    }

    private fun <T> pendingReplay(
        ledger: RegistryLedger,
        command: RegistryCommand<T>,
        receipt: StoredReceipt,
        repeated: LateAudit,
    ): RegistryStep.Done<T> {
        val transitionId = receipt.transitionId
        val row = (authority.transitions as? AuthorityTransitions.Active)?.rows?.let { rows -> transitionId?.let { rows.findById(it) } }
        return when (row?.state) {
            TransitionLifecycle.FAILED, TransitionLifecycle.TERMINATED -> {
                ledger.settleReceipt(receipt.id, StoredReceipt.REJECTED, StoredReceipt.REJECTED_PREFIX + TRANSITION_FAILED)
                RegistryStep.Done(rejectedReplay(receipt, TRANSITION_FAILED), repeated, commit = true)
            }

            TransitionLifecycle.COMPLETED -> {
                RegistryStep.Done(replayed(receipt.copy(state = StoredReceipt.APPLIED), command.successStatus), repeated, commit = false)
            }

            else -> {
                val pending =
                    transitionId?.let {
                        RegistryCommandOutcome.Pending(
                            transitionId = it,
                            expectedRevision = row?.view?.expectedRevision ?: command.expectedRevision,
                            retryAfterSeconds = TransitionOutcome.RETRY_AFTER_SECONDS,
                            statusUrl = ledger.audience.statusUrl(it),
                            proof = null,
                        )
                    }
                val answer =
                    RegistryCommandOutcome.Replayed(
                        state = StoredReceipt.PENDING,
                        status = RegistryCommandOutcome.HTTP_ACCEPTED,
                        transitionId = transitionId,
                        result = receipt.result,
                        pending = pending,
                    )
                RegistryStep.Done(answer, repeated, commit = false)
            }
        }
    }

    private fun replayed(
        receipt: StoredReceipt,
        status: Int,
    ) = RegistryCommandOutcome.Replayed(receipt.state, status, receipt.transitionId, receipt.result)

    private fun rejectedReplay(
        receipt: StoredReceipt,
        reason: String,
    ) = RegistryCommandOutcome.Replayed(StoredReceipt.REJECTED, HTTP_CONFLICT, receipt.transitionId, receipt.result, reason)

    private fun refuse(
        rejection: RegistryCommandOutcome.Rejected,
        anchor: Long?,
    ): RegistryStep.Done<Nothing> =
        RegistryStep.Done(rejection, LateAudit(auditOutcomeOf(rejection), rejection.reason, anchor), commit = false)

    fun <T> finish(
        ledger: RegistryLedger,
        command: RegistryCommand<T>,
        step: RegistryStep.Done<T>,
    ): RegistryCommandOutcome<T> {
        val late = step.late ?: return step.outcome
        return if (appendLate(ledger, command, late)) step.outcome else ledger.errors.unavailable(AUDIT_UNAVAILABLE)
    }

    /** A refusal found outside the locked attempt: audited on its own. */
    fun <T> refusedLate(
        ledger: RegistryLedger,
        command: RegistryCommand<T>,
        rejection: RegistryCommandOutcome.Rejected,
        anchor: Long?,
    ): RegistryCommandOutcome<T> =
        finish(
            ledger,
            command,
            RegistryStep.Done(rejection, LateAudit(auditOutcomeOf(rejection), rejection.reason, anchor), commit = false),
        )

    private fun appendLate(
        ledger: RegistryLedger,
        command: RegistryCommand<*>,
        late: LateAudit,
    ): Boolean =
        try {
            transactions.executeWithoutResult {
                ledger.audit(command.kind, command.targetUuid, late.outcome, late.reason, late.beforeRevision, afterRevision = null)
            }
            true
        } catch (ex: DataAccessException) {
            log.warn("Registry audit row not stored: command={} failure={}", command.kind, ex.javaClass.simpleName)
            false
        } catch (ex: TransactionException) {
            log.warn("Registry audit row not stored: command={} failure={}", command.kind, ex.javaClass.simpleName)
            false
        }

    /** Maps a database failure to the side's answer; the database's own message may quote a row, so only its type is logged. */
    fun <R : Any> guarded(
        ledger: RegistryLedger,
        command: RegistryCommand<*>,
        block: () -> R?,
    ): Guarded<R> =
        try {
            Guarded.Ok(requireNotNull(block()) { "A registry transaction answered nothing" })
        } catch (ex: DataIntegrityViolationException) {
            logFailure(command, ex)
            Guarded.Failed(ledger.errors.conflict(CONSTRAINT_CONFLICT))
        } catch (ex: DataAccessException) {
            logFailure(command, ex)
            Guarded.Failed(ledger.errors.unavailable(METADATA_UNAVAILABLE))
        } catch (ex: TransactionException) {
            logFailure(command, ex)
            Guarded.Failed(ledger.errors.unavailable(METADATA_UNAVAILABLE))
        }

    private fun logFailure(
        command: RegistryCommand<*>,
        cause: RuntimeException,
    ) {
        log.warn(
            "Registry command not applied: command={} correlationId={} failure={}",
            command.kind,
            command.correlationId,
            cause.javaClass.simpleName,
        )
    }

    companion object {
        private val log = LoggerFactory.getLogger(RegistryCommandEngine::class.java)
        const val LOCK_SET_DRIFT = "lock_set_drift"
        const val SETTLEMENT_PENDING = "settlement_pending"
        const val DIGEST_MISMATCH = "idempotency_digest_mismatch"
        const val TRANSITION_FAILED = "transition_failed"
        const val AUDIT_UNAVAILABLE = "audit_unavailable"
        const val METADATA_UNAVAILABLE = "metadata_unavailable"
        const val CONSTRAINT_CONFLICT = "constraint_conflict"
        private const val HTTP_CONFLICT = 409
        private const val HTTP_SERVER_ERROR = 500

        fun auditOutcomeOf(rejection: RegistryCommandOutcome.Rejected): RegistryAuditOutcome =
            when {
                rejection.status >= HTTP_SERVER_ERROR -> RegistryAuditOutcome.IMPAIRED
                rejection.status == HTTP_CONFLICT -> RegistryAuditOutcome.CONFLICT
                else -> RegistryAuditOutcome.DENIED
            }
    }
}

/** The command's target as an audit row records it; null for a create. */
internal val RegistryCommand<*>.targetUuid: UUID?
    get() = targetId?.let { runCatching { UUID.fromString(it) }.getOrNull() }
