package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.BusinessAttempt
import co.datapipelines.auth.oauth.BusinessCodeHolder
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.auth.oauth.OpaqueSecrets
import co.datapipelines.auth.oauth.StoredProtocolSession
import co.datapipelines.authorization.BusinessSessionState
import co.datapipelines.authorization.ClosureScope
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.SessionOpenOutcome
import co.datapipelines.authorization.SessionOpenRequest
import co.datapipelines.authorization.SignInProofTarget
import co.datapipelines.authorization.TransitionAction
import co.datapipelines.authorization.TransitionAudience
import co.datapipelines.authorization.TransitionCommand
import co.datapipelines.authorization.TransitionOutcome
import co.datapipelines.authorization.TransitionPins
import co.datapipelines.authorization.TransitionStatusFallback
import co.datapipelines.authorization.VerifiedTransitionContext
import co.datapipelines.authorization.VerifiedUpstreamIdentity
import co.datapipelines.authorization.WriteCallerKind
import co.datapipelines.authorization.WriteScopeKind
import java.security.MessageDigest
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
    private val evidence: BusinessEvidence,
) {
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
                session.row.state == BusinessSessionState.UNBOUND.wire -> ended(session)
                else -> end(session, opening, request)
            }
        }
    }

    private class Found(
        val session: StoredProtocolSession?,
    )

    /** A session past its time still admitted writes, so only a recorded end makes it uninteresting. */
    private fun unsettled(session: StoredProtocolSession): Boolean = BusinessSessionState.fromWire(session.row.state) !in OVER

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
                active.transitions.begin(command(session), context(session))
            }.then { outcome ->
                when (outcome) {
                    is TransitionOutcome.Terminated -> ended(session)
                    is TransitionOutcome.Pending -> withhold(session, opening, request)
                    is TransitionOutcome.Rejected -> rejected(outcome, session, opening, request)
                    is TransitionOutcome.Completed, is TransitionOutcome.Unchanged -> Step.Unavailable("previous_session_unsettled")
                }
            }

    /** Another transition holds the session's fence. It stands in the way exactly as this one would. */
    private fun rejected(
        outcome: TransitionOutcome.Rejected,
        session: StoredProtocolSession,
        opening: BusinessSessionOpening.Opening,
        request: SessionOpenRequest,
    ): Step<Blocked> =
        if (outcome.httpStatus == HTTP_CONFLICT) withhold(session, opening, request) else Step.Unavailable("previous_session_unsettled")

    private fun withhold(
        session: StoredProtocolSession,
        opening: BusinessSessionOpening.Opening,
        request: SessionOpenRequest,
    ): Step<Blocked> =
        parts.gated { operation ->
            parts.holdInstallation()
            parts.signIn.sessions.markPending(session.row.sid)
            if (!parts.signIn.openings.consume(opening.grant.row.id, null)) refuse(BusinessSessionOpening.DENIED, "opening_spent")
            Blocked(SessionOpenOutcome.Conflict(PENDING, opening.grant.row.clientId, fallback(operation, session, opening, request)))
        }

    /** Only the same person, in the browser that made this very sign-in, may watch the end they are waiting for. */
    private fun fallback(
        operation: BusinessOperation,
        session: StoredProtocolSession,
        opening: BusinessSessionOpening.Opening,
        request: SessionOpenRequest,
    ): TransitionStatusFallback? {
        val holder = opening.code.holder as? BusinessCodeHolder.Linked
        val attempt = opening.code.attemptId?.let(parts.signIn.attempts::find)
        val transition = parts.signIn.sessions.pendingTransition(session.row.sid)
        if (holder == null || attempt == null || transition == null) return null
        val browser = request.attemptLocator?.let(OpaqueSecrets::locatorDigest)
        val sameBrowser = browser != null && MessageDigest.isEqual(browser, opening.grant.browserDigest)
        if (!sameBrowser || holder.principalId != session.row.subjectPrincipalId || session.row.origin != request.origin) return null
        operation.epochs.requireSame(attempt.epochs.authorization, attempt.epochs.restore, BusinessSessionOpening.DENIED)
        val identity = identityOf(holder, attempt) ?: return null
        val proof = BusinessSignInProofs.PREFIX + OpaqueSecrets.generate()
        val target = SignInProofTarget.TransitionStatus(transition, holder.principalId, holder.identityLinkId)
        evidence.store(attempt, identity, target, proof, notAfter = identity.authenticatedAt.plus(BusinessEvidence.LIFE))
        return TransitionStatusFallback(TransitionAudience.BUSINESS.statusUrl(transition), proof)
    }

    /** What the callback verified; it kept the link and the instant, and the link names the identity. */
    private fun identityOf(
        holder: BusinessCodeHolder.Linked,
        attempt: BusinessAttempt,
    ): VerifiedUpstreamIdentity? {
        val link = parts.identity.findIdentityLink(holder.identityLinkId) ?: return null
        return attempt.consumedAt?.let { VerifiedUpstreamIdentity(link.issuer, link.subject, it) }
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
        val NOTHING = Step.Done(Blocked(null))
        val OVER = setOf(BusinessSessionState.ENDED, BusinessSessionState.EXPIRED, BusinessSessionState.REVOKED)
    }
}
