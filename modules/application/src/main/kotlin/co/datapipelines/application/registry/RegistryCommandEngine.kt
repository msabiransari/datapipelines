package co.datapipelines.application.registry

import co.datapipelines.application.admission.FenceReactivationOutcome
import co.datapipelines.application.authority.AuthorityFenceGate
import co.datapipelines.application.authority.AuthorityTransitionRuntime
import co.datapipelines.authorization.FenceTarget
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
    data object Fresh : RegistryStep<Nothing>

    class Done<out T>(
        val outcome: RegistryCommandOutcome<T>,
        val late: LateAudit?,
        val commit: Boolean,
    ) : RegistryStep<T>

    /** The locked rows now end an authority the unlocked read did not see: the command goes through the transition service. */
    data class Reroute(
        val closure: RegistryClosure,
    ) : RegistryStep<Nothing>

    /** The receipt was checked under the anchor. The transition command lock is taken after releasing it. */
    data class RepeatPending(
        val receipt: StoredReceipt,
        val identity: String,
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
            direct(ledger, command, reopenHintFor(ledger, routed?.reopen.orEmpty()))
        }
    }

    /**
     * A restore refused by the unlocked live check locks only the anchor. If authority ends after that check,
     * the locked check returns the ordinary refusal while holding the hinted fences and no registry row lock.
     * That refusal discloses no receipt, makes no registry write, and releases the fences on rollback (F4).
     */
    private fun reopenHintFor(
        ledger: RegistryLedger,
        reopen: Set<FenceTarget>,
    ): Set<FenceTarget> =
        if (reopen.isEmpty() || transactions.execute { ledger.callerRefusal(underAnchor = false) == null } != true) emptySet() else reopen

    /** One metadata transaction; [reopenHint] is locked first, before the anchor, so a restore keeps the lock order. */
    fun <T> direct(
        ledger: RegistryLedger,
        command: RegistryCommand<T>,
        reopenHint: Set<FenceTarget>,
    ): RegistryCommandOutcome<T> = requireNotNull(executeStep(ledger, command) { decide(ledger, command, reopenHint) })

    private fun <T> executeStep(
        ledger: RegistryLedger,
        command: RegistryCommand<T>,
        decide: () -> RegistryStep<T>,
    ): RegistryCommandOutcome<T>? {
        val stepped =
            guarded(ledger, command) {
                transactions.execute { status ->
                    decide().also { step ->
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
                    RegistryStep.Fresh -> null
                    is RegistryStep.Reroute -> reductions.reduce(ledger, command, step.closure)
                    is RegistryStep.RepeatPending -> repeatPending(ledger, command, step)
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
        checked.receipt?.let { return replay(ledger, command, checked, it) }
        return when (val plan = command.plan(true)) {
            is RegistryPlan.Refuse -> refuse(plan.rejection, anchor)
            is RegistryPlan.Unchanged -> RegistryStep.Done(RegistryCommandOutcome.Applied(plan.value), late = null, commit = true)
            is RegistryPlan.Write -> write(ledger, command, plan, Locked(anchor, checked.identity, reopenHint))
        }
    }

    /** Check live authority and return a stored answer before performing work needed only for fresh commands. */
    fun <T> storedAnswer(
        ledger: RegistryLedger,
        command: RegistryCommand<T>,
    ): RegistryCommandOutcome<T>? {
        check(!TransactionSynchronizationManager.isActualTransactionActive()) { "Registry receipt prechecks run outside a transaction" }
        return executeStep(ledger, command) { checkStoredAnswer(ledger, command) { RegistryStep.Fresh } }
    }

    /** When begin answered before the joined write, recheck authority and the receipt without entering the plan. */
    fun <T> afterBegin(
        ledger: RegistryLedger,
        command: RegistryCommand<T>,
        missing: RegistryCommandOutcome.Rejected,
    ): RegistryCommandOutcome<T> =
        requireNotNull(
            executeStep(ledger, command) {
                checkStoredAnswer(ledger, command) { anchor -> refuse(missing, anchor) }
            },
        )

    private fun checkStoredAnswer(
        ledger: RegistryLedger,
        command: RegistryCommand<*>,
        onFresh: (Long) -> RegistryStep<Nothing>,
    ): RegistryStep<Nothing> =
        when (val check = RegistryReceiptCheck.underLock(ledger, command)) {
            is RegistryReceiptCheck.Refused -> refuse(check.rejection, check.anchor)
            is RegistryReceiptCheck.Authorized -> check.receipt?.let { replay(ledger, command, check, it) } ?: onFresh(check.anchor)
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
        val (auditTarget, auditApproval) = command.auditIdsOf(written.pin)
        ledger.audit(command.kind, auditTarget, RegistryAuditOutcome.ALLOWED, command.kind, locked.anchor, after, auditApproval)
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

    private fun replay(
        ledger: RegistryLedger,
        command: RegistryCommand<*>,
        check: RegistryReceiptCheck.Authorized,
        receipt: StoredReceipt,
    ): RegistryStep<Nothing> =
        when {
            receipt.state != StoredReceipt.PENDING -> RegistryReceiptAnswers.repeated(ledger, command, receipt, check.anchor)
            !authority.isActive -> refuse(ledger.errors.unavailable(AuthorityFenceGate.RUNTIME_UNAVAILABLE), check.anchor)
            else -> RegistryStep.RepeatPending(receipt, requireNotNull(check.identity))
        }

    private fun <T> repeatPending(
        ledger: RegistryLedger,
        command: RegistryCommand<T>,
        pending: RegistryStep.RepeatPending,
    ): RegistryCommandOutcome<T> {
        val began = guarded(ledger, command) { reductions.repeatBegin(ledger, command, pending) }
        return when (began) {
            is Guarded.Failed -> refusedLate(ledger, command, began.rejection, null)
            is Guarded.Ok -> requireNotNull(executeStep(ledger, command) { settleRepeat(ledger, command, pending, began.value) })
        }
    }

    private fun settleRepeat(
        ledger: RegistryLedger,
        command: RegistryCommand<*>,
        pending: RegistryStep.RepeatPending,
        transition: TransitionOutcome,
    ): RegistryStep.Done<Nothing> =
        when (val check = RegistryReceiptCheck.underLock(ledger, command)) {
            is RegistryReceiptCheck.Refused -> {
                refuse(check.rejection, check.anchor)
            }

            is RegistryReceiptCheck.Authorized -> {
                val receipt = check.receipt?.takeIf { it.id == pending.receipt.id }
                if (receipt == null) {
                    refuse(ledger.errors.conflict(TRANSITION_FAILED), check.anchor)
                } else {
                    RegistryReceiptAnswers.settleRepeat(ledger, command, check.anchor, pending.identity, receipt, transition)
                }
            }
        }

    /** The closure committed. Settle its receipt and record its terminal failure in one later transaction. */
    fun <T> failedClosure(
        ledger: RegistryLedger,
        command: RegistryCommand<T>,
        retryId: String,
    ): RegistryCommandOutcome<T> {
        val settled =
            guarded(ledger, command) {
                transactions.execute {
                    val anchor = ledger.lockAnchor()
                    val receipt = requireNotNull(ledger.findReceipt(retryId)) { "No receipt for committed registry closure" }
                    if (ledger.settleReceipt(receipt.id, StoredReceipt.REJECTED, StoredReceipt.REJECTED_PREFIX + TRANSITION_FAILED) > 0) {
                        ledger.audit(
                            command.kind,
                            command.targetUuid,
                            RegistryAuditOutcome.CONFLICT,
                            TRANSITION_FAILED,
                            anchor,
                            null,
                            command.auditApprovalId,
                        )
                    }
                    RegistryReceiptAnswers.failed(ledger, receipt)
                }
            }
        return when (settled) {
            is Guarded.Failed -> refusedLate(ledger, command, settled.rejection, null)
            is Guarded.Ok -> settled.value
        }
    }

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
                ledger.audit(
                    command.kind,
                    command.targetUuid,
                    late.outcome,
                    late.reason,
                    late.beforeRevision,
                    afterRevision = null,
                    approvalId = command.auditApprovalId,
                )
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
