package co.datapipelines.application.registry

import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.business.BusinessIdentityRepository
import co.datapipelines.auth.business.BusinessInstallationRepository
import co.datapipelines.auth.business.BusinessReductionPin
import co.datapipelines.authorization.AuthorityScopeResolution
import co.datapipelines.authorization.ClosureScope
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.EligibilityEvidence
import co.datapipelines.authorization.EligibilityVerdict
import co.datapipelines.authorization.ReductionScopeResolution
import co.datapipelines.authorization.TargetApplyOutcome
import co.datapipelines.authorization.TransitionEligibility
import co.datapipelines.authorization.TransitionTargetApplier
import co.datapipelines.authorization.TransitionTargetResolver
import co.datapipelines.authorization.TransitionView
import co.datapipelines.authorization.VerifiedTransitionContext
import java.time.Instant
import java.util.UUID

/** The receipts of one side, as the transition's final transaction reads and settles them. */
internal interface RegistryReceiptBook {
    /** Holds the side's anchor in share mode; false when the side is not serving. */
    fun lockAnchorForShare(): Boolean

    fun now(): Instant

    fun findByTransition(
        transitionId: UUID,
        forUpdate: Boolean,
    ): StoredReceipt?

    fun settle(
        receiptId: UUID,
        state: String,
    )

    /** Whether the row still has the exact state and revision the command wrote. */
    fun matches(pin: BusinessReductionPin): Boolean
}

internal class SystemReceiptBook(
    private val repository: AuthProviderRepository,
) : RegistryReceiptBook {
    override fun lockAnchorForShare(): Boolean = repository.lockRegistryStateForShare() != null

    override fun now(): Instant = repository.currentDbTime()

    override fun findByTransition(
        transitionId: UUID,
        forUpdate: Boolean,
    ): StoredReceipt? =
        repository.findCommandByTransition(transitionId, forUpdate)?.let {
            StoredReceipt(it.id, it.commandKind, it.requestDigest, it.state, it.transitionId, it.resultRef)
        }

    override fun settle(
        receiptId: UUID,
        state: String,
    ) {
        repository.settleCommand(receiptId, state, resultRef = null)
    }

    override fun matches(pin: BusinessReductionPin): Boolean = repository.matchesProviderPin(pin)
}

internal class BusinessReceiptBook(
    private val installation: BusinessInstallationRepository,
    private val identity: BusinessIdentityRepository,
) : RegistryReceiptBook {
    override fun lockAnchorForShare(): Boolean = installation.lockInstallationForShare()?.serviceState == ENABLED

    override fun now(): Instant = installation.currentDbTime()

    override fun findByTransition(
        transitionId: UUID,
        forUpdate: Boolean,
    ): StoredReceipt? {
        val row =
            if (forUpdate) {
                installation.findCommandReceiptByTransitionForUpdate(transitionId)
            } else {
                installation.findCommandReceiptByTransition(transitionId)
            }
        return row?.let { StoredReceipt(it.id, it.commandKind, it.requestDigest, it.state, it.transitionId, it.resultRef) }
    }

    override fun settle(
        receiptId: UUID,
        state: String,
    ) {
        installation.settleCommandReceipt(receiptId, state, resultRef = null, resultRevision = null)
    }

    override fun matches(pin: BusinessReductionPin): Boolean = !pin.target.isSystem && identity.matchesReductionPin(pin)

    private companion object {
        const val ENABLED = "ENABLED"
    }
}

/**
 * Verifies the target of a registry closure (#1293 round 2, R2-D2). Only a registry command that asked for exactly this
 * authority is verified; its scope is the one the command resolved. Under the fence locks the command's own locked work
 * runs here, so the stored change commits with the closed fence or not at all.
 */
