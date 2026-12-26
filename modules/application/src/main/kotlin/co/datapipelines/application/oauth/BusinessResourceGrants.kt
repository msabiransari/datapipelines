package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.BusinessGrantType
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.PreparedIssuerKey
import co.datapipelines.auth.oauth.StoredProtocolSession
import co.datapipelines.authorization.BusinessSessionState
import co.datapipelines.authorization.IssuedResourceGrant
import co.datapipelines.authorization.ResourceGrantIssuer
import co.datapipelines.authorization.ResourceGrantOutcome
import co.datapipelines.authorization.VerifiedBusinessSession
import java.util.UUID

/**
 * Issues a resource grant from a session its caller verified (#1239 §A.2, step 4). The verification is not trusted for
 * longer than it took: the session is held and read again, and the selected assignment alone is asked about again.
 */
internal class BusinessResourceGrants(
    private val parts: BusinessOauthParts,
    private val reader: BusinessSessionReader,
    private val selections: BusinessSelections,
    private val mint: BusinessMint,
) : ResourceGrantIssuer {
    override fun issue(session: VerifiedBusinessSession): ResourceGrantOutcome {
        val selected = session.selection ?: return ResourceGrantOutcome.Restricted(session.state)
        val step =
            selections
                .choose(
                    selected.assignmentId,
                ) { operation -> requirePerson(operation, session, parts.signIn.sessions.find(session.sid)).second }
                .then { choice ->
                    parts.transactions.read { FirstKey(parts.keys.prepareFirst()) }.then { first ->
                        parts.gated { operation -> issue(operation, session, choice, first.prepared) }
                    }
                }
        return when (step) {
            is Step.Done -> {
                ResourceGrantOutcome.Active(step.value)
            }

            is Step.Unavailable -> {
                ResourceGrantOutcome.Impaired(step.reason)
            }

            is Step.Refused -> {
                SystemOauthParts.noteRefusal("business_resource_grant", step.error, step.reason)
                if (step.reason == MOVED) ResourceGrantOutcome.Conflict(step.reason) else ResourceGrantOutcome.Denied(step.reason)
            }
        }
    }

    private class FirstKey(
        val prepared: PreparedIssuerKey?,
    )

    private fun issue(
        operation: BusinessOperation,
        session: VerifiedBusinessSession,
        choice: BusinessChoice,
        first: PreparedIssuerKey?,
    ): IssuedResourceGrant {
        parts.requireSigner(first)
        val (live, person) = requirePerson(operation, session, parts.signIn.sessions.findForShare(session.sid))
        val only = requireNotNull(session.selection) { "an issued session has a selection" }.assignmentId
        val confirmed = selections.confirm(operation, person, choice, DENIED, only)
        val selected = confirmed.eligible.singleOrNull() ?: refuse(DENIED, confirmed.absent ?: "not_eligible")
        val source = SessionGrantSource(BusinessGrantType.SESSION, live.stored.row, live.familyId, null, UUID.randomUUID().toString())
        val credential = source.credential(operation, person, selected, parts.grants.primaryNow())
        val minted = mint.write(credential)
        return IssuedResourceGrant(minted.grantId, minted.value, selected.authority.scope, minted.expiresAt, minted.seconds)
    }

    /** The session exactly as it was verified: a later revision of it belongs to a page that knows nothing of this call. */
    private fun requirePerson(
        operation: BusinessOperation,
        verified: VerifiedBusinessSession,
        stored: StoredProtocolSession?,
    ): Pair<LiveSession, BusinessPerson> {
        val live = reader.requireLive(operation, stored, DENIED)
        val row = live.stored.row
        val same = row.sessionRevision == verified.sessionRevision && row.contextRevision == verified.contextRevision
        if (!same || live.state != BusinessSessionState.ACTIVE) refuse(DENIED, MOVED)
        val person = requireNotNull(live.person) { "an active session has a person" }
        if (person.principalId != verified.subjectPrincipalId || row.clientId != verified.clientId) refuse(DENIED, "session_mismatch")
        return live to person
    }

    private companion object {
        val DENIED = OauthError.ACCESS_DENIED
        const val MOVED = "session_moved"
    }
}
