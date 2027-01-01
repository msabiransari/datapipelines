package co.datapipelines.application.pages

import co.datapipelines.pages.ContinuityHold
import co.datapipelines.pages.ContinuityState
import co.datapipelines.pages.OperationOutcome
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.ParticipantMarkers
import co.datapipelines.pages.ServingParticipants
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.WorkspaceJournal
import co.datapipelines.pages.WorkspaceReceipt
import co.datapipelines.pages.WorkspaceReservation
import co.datapipelines.pages.cancelledMarker
import co.datapipelines.pages.classifyContinuity
import co.datapipelines.pages.witness.WitnessHeadChangedException
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.typesystem.DatapipelinesException
import org.springframework.jdbc.core.JdbcOperations
import java.sql.Connection

/** What a writer whose reply was lost may say about one reservation. */
sealed interface Confirmation {
    /** Both stores hold this reservation's committed outcome, with the site revision of its own receipt. */
    data class CommittedProven(
        val siteRevision: Long?,
    ) : Confirmation

    data object NotProven : Confirmation
}

/** Runs one metadata transaction outside any witness call. */
internal interface LocalTransactions {
    fun <T : Any> run(work: (Connection) -> T): T
}

/**
 * The live writer's confirmation of its own reservation after its write threw (#1431, lines L1 to L10 of the brief). It does
 * the steps of a recovery itself, so that it can tell three things apart: the operation is proven, it is not proven, or the
 * history moved while it was being read. Only the last one, [WitnessHeadChangedException], is read again, at most
 * [WorkspaceSettlement.MAX_HEAD_ATTEMPTS] times in all. Every other failure leaves this class as thrown and proves nothing.
 *
 * Proof is reached either by settling the pending reservation here (L3 to L6), or from history that someone else settled:
 * the witnessed outcome (L7), one repeatable metadata snapshot (L8) and an unchanged witness after it (L9).
 */
