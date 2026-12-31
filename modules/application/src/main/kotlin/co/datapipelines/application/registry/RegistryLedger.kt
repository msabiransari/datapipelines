package co.datapipelines.application.registry

import co.datapipelines.auth.business.BusinessReductionPin
import co.datapipelines.auth.business.BusinessReductionTarget
import co.datapipelines.authorization.ClosureScope
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.ResolvedTargetScope
import co.datapipelines.authorization.TransitionAudience
import co.datapipelines.authorization.VerifiedTransitionContext
import java.util.UUID

/** A stored receipt, as either side keeps it. */
internal data class StoredReceipt(
    val id: UUID,
    val commandKind: String,
    val requestDigest: String,
    val state: String,
    val transitionId: UUID?,
    val resultRef: String?,
) {
    /** The `{id, state, revision}` the receipt pins; null for a rejected receipt. */
    val result: ReceiptResult?
        get() =
            resultRef
                ?.takeUnless { state == REJECTED }
                ?.let(BusinessReductionPin::parse)
                ?.let { ReceiptResult(it.id, it.state, it.revision) }

    /** The reason a rejected receipt stores. */
    val rejectionReason: String? get() = resultRef?.takeIf { state == REJECTED }?.removePrefix(REJECTED_PREFIX)

    companion object {
        const val APPLIED = "APPLIED"
        const val PENDING = "PENDING"
        const val REJECTED = "REJECTED"
        const val REJECTED_PREFIX = "rejected:"
    }
}

/** The answers either side gives, in its own error catalogue (System: `resource.*`; Business: the authorizer's codes). */
internal interface RegistryErrors {
    fun invalid(
        reason: String,
        message: String,
    ): RegistryCommandOutcome.Rejected

    fun forbidden(reason: String): RegistryCommandOutcome.Rejected

    fun notFound(reason: String): RegistryCommandOutcome.Rejected

    fun conflict(
        reason: String,
        message: String = reason,
    ): RegistryCommandOutcome.Rejected

    fun unavailable(reason: String): RegistryCommandOutcome.Rejected
}

/**
 * One side's command ledger for one caller (#1293 round 2): the anchor row every command locks first, the live caller check
 * that runs under it, the receipts, the revision and the audit. The engine is the same for both sides.
 */
internal interface RegistryLedger {
    val errors: RegistryErrors
    val audience: TransitionAudience

    /** The reason a command is refused when [lockAnchor] finds the side not serving. */
    val unavailableReason: String

    /** Locks the registry singleton (System) or the installation row (Business); null when the side is not serving. */
    fun lockAnchor(): Long?

    /**
     * The live caller, re-derived from stored rows; null when the caller may run the command. With [underAnchor] it is read
     * under the anchor lock. Without it the same check is read without any lock, asked before a restore locks its fences
     * ahead of the anchor: a caller it refuses takes no lock but the anchor's, and is refused under the anchor as before
     * (#1293 r5 F4).
     */
    fun callerRefusal(underAnchor: Boolean): RegistryCommandOutcome.Rejected?

    /** The 64-hex identity of this caller's command under [idempotencyKey]. */
    fun identityKey(
        kind: String,
        targetId: String?,
        idempotencyKey: String,
    ): String

    fun findReceipt(identityKey: String): StoredReceipt?

    fun insertReceipt(
        identityKey: String,
        kind: String,
        requestDigest: String,
        state: String,
        transitionId: UUID?,
        pin: BusinessReductionPin,
        correlationId: UUID,
    )

    fun settleReceipt(
        receiptId: UUID,
        state: String,
        resultRef: String?,
    ): Int

    /** Moves the registry or authorization revision on by one and returns the new value. */
    fun advanceRevision(): Long

    /** [approvalId] is the entry approval an approval event changed (#1338); [targetId] stays the row that owns it. */
    @Suppress("LongParameterList")
    fun audit(
        kind: String,
        targetId: UUID?,
        outcome: RegistryAuditOutcome,
        reason: String,
        beforeRevision: Long?,
        afterRevision: Long?,
        approvalId: UUID? = null,
    )

    /** The transition this command's closure recorded under [targetRef], and whether it waits for admitted writes. */
    fun recordedTransition(targetRef: String): RecordedTransition?

