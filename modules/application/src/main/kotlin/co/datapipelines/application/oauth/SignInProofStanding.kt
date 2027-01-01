package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.BusinessAttempt
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.ProtocolSessionRow
import co.datapipelines.authorization.LinkIntent
import co.datapipelines.authorization.SignInProofPurpose
import co.datapipelines.authorization.VerifiedSignInProof
import java.util.UUID

/** Who a session's end belongs to: the acting person, and otherwise its own. */
internal fun ProtocolSessionRow.initiator(): UUID? = actorPrincipalId ?: subjectPrincipalId

/** Whether [principalId], signed in through [linkId], is the person who can end this session and watch that end. */
internal fun ProtocolSessionRow.isInitiatedBy(
    principalId: UUID,
    linkId: UUID,
): Boolean = initiator() == principalId && identityLinkId == linkId

/**
 * What a sign-in proof rests on (#1239 §A.2): the entry of its sign-in, and for each purpose the identity, link, session or
 * onboarding it names. All of it is read again when the proof is used.
 */
internal class SignInProofStanding(
    private val parts: BusinessOauthParts,
    private val people: BusinessPeople,
    private val links: LinkSignIns,
) {
    fun requireProof(
        operation: BusinessOperation,
        attempt: BusinessAttempt,
        proof: VerifiedSignInProof,
        origin: String,
    ) {
        when (proof.purpose) {
            SignInProofPurpose.MANAGED_ONBOARDING -> {
                requireEntry(attempt)
                requireNewcomer(operation, attempt, proof)
            }

            SignInProofPurpose.IDENTITY_LINK -> {
                val subject = requireNotNull(proof.link) { "a link proof names its session" }
                requireLinkSignIn(operation, attempt, LinkPins(subject, proof.clientId, origin, proof.providerId))
            }

            SignInProofPurpose.TRANSITION_STATUS -> {
                requireEntry(attempt)
                requireInitiator(attempt, proof)
            }
        }
    }

    /** The link checks for [pins], at the entry the link sign-in came in by. */
    fun requireLinkSignIn(
        operation: BusinessOperation,
        attempt: BusinessAttempt,
        pins: LinkPins,
    ): LinkIntent {
        val intent = links.require(operation, pins)
        requireEntry(attempt)
        return intent
    }

    private fun requireEntry(attempt: BusinessAttempt) {
        people.requireEntry(requireNotNull(BusinessFlowPinsCodec.decode(attempt.pinsJson).entry) { "an attempt pins its entry" }, DENIED)
    }

    private fun requireNewcomer(
        operation: BusinessOperation,
        attempt: BusinessAttempt,
        proof: VerifiedSignInProof,
    ) {
        if (parts.identity.findIdentityLinkByIssuerSubject(proof.identity.issuer, proof.identity.subject) != null) {
            refuse(DENIED, "identity_already_linked")
        }
        if (!operation.active.onboarding.isRegistered(attempt.request.clientId, attempt.request.resource)) {
            refuse(DENIED, "onboarding_not_registered")
        }
    }

    /** The transition may be over by now; whose session it was about never changes. */
    private fun requireInitiator(
        attempt: BusinessAttempt,
        proof: VerifiedSignInProof,
    ) {
        val principalId = requireNotNull(proof.principalId) { "a status proof names its person" }
        val linkId = requireNotNull(proof.identityLinkId) { "a status proof names its link" }
        val transitionId = requireNotNull(proof.transitionId) { "a status proof names its transition" }
        val link =
            parts.identity
                .findIdentityLinkByIssuerSubject(proof.identity.issuer, proof.identity.subject)
                ?.takeIf { it.id == linkId && it.principalId == principalId }
                ?: refuse(DENIED, "link_mismatch")
        people.requireUsable(link, attempt.request.entry.providerId, DENIED)
        val session = parts.signIn.sessions.findByTransition(transitionId)
        if (session?.row?.isInitiatedBy(principalId, linkId) != true) refuse(DENIED, "transition_mismatch")
    }

    private companion object {
        val DENIED = OauthError.ACCESS_DENIED
    }
}
