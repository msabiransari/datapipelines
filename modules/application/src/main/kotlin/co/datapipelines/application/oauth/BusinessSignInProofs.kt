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
    people: BusinessPeople,
    private val reader: BusinessSessionReader,
) : SignInProofIssuer,
    SignInProofVerifier {
    private val standing = SignInProofStanding(parts, people, reader)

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
                standing.require(operation, attempt, identity, target)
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
        // A refused attempt has an end as well; only a completed one proves that somebody signed in.
        val consumed = attempt.consumedAt?.takeIf { attempt.state == COMPLETED } ?: refuse(DENIED, "attempt_not_completed")
        if (!consumed.plus(BusinessEvidence.LIFE).isAfter(parts.grants.primaryNow())) refuse(DENIED, "attempt_not_fresh")
        return attempt
    }

    override fun consume(
        proof: String,
        purpose: SignInProofPurpose,
        binding: SignInProofBinding,
    ): SignInProofVerdict =
        joined { operation ->
            if (purpose == SignInProofPurpose.TRANSITION_STATUS) refuse(DENIED, "status_proof_is_read_only")
            parts.holdInstallation()
            val stored = requireProof(operation, proof, purpose, binding)
            val verified = requireStanding(operation, stored)
            if (!parts.signIn.proofs.consume(stored.row.id)) refuse(DENIED, "proof_spent")
            verified
        }

    override fun consumeEvidence(session: VerifiedBusinessSession): SignInProofVerdict =
        joined { operation ->
            parts.holdInstallation()
            val live = reader.requireLive(operation, parts.signIn.sessions.findForUpdate(session.sid), DENIED)
            val row = live.stored.row
            val same = row.sessionRevision == session.sessionRevision && row.clientId == session.clientId
            if (!same || row.state != BusinessSessionState.UNBOUND.wire) refuse(DENIED, "session_not_unbound")
            val stored = row.evidenceProofId?.let(parts.signIn.proofs::find) ?: refuse(DENIED, "evidence_missing")
            requireUsable(operation, stored, SignInProofPurpose.MANAGED_ONBOARDING)
            val verified = requireStanding(operation, stored)
            if (!parts.signIn.proofs.consume(stored.row.id)) refuse(DENIED, "proof_spent")
            verified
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
                requireStanding(operation, stored)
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

    /** What the proof was issued for is asked again when it is used: minutes passed, and any of it may have ended. */
    private fun requireStanding(
        operation: BusinessOperation,
        stored: StoredSignInProof,
    ): VerifiedSignInProof {
        val attempt = parts.signIn.attempts.find(stored.row.attemptId) ?: refuse(DENIED, "attempt_unknown")
        val verified = opened(stored)
        standing.require(operation, attempt, verified.identity, verified.target())
        return verified
    }

    private fun VerifiedSignInProof.target(): SignInProofTarget =
        when (purpose) {
            SignInProofPurpose.MANAGED_ONBOARDING -> {
                SignInProofTarget.ManagedOnboarding
            }

            SignInProofPurpose.IDENTITY_LINK -> {
                SignInProofTarget.IdentityLink(requireNotNull(link) { "a link proof names its session" })
            }

            SignInProofPurpose.TRANSITION_STATUS -> {
                SignInProofTarget.TransitionStatus(
                    requireNotNull(transitionId) { "a status proof names its transition" },
                    requireNotNull(principalId) { "a status proof names its person" },
                    requireNotNull(identityLinkId) { "a status proof names its link" },
                )
            }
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
        private const val COMPLETED = "CONSUMED"
        private val FORM = Regex("$PREFIX[A-Za-z0-9_-]{43}")
        private val DENIED = OauthError.ACCESS_DENIED
    }
}
