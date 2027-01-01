package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.BusinessOauthGrantRow
import co.datapipelines.authorization.BusinessSessionState

/** Reads the person a stored grant was issued to again, in the exchange of a subject token and at every use. */
internal class BusinessGrantHolders(
    private val parts: BusinessOauthParts,
    private val people: BusinessPeople = BusinessPeople(parts),
) {
    /**
     * The person behind the exact link and entry the grant came through, on the session it was issued for at that very
     * context. Another live link of the same person never stands in for it.
     */
    fun requirePerson(
        grant: BusinessOauthGrantRow,
        pins: BusinessFlowPins,
    ): BusinessPerson {
        val dead = BusinessGrantJudge.DEAD
        if (grant.actorPrincipalId != null) refuse(dead, "grant_type_not_supported")
        val signIn = requireNotNull(grant.signIn) { "a person's grant names its session" }
        val session =
            parts.signIn.sessions
                .findForShare(signIn.sid)
                ?.takeIf { it.live } ?: refuse(dead, "session_not_live")
        val row = session.row
        val moved = BusinessGrantJudge.SESSION_MOVED
        if (row.sessionRevision != signIn.sessionRevision || row.contextRevision != signIn.contextRevision) refuse(dead, moved)
        if (row.state == BusinessSessionState.PENDING_TRANSITION.wire) refuse(dead, BusinessGrantJudge.SESSION_PENDING)
        if (row.state != BusinessSessionState.ACTIVE.wire || row.selectedAssignmentId != grant.assignmentId) refuse(dead, moved)
        return people.require(pins, grant.subjectPrincipalId, signIn.identityLinkId, dead)
    }
}
