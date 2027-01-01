package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.GrantDelegationPin
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.PreparedIssuerKey
import co.datapipelines.auth.oauth.StoredSystemGrant
import co.datapipelines.auth.oauth.SystemGrantType
import co.datapipelines.auth.oauth.TokenOutcome
import co.datapipelines.auth.oauth.TokenRequest
import co.datapipelines.auth.oauth.VerifiedClientAssertion
import co.datapipelines.authorization.LockedSystemConsent
import co.datapipelines.authorization.SideClearance
import co.datapipelines.authorization.SystemGrantScope

/**
 * RFC 8693 for a confidential delegation backend (#1239 §A.2; client-administration R4 step 4). The backend proves its own
 * key and hands in the subject token of a member's confirmation that names it. What it gets is the backend's credential for
 * that one member and operation: it never lasts longer than the subject token and ends with everything that one rests on.
 *
 * As for a service, a decided refusal spends the assertion and an outage leaves it for the retry. The subject token itself
 * is not spent: until it expires or is replaced it may be exchanged again.
 */
internal class SystemTokenExchange(
    private val parts: SystemOauthParts,
    private val mint: SystemMint,
    private val standing: SystemDelegationStanding,
) {
    fun exchange(request: TokenRequest.Exchange): Step<TokenOutcome.Issued> =
        parts.transactions.read { Backend(prove(request), parts.keys.prepareFirst()) }.then { backend ->
            val step = parts.gated { active, clearance -> issue(active, clearance, request, backend) }
            if (step is Step.Refused) parts.transactions.run { spend(backend.assertion) }.then { step } else step
        }

    private class Backend(
        val assertion: VerifiedClientAssertion,
        val first: PreparedIssuerKey?,
    )

    private fun prove(request: TokenRequest.Exchange): VerifiedClientAssertion {
        val assertion =
            parts.backendAssertions.verify(request.assertion, parts.endpoints.token, parts.attempts.primaryNow())
                ?: refuse(OauthError.INVALID_CLIENT, "client_not_authenticated")
        if (request.clientId != null && request.clientId != assertion.clientId) refuse(OauthError.INVALID_CLIENT, "client_id_mismatch")
        val client =
            parts.clients.find(assertion.clientId)?.takeIf { it.state == SystemMintChecks.ACTIVE && it.kind == DELEGATION }
                ?: refuse(OauthError.INVALID_CLIENT, "client_not_active")
        if (client.resource != request.resource) refuse(OauthError.INVALID_TARGET, SystemInteractiveClients.RESOURCE_MISMATCH)
        SystemMintChecks.requireScope(request.scope, SystemGrantScope.WORKSPACE)
        return assertion
    }

    private fun issue(
        active: SystemOauthActivation,
        clearance: SideClearance,
        request: TokenRequest.Exchange,
        backend: Backend,
    ): TokenOutcome.Issued {
        if (!parts.keys.openForMint(backend.first)) unavailable("issuer_key_unavailable")
        val subject = parts.stored.requireStored(request.subjectToken, parts.endpoints.token)
        if (subject.row.type != SystemGrantType.DELEGATION_SUBJECT) refuse(DENIED, "not_a_subject_token")
        SystemOauthParts.requireEpoch(clearance, subject.row.authorizationEpoch, DENIED)
        val pins = SystemFlowPinsCodec.decode(subject.row.pinsJson)
        val login = requireNotNull(pins.login) { "a member's grant pins its login" }
        val entry = requireNotNull(pins.entry) { "a member's grant pins its entry" }
        val consent = requireNotNull(pins.delegation) { "a subject token pins its confirmation" }
        requireAsked(request, backend.assertion, consent)
        val live = standing.requireLive(active, consent, DelegatingSignIn(login, entry), DENIED)
        requireCurrentSubject(subject, live)
        if (!spend(backend.assertion)) refuse(OauthError.INVALID_CLIENT, "assertion_replayed")
        val actions = listOf(consent.backend.action)
        val issuedAt = SystemMint.tokenStart(parts.attempts.primaryNow())
        return mint.write(
            SystemCredential(
                type = SystemGrantType.TOKEN_EXCHANGE,
                familyId = live.family.id,
                authority = live.backend,
                pins =
                    pins.copy(
                        admissionRevision = live.backend.admissionRevision,
                        actions = actions,
                        clientKeyRevision = backend.assertion.keyRevision,
                    ),
                authorizationEpoch = clearance.epoch,
                issuedAt = issuedAt,
                expiresAt = SystemMint.tokenEnd(issuedAt, actions, DENIED, subject.row.expiresAt, live.end),
                entry = live.entryPin(entry),
                origins = listOf(live.authority),
                delegation = GrantDelegationPin(live.family.generation, subject.row.id),
                clientKid = backend.assertion.kid,
            ),
        )
    }

    /** The confirmation names this very backend and key; another backend's subject token is worth nothing here. */
    private fun requireAsked(
        request: TokenRequest.Exchange,
        assertion: VerifiedClientAssertion,
        consent: LockedSystemConsent,
    ) {
        val named =
            consent.backend.clientId == assertion.clientId && consent.selectors.kid == assertion.kid &&
                consent.backendKeyRevision == assertion.keyRevision
        if (!named) refuse(DENIED, "subject_of_another_backend")
        if (request.resource != consent.audience) refuse(OauthError.INVALID_TARGET, SystemInteractiveClients.RESOURCE_MISMATCH)
        if (request.workspaceId != null && request.workspaceId != consent.selectors.workspaceId) refuse(DENIED, "workspace_mismatch")
    }

    /** The one subject token of the family's current generation, judged again under the family's lock. */
    private fun requireCurrentSubject(
        subject: StoredSystemGrant,
        live: LiveDelegation,
    ) {
        val now = parts.grants.findForShare(subject.row.id) ?: refuse(DENIED, "grant_missing")
        if (!now.usable || now.revision != subject.revision) refuse(DENIED, "grant_ended")
        val current = live.family.subjectTokenId == subject.row.id && live.family.generation == subject.row.delegation?.generation
        if (!current) refuse(DENIED, "generation_replaced")
        if (parts.keys.pinOf(subject.row.signingKeyId)?.stands != true) refuse(DENIED, "issuer_key_withdrawn")
    }

    private fun spend(assertion: VerifiedClientAssertion): Boolean =
        parts.spentAssertions.consumeAssertion(assertion.clientId, assertion.jtiDigest, assertion.expiresAt)

    private companion object {
        const val DELEGATION = "delegation"
        val DENIED = OauthError.INVALID_GRANT
    }
}
