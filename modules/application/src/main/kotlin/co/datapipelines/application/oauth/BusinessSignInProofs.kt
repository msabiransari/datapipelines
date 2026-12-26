package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.BusinessAttempt
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.OpaqueSecrets
import co.datapipelines.auth.oauth.StoredSignInProof
import co.datapipelines.authorization.BusinessSessionState
import co.datapipelines.authorization.IssuedSignInProof
import co.datapipelines.authorization.LinkProofSubject
import co.datapipelines.authorization.RegistrySide
import co.datapipelines.authorization.SignInProofBinding
import co.datapipelines.authorization.SignInProofIssue
import co.datapipelines.authorization.SignInProofIssuer
import co.datapipelines.authorization.SignInProofPurpose
import co.datapipelines.authorization.SignInProofTarget
import co.datapipelines.authorization.SignInProofVerdict
import co.datapipelines.authorization.SignInProofVerifier
import co.datapipelines.authorization.VerifiedBusinessSession
import co.datapipelines.authorization.VerifiedSignInProof
import co.datapipelines.authorization.VerifiedUpstreamIdentity
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.security.MessageDigest
import java.util.UUID

/**
 * Seals and opens sign-in proofs (#1239 §A.2, for #1254 and #1294). A proof names one purpose, side, client, origin and
 * browser. A refusal never says which part did not fit; the reason is for the log.
 */
