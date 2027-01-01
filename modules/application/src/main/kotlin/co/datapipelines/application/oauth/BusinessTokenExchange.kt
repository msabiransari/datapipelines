package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.BusinessConsentFamily
import co.datapipelines.auth.oauth.BusinessGrantType
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.StoredBusinessGrant
import co.datapipelines.auth.oauth.TokenOutcome
import co.datapipelines.auth.oauth.TokenRequest
import co.datapipelines.auth.oauth.VerifiedClientAssertion
import co.datapipelines.authorization.LockedDelegationConsent

/**
 * RFC 8693 for a Business delegation backend (#1239 §A.2/§A.3; client-administration R4). The backend proves its own key and
 * hands in the subject token of a person's confirmation that names it. What it gets speaks for that person, for the one
 * confirmed operation at the backend's own resource. It never lasts longer than the subject token and never exceeds the
 * session it was confirmed in.
 *
 * A decided refusal spends the assertion and an outage leaves it for the retry. The subject token itself is not spent:
 * until it expires or is replaced it may be exchanged again.
 */
internal class BusinessTokenExchange(
    private val parts: BusinessOauthParts,
    private val people: BusinessGrantHolders,
    private val selections: BusinessSelections,
    private val standing: BusinessDelegationStanding,
    private val mint: BusinessMint,
) {
    fun exchange(
        request: TokenRequest.Exchange,
        correlationId: String,
    ): Step<TokenOutcome.Issued> =
        parts.transactions.read { prove(request) }.then { backend ->
            val step = decide(request, backend, correlationId)
            if (step is Step.Refused) parts.transactions.run { parts.revocable.spend(backend) }.then { step } else step
        }

    private fun prove(request: TokenRequest.Exchange): VerifiedClientAssertion {
        val assertion =
            parts.backendAssertions.verify(request.assertion, parts.endpoints.token, parts.grants.primaryNow())
                ?: refuse(OauthError.INVALID_CLIENT, "client_not_authenticated")
        if (request.clientId != null && request.clientId != assertion.clientId) refuse(OauthError.INVALID_CLIENT, "client_id_mismatch")
        val client =
            parts.delegations.findClient(assertion.clientId)?.takeIf { it.live }
                ?: refuse(OauthError.INVALID_CLIENT, "client_not_active")
        if (client.audience != request.resource) refuse(OauthError.INVALID_TARGET, "resource_mismatch")
        if (request.workspaceId != null) refuse(OauthError.INVALID_REQUEST, "workspace_selector_not_allowed")
        return assertion
    }

    /** The subject token as its family, session and person stand now; found by its signature and judged under the locks. */
    private class Asked(
        val subject: StoredBusinessGrant,
        val pins: BusinessFlowPins,
        val consent: LockedDelegationConsent,
    )

    private fun decide(
        request: TokenRequest.Exchange,
        backend: VerifiedClientAssertion,
        correlationId: String,
    ): Step<TokenOutcome.Issued> =
        parts.transactions.read { requireAsked(request, backend) }.then { asked ->
            selections
                .choose(asked.subject.row.assignmentId) { operation ->
                    operation.epochs.requireSame(asked.subject.row.authorizationEpoch, asked.subject.row.restoreEpoch, DENIED)
                    people.requirePerson(asked.subject.row, asked.pins)
                }.then { choice ->
                    parts.transactions.read { PreparedAuthority(choice, parts.keys.prepareFirst()) }.then { prepared ->
                        parts.gated { operation -> issue(operation, asked, backend, prepared, correlationId) }
                    }
                }
        }

    /** The confirmation names this very backend; another backend's subject token is worth nothing here. */
    private fun requireAsked(
        request: TokenRequest.Exchange,
        backend: VerifiedClientAssertion,
    ): Asked {
        val subject = parts.stored.requireStored(request.subjectToken, parts.endpoints.token)
        if (subject.row.type != BusinessGrantType.DELEGATION_SUBJECT) refuse(DENIED, "not_a_subject_token")
        val pins = BusinessFlowPinsCodec.decode(subject.row.pinsJson)
        val consent = requireNotNull(pins.delegation) { "a subject token pins its confirmation" }
        if (consent.delegationClientId != backend.clientId) refuse(DENIED, "subject_of_another_backend")
        if (consent.targetAudience != request.resource) refuse(OauthError.INVALID_TARGET, "resource_mismatch")
        val scope = if (subject.row.tenantId == null) BUSINESS else TENANT
        if (request.scope != null && request.scope != scope) refuse(OauthError.INVALID_SCOPE, "scope_not_confirmed")
        return Asked(subject, pins, consent)
    }

    private fun issue(
        operation: BusinessOperation,
        asked: Asked,
        assertion: VerifiedClientAssertion,
        prepared: PreparedAuthority,
        correlationId: String,
    ): TokenOutcome.Issued {
        parts.requireSigner(prepared.firstKey)
        val row = asked.subject.row
        val consent = asked.consent
        operation.epochs.requireSame(row.authorizationEpoch, row.restoreEpoch, DENIED)
        val backend = standing.requireBackend(operation, consent, DENIED)
        if (backend.key.kid != assertion.kid || backend.key.revision != assertion.keyRevision) refuse(DENIED, "key_not_confirmed")
        val person = people.requirePerson(row, asked.pins)
        val confirmed = selections.confirm(operation, person, prepared.choice, DENIED, row.assignmentId)
        val selected = confirmed.eligible.singleOrNull() ?: refuse(DENIED, confirmed.absent ?: "not_eligible")
        if (selected.authority.pins != asked.pins.authority) refuse(DENIED, "original_pins_changed")
        backend.requireScope(selected.authority.scope, DENIED)
        standing.requireUnmoved(operation, consent, DENIED)
        requireCurrentSubject(asked.subject, standing.requireFamily(consent, DENIED))
        if (!parts.revocable.spend(assertion)) refuse(OauthError.INVALID_CLIENT, "assertion_replayed")
        val issuedAt = SystemMint.tokenStart(parts.grants.primaryNow())
        val end = earliestEnd(row.expiresAt, selected.until, selected.authority.validUntil, consent.expiresAt, backend.end)
        val minted =
            mint.write(
                BusinessCredential(
                    type = BusinessGrantType.TOKEN_EXCHANGE,
                    familyId = row.familyId,
                    authority = selected.authority,
                    audience = consent.targetAudience,
                    pins = asked.pins.copy(eligibleUntil = selected.until, clientKeyRevision = assertion.keyRevision),
                    epochs = operation.epochs,
                    issuedAt = issuedAt,
                    expiresAt = BusinessMint.tokenEnd(issuedAt, DENIED, end),
                    correlationId = correlationId,
                    clientKid = assertion.kid,
                    signIn = row.signIn,
                    delegation = row.delegation?.copy(parentGrantId = row.id),
                ),
            )
        return TokenOutcome.Issued(assertion.clientId, minted.value, minted.seconds, minted.scope, exchanged = true)
    }

    /** The one subject token of the family's current generation, judged again under the family's lock. */
    private fun requireCurrentSubject(
        subject: StoredBusinessGrant,
        family: BusinessConsentFamily,
    ) {
        val now = parts.grants.findForShare(subject.row.id) ?: refuse(DENIED, "grant_missing")
        if (!now.usable || now.revision != subject.revision) refuse(DENIED, "grant_ended")
        val current = family.subjectTokenId == subject.row.id && family.generation == subject.row.delegation?.generation
        if (!current) refuse(DENIED, "generation_replaced")
        if (parts.keys.pinOf(subject.row.signingKeyId)?.stands != true) refuse(DENIED, "issuer_key_withdrawn")
    }

    private companion object {
        val DENIED = OauthError.INVALID_GRANT
        const val BUSINESS = "business"
        const val TENANT = "tenant"
    }
}
