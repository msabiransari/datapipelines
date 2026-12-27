package co.datapipelines.application.oauth

import co.datapipelines.application.transition.RecordingDecision
import co.datapipelines.application.transition.TransitionCoordinator
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.auth.oauth.OpaqueSecrets
import co.datapipelines.auth.oauth.StoredProtocolSession
import co.datapipelines.authorization.BusinessSessionState
import co.datapipelines.authorization.ClosureScope
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.SessionOpenOutcome
import co.datapipelines.authorization.SessionOpenRequest
import co.datapipelines.authorization.TransitionAction
import co.datapipelines.authorization.TransitionAudience
import co.datapipelines.authorization.TransitionCommand
import co.datapipelines.authorization.TransitionOutcome
import co.datapipelines.authorization.TransitionPins
import co.datapipelines.authorization.VerifiedTransitionContext
import co.datapipelines.authorization.WriteCallerKind
import co.datapipelines.authorization.WriteScopeKind
import java.util.UUID

/** Null when nothing stands in the way of a new session. */
internal class Blocked(
    val conflict: SessionOpenOutcome.Conflict?,
)

/**
 * Ends the session a browser already holds for a client, before another replaces it (#1239 §A.2, step 3). The end is the
 * ordinary logout transition: its fence closes, and the session is over only when every write it admitted has settled. It
 * is asked for under one stable id, so a repeated sign-in continues the same end and never starts a second one.
 */
