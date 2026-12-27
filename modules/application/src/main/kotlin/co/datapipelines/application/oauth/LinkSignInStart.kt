package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.BusinessLinkPin
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.UpstreamStart
import co.datapipelines.authorization.LinkBegin
import co.datapipelines.authorization.LinkProofSubject
import co.datapipelines.authorization.LinkStart
import co.datapipelines.authorization.VerifiedBusinessSession
import org.springframework.transaction.support.TransactionSynchronizationManager

/**
 * Starts the sign-in that adds a second identity to a signed-in person (#1239 §A.2). Only the protected call that verified
 * the person's session gets here; no authorization request can. The provider is reached through the ordinary sign-in's own
 * entry and attempt, between two transactions that both ask the link checks.
 */
internal class LinkSignInStart(
    private val parts: BusinessOauthParts,
    private val links: LinkSignIns,
    private val authorization: BusinessAuthorizationFlow,
) {
    fun begin(
        session: VerifiedBusinessSession,
        start: LinkStart,
    ): LinkBegin {
        check(!TransactionSynchronizationManager.isActualTransactionActive()) { "A provider is never contacted inside a transaction" }
        val step =
            parts.gated { operation -> prepared(operation, session, start) }.then { prepared ->
                when (val upstream = parts.signIn.upstream.begin(prepared.entry.providerId)) {
                    is UpstreamStart.Refused -> Step.Refused(DENIED, upstream.reason)
                    is UpstreamStart.Unavailable -> Step.Unavailable(upstream.reason)
                    is UpstreamStart.Ready -> parts.gated { operation -> store(operation, prepared, upstream) }
                }
            }
        return when (step) {
            is Step.Done -> {
                step.value
            }

            is Step.Refused -> {
                SystemOauthParts.noteRefusal(OPERATION, step.error, step.reason)
                LinkBegin.Denied(step.reason)
            }

            is Step.Unavailable -> {
                LinkBegin.Unavailable(step.reason)
            }
        }
    }

    private fun prepared(
        operation: BusinessOperation,
        session: VerifiedBusinessSession,
        start: LinkStart,
    ): AttemptStart {
        if (start.state.isBlank() || start.state.length > MAX_STATE) refuse(DENIED, "state_malformed")
        val subject = LinkProofSubject(links.requirePresented(session), start.intentId, session.sid, session.sessionRevision)
        val intent = links.require(operation, LinkPins(subject, session.clientId, session.origin, providerId = null))
        val client = parts.requireInteractive(session.clientId, session.audience, DENIED)
        if (client.origin == null || client.origin != session.origin) refuse(DENIED, "link_intent_mismatch")
        if (start.redirectUri !in client.redirects) refuse(DENIED, "redirect_not_registered")
        return AttemptStart(
            client = client,
            entry = authorization.resolveEntry(client, start.redirectUri, intent.providerId),
            redirectUri = start.redirectUri,
            state = start.state,
            codeChallenge = null,
            link = BusinessLinkPin(subject.intentId, subject.principalId, subject.sessionId, subject.sessionRevision),
        )
    }

    private fun store(
        operation: BusinessOperation,
        prepared: AttemptStart,
        upstream: UpstreamStart.Ready,
    ): LinkBegin {
        parts.holdInstallation()
        val link = requireNotNull(prepared.link) { "a link sign-in has its pins" }
        val subject = LinkProofSubject(link.principalId, link.intentId, link.sessionId, link.sessionRevision)
        links.require(operation, LinkPins(subject, prepared.client.clientId, prepared.client.origin, prepared.entry.providerId))
        val stored = authorization.store(operation, prepared, upstream) ?: refuse(DENIED, "link_intent_in_use")
        return LinkBegin.Redirect(stored.location, stored.locator, stored.ttlSeconds)
    }

    private companion object {
        const val OPERATION = "business_link_begin"

        /** The bound of the authorization form; the state comes back through the same return. */
        const val MAX_STATE = 1024
        val DENIED = OauthError.ACCESS_DENIED
    }
}
