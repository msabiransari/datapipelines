package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.BusinessAttempt
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.OpaqueSecrets
import co.datapipelines.auth.oauth.StoredSignInProof
import co.datapipelines.authorization.BusinessSessionState
import co.datapipelines.authorization.IssuedSignInProof
import co.datapipelines.authorization.LinkBegin
import co.datapipelines.authorization.LinkProofSubject
import co.datapipelines.authorization.LinkStart
import co.datapipelines.authorization.RegistrySide
import co.datapipelines.authorization.SignInProofBinding
import co.datapipelines.authorization.SignInProofIssue
import co.datapipelines.authorization.SignInProofIssuer
import co.datapipelines.authorization.SignInProofPurpose
import co.datapipelines.authorization.SignInProofVerdict
import co.datapipelines.authorization.SignInProofVerifier
import co.datapipelines.authorization.VerifiedBusinessSession
import co.datapipelines.authorization.VerifiedSignInProof
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.security.MessageDigest
import java.util.UUID

/**
 * Issues, opens and spends sign-in proofs (#1239 §A.2, for #1254 and #1294). A proof names one purpose, side, client, origin
 * and browser, and it is made of what one callback verified; no caller names an identity. A refusal never says which part
 * did not fit; the reason is for the log.
 */
internal class BusinessSignInProofs(
    private val parts: BusinessOauthParts,
    private val evidence: BusinessEvidence,
    people: BusinessPeople,
    private val reader: BusinessSessionReader,
    private val links: LinkSignIns,
) : SignInProofIssuer,
    SignInProofVerifier {
    private val standing = SignInProofStanding(parts, people, links)
    private val starts = LinkSignInStart(parts, links, BusinessAuthorizationFlow(parts))

    override fun begin(
        session: VerifiedBusinessSession,
        start: LinkStart,
    ): LinkBegin = starts.begin(session, start)

    override fun issue(
        session: VerifiedBusinessSession,
        intentId: UUID,
        binding: SignInProofBinding,
    ): SignInProofIssue =
        when (val step = joined { operation -> issueLinkProof(operation, session, intentId, binding) }) {
            is Step.Done -> SignInProofIssue.Issued(step.value)
            is Step.Refused -> SignInProofIssue.Denied(step.reason)
            is Step.Unavailable -> SignInProofIssue.Unavailable(step.reason)
        }

    private fun issueLinkProof(
        operation: BusinessOperation,
        session: VerifiedBusinessSession,
        intentId: UUID,
        binding: SignInProofBinding,
    ): IssuedSignInProof {
        parts.holdInstallation()
        val attempt = requireAttempt(operation, binding)
        val pins = LinkPins.of(attempt) ?: refuse(DENIED, "attempt_purpose_mismatch")
        // A refused attempt has an end as well; only a completed one proves that somebody signed in.
        if (attempt.state != COMPLETED) refuse(DENIED, "attempt_not_completed")
        if (!pins.belongTo(session, intentId)) refuse(DENIED, "link_subject_mismatch")
        // The first proof took the record with it, so this is decided before anybody is asked for either.
        if (parts.signIn.proofs.hasLinkProof(attempt.id, intentId)) refuse(DENIED, "proof_already_issued")
        if (attempt.verifiedSealed == null) refuse(DENIED, "callback_record_missing")
        links.requirePresented(session)
        val intent = standing.requireLinkSignIn(operation, attempt, pins)
        val value = PREFIX + OpaqueSecrets.generate()
        val stored = evidence.store(attempt, SignInProofTarget.IdentityLink(pins.subject, intent.expiresAt), value).orStop()
        return IssuedSignInProof(stored.id, value, stored.expiresAt)
    }

    /** The link sign-in began for exactly the session that now asks for its proof. */
    private fun LinkPins.belongTo(
        session: VerifiedBusinessSession,
        intentId: UUID,
    ): Boolean {
        val sameSession = subject.sessionId == session.sid && subject.sessionRevision == session.sessionRevision
        val sameClient = clientId == session.clientId && origin == session.origin
        return sameSession && sameClient && subject.principalId == session.subjectPrincipalId && subject.intentId == intentId
    }

    /** The sign-in of the browser in [binding], at the application it began at. */
    private fun requireAttempt(
        operation: BusinessOperation,
        binding: SignInProofBinding,
    ): BusinessAttempt {
        val attempt =
            parts.signIn.attempts.findByBrowser(OpaqueSecrets.locatorDigest(binding.browser)) ?: refuse(DENIED, "attempt_unknown")
        operation.epochs.requireSame(attempt.epochs.authorization, attempt.epochs.restore, DENIED)
        val sameClient = binding.side == RegistrySide.BUSINESS && attempt.request.clientId == binding.clientId
        if (!sameClient || attempt.request.origin != binding.origin) refuse(DENIED, "attempt_binding_mismatch")
        return attempt
    }

    override fun consume(
        proof: String,
        purpose: SignInProofPurpose,
        binding: SignInProofBinding,
    ): SignInProofVerdict =
        spent { operation ->
            if (purpose == SignInProofPurpose.TRANSITION_STATUS) refuse(DENIED, "status_proof_is_read_only")
            parts.holdInstallation()
            val stored = requireProof(proof, binding)
            val verified = requireStanding(operation, stored, opened(operation, stored, purpose))
            if (!parts.signIn.proofs.consume(stored.row.id)) refuse(DENIED, "proof_spent")
            verified
        }

    override fun consumeEvidence(session: VerifiedBusinessSession): SignInProofVerdict =
        spent { operation ->
            parts.holdInstallation()
            val held = parts.signIn.sessions.findForUpdate(session.sid)
            val row = held?.takeIf { it.live }?.row ?: refuse(DENIED, "session_not_live")
            val same = row.sessionRevision == session.sessionRevision && row.clientId == session.clientId
            if (!same || row.state != BusinessSessionState.UNBOUND.wire) refuse(DENIED, "session_not_unbound")
            val stored = row.evidenceProofId?.let(parts.signIn.proofs::find) ?: refuse(DENIED, "evidence_missing")
            val opened = opened(operation, stored, SignInProofPurpose.MANAGED_ONBOARDING)
            reader.requireLive(operation, held, DENIED)
            val verified = requireStanding(operation, stored, opened)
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
                val stored = requireProof(proof, binding)
                val opened = opened(operation, stored, SignInProofPurpose.TRANSITION_STATUS)
                if (stored.row.transitionId != transitionId) refuse(DENIED, "another_transition")
                requireStanding(operation, stored, opened)
            }
        return verdict(step)
    }

    private fun spent(block: (BusinessOperation) -> VerifiedSignInProof): SignInProofVerdict = verdict(joined(block))

    /** Runs in the transaction the caller already has, so a proof exists and is spent exactly when the caller's work commits. */
    private fun <T : Any> joined(block: (BusinessOperation) -> T): Step<T> {
        check(TransactionSynchronizationManager.isActualTransactionActive()) { "A proof is spent inside the transaction it pays for" }
        return parts.transactions.read { parts.open(block) }
    }

    private fun verdict(step: Step<VerifiedSignInProof>): SignInProofVerdict =
        when (step) {
            is Step.Done -> SignInProofVerdict.Verified(step.value)
            is Step.Refused -> SignInProofVerdict.Denied(step.reason)
            is Step.Unavailable -> SignInProofVerdict.Unavailable(step.reason)
        }

    private fun requireProof(
        proof: String,
        binding: SignInProofBinding,
    ): StoredSignInProof {
        if (!FORM.matches(proof)) refuse(DENIED, "proof_malformed")
        val stored = parts.signIn.proofs.findByDigest(OpaqueSecrets.signInProofDigest(proof)) ?: refuse(DENIED, "proof_unknown")
        val row = stored.row
        val sameBrowser = MessageDigest.isEqual(stored.browserDigest, OpaqueSecrets.locatorDigest(binding.browser))
        val sameClient = binding.side == RegistrySide.BUSINESS && row.clientId == binding.clientId && row.origin == binding.origin
        if (!sameClient || !sameBrowser) refuse(DENIED, "proof_binding_mismatch")
        return stored
    }

    /** What the proof was issued for is asked again when it is used: minutes passed, and any of it may have ended. */
    private fun requireStanding(
        operation: BusinessOperation,
        stored: StoredSignInProof,
        opened: VerifiedSignInProof,
    ): VerifiedSignInProof {
        val attempt = parts.signIn.attempts.find(stored.row.attemptId) ?: refuse(DENIED, "attempt_unknown")
        standing.requireProof(operation, attempt, opened, stored.row.origin)
        return opened
    }

    /** The unspent proof with what its callback verified, before any of its ends and under the epochs it was issued in. */
    private fun opened(
        operation: BusinessOperation,
        stored: StoredSignInProof,
        purpose: SignInProofPurpose,
    ): VerifiedSignInProof {
        val callback = parts.requireUsableEvidence(stored, purpose, DENIED, "proof_not_usable")
        val row = stored.row
        operation.epochs.requireSame(row.epochs.authorization, row.epochs.restore, DENIED)
        return VerifiedSignInProof(
            proofId = row.id,
            purpose = purpose,
            clientId = row.clientId,
            providerId = row.providerId,
            providerRevision = row.providerRevision,
            attemptId = row.attemptId,
            identity = callback.identity,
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
