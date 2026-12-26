package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.BusinessAttempt
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.authorization.BusinessSessionState
import co.datapipelines.authorization.LinkProofSubject
import co.datapipelines.authorization.SignInProofTarget
import co.datapipelines.authorization.VerifiedUpstreamIdentity

/**
 * What a sign-in proof rests on (#1239 §A.2): the entry of its sign-in, and for each purpose the identity, link, session or
 * onboarding it names. Issuing and using a proof ask exactly the same questions.
 */
internal class SignInProofStanding(
    private val parts: BusinessOauthParts,
    private val people: BusinessPeople,
    private val reader: BusinessSessionReader,
) {
    fun require(
        operation: BusinessOperation,
        attempt: BusinessAttempt,
        identity: VerifiedUpstreamIdentity,
        target: SignInProofTarget,
    ) {
        val entry = requireNotNull(BusinessFlowPinsCodec.decode(attempt.pinsJson).entry) { "an attempt pins its entry" }
        people.requireEntry(entry, DENIED)
        when (target) {
            is SignInProofTarget.ManagedOnboarding -> requireNewcomer(operation, attempt, identity)
            is SignInProofTarget.IdentityLink -> requireSession(operation, attempt, target.subject)
            is SignInProofTarget.TransitionStatus -> requireLink(attempt, identity, target)
        }
    }

    private fun requireNewcomer(
        operation: BusinessOperation,
        attempt: BusinessAttempt,
        identity: VerifiedUpstreamIdentity,
    ) {
        if (parts.identity.findIdentityLinkByIssuerSubject(identity.issuer, identity.subject) != null) {
            refuse(DENIED, "identity_already_linked")
        }
        if (!operation.active.onboarding.isRegistered(attempt.request.clientId, attempt.request.resource)) {
            refuse(DENIED, "onboarding_not_registered")
        }
    }

    private fun requireLink(
        attempt: BusinessAttempt,
        identity: VerifiedUpstreamIdentity,
        target: SignInProofTarget.TransitionStatus,
    ) {
        val link =
            parts.identity
                .findIdentityLinkByIssuerSubject(identity.issuer, identity.subject)
                ?.takeIf { it.id == target.identityLinkId && it.principalId == target.principalId }
                ?: refuse(DENIED, "link_mismatch")
        people.requireUsable(link, attempt.request.entry.providerId, DENIED)
    }

    /** The signed-in session the second identity is for, whole and unchanged since the person asked for the link. */
    private fun requireSession(
        operation: BusinessOperation,
        attempt: BusinessAttempt,
        subject: LinkProofSubject,
    ) {
        val live = reader.requireLive(operation, parts.signIn.sessions.findForShare(subject.sessionId), DENIED)
        val row = live.stored.row
        val same = row.subjectPrincipalId == subject.principalId && row.sessionRevision == subject.sessionRevision
        if (!same || row.clientId != attempt.request.clientId || row.origin != attempt.request.origin) refuse(DENIED, "session_mismatch")
        if (live.state !in LINKABLE) refuse(DENIED, "session_not_linkable")
    }

    private companion object {
        val DENIED = OauthError.ACCESS_DENIED

        /** A session on its way out, or without a person of its own, takes no second identity. */
        val LINKABLE = setOf(BusinessSessionState.ACTIVE, BusinessSessionState.CHOOSING, BusinessSessionState.NO_ACCESS)
    }
}