internal class BusinessSignInProofs(
    private val parts: BusinessOauthParts,
    private val evidence: BusinessEvidence,
    private val people: BusinessPeople,
) : SignInProofIssuer,
    SignInProofVerifier {
    override fun issue(
        attemptId: UUID,
        binding: SignInProofBinding,
        identity: VerifiedUpstreamIdentity,
        target: SignInProofTarget,
    ): SignInProofIssue {
        val step =
            parts.gated { operation ->
                parts.holdInstallation()
                val attempt = requireAttempt(operation, attemptId, binding)
                requireTarget(operation, attempt, identity, target)
                val value = PREFIX + OpaqueSecrets.generate()
                val notAfter = identity.authenticatedAt.plus(BusinessEvidence.LIFE)
                val stored = evidence.store(attempt, identity, target, value, notAfter)
                IssuedSignInProof(stored.id, value, stored.expiresAt)
            }
        return when (step) {
            is Step.Done -> SignInProofIssue.Issued(step.value)
            is Step.Refused -> SignInProofIssue.Denied(step.reason)
            is Step.Unavailable -> SignInProofIssue.Unavailable(step.reason)
        }
    }

    private fun requireAttempt(
        operation: BusinessOperation,
        attemptId: UUID,
        binding: SignInProofBinding,
    ): BusinessAttempt {
        val attempt = parts.signIn.attempts.find(attemptId) ?: refuse(DENIED, "attempt_unknown")
        operation.epochs.requireSame(attempt.epochs.authorization, attempt.epochs.restore, DENIED)
        val sameClient = binding.side == RegistrySide.BUSINESS && attempt.request.clientId == binding.clientId
        val sameBrowser = MessageDigest.isEqual(attempt.browserDigest, OpaqueSecrets.locatorDigest(binding.browser))
        if (!sameClient || !sameBrowser || attempt.request.origin != binding.origin) refuse(DENIED, "attempt_binding_mismatch")
        val consumed = attempt.consumedAt ?: refuse(DENIED, "attempt_not_completed")
        if (!consumed.plus(BusinessEvidence.LIFE).isAfter(parts.grants.primaryNow())) refuse(DENIED, "attempt_not_fresh")
        val entry = requireNotNull(BusinessFlowPinsCodec.decode(attempt.pinsJson).entry) { "an attempt pins its entry" }
        people.requireEntry(entry, DENIED)
        return attempt
    }

    private fun requireTarget(
        operation: BusinessOperation,
        attempt: BusinessAttempt,
        identity: VerifiedUpstreamIdentity,
        target: SignInProofTarget,
    ) {
        val link = parts.identity.findIdentityLinkByIssuerSubject(identity.issuer, identity.subject)
        when (target) {
            is SignInProofTarget.ManagedOnboarding -> {
                if (link != null) refuse(DENIED, "identity_already_linked")
                if (!operation.active.onboarding.isRegistered(attempt.request.clientId, attempt.request.resource)) {
                    refuse(DENIED, "onboarding_not_registered")
                }
            }

            is SignInProofTarget.IdentityLink -> {
                requireSession(attempt, target.subject)
            }

            is SignInProofTarget.TransitionStatus -> {
                if (link == null || link.id != target.identityLinkId ||
                    link.principalId != target.principalId
                ) {
                    refuse(DENIED, "link_mismatch")
                }
                people.requireUsable(link, attempt.request.entry.providerId, DENIED)
            }
        }
    }

    /** The signed-in session the second identity is for, unchanged since the person asked for the link. */
    private fun requireSession(
        attempt: BusinessAttempt,
        subject: LinkProofSubject,
    ) {
        val stored = parts.signIn.sessions.findForShare(subject.sessionId)
        val row = stored?.takeIf { it.live }?.row ?: refuse(DENIED, "session_not_live")
        val same = row.subjectPrincipalId == subject.principalId && row.sessionRevision == subject.sessionRevision
        if (!same || row.clientId != attempt.request.clientId || row.origin != attempt.request.origin) refuse(DENIED, "session_mismatch")
    }

    override fun consume(
        proof: String,
        purpose: SignInProofPurpose,
        binding: SignInProofBinding,
    ): SignInProofVerdict =
        joined { operation ->
            if (purpose == SignInProofPurpose.TRANSITION_STATUS) refuse(DENIED, "status_proof_is_read_only")
            val stored = requireProof(operation, proof, purpose, binding)
            if (!parts.signIn.proofs.consume(stored.row.id)) refuse(DENIED, "proof_spent")
            opened(stored)
        }

    override fun consumeEvidence(session: VerifiedBusinessSession): SignInProofVerdict =
        joined { operation ->
            val row =
                parts.signIn.sessions
                    .findForUpdate(session.sid)
                    ?.takeIf { it.live }
                    ?.row ?: refuse(DENIED, "session_not_live")
            val same = row.sessionRevision == session.sessionRevision && row.clientId == session.clientId
            if (!same || row.state != BusinessSessionState.UNBOUND.wire) refuse(DENIED, "session_not_unbound")
            val stored = row.evidenceProofId?.let(parts.signIn.proofs::find) ?: refuse(DENIED, "evidence_missing")
            requireUsable(operation, stored, SignInProofPurpose.MANAGED_ONBOARDING)
            if (!parts.signIn.proofs.consume(stored.row.id)) refuse(DENIED, "proof_spent")
            opened(stored)
        }

    override fun readStatus(
        proof: String,
        transitionId: UUID,
        binding: SignInProofBinding,
    ): SignInProofVerdict {
        val step =
            parts.gated { operation ->
                val stored = requireProof(operation, proof, SignInProofPurpose.TRANSITION_STATUS, binding)
                if (stored.row.transitionId != transitionId) refuse(DENIED, "another_transition")
                opened(stored)
            }
        return verdict(step)
    }

    /** Runs in the transaction the caller already has, so the proof is spent exactly when the caller's work commits. */
    private fun joined(block: (BusinessOperation) -> VerifiedSignInProof): SignInProofVerdict {
        check(TransactionSynchronizationManager.isActualTransactionActive()) { "A proof is spent inside the transaction it pays for" }
        return verdict(parts.transactions.read { parts.open(block) })
    }

    private fun verdict(step: Step<VerifiedSignInProof>): SignInProofVerdict =
        when (step) {
            is Step.Done -> SignInProofVerdict.Verified(step.value)
            is Step.Refused -> SignInProofVerdict.Denied(step.reason)
            is Step.Unavailable -> SignInProofVerdict.Unavailable(step.reason)
        }

    private fun requireProof(
        operation: BusinessOperation,
        proof: String,
        purpose: SignInProofPurpose,
        binding: SignInProofBinding,
    ): StoredSignInProof {
        if (!FORM.matches(proof)) refuse(DENIED, "proof_malformed")
        val stored = parts.signIn.proofs.findByDigest(OpaqueSecrets.signInProofDigest(proof)) ?: refuse(DENIED, "proof_unknown")
        requireUsable(operation, stored, purpose)
        val row = stored.row
        val sameBrowser = MessageDigest.isEqual(stored.browserDigest, OpaqueSecrets.locatorDigest(binding.browser))
        val sameClient = binding.side == RegistrySide.BUSINESS && row.clientId == binding.clientId && row.origin == binding.origin
        if (!sameClient || !sameBrowser) refuse(DENIED, "proof_binding_mismatch")
        return stored
    }

    private fun requireUsable(
        operation: BusinessOperation,
        stored: StoredSignInProof,
        purpose: SignInProofPurpose,
    ) {
        if (!stored.usable || stored.row.purpose != purpose.wire) refuse(DENIED, "proof_not_usable")
        operation.epochs.requireSame(stored.row.epochs.authorization, stored.row.epochs.restore, DENIED)
    }

    private fun opened(stored: StoredSignInProof): VerifiedSignInProof {
        val row = stored.row
        val identity = SealedIdentity.decode(parts.signIn.sealer.open(stored.evidenceSealed, SealedIdentity.context(row.id)))
        return VerifiedSignInProof(
            proofId = row.id,
            purpose = SignInProofPurpose.fromWire(row.purpose),
            clientId = row.clientId,
            providerId = row.providerId,
            providerRevision = row.providerRevision,
            attemptId = row.attemptId,
            identity = identity,
            principalId = row.principalId,
            identityLinkId = row.identityLinkId,
            link = linkOf(stored),
            transitionId = row.transitionId,
            expiresAt = row.expiresAt,
        )
    }

    private fun linkOf(stored: StoredSignInProof): LinkProofSubject? {
        val row = stored.row
        val intent = row.intentId ?: return null
        return LinkProofSubject(
            principalId = requireNotNull(row.principalId) { "a link proof names its person" },
            intentId = intent,
            sessionId = requireNotNull(row.sessionId) { "a link proof names its session" },
            sessionRevision = requireNotNull(row.sessionRevision) { "a link proof pins its session" },
        )
    }

    companion object {
        const val PREFIX = "dpa_proof_"
        private val FORM = Regex("$PREFIX[A-Za-z0-9_-]{43}")
        private val DENIED = OauthError.ACCESS_DENIED
    }
}
