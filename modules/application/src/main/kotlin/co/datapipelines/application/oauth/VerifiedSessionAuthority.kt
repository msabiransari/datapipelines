package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.PreparedIssuerKey
import co.datapipelines.auth.oauth.StoredProtocolSession
import co.datapipelines.authorization.BusinessSelection
import co.datapipelines.authorization.BusinessSessionState
import co.datapipelines.authorization.VerifiedBusinessSession

/** What was asked and generated outside the transaction that will issue something from a session. */
internal class PreparedAuthority(
    val choice: BusinessChoice,
    val firstKey: PreparedIssuerKey?,
)

/** The session with its person and selected assignment, live and held until the caller's transaction ends. */
internal class SessionAuthority(
    val session: LiveSession,
    val person: BusinessPerson,
    val selected: EligibleAuthority,
)

/**
 * Reads again what a caller verified a moment ago before something is issued from it (#1239 §A.2, step 4). The verification is
 * not trusted for longer than it took: the session is held and read again, and the selected assignment alone is asked
 * about again, outside every lock.
 */
internal class VerifiedSessionAuthority(
    private val parts: BusinessOauthParts,
    private val reader: BusinessSessionReader,
    private val selections: BusinessSelections,
) {
    fun prepare(
        session: VerifiedBusinessSession,
        selected: BusinessSelection,
    ): Step<PreparedAuthority> =
        selections
            .choose(selected.assignmentId) { operation ->
                requirePerson(operation, session, parts.signIn.sessions.find(session.sid)).second
            }.then { choice -> parts.transactions.read { PreparedAuthority(choice, parts.keys.prepareFirst()) } }

    /** Inside a transaction that holds the installation row. */
    fun require(
        operation: BusinessOperation,
        session: VerifiedBusinessSession,
        selected: BusinessSelection,
        choice: BusinessChoice,
    ): SessionAuthority {
        val (live, person) = requirePerson(operation, session, parts.signIn.sessions.findForShare(session.sid))
        val confirmed = selections.confirm(operation, person, choice, DENIED, selected.assignmentId)
        val eligible = confirmed.eligible.singleOrNull() ?: refuse(DENIED, confirmed.absent ?: "not_eligible")
        return SessionAuthority(live, person, eligible)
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

    companion object {
        val DENIED = OauthError.ACCESS_DENIED

        /** The session lives on in a later context. */
        const val MOVED = "session_moved"
    }
}
