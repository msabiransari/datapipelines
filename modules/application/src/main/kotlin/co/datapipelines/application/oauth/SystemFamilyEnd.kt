package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.OauthTrigger
import co.datapipelines.auth.oauth.SystemFamilyRow
import java.util.UUID

/**
 * Ends one minted family completely, or says that it is not over yet (#1239 §A.4). A family that already ended for any
 * reason, with every write it had admitted settled, needs nothing more and also ends while issuance is inactive.
 */
internal class SystemFamilyEnd(
    private val parts: SystemOauthParts,
) {
    /** [Step.Done] only when nothing of the family can still take effect; otherwise the same request may be repeated. */
    fun end(
        trigger: OauthTrigger,
        cause: UUID,
        familyId: UUID,
        correlationId: String,
    ): Step<Unit> =
        parts.transactions.read { state(familyId) }.then { family ->
            if (family.over) Step.Done(Unit) else close(trigger, cause, family.row, correlationId)
        }

    private fun close(
        trigger: OauthTrigger,
        cause: UUID,
        family: SystemFamilyRow,
        correlationId: String,
    ): Step<Unit> {
        val answer =
            parts.transactions.read {
                val active = parts.activation ?: unavailable(SystemOauthParts.INACTIVE)
                active.requireOpen()
                active.closures.close(trigger, cause, family, correlationId)
            }
        return when {
            answer !is Step.Done -> Step.Unavailable("closure_unavailable")
            answer.value == ClosureAnswer.SETTLED -> Step.Done(Unit)
            answer.value == ClosureAnswer.REFUSED -> endedElsewhere(family.id)
            else -> Step.Unavailable("closure_pending")
        }
    }

    /** Another cause closed the family between the two reads; it counts as ended only once that closure settled. */
    private fun endedElsewhere(familyId: UUID): Step<Unit> {
        val again = parts.transactions.read { state(familyId) }
        return if (again is Step.Done && again.value.over) Step.Done(Unit) else Step.Unavailable("closure_pending")
    }

    private class State(
        val row: SystemFamilyRow,
        val over: Boolean,
    )

    private fun state(familyId: UUID): State {
        val row = requireNotNull(parts.grants.findFamily(familyId)) { "a minted family is never deleted before its grants" }
        return State(row, !row.open && !parts.grants.hasUnsettledClosure(familyId))
    }
}
