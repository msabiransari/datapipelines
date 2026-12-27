package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.BusinessAttempt
import co.datapipelines.auth.oauth.BusinessCodeHolder
import co.datapipelines.auth.oauth.OpaqueSecrets
import co.datapipelines.auth.oauth.ProtocolSessionRow
import co.datapipelines.authorization.InteractiveClientResolution
import co.datapipelines.authorization.SessionOpenRequest
import co.datapipelines.authorization.TransitionAudience
import co.datapipelines.authorization.TransitionStatusFallback
import java.security.MessageDigest
import java.util.UUID

/**
 * Offers the person who waits for their earlier session to end a proof to watch exactly that end (#1239 §A.2, step 3). It
 * runs in the transaction that withholds the new session. The offer is a courtesy: whatever does not fit, there is none,
 * and the withheld sign-in is the same with or without it.
 */
internal class TransitionStatusOffer(
    private val parts: BusinessOauthParts,
    private val evidence: BusinessEvidence,
) {
    /** [transitionId] is the transition the logout reported; without it the session must have exactly one that blocks. */
    fun offer(
        session: ProtocolSessionRow,
        attempt: BusinessAttempt,
        opening: BusinessSessionOpening.Opening,
        request: SessionOpenRequest,
        transitionId: UUID?,
    ): TransitionStatusFallback? {
        val holder = opening.code.holder as? BusinessCodeHolder.Linked ?: return null
        val mayWatch = sameBrowser(opening, request) && registered(session, opening, request) && watches(session, holder, attempt)
        if (!mayWatch) return null
        val blocking = parts.signIn.sessions.blockingTransition(session.sid, holder.principalId, transitionId) ?: return null
        val proof = BusinessSignInProofs.PREFIX + OpaqueSecrets.generate()
        val target = SignInProofTarget.TransitionStatus(blocking, holder.principalId, holder.identityLinkId)
        return when (evidence.store(attempt, target, proof)) {
            is Step.Done -> TransitionStatusFallback(TransitionAudience.BUSINESS.statusUrl(blocking), proof)
            is Step.Refused, is Step.Unavailable -> null
        }
    }

    private fun sameBrowser(
        opening: BusinessSessionOpening.Opening,
        request: SessionOpenRequest,
    ): Boolean {
        val browser = request.attemptLocator?.let(OpaqueSecrets::locatorDigest) ?: return false
        return MessageDigest.isEqual(browser, opening.grant.browserDigest)
    }

    /** The application is still registered for this grant at the origin that asks, and the earlier session was its own. */
    private fun registered(
        session: ProtocolSessionRow,
        opening: BusinessSessionOpening.Opening,
        request: SessionOpenRequest,
    ): Boolean {
        val grant = opening.grant.row
        val client = (parts.signIn.clients.read(grant.clientId, grant.audience) as? InteractiveClientResolution.Resolved)?.client
        return client?.origin == request.origin && grant.origin == request.origin && session.origin == request.origin
    }

    /** The person came back through the very link the earlier session was opened with, and the callback verified that link. */
    private fun watches(
        session: ProtocolSessionRow,
        holder: BusinessCodeHolder.Linked,
        attempt: BusinessAttempt,
    ): Boolean {
        if (!session.isInitiatedBy(holder.principalId, holder.identityLinkId)) return false
        val link = parts.identity.findIdentityLink(holder.identityLinkId) ?: return false
        return when (val record = evidence.recordOf(attempt)) {
            is Step.Done -> record.value.identity.issuer == link.issuer && record.value.identity.subject == link.subject
            is Step.Refused, is Step.Unavailable -> false
        }
    }
}
