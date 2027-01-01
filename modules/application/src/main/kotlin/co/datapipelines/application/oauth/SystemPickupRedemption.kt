package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.GrantDelegationPin
import co.datapipelines.auth.oauth.OauthCodeState
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.OauthPurpose
import co.datapipelines.auth.oauth.OpaqueSecrets
import co.datapipelines.auth.oauth.Pkce
import co.datapipelines.auth.oauth.PreparedIssuerKey
import co.datapipelines.auth.oauth.SystemCode
import co.datapipelines.auth.oauth.SystemGrantType
import co.datapipelines.auth.oauth.TokenOutcome
import co.datapipelines.auth.oauth.TokenRequest
import co.datapipelines.authorization.SideClearance

/**
 * The redemption of a pickup code (#1239 §A.2; client-administration R4 step 3). It replaces the confirmation's generation
 * and returns its one subject token, which only the backend's exchange accepts.
 *
 * A pickup code works once and is never answered twice. Presenting a spent one ends nothing: the confirmation belongs to
 * the member, and an application that lost the reply starts a new pickup.
 */
internal class SystemPickupRedemption(
    private val parts: SystemOauthParts,
    private val interactive: SystemInteractiveClients,
    private val mint: SystemMint,
    private val standing: SystemDelegationStanding,
) {
    fun redeem(request: TokenRequest.Pickup): Step<TokenOutcome.Subject> =
        parts.transactions.read { Presented(verifiedCode(request), parts.keys.prepareFirst()) }.then { presented ->
            parts.gated { active, clearance -> redeem(active, clearance, presented) }
        }

    private class Presented(
        val code: SystemCode,
        val first: PreparedIssuerKey?,
    )

    private fun verifiedCode(request: TokenRequest.Pickup): SystemCode {
        val client = interactive.requireRedeemer(request.clientId, request.resource, request.origin)
        val code = parts.codes.findByDigest(OpaqueSecrets.codeDigest(request.code)) ?: refuse(DENIED, "code_unknown")
        val bound =
            code.purpose == OauthPurpose.SYSTEM_DELEGATION_PICKUP && code.clientId == client.clientId &&
                code.redirectUri == request.redirectUri && code.resource == request.resource &&
                Pkce.matches(request.codeVerifier, code.codeChallenge)
        if (!bound) refuse(DENIED, "code_mismatch")
        if (code.state != OauthCodeState.ISSUED || !code.current) refuse(DENIED, "code_not_usable")
        return code
    }

    private fun redeem(
        active: SystemOauthActivation,
        clearance: SideClearance,
        presented: Presented,
    ): TokenOutcome.Subject {
        val code = presented.code
        if (!parts.keys.openForMint(presented.first)) unavailable("issuer_key_unavailable")
        SystemOauthParts.requireEpoch(clearance, code.authorizationEpoch, DENIED)
        val pins = SystemFlowPinsCodec.decode(code.pinsJson)
        val login = requireNotNull(pins.login) { "a code pins its login" }
        val entry = requireNotNull(pins.entry) { "a code pins its entry" }
        val consent = requireNotNull(pins.delegation) { "a pickup code pins its confirmation" }
        val live = standing.requireLive(active, consent, DelegatingSignIn(login, entry), DENIED)
        if (!parts.codes.consumePickup(code.id)) refuse(DENIED, "code_spent")
        val issuedAt = SystemMint.tokenStart(parts.attempts.primaryNow())
        val expiresAt = SystemMint.tokenEnd(issuedAt, pins.actions, DENIED, live.end)
        val generation = live.family.generation + 1
        val token =
            mint.sign(
                SystemCredential(
                    type = SystemGrantType.DELEGATION_SUBJECT,
                    familyId = live.family.id,
                    authority = live.origin,
                    pins = pins,
                    authorizationEpoch = code.authorizationEpoch,
                    issuedAt = issuedAt,
                    expiresAt = expiresAt,
                    codeId = code.id,
                    entry = live.entryPin(entry),
                    origins = listOf(live.authority),
                    audience = parts.endpoints.token,
                    delegation = GrantDelegationPin(generation, subjectTokenId = null),
                ),
            )
        check(parts.confirmations.advance(live.family.id, live.family.generation, token.grantId)) { "the family is held" }
        return TokenOutcome.Subject(token.value, expiresAt, generation)
    }

    private companion object {
        val DENIED = OauthError.INVALID_GRANT
    }
}
