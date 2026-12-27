package co.datapipelines.application.transition

import co.datapipelines.auth.oauth.NewOauthReceipt
import co.datapipelines.auth.oauth.OauthClosableRow
import co.datapipelines.auth.oauth.OauthReceiptRow
import co.datapipelines.auth.oauth.OauthRevocationRepository
import co.datapipelines.auth.oauth.OauthTargetKind
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.EligibilityEvidence
import co.datapipelines.authorization.EligibilityVerdict
import co.datapipelines.authorization.TargetApplyOutcome
import co.datapipelines.authorization.TransitionEligibility
import co.datapipelines.authorization.TransitionTargetApplier
import co.datapipelines.authorization.TransitionView
import java.time.Clock
import java.time.Instant
import java.util.UUID

/** The JDBC [OauthClosureLedger] of one side, over the receipts and the rows they close. */
internal class JdbcOauthClosureLedger(
    private val repository: OauthRevocationRepository,
) : OauthClosureLedger {
    override fun verify(
        command: OauthClosureCommand,
        fresh: List<OauthClosureTarget>,
    ): OauthLedgerVerdict {
        val stored = repository.findByCommandKey(command.commandKey.bytes())
        val contradiction = stored?.let { contradiction(it, command, fresh) }
        val refusal = contradiction ?: fresh.firstNotNullOfOrNull { targetRefusal(command, it) }
        return refusal?.let { OauthLedgerVerdict.Refused(it) } ?: OauthLedgerVerdict.Allowed
    }

    override fun open(
        command: OauthClosureCommand,
        fresh: List<OauthClosureTarget>,
    ): OauthLedgerVerdict {
        val stored =
            repository.openOrLock(
                NewOauthReceipt(
                    id = command.receiptId,
                    trigger = command.trigger,
                    commandKey = command.commandKey.bytes(),
                    commandDigest = command.originDigest.bytes(),
                    origin = command.origin,
                    correlationId = command.correlationId,
                ),
            )
        contradiction(stored, command, fresh)?.let { return OauthLedgerVerdict.Refused(it) }
        fresh.forEach { tombstone(command, it) }
        return OauthLedgerVerdict.Allowed
    }

    override fun attach(
        command: OauthClosureCommand,
        target: OauthClosureTarget,
        transitionId: UUID,
    ) = repository.attachTarget(command.receiptId, target.kind, target.id, target.revision, transitionId)

    override fun seal(command: OauthClosureCommand) {
        repository.seal(command.receiptId)
    }

    override fun reconcile(command: OauthClosureCommand): Boolean = repository.reconcile(command.receiptId)

    /** One key means one command: another digest conflicts, and a sealed receipt accepts no further target. */
    private fun contradiction(
        stored: OauthReceiptRow,
        command: OauthClosureCommand,
        fresh: List<OauthClosureTarget>,
    ): String? =
        when {
            stored.trigger != command.trigger -> REASON_RECEIPT_CONFLICT
            !TransitionDigests.same(Digest32.of(stored.commandDigest), command.originDigest) -> REASON_RECEIPT_CONFLICT
            (stored.sealed || stored.state != OauthRevocationRepository.STATE_PENDING) && fresh.isNotEmpty() -> REASON_RECEIPT_FINISHED
            else -> null
        }

    /**
     * A target must exist on this side and belong to the origin that closes it. One that is already closed is still a
     * target: its fences are joined, so the receipt waits for the writes the first closure is waiting for.
     */
    private fun targetRefusal(
        command: OauthClosureCommand,
        target: OauthClosureTarget,
    ): String? {
        val row = repository.closable(target.kind, target.id)
        return when {
            row == null -> REASON_TARGET_MISSING
            !belongs(command, row) -> REASON_TARGET_FOREIGN
            row.open && row.revision != target.revision -> REASON_TARGET_MOVED
            else -> null
        }
    }

    private fun belongs(
        command: OauthClosureCommand,
        row: OauthClosableRow,
    ): Boolean {
        val client = command.origin.clientId
        val subject = command.origin.subjectId
        return (client == null || row.clientId == client) && (subject == null || row.subjectId == null || row.subjectId == subject)
    }

    /** A signing key was retired with its command, before this closure; its row is not touched here. */
    private fun tombstone(
        command: OauthClosureCommand,
        target: OauthClosureTarget,
    ) {
        if (target.kind == OauthTargetKind.SIGNING_KEY) return
        val cause = requireNotNull(command.trigger.closeCause(command.side)) { "${command.trigger.wire} closes no family" }
        val id = UUID.fromString(target.id)
        if (target.kind.isFamily) repository.closeFamily(id, cause) else repository.endAuthority(id, authorityCause(cause))
    }

    private fun authorityCause(familyCause: String): String = if (familyCause == ACTION_WITHDRAWAL) MEMBER_WITHDRAWAL else familyCause

    companion object {
        const val REASON_RECEIPT_CONFLICT = "receipt_conflict"
        const val REASON_RECEIPT_FINISHED = "receipt_finished"
        const val REASON_TARGET_MISSING = "target_missing"
        const val REASON_TARGET_FOREIGN = "target_foreign"
        const val REASON_TARGET_MOVED = "target_moved"
        private const val ACTION_WITHDRAWAL = "action_withdrawal"
        private const val MEMBER_WITHDRAWAL = "member_withdrawal"
    }
}

