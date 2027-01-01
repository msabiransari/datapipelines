package co.datapipelines.application.oauth

import co.datapipelines.application.business.AuditOutcome
import co.datapipelines.auth.oauth.AuthorizeOutcome
import co.datapipelines.auth.oauth.BusinessAttempt
import co.datapipelines.auth.oauth.BusinessCallback
import co.datapipelines.auth.oauth.BusinessCodeHolder
import co.datapipelines.auth.oauth.NewBusinessCode
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.OpaqueSecrets
import co.datapipelines.auth.oauth.UpstreamAnswer
import co.datapipelines.auth.oauth.UpstreamVerdict
import co.datapipelines.authorization.EntryPins
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

/**
 * `GET /oauth2/business/callback/{provider}` (#1239 §A.2, step 1).
 *
 * The upstream state finds the attempt, and the attempt counts only in the browser that began it and at the provider it was
 * sent to; anything else ends here and touches nothing. A verified identity gets a code for the exact registered return
 * only through an active link that already exists. This route never creates or changes a link.
 *
 * What the provider verified is sealed on the attempt in the statement that completes it. A sign-in that adds an identity to
 * a signed-in person ends with exactly that: no code, session or family comes of it, and the browser only learns that it is
 * over. Its protected completion makes the proof.
 */
