package co.datapipelines.application.registry

import co.datapipelines.application.authority.AuthorityTransitionAdapters
import co.datapipelines.application.authority.AuthorityTransitionRuntime
import co.datapipelines.application.authority.AuthorityTransitions
import co.datapipelines.authorization.TransitionAction
import co.datapipelines.authorization.TransitionCommand
import co.datapipelines.authorization.TransitionError
import co.datapipelines.authorization.TransitionOutcome
import co.datapipelines.authorization.TransitionPins
import java.util.UUID

/**
 * A registry command that ends one authority (#1293 round 2, R2-D2): one `TransitionService.begin` with
 * `AUTHORITY_INVALIDATION` and one closure. The stored change, its receipt and its audit row are written by the registry
 * target resolver under the fence locks, in the transaction that closes the fence, so they commit together or not at all.
 */
internal class RegistryReductions(
    private val engine: RegistryCommandEngine,
    private val authority: AuthorityTransitionRuntime,
) {
    fun <T> reduce(
        ledger: RegistryLedger,
        command: RegistryCommand<T>,
        closure: RegistryClosure,
    ): RegistryCommandOutcome<T> {
        val service = (authority.transitions as AuthorityTransitions.Active).service
        val identity = command.idempotencyKey?.let { ledger.identityKey(command.kind, command.targetId, it) }
        val retryId = identity ?: RegistryDigests.sha256Hex("${command.kind}|${UUID.randomUUID()}")
        val targetRef = "${AuthorityTransitionAdapters.REGISTRY_TARGET_PREFIX}${command.kind}:$retryId"
        val work = ReductionWork(ledger, command, closure, retryId, targetRef)
        val pending = PendingRegistryCommand(closure.authority, closure.scope, targetRef, work)
        val began =
            engine.guarded(ledger, command) {
                authority.join.during(
                    pending,
                ) { service.begin(transitionCommand(command, closure, retryId, targetRef), contextOf(ledger, command)) }
            }
        return when (began) {
            is Guarded.Failed -> engine.refusedLate(ledger, command, began.rejection, work.anchor)
            is Guarded.Ok -> answer(ledger, command, work, pending, began.value)
        }
    }

    private fun <T> answer(
        ledger: RegistryLedger,
        command: RegistryCommand<T>,
        work: ReductionWork<T>,
        pending: PendingRegistryCommand,
        outcome: TransitionOutcome,
    ): RegistryCommandOutcome<T> {
        val refusal = work.refusal
        val unchanged = work.unchanged
        val written = work.written
        return when {
            refusal != null -> engine.refusedLate(ledger, command, refusal, work.anchor)

            unchanged != null -> RegistryCommandOutcome.Applied(unchanged.value)

            work.repeated -> engine.direct(ledger, command, emptySet())

            pending.committed && written != null -> committed(command, written, outcome)

            outcome is TransitionOutcome.Rejected -> engine.refusedLate(ledger, command, rejectionOf(ledger, outcome), work.anchor)

            // begin answered a transition it already holds for this retry id: the receipt answers the repeat.
            else -> engine.direct(ledger, command, emptySet())
        }
    }

    private fun <T> committed(
        command: RegistryCommand<T>,
        written: RegistryWrite<T>,
        outcome: TransitionOutcome,
    ): RegistryCommandOutcome<T> =
        when (outcome) {
            is TransitionOutcome.Pending -> {
                RegistryCommandOutcome.Pending(
                    transitionId = outcome.transitionId,
                    expectedRevision = outcome.expectedRevision,
                    retryAfterSeconds = outcome.retryAfterSeconds,
                    statusUrl = outcome.statusUrl,
                    proof = outcome.proof?.secret(),
                )
            }

            else -> {
                RegistryCommandOutcome.Applied(written.value, command.successStatus)
            }
        }

    private fun transitionCommand(
        command: RegistryCommand<*>,
        closure: RegistryClosure,
        retryId: String,
        targetRef: String,
    ): TransitionCommand {
        val rowId = command.targetId ?: retryId
        return TransitionCommand(
            action = TransitionAction.AUTHORITY_INVALIDATION,
            retryId = retryId,
            closure = closure.authority,
            expectedRevision = command.expectedRevision,
            targetRef = targetRef,
            pins = TransitionPins(sourceId = rowId, sourceRevision = command.expectedRevision, targetId = rowId),
        )
    }

    private fun contextOf(
        ledger: RegistryLedger,
        command: RegistryCommand<*>,
    ) = ledger.context(command.expectedRevision)

    private fun rejectionOf(
        ledger: RegistryLedger,
        rejected: TransitionOutcome.Rejected,
    ): RegistryCommandOutcome.Rejected =
        when (rejected.error) {
            TransitionError.INVALID_INPUT -> ledger.errors.invalid(rejected.reason, rejected.reason)
            TransitionError.INVALID_TOKEN, TransitionError.NOT_ALLOWED -> ledger.errors.forbidden(rejected.reason)
            TransitionError.NOT_FOUND -> ledger.errors.notFound(rejected.reason)
            TransitionError.CONFLICT, TransitionError.CONTEXT_CHANGED -> ledger.errors.conflict(rejected.reason)
            TransitionError.UNAVAILABLE -> ledger.errors.unavailable(rejected.reason)
        }

    /** The locked work, run by the registry target resolver inside `begin`'s transaction. */
    private class ReductionWork<T>(
        private val ledger: RegistryLedger,
        private val command: RegistryCommand<T>,
        private val closure: RegistryClosure,
        private val retryId: String,
        private val targetRef: String,
    ) : LockedRegistryWork {
        var anchor: Long? = null
        var refusal: RegistryCommandOutcome.Rejected? = null
        var unchanged: RegistryPlan.Unchanged<T>? = null
        var repeated = false
        var written: RegistryWrite<T>? = null
        private var afterRevision: Long? = null

        override fun writeUnderLocks(): Boolean {
            val locked = ledger.lockAnchor() ?: return refuse(ledger.errors.unavailable(ledger.unavailableReason))
            anchor = locked
            ledger.verifyCaller()?.let { return refuse(it) }
            if (ledger.findReceipt(retryId) != null) {
                repeated = true
                return false
            }
            return when (val plan = command.plan(true)) {
                is RegistryPlan.Refuse -> {
                    refuse(plan.rejection)
                }

                is RegistryPlan.Unchanged -> {
                    unchanged = plan
                    false
                }

                is RegistryPlan.Write -> {
                    writeLocked(plan)
                }
            }
        }

        private fun writeLocked(plan: RegistryPlan.Write<T>): Boolean {
            if (plan.closure != closure ||
                plan.reopen.isNotEmpty()
            ) {
                return refuse(ledger.errors.conflict(RegistryCommandEngine.LOCK_SET_DRIFT))
            }
            written = plan.apply()
            afterRevision = ledger.advanceRevision()
            return true
        }

        private fun refuse(rejection: RegistryCommandOutcome.Rejected): Boolean {
            refusal = rejection
            return false
        }

        override fun record() {
            val write = requireNotNull(written) { "A registry closure recorded before its write" }
            val transition = requireNotNull(ledger.recordedTransition(targetRef)) { "The closing transition is not recorded" }
            ledger.insertReceipt(
                retryId,
                command.kind,
                command.requestDigest,
                StoredReceipt.PENDING,
                transition.id,
                write.pin,
                command.correlationId,
            )
            val outcome = if (transition.waitsForWrites) RegistryAuditOutcome.PENDING else RegistryAuditOutcome.ALLOWED
            ledger.audit(command.kind, write.pin.id, outcome, command.kind, anchor, afterRevision)
        }
    }
}