    /** The current context for begin, or the stored session binding of a repeat already authorized under the anchor. */
    fun context(
        expectedRevision: Long,
        originalSessionId: UUID? = null,
    ): VerifiedTransitionContext
}

/** A closing transition as its command's receipt and audit row record it. */
internal data class RecordedTransition(
    val id: UUID,
    val waitsForWrites: Boolean,
)

/** Audit outcomes; Business has no `CONFLICT`, so its ledger records a refusal as `DENIED`. */
internal enum class RegistryAuditOutcome {
    ALLOWED,
    PENDING,
    DENIED,
    CONFLICT,
    REPEATED,
    IMPAIRED,
}

/** The one authority a registry command ends, and where its target lives. */
internal data class RegistryClosure(
    val authority: ClosureScope.Authority,
    val scope: ResolvedTargetScope,
)

/** A row a command wrote, with the pin its receipt stores. */
internal data class RegistryWrite<T>(
    val value: T,
    val pin: BusinessReductionPin,
)

/** What a command decides from the rows it read (locked or not). */
internal sealed interface RegistryPlan<out T> {
    data class Refuse(
        val rejection: RegistryCommandOutcome.Rejected,
    ) : RegistryPlan<Nothing>

    /** Every field equals the stored row: answered with the current resource, nothing written (R2-D9). */
    data class Unchanged<T>(
        val value: T,
    ) : RegistryPlan<T>

    /**
     * A change: [closure] when it ends an authority, [reopen] when it restores one; [apply] writes the rows and returns the
     * resource and its pin. Called only under the locks.
     */
    class Write<T>(
        val closure: RegistryClosure?,
        val reopen: Set<FenceTarget> = emptySet(),
        val apply: () -> RegistryWrite<T>,
    ) : RegistryPlan<T>
}

/**
 * One registry command. [plan] reads the target rows (`FOR UPDATE` when `locked`) and decides; it never writes, and it is
 * asked twice: once without locks to route the command, once under them to decide it.
 */
internal class RegistryCommand<T>(
    val kind: String,
    val targetId: String?,
    val idempotencyKey: String?,
    val requestDigest: String,
    val expectedRevision: Long,
    val correlationId: UUID,
    val successStatus: Int = RegistryCommandOutcome.HTTP_OK,
    val verifyTarget: () -> RegistryCommandOutcome.Rejected? = { null },
    /** The entry approval a withdrawal names, recorded on its refusal's audit row (#1338). */
    val auditApprovalId: UUID? = null,
    val plan: (locked: Boolean) -> RegistryPlan<T>,
)

/**
 * The audit row's target and approval for a write that stored [pin]: an approval event is owned by the provider the
 * command targets and names the approval it changed (#1338); every other event names the row it wrote.
 */
internal fun RegistryCommand<*>.auditIdsOf(pin: BusinessReductionPin): Pair<UUID?, UUID?> =
    if (pin.target == BusinessReductionTarget.ENTRY_APPROVAL) targetUuid to pin.id else pin.id to null

/** The authorization and receipt check shared by direct commands, closures, and retries. */
internal sealed interface RegistryReceiptCheck {
    data class Refused(
        val rejection: RegistryCommandOutcome.Rejected,
        val anchor: Long?,
    ) : RegistryReceiptCheck

    data class Authorized(
        val anchor: Long,
        val identity: String?,
        val receipt: StoredReceipt?,
    ) : RegistryReceiptCheck

    companion object {
        fun underLock(
            ledger: RegistryLedger,
            command: RegistryCommand<*>,
        ): RegistryReceiptCheck {
            val anchor = ledger.lockAnchor() ?: return Refused(ledger.errors.unavailable(ledger.unavailableReason), null)
            val refusal = ledger.callerRefusal(underAnchor = true) ?: command.verifyTarget()
            if (refusal != null) return Refused(refusal, anchor)
            val identity = command.idempotencyKey?.let { ledger.identityKey(command.kind, command.targetId, it) }
            val receipt = identity?.let(ledger::findReceipt)
            return if (receipt != null && receipt.requestDigest != command.requestDigest) {
                Refused(ledger.errors.conflict(RegistryCommandEngine.DIGEST_MISMATCH), anchor)
            } else {
                Authorized(anchor, identity, receipt)
            }
        }
    }
}
