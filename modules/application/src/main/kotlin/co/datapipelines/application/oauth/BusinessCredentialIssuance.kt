package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.authorization.BusinessSessionState
import co.datapipelines.authorization.CredentialIssuance
import co.datapipelines.authorization.IssuanceGrant
import co.datapipelines.authorization.TransitionAction
import co.datapipelines.authorization.TransitionView

/**
 * Authorizes the one credential issuance of a completed context switch (#1239 §A.4, for #1294), inside the exchange
 * transaction that spends it. The session must already be in the state the transition committed: live and selected under
 * its whole lineage, at session revision [TransitionView.pendingRevision], on the very assignment the transition pinned as
 * its target. A failure throws, which takes the spent exchange back.
 *
 * [IssuanceGrant.reference] is the sign-in family the new credentials belong to. An acting start is refused until #1300
 * supplies the live approval behind it.
 */
internal class BusinessCredentialIssuance(
    private val parts: BusinessOauthParts,
    private val reader: BusinessSessionReader,
) : CredentialIssuance {
    override fun authorize(transition: TransitionView): IssuanceGrant {
        val step =
            parts.transactions.join {
                parts.holdInstallation()
                parts.open { operation -> grant(operation, transition) }
            }
        return when (step) {
            is Step.Done -> step.value
            is Step.Refused -> error("issuance refused: ${step.reason}")
            is Step.Unavailable -> error("issuance unavailable: ${step.reason}")
        }
    }

    private fun grant(
        operation: BusinessOperation,
        transition: TransitionView,
    ): IssuanceGrant {
        val ours = transition.namespace == OauthSide.BUSINESS.namespace && transition.action == TransitionAction.CONTEXT_SWITCH
        if (!ours) refuse(DENIED, "not_a_business_context_switch")
        val sid = transition.sid ?: refuse(DENIED, "session_missing")
        val live = reader.requireLive(operation, parts.signIn.sessions.findForShare(sid), DENIED)
        val row = live.stored.row
        if (live.state != BusinessSessionState.ACTIVE || row.sessionRevision != transition.pendingRevision) refuse(DENIED, "session_moved")
        if (row.subjectPrincipalId.toString() != transition.subjectId || row.clientId.toString() != transition.clientId) {
            refuse(DENIED, "session_mismatch")
        }
        val selected = requireNotNull(live.authority) { "an active session has its assignment" }.selection
        val target = transition.pins.targetId to transition.pins.targetRevision
        if (target != selected.assignmentId.toString() to selected.assignmentRevision) refuse(DENIED, "target_mismatch")
        return IssuanceGrant(transition.transitionId, transition.pendingRevision, live.familyId)
    }

    private companion object {
        val DENIED = VerifiedSessionAuthority.DENIED
    }
}