internal class RegistryTransitionTargetResolver(
    private val join: RegistryCommandJoin,
) : TransitionTargetResolver {
    override fun resolveAuthority(
        authority: ClosureScope.Authority,
        context: VerifiedTransitionContext,
        underFenceLocks: Boolean,
    ): AuthorityScopeResolution {
        val pending = join.pendingFor(authority) ?: return AuthorityScopeResolution.Unverified(COMMAND_REQUIRED)
        return if (underFenceLocks && !join.writeLocked(pending)) {
            AuthorityScopeResolution.Unverified(COMMAND_REFUSED)
        } else {
            AuthorityScopeResolution.Resolved(pending.scope)
        }
    }

    override fun resolveReduction(
        reduction: ClosureScope.Reduction,
        context: VerifiedTransitionContext,
        underFenceLocks: Boolean,
    ): ReductionScopeResolution = ReductionScopeResolution.Unverified(COMMAND_REQUIRED)

    /** Whether a registry command is waiting for this closure on the calling thread. */
    fun owns(authority: ClosureScope.Authority): Boolean = join.pendingFor(authority) != null

    /** Whether any registry command is in progress on the calling thread. */
    fun isBusy(): Boolean = join.isBusy()

    companion object {
        const val COMMAND_REQUIRED = "registry_command_required"
        const val COMMAND_REFUSED = "registry_command_refused"
    }
}

/**
 * Says whether the row a registry command wrote still carries exactly the state and revision its receipt pins (R2-D5). A
 * later write to that row is drift: the transition does not complete and the fence stays closed. It writes nothing.
 */
internal class RegistryTransitionEligibility(
    private val books: Map<String, RegistryReceiptBook>,
) : TransitionEligibility {
    override fun gather(
        transition: TransitionView,
        deadline: Instant,
    ): EligibilityEvidence {
        val book = books[transition.namespace] ?: return EligibilityEvidence.Unavailable(LEDGER_MISSING)
        return EligibilityEvidence.Observed(book.now(), eligible = carries(book, transition), reason = REGISTRY_CHANGED)
    }

    override fun recheck(
        transition: TransitionView,
        evidence: EligibilityEvidence,
        lockedEpochs: Map<Digest32, Long>,
        now: Instant,
    ): EligibilityVerdict {
        val book = books[transition.namespace] ?: return EligibilityVerdict.Unavailable(LEDGER_MISSING)
        return when {
            !book.lockAnchorForShare() -> EligibilityVerdict.Unavailable(LEDGER_UNAVAILABLE)
            evidence !is EligibilityEvidence.Observed -> EligibilityVerdict.Unavailable("evidence_not_ready")
            !carries(book, transition) -> EligibilityVerdict.Changed(REGISTRY_CHANGED)
            else -> EligibilityVerdict.Eligible
        }
    }

    private fun carries(
        book: RegistryReceiptBook,
        transition: TransitionView,
    ): Boolean {
        val pin = BusinessReductionPin.parse(book.findByTransition(transition.transitionId, forUpdate = false)?.resultRef)
        return pin != null && book.matches(pin)
    }

    companion object {
        const val REGISTRY_CHANGED = "registry_row_changed"
        const val LEDGER_MISSING = "registry_ledger_missing"
        const val LEDGER_UNAVAILABLE = "registry_ledger_unavailable"
    }
}

/** Settles the receipt of a completed registry closure in the transition's final transaction; it changes nothing else. */
internal class RegistryTransitionApplier(
    private val books: Map<String, RegistryReceiptBook>,
) : TransitionTargetApplier {
    override fun apply(
        transition: TransitionView,
        lockedEpochs: Map<Digest32, Long>,
    ): TargetApplyOutcome {
        val book = books[transition.namespace] ?: return TargetApplyOutcome.Unavailable(RegistryTransitionEligibility.LEDGER_MISSING)
        book.findByTransition(transition.transitionId, forUpdate = true)?.let { book.settle(it.id, StoredReceipt.APPLIED) }
        return TargetApplyOutcome.Applied()
    }
}