/**
 * Routes the private closure past the domain eligibility of public transitions. A revocation is always eligible: nothing
 * may keep a closed OAuth fact waiting for an approval, and no reopen follows it. A reserved executor's row that no writer
 * stores is refused here and never reaches [delegate].
 */
internal class OauthClosureEligibility(
    private val delegate: TransitionEligibility,
    private val clock: Clock,
) : TransitionEligibility {
    override fun gather(
        transition: TransitionView,
        deadline: Instant,
    ): EligibilityEvidence =
        when (OauthClosureIdentity.standingOf(transition)) {
            OauthClosureStanding.EXACT -> {
                EligibilityEvidence.Observed(clock.instant(), eligible = true, reason = REASON_REVOCATION)
            }

            OauthClosureStanding.MALFORMED -> {
                EligibilityEvidence.Observed(clock.instant(), eligible = false, reason = OauthClosureIdentity.REASON_MALFORMED)
            }

            OauthClosureStanding.NOT_RESERVED -> {
                delegate.gather(transition, deadline)
            }
        }

    override fun recheck(
        transition: TransitionView,
        evidence: EligibilityEvidence,
        lockedEpochs: Map<Digest32, Long>,
        now: Instant,
    ): EligibilityVerdict =
        when (OauthClosureIdentity.standingOf(transition)) {
            OauthClosureStanding.EXACT -> EligibilityVerdict.Eligible
            OauthClosureStanding.MALFORMED -> EligibilityVerdict.Changed(OauthClosureIdentity.REASON_MALFORMED)
            OauthClosureStanding.NOT_RESERVED -> delegate.recheck(transition, evidence, lockedEpochs, now)
        }

    private companion object {
        const val REASON_REVOCATION = "oauth_revocation"
    }
}

/** The private closure tombstoned its rows when it closed the fences, so its finalization applies nothing further. */
internal class OauthClosureApplier(
    private val delegate: TransitionTargetApplier,
) : TransitionTargetApplier {
    override fun apply(
        transition: TransitionView,
        lockedEpochs: Map<Digest32, Long>,
    ): TargetApplyOutcome =
        when (OauthClosureIdentity.standingOf(transition)) {
            OauthClosureStanding.EXACT -> TargetApplyOutcome.Applied()
            OauthClosureStanding.MALFORMED -> TargetApplyOutcome.Changed(OauthClosureIdentity.REASON_MALFORMED)
            OauthClosureStanding.NOT_RESERVED -> delegate.apply(transition, lockedEpochs)
        }
}