internal class BusinessCallbackFlow(
    private val parts: BusinessOauthParts,
    private val people: BusinessPeople,
    private val evidence: BusinessEvidence,
    private val links: LinkSignIns,
) {
    fun complete(callback: BusinessCallback): AuthorizeOutcome {
        val attempt =
            when (val read = parts.transactions.read { ownAttempt(callback) }) {
                is Step.Done -> read.value
                is Step.Refused -> return BusinessAnswers.local(OPERATION, read)
                is Step.Unavailable -> return AuthorizeOutcome.Local(OauthError.TEMPORARILY_UNAVAILABLE)
            }
        val step = verified(attempt, callback)
        if (step is Step.Refused) parts.transactions.run { parts.signIn.attempts.refuse(attempt.id) }
        val state = parts.signIn.sealer.open(attempt.stateSealed, AttemptSecrets.stateContext(attempt.id))
        return BusinessAnswers.toReturn(OPERATION, step, attempt.request.redirectUri, state)
    }

    /** The pending attempt of this browser at this provider, whose return is still registered. It never says which part failed. */
    private fun ownAttempt(callback: BusinessCallback): BusinessAttempt {
        val unknown = OauthError.INVALID_REQUEST
        val attempt =
            parts.signIn.attempts.findByUpstreamState(OpaqueSecrets.upstreamStateDigest(callback.state))
                ?: refuse(unknown, "attempt_unknown")
        val browser = callback.locator?.let(OpaqueSecrets::locatorDigest)
        if (browser == null || !MessageDigest.isEqual(browser, attempt.browserDigest)) refuse(unknown, "attempt_of_another_browser")
        if (!attempt.pending) refuse(unknown, "attempt_not_pending")
        val provider = parts.signIn.providers.findProviderByRegistrationId(callback.registrationId)
        if (provider?.id != attempt.request.entry.providerId) refuse(unknown, "provider_mismatch")
        requireRegistered(attempt, unknown)
        return attempt
    }

    /** The application is registered now, at the origin and with the return the attempt was begun for. */
    private fun requireRegistered(
        attempt: BusinessAttempt,
        denied: OauthError,
    ) {
        val client = parts.requireInteractive(attempt.request.clientId, attempt.request.resource, denied)
        if (client.origin != attempt.request.origin) refuse(denied, "registration_moved")
        if (attempt.request.redirectUri !in client.redirects) refuse(denied, "redirect_not_registered")
    }

    private fun verified(
        attempt: BusinessAttempt,
        callback: BusinessCallback,
    ): Step<AuthorizeOutcome> {
        val code = callback.code ?: return Step.Refused(OauthError.ACCESS_DENIED, "upstream_refused")
        return parts.gated { operation -> requireCurrent(operation, attempt) }.then { entry ->
            val secrets =
                AttemptSecrets.decode(parts.signIn.sealer.open(attempt.upstreamSealed, AttemptSecrets.upstreamContext(attempt.id)))
            when (val verdict = parts.signIn.upstream.verify(entry.providerId, secrets, UpstreamAnswer(code, callback.issuer))) {
                is UpstreamVerdict.Refused -> Step.Refused(OauthError.ACCESS_DENIED, verdict.reason)
                is UpstreamVerdict.Unavailable -> Step.Unavailable(verdict.reason)
                is UpstreamVerdict.Verified -> parts.gated { operation -> settle(operation, attempt, verdict) }
            }
        }
    }

    /** The epochs, registration and entry the attempt began under, unchanged; for an added identity its intent and session too. */
    private fun requireCurrent(
        operation: BusinessOperation,
        attempt: BusinessAttempt,
    ): EntryPins {
        operation.epochs.requireSame(attempt.epochs.authorization, attempt.epochs.restore, OauthError.ACCESS_DENIED)
        val pins = requireNotNull(BusinessFlowPinsCodec.decode(attempt.pinsJson).entry) { "an attempt pins its entry" }
        val entry = people.requireEntry(pins, OauthError.ACCESS_DENIED).pins
        LinkPins.of(attempt)?.let { links.require(operation, it) }
        return entry
    }

    /** Completes the attempt with what the provider verified. If this does not commit, the attempt can never be completed. */
    private fun settle(
        operation: BusinessOperation,
        attempt: BusinessAttempt,
        verdict: UpstreamVerdict.Verified,
    ): AuthorizeOutcome {
        parts.holdInstallation()
        requireRegistered(attempt, OauthError.ACCESS_DENIED)
        val entry = requireCurrent(operation, attempt)
        if (!parts.signIn.attempts.complete(attempt.id, evidence.seal(attempt, verdict))) refuse(OauthError.ACCESS_DENIED, "attempt_spent")
        if (attempt.link == null) return issue(operation, attempt, entry, verdict)
        val state = parts.signIn.sealer.open(attempt.stateSealed, AttemptSecrets.stateContext(attempt.id))
        return AuthorizeOutcome.LinkCompleted(attempt.request.redirectUri, state)
    }

    private fun issue(
        operation: BusinessOperation,
        attempt: BusinessAttempt,
        entry: EntryPins,
        verdict: UpstreamVerdict.Verified,
    ): AuthorizeOutcome {
        val now = parts.grants.primaryNow()
        val link = parts.identity.findIdentityLinkByIssuerSubject(verdict.issuer, verdict.subject)
        val code = OpaqueSecrets.generate()
        val id = UUID.randomUUID()
        val codeEnd = now.plus(parts.signIn.limits.codeTtl)
        val holder: BusinessCodeHolder
        val expiresAt: Instant
        if (link != null) {
            people.requireUsable(link, entry.providerId, OauthError.ACCESS_DENIED)
            holder = BusinessCodeHolder.Linked(link.principalId, link.id, link.revision)
            expiresAt = codeEnd
        } else {
            val proof = onboardingEvidence(operation, attempt)
            holder = BusinessCodeHolder.Unbound(proof.id)
            expiresAt = minOf(codeEnd, proof.expiresAt)
        }
        parts.signIn.codes.insert(
            NewBusinessCode(
                id = id,
                codeDigest = OpaqueSecrets.codeDigest(code),
                attempt = attempt,
                holder = holder,
                pinsJson = BusinessFlowPinsCodec.encode(BusinessFlowPins(entry = entry, linkRevision = link?.revision)),
                createdAt = now,
                expiresAt = expiresAt,
            ),
        )
        audit(id, attempt, link?.principalId)
        val state = parts.signIn.sealer.open(attempt.stateSealed, AttemptSecrets.stateContext(attempt.id))
        return AuthorizeOutcome.Code(attempt.request.redirectUri, code, state)
    }

    /** Without a registered onboarding, and always outside a browser, an identity nobody linked is refused. */
    private fun onboardingEvidence(
        operation: BusinessOperation,
        attempt: BusinessAttempt,
    ): StoredEvidence {
        val open =
            attempt.request.origin != null && operation.active.onboarding.isRegistered(attempt.request.clientId, attempt.request.resource)
        if (!open) refuse(OauthError.ACCESS_DENIED, "identity_not_linked")
        val completed = requireNotNull(parts.signIn.attempts.find(attempt.id)) { "the attempt was completed in this transaction" }
        return evidence.storeForOnboarding(completed).orStop()
    }

    private fun audit(
        codeId: UUID,
        attempt: BusinessAttempt,
        principalId: UUID?,
    ) {
        parts.installation.appendAuditEvent(
            correlationId = codeId,
            action = CODE_ISSUED,
            scope = "business",
            outcome = AuditOutcome.ALLOWED.name,
            reasonCode = if (principalId == null) "managed_onboarding" else "linked",
            callerId = principalId?.toString(),
            subjectPrincipalId = principalId,
            detailsJson = """{"client_id":"${attempt.request.clientId}","code_id":"$codeId"}""",
        )
    }

    companion object {
        const val CODE_ISSUED = "business.oauth_code.issued"
        private const val OPERATION = "business_callback"
    }
}