internal class WriterConfirmation(
    private val continuity: WorkspaceContinuity,
    private val authority: WorkspaceAuthority,
    private val transactions: LocalTransactions,
    private val jdbc: JdbcOperations,
    private val boundPeer: BoundPeerSettlement? = null,
) {
    /** One reservation, whether its effect ran to its end, and the site revision that effect returned. */
    data class Claim(
        val reservation: WorkspaceReservation,
        val effectRan: Boolean,
        val expectedRevision: Long?,
    ) {
        val scope get() = reservation.target.metadata.scope

        fun pendingIn(prefix: WorkspacePrefix): Boolean = prefix.state == WorkspacePrefix.State.PENDING && prefix.pending == reservation
    }

    /** Where the settling lines end: settled here, or a prefix in which the reservation is no longer pending. */
    private sealed interface Step {
        data class Settled(
            val receipt: WorkspaceReceipt,
        ) : Step

        data class Elsewhere(
            val prefix: WorkspacePrefix,
        ) : Step
    }

    /** L1: the one retry. */
    fun prove(claim: Claim): Confirmation {
        var attempt = 1
        while (true) {
            try {
                return attempt(claim)
            } catch (moved: WitnessHeadChangedException) {
                if (attempt < WorkspaceSettlement.MAX_HEAD_ATTEMPTS) attempt++ else throw moved
            }
        }
    }

    /** L2: a reservation still pending is settled here; anything else is read from history. */
    private fun attempt(claim: Claim): Confirmation {
        val prefix = continuity.observe(claim.scope)
        val step = if (claim.pendingIn(prefix)) locked(claim) else Step.Elsewhere(prefix)
        return when (step) {
            is Step.Settled -> terminal(claim, ContinuityState.MEMBER, step.receipt.outcome, step.receipt)
            is Step.Elsewhere -> historical(claim, step.prefix)
        }
    }

    /** L3: the outcome is decided under the marker lock, against whichever of the writer and a recovery took it first. */
    private fun locked(claim: Claim): Step {
        val current = continuity.observe(claim.scope)
        if (!claim.pendingIn(current)) return Step.Elsewhere(current)
        val fence = current.deployment.fence
        return try {
            verified(claim, transactions.run { db -> WorkspaceJournal(db).recover(claim.reservation, fence) })
        } catch (hold: ContinuityHold) {
            overtaken(claim, hold)
        }
    }

    /** L5: the committed marker and receipt, read again without the lock, are what will be witnessed. */
    private fun verified(
        claim: Claim,
        receipt: WorkspaceReceipt,
    ): Step {
        val control = continuity.observe(claim.scope)
        if (!claim.pendingIn(control)) return Step.Elsewhere(control)
        transactions.run { db -> WorkspaceJournal(db).requireCommitted(claim.reservation, receipt) }
        return settled(claim, control, receipt)
    }

    /** L4: a hold is final only while the reservation is still pending; otherwise a peer settled it and history decides. */
    private fun overtaken(
        claim: Claim,
        hold: ContinuityHold,
    ): Step {
        val check = observedAfter(claim, hold)
        if (claim.pendingIn(check)) throw hold
        return Step.Elsewhere(check)
    }

    /** L6: a settlement counts only when the prefix it returns is ready with exactly this outcome. */
    @Suppress("TooGenericExceptionCaught") // Each witness backend reports a stale head with its own type.
    private fun settled(
        claim: Claim,
        control: WorkspacePrefix,
        receipt: WorkspaceReceipt,
    ): Step {
        val settledContent =
            if (receipt.outcome == OperationOutcome.CANCELLED) {
                claim.reservation.predecessor.markers.content
                    ?.copy(committedSequence = claim.reservation.target.metadata.committedSequence)
            } else {
                claim.reservation.target.content
            }
        if (settledContent != null) {
            checkNotNull(boundPeer).settlePeer(claim.reservation, receipt.outcome)
        }
        val markers = ParticipantMarkers(receipt.metadata, settledContent)
        val complete =
            try {
                authority.settle(control, receipt, markers)
            } catch (failure: Exception) {
                return displaced(claim, control, failure)
            }
        val outcome = complete.settledOutcome(claim.reservation)
        return when (complete.state) {
            WorkspacePrefix.State.HELD, WorkspacePrefix.State.RETIRED -> {
                Step.Elsewhere(complete)
            }

            WorkspacePrefix.State.READY -> {
                if (complete.markers != markers || outcome != receipt.outcome) throw ContinuityHold()
                Step.Settled(receipt)
            }

            else -> {
                throw ContinuityHold()
            }
        }
    }

    /** L6, failed append: settled by someone else, overtaken by another workspace's entry, or a failure of its own. */
    private fun displaced(
        claim: Claim,
        control: WorkspacePrefix,
        failure: Exception,
    ): Step {
        val check = observedAfter(claim, failure)
        if (!claim.pendingIn(check)) return Step.Elsewhere(check)
        val sameFence = check.deployment.identity == control.deployment.identity && check.deployment.fence == control.deployment.fence
        throw when {
            !sameFence -> ContinuityHold()
            check.deployment != control.deployment -> WitnessHeadChangedException(failure)
            else -> failure
        }
    }

    /** Reads the witness again because of [first], which stays the reported failure when that read fails too. */
    @Suppress("TooGenericExceptionCaught") // Whatever the second read throws is attached to the first failure.
    private fun observedAfter(
        claim: Claim,
        first: Exception,
    ): WorkspacePrefix =
        try {
            continuity.observe(claim.scope)
        } catch (moved: WitnessHeadChangedException) {
            throw moved
        } catch (unreadable: Exception) {
            if (unreadable !== first) first.addSuppressed(unreadable)
            throw first
        }

    /** L7 to L9: the witnessed outcome, one metadata snapshot, and the same witness after it. */
    private fun historical(
        claim: Claim,
        prefix: WorkspacePrefix,
    ): Confirmation {
        requireActive(prefix)
        val witnessed = prefix.settledOutcome(claim.reservation) ?: throw ContinuityHold()
        val evidence =
            jdbc.snapshot { db ->
                val journal = WorkspaceJournal(db)
                val markers = ServingParticipants.captured(db, claim.scope.installationId, claim.scope.workspaceId)
                Triple(markers, prefix.pending?.let(journal::receipts).orEmpty(), Reply(journal.readback(claim.scope, claim.operation)))
            }
        requireUnchanged(prefix, continuity.observe(claim.scope))
        val (markers, pendingRows, reply) = evidence
        return terminal(claim, classifyContinuity(prefix, markers, pendingRows), witnessed, reply.receipt)
    }

    private data class Reply(
        val receipt: WorkspaceReceipt?,
    )

    private val Claim.operation get() = reservation.operationId

    /** L9: an unchanged stamp closes the bracket. Only a moved head of the same fence is worth reading again. */
    private fun requireUnchanged(
        prefix: WorkspacePrefix,
        after: WorkspacePrefix,
    ) {
        requireActive(after)
        if (after.stamp() != prefix.stamp()) {
            val sameFence = after.deployment.identity == prefix.deployment.identity && after.deployment.fence == prefix.deployment.fence
            throw when {
                !sameFence -> ContinuityHold()
                after.deployment != prefix.deployment -> WitnessHeadChangedException()
                else -> DatapipelinesException(PagesErrorCodes.PAGE_UNAVAILABLE, "Workspace admission unavailable")
            }
        }
    }

    private fun requireActive(prefix: WorkspacePrefix) {
        if (prefix.state == WorkspacePrefix.State.HELD) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_RECOVERY_HOLD, "Admission held")
        }
        if (prefix.state == WorkspacePrefix.State.RETIRED) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_UNAVAILABLE, "Workspace admission unavailable")
        }
    }

    /** L10: committed and proven, cancelled (a quiet no), or a contradiction. */
    private fun terminal(
        claim: Claim,
        state: ContinuityState,
        witnessed: OperationOutcome,
        receipt: WorkspaceReceipt?,
    ): Confirmation {
        val agreed = state == ContinuityState.MEMBER || state == ContinuityState.INTERRUPTED
        return when {
            agreed && cancelled(claim, witnessed, receipt) -> {
                Confirmation.NotProven
            }

            agreed && claim.effectRan && receipt != null && committed(claim, witnessed, receipt) -> {
                Confirmation.CommittedProven(receipt.resultingSiteRevision)
            }

            else -> {
                throw ContinuityHold()
            }
        }
    }

    private fun cancelled(
        claim: Claim,
        witnessed: OperationOutcome,
        receipt: WorkspaceReceipt?,
    ): Boolean =
        witnessed == OperationOutcome.CANCELLED && receipt?.outcome == OperationOutcome.CANCELLED &&
            receipt.metadata == claim.reservation.cancelledMarker() && receipt.resultingSiteRevision == null

    private fun committed(
        claim: Claim,
        witnessed: OperationOutcome,
        receipt: WorkspaceReceipt,
    ): Boolean =
        witnessed == OperationOutcome.COMMITTED &&
            receipt.outcome == OperationOutcome.COMMITTED && receipt.metadata == claim.reservation.target.metadata &&
            receipt.resultingSiteRevision == claim.expectedRevision
}

/** The unlocked marker and receipt of [reservation] are exactly the committed [receipt]; anything else holds. */
internal fun WorkspaceJournal.requireCommitted(
    reservation: WorkspaceReservation,
    receipt: WorkspaceReceipt,
) {
    val scope = reservation.target.metadata.scope
    if (observe(scope) != receipt.metadata) throw ContinuityHold()
    if (readback(scope, reservation.operationId) != receipt) throw ContinuityHold()
}