internal class PreviousSessions(
    private val parts: BusinessOauthParts,
    evidence: BusinessEvidence,
) {
    private val watching = TransitionStatusOffer(parts, evidence)

    fun settle(
        opening: BusinessSessionOpening.Opening,
        request: SessionOpenRequest,
    ): Step<Blocked> {
        val locator = request.previousLocators[opening.grant.row.clientId] ?: return NOTHING
        val found = parts.transactions.read { Found(parts.signIn.sessions.findByLocator(OpaqueSecrets.sessionLocatorDigest(locator))) }
        return found.then { held ->
            val session = held.session
            when {
                session == null || session.row.clientId != opening.grant.row.clientId || !unsettled(session) -> NOTHING
                session.row.state == BusinessSessionState.UNBOUND.wire -> replaced(session, opening, request)
                else -> end(session, opening, request)
            }
        }
    }

    private class Found(
        val session: StoredProtocolSession?,
    )

    /** A session past its time still admitted writes, so only a recorded end makes it uninteresting. */
    private fun unsettled(session: StoredProtocolSession): Boolean = BusinessSessionState.fromWire(session.row.state) !in OVER

    /** Nobody acted through a session without a person, so it needs no transition; the application must still be registered. */
    private fun replaced(
        session: StoredProtocolSession,
        opening: BusinessSessionOpening.Opening,
        request: SessionOpenRequest,
    ): Step<Blocked> =
        parts.transactions.run {
            parts.holdInstallation()
            parts.requireRegistered(opening.grant.row, request.origin)
            parts.signIn.sessions.end(session.row.sid)
            Blocked(null)
        }

    /** The end of a logout that was authorized when it was recorded; nothing is decided again. */
    private fun ended(session: StoredProtocolSession): Step<Blocked> =
        parts.transactions.run {
            parts.signIn.sessions.end(session.row.sid)
            Blocked(null)
        }

    private fun end(
        session: StoredProtocolSession,
        opening: BusinessSessionOpening.Opening,
        request: SessionOpenRequest,
    ): Step<Blocked> =
        parts.transactions
            .read {
                val active = parts.activation ?: unavailable(BusinessOauthParts.INACTIVE)
                active.requireOpen()
                active.transitions.beginIf(command(session), context(session)) { registered(opening, request) }
            }.then { outcome ->
                when (outcome) {
                    is TransitionOutcome.Terminated -> ended(session)
                    is TransitionOutcome.Pending -> withhold(session, opening, request, outcome.transitionId)
                    is TransitionOutcome.Rejected -> rejected(outcome, session, opening, request)
                    is TransitionOutcome.Completed, is TransitionOutcome.Unchanged -> Step.Unavailable("previous_session_unsettled")
                }
            }

    /** Asked by the recording transaction itself: a registration that ended or moved until then ends nobody's session. */
    private fun registered(
        opening: BusinessSessionOpening.Opening,
        request: SessionOpenRequest,
    ): RecordingDecision {
        val decided =
            parts.transactions.join {
                parts.holdInstallation()
                parts.requireRegistered(opening.grant.row, request.origin)
            }
        return when (decided) {
            is Step.Done -> RecordingDecision.ALLOWED
            is Step.Refused -> RecordingDecision.REFUSED
            is Step.Unavailable -> RecordingDecision.UNAVAILABLE
        }
    }

    /**
     * Another transition holds the session's fence and stands in the way exactly as this one would, or the application lost
     * its registration before the logout was recorded and this opening is over.
     */
    private fun rejected(
        outcome: TransitionOutcome.Rejected,
        session: StoredProtocolSession,
        opening: BusinessSessionOpening.Opening,
        request: SessionOpenRequest,
    ): Step<Blocked> =
        when {
            outcome.httpStatus == HTTP_CONFLICT -> withhold(session, opening, request, transitionId = null)
            outcome.reason == TransitionCoordinator.REASON_CONDITION_REFUSED -> Step.Refused(BusinessSessionOpening.DENIED, NOT_REGISTERED)
            else -> Step.Unavailable("previous_session_unsettled")
        }

    /**
     * Records that the earlier session waits for its end and spends the opening grant; the sign-in goes no further. Whether
     * its person may watch that end is decided here, from rows read in this transaction, and changes nothing else.
     */
    private fun withhold(
        session: StoredProtocolSession,
        opening: BusinessSessionOpening.Opening,
        request: SessionOpenRequest,
        transitionId: UUID?,
    ): Step<Blocked> =
        parts.gated { operation ->
            parts.holdInstallation()
            parts.signIn.sessions.markPending(session.row.sid)
            val held = parts.signIn.sessions.findForUpdate(session.row.sid)
            val attempt = opening.code.attemptId?.let(parts.signIn.attempts::findForUpdate)
            attempt?.let { operation.epochs.requireSame(it.epochs.authorization, it.epochs.restore, BusinessSessionOpening.DENIED) }
            if (!parts.signIn.openings.consume(opening.grant.row.id, null)) refuse(BusinessSessionOpening.DENIED, "opening_spent")
            val fallback = if (held == null || attempt == null) null else watching.offer(held.row, attempt, opening, request, transitionId)
            Blocked(SessionOpenOutcome.Conflict(PENDING, opening.grant.row.clientId, fallback))
        }

    private fun command(session: StoredProtocolSession) =
        TransitionCommand(
            action = TransitionAction.LOGOUT,
            retryId = "session-replacement:${session.row.sid}",
            closure = ClosureScope.Session(session.row.sid),
            expectedRevision = session.row.sessionRevision,
            targetRef = targetOf(session.row.sid),
            pins = TransitionPins(sourceId = session.row.sid.toString(), sourceRevision = session.row.sessionRevision),
        )

    /** The session row itself is the verified caller: its locator was presented and its lineage is stored. */
    private fun context(session: StoredProtocolSession): VerifiedTransitionContext {
        val row = session.row
        val subject = requireNotNull(row.subjectPrincipalId) { "only an unbound session has no subject" }.toString()
        val actor = row.actorPrincipalId?.toString()
        return VerifiedTransitionContext(
            audience = TransitionAudience.BUSINESS,
            callerKind = WriteCallerKind.HUMAN,
            callerId = actor ?: subject,
            clientId = row.clientId.toString(),
            subjectId = subject,
            actorId = actor,
            sid = row.sid,
            namespace = OauthSide.BUSINESS.namespace,
            scope = if (session.selectedTenantId == null) WriteScopeKind.BUSINESS else WriteScopeKind.TENANT,
            tenantId = session.selectedTenantId?.toString(),
            workspaceId = null,
            activeTargetRef = targetOf(row.sid),
            activeRevision = row.sessionRevision,
            verifiedProofDigest = Digest32.of(OpaqueSecrets.sessionLocatorDigest(row.sid.toString())),
        )
    }

    private fun targetOf(sid: UUID) = "session:$sid"

    private companion object {
        const val PENDING = "previous_session_pending"
        const val HTTP_CONFLICT = 409
        const val NOT_REGISTERED = "registration_ended_before_logout"
        val NOTHING = Step.Done(Blocked(null))
        val OVER = setOf(BusinessSessionState.ENDED, BusinessSessionState.EXPIRED, BusinessSessionState.REVOKED)
    }
}
