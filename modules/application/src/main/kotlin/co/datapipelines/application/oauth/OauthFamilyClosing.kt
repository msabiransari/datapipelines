package co.datapipelines.application.oauth

import co.datapipelines.application.transition.OauthClosureCommand
import co.datapipelines.application.transition.OauthClosureCoordinator
import co.datapipelines.application.transition.OauthClosureDigests
import co.datapipelines.application.transition.OauthClosureOutcome
import co.datapipelines.application.transition.OauthClosureTarget
import co.datapipelines.auth.oauth.OauthFamilyRepository
import co.datapipelines.auth.oauth.OauthFamilyRow
import co.datapipelines.auth.oauth.OauthOrigin
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.auth.oauth.OauthTrigger
import co.datapipelines.authorization.ClientSideAccess
import co.datapipelines.authorization.ClientSideVerdict
import co.datapipelines.authorization.RegistrySide
import co.datapipelines.authorization.SideClearance
import co.datapipelines.authorization.SideClearanceSource
import java.util.UUID

/** Recovery's gate of one side: its clearance, asked again by every operation and never kept (#1239 §A.4). */
internal class OauthSideGate(
    private val side: RegistrySide,
    private val sideAccess: ClientSideAccess,
    private val clearance: SideClearanceSource,
) {
    fun requireOpen(): SideClearance {
        val current = clearance.current(side) ?: unavailable("side_clearance_unproven")
        return when (val verdict = sideAccess.requireOpen(current.installation, side, current.scope, current.epoch)) {
            ClientSideVerdict.Open -> current
            is ClientSideVerdict.Closed -> unavailable(verdict.reason)
            is ClientSideVerdict.Stale -> unavailable(verdict.reason)
            is ClientSideVerdict.Unavailable -> unavailable(verdict.reason)
        }
    }
}

/** How far a client's own closure got. */
internal enum class ClosureAnswer { SETTLED, PENDING, REFUSED, UNAVAILABLE }

/** Closes one minted family for a cause its client can prove or a person's withdrawal of it (#1239 §A.4). */
internal class OauthGrantClosures(
    private val coordinator: OauthClosureCoordinator,
    private val digests: OauthClosureDigests,
    private val side: OauthSide,
) {
    /**
     * Closes [family] because of [cause], the stable id of what was presented: the grant a client revoked, the spent code it
     * replayed, or the confirmation a person withdrew. A retry carries the same cause and joins the first receipt. A
     * family's revision moves only when it closes, so the retry still names the revision the family was open at.
     */
    fun close(
        trigger: OauthTrigger,
        cause: UUID,
        family: OauthFamilyRow,
        correlationId: String,
    ): ClosureAnswer {
        val origin = originOf(trigger, family)
        val holders = listOf(family.clientId, family.subjectId).map { it.toString() }
        val target = OauthClosureTarget(family.kind, family.id.toString(), if (family.open) family.revision else family.revision - 1)
        val outcome =
            coordinator.begin(
                OauthClosureCommand(
                    side = side,
                    namespace = side.namespace,
                    trigger = trigger,
                    commandKey = digests.receiptKey(side, trigger, listOf(cause.toString())),
                    originDigest = digests.originDigest(listOf(origin.kind) + holders + target.id),
                    origin = origin,
                    correlationId = correlationId,
                    targets = listOf(target),
                ),
            )
        return when (outcome) {
            is OauthClosureOutcome.Closed -> if (outcome.settled) ClosureAnswer.SETTLED else ClosureAnswer.PENDING
            is OauthClosureOutcome.Refused -> ClosureAnswer.REFUSED
            is OauthClosureOutcome.Unavailable -> ClosureAnswer.UNAVAILABLE
        }
    }

    private fun originOf(
        trigger: OauthTrigger,
        family: OauthFamilyRow,
    ): OauthOrigin =
        if (trigger == OauthTrigger.CONSENT_WITHDRAWAL) {
            OauthOrigin(kind = if (side == OauthSide.BUSINESS) "human" else "member", subjectId = family.subjectId)
        } else {
            OauthOrigin(kind = "client", clientId = family.clientId, subjectId = family.subjectId)
        }
}

/**
 * Ends one minted family completely, or says that it is not over yet (#1239 §A.4). A family that already ended for any
 * reason, with every write it had admitted settled, needs nothing more and also ends while issuance is inactive.
 */
internal class OauthFamilyEnd(
    private val transactions: OauthTransactions,
    private val families: OauthFamilyRepository,
    /** The closer of an open side; it stops the step while issuance is inactive or the side is not proven open. */
    private val closer: () -> OauthGrantClosures,
) {
    /** [Step.Done] only when nothing of the family can still take effect; otherwise the same request may be repeated. */
    fun end(
        trigger: OauthTrigger,
        cause: UUID,
        familyId: UUID,
        correlationId: String,
    ): Step<Unit> =
        transactions.read { state(familyId) }.then { family ->
            if (family.over) Step.Done(Unit) else close(trigger, cause, family.row, correlationId)
        }

    /** Whether nothing of the family can take effect any more, so that there is nothing left to end. */
    fun over(familyId: UUID): Step<Boolean> = transactions.read { state(familyId).over }

    private fun close(
        trigger: OauthTrigger,
        cause: UUID,
        family: OauthFamilyRow,
        correlationId: String,
    ): Step<Unit> {
        val answer =
            transactions.read { closer().close(trigger, cause, family, correlationId) }
        return when {
            answer !is Step.Done || answer.value == ClosureAnswer.UNAVAILABLE -> Step.Unavailable("closure_unavailable")
            answer.value == ClosureAnswer.SETTLED -> Step.Done(Unit)
            answer.value == ClosureAnswer.REFUSED -> endedElsewhere(family.id)
            else -> Step.Unavailable(PENDING)
        }
    }

    /** Another cause closed the family between the two reads; it counts as ended only once that closure settled. */
    private fun endedElsewhere(familyId: UUID): Step<Unit> {
        val again = transactions.read { state(familyId) }
        return if (again is Step.Done && again.value.over) Step.Done(Unit) else Step.Unavailable(PENDING)
    }

    private class State(
        val row: OauthFamilyRow,
        val over: Boolean,
    )

    private fun state(familyId: UUID): State {
        val row = requireNotNull(families.findFamily(familyId)) { "a minted family is never deleted before its grants" }
        return State(row, !row.open && !families.hasUnsettledClosure(familyId))
    }

    companion object {
        /** The family is closed, and writes it had admitted still settle. */
        const val PENDING = "closure_pending"
    }
}
