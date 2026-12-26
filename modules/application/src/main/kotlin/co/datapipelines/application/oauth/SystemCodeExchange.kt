package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.GrantEntryPin
import co.datapipelines.auth.oauth.OauthCodeState
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.OauthPurpose
import co.datapipelines.auth.oauth.OauthTrigger
import co.datapipelines.auth.oauth.OpaqueSecrets
import co.datapipelines.auth.oauth.OriginAuthorityRow
import co.datapipelines.auth.oauth.Pkce
import co.datapipelines.auth.oauth.PreparedIssuerKey
import co.datapipelines.auth.oauth.SystemCode
import co.datapipelines.auth.oauth.SystemGrantType
import co.datapipelines.auth.oauth.TokenOutcome
import co.datapipelines.auth.oauth.TokenRequest
import co.datapipelines.authorization.InteractiveClient
import co.datapipelines.authorization.InteractiveClientResolution
import co.datapipelines.authorization.SideClearance
import co.datapipelines.authorization.SystemActionPin
import co.datapipelines.authorization.SystemMintAuthority
import co.datapipelines.authorization.SystemSubject
import java.time.Instant
import java.util.UUID

/**
 * The ordinary code exchange of a public System client (#1239 §A.2). A code works once, for the client, return, resource and
 * verifier it was issued to. Presenting a spent one again with all of them right closes exactly the family it minted.
 */
internal class SystemCodeExchange(
    private val parts: SystemOauthParts,
    private val interactive: SystemInteractiveClients,
    private val mint: SystemMint,
    private val origins: SystemOrigins,
    private val ending: SystemFamilyEnd,
) {
    fun exchange(
        request: TokenRequest.Code,
        correlationId: String,
    ): Step<TokenOutcome.Issued> =
        parts.transactions.read { verifiedCode(request) }.then { code ->
            if (code.state == OauthCodeState.CONSUMED) replay(code, correlationId) else redeemOnce(code, correlationId)
        }

    private fun redeemOnce(
        code: SystemCode,
        correlationId: String,
    ): Step<TokenOutcome.Issued> {
        val step =
            parts.transactions.read { FirstKey(parts.keys.prepareFirst()) }.then { first ->
                parts.gated { active, clearance -> redeem(active, clearance, code, first.prepared) }
            }
        val lostRace = step is Step.Refused && step.reason == CODE_SPENT
        return if (lostRace) replay(code, correlationId) else step
    }

    private class FirstKey(
        val prepared: PreparedIssuerKey?,
    )

    /** Everything about the request that needs no lock. A wrong value never says which one it was. */
    private fun verifiedCode(request: TokenRequest.Code): SystemCode {
        val client = verifiedClient(request)
        val code = parts.codes.findByDigest(OpaqueSecrets.codeDigest(request.code)) ?: refuse(OauthError.INVALID_GRANT, "code_unknown")
        val bound =
            code.purpose == OauthPurpose.ORDINARY && code.clientId == client.clientId && code.redirectUri == request.redirectUri &&
                code.resource == request.resource && Pkce.matches(request.codeVerifier, code.codeChallenge)
        if (!bound) refuse(OauthError.INVALID_GRANT, "code_mismatch")
        val spent = code.state == OauthCodeState.CONSUMED
        if (!spent && (code.state != OauthCodeState.ISSUED || !code.current)) refuse(OauthError.INVALID_GRANT, "code_not_usable")
        return code
    }

    private fun verifiedClient(request: TokenRequest.Code): InteractiveClient =
        when (val read = interactive.read(request.clientId, request.resource)) {
            is InteractiveClientResolution.Resolved -> {
                read.client.takeIf { it.origin == request.origin } ?: refuse(OauthError.INVALID_REQUEST, "origin_mismatch")
            }

            is InteractiveClientResolution.Denied -> {
                refuse(
                    if (read.reason == SystemInteractiveClients.RESOURCE_MISMATCH) OauthError.INVALID_TARGET else OauthError.INVALID_CLIENT,
                    read.reason,
                )
            }

            is InteractiveClientResolution.Unavailable -> {
                unavailable(read.reason)
            }
        }

    private fun redeem(
        active: SystemOauthActivation,
        clearance: SideClearance,
        code: SystemCode,
        first: PreparedIssuerKey?,
    ): TokenOutcome.Issued {
        val denied = OauthError.INVALID_GRANT
        if (!parts.keys.openForMint(first)) unavailable("issuer_key_unavailable")
        SystemOauthParts.requireEpoch(clearance, code.authorizationEpoch, denied)
        val pins = SystemFlowPinsCodec.decode(code.pinsJson)
        val login = requireNotNull(pins.login) { "a code pins its login" }
        val entryPins = requireNotNull(pins.entry) { "a code pins its entry" }
        val ceremony = parts.checks.requireLiveSignIn(code.signIn, login, denied)
        val client = parts.checks.requireClient(code.clientId, code.clientIncarnation, active.ownerEpochs, denied)
        parts.checks.requireEntry(entryPins, denied)
        val member = SystemSubject.Member(code.signIn.memberId, code.signIn.ceremonyId, code.signIn.factorEpoch)
        val authority = active.access.resolveForMint(client, member, code.resource, code.workspaceId).orStop(denied)
        parts.checks.requireAdmission(authority, SystemMintRequest(client, member, code.workspaceId), denied)
        if (authority.admissionId != code.admissionId || authority.admissionRevision != pins.admissionRevision) {
            refuse(denied, "admission_moved")
        }
        val entry = GrantEntryPin(code.signIn, code.entryId, code.providerId)
        val now = parts.attempts.primaryNow()
        val live = origins.liveFor(entry, authority, surviving(pins.actions, authority), now, ceremony.expiresAt)
        if (live.isEmpty()) refuse(denied, "no_eligible_action")
        return write(code, pins, authority, entry, live.map { it.first } to live.map { it.second }, ceremony.expiresAt)
    }

    /** The actions the code was issued with that are still approved by the same grant at the same revision. */
    private fun surviving(
        pinned: List<SystemActionPin>,
        authority: SystemMintAuthority,
    ): List<SystemActionPin> = pinned.filter { it in authority.actions }

    private fun write(
        code: SystemCode,
        pins: SystemFlowPins,
        authority: SystemMintAuthority,
        entry: GrantEntryPin,
        live: Pair<List<SystemActionPin>, List<OriginAuthorityRow>>,
        signInEnd: Instant,
    ): TokenOutcome.Issued {
        val (actions, authorities) = live
        val issuedAt = SystemMint.tokenStart(parts.attempts.primaryNow())
        val expiresAt = SystemMint.tokenEnd(issuedAt, actions, OauthError.INVALID_GRANT, signInEnd, authority.expiresAt)
        val familyId = UUID.randomUUID()
        val type = SystemGrantType.AUTHORIZATION_CODE
        parts.grants.insertFamily(familyId, type, code.clientId, code.signIn.memberId, code.signIn, issuedAt, expiresAt)
        if (!parts.codes.consume(code.id, familyId)) refuse(OauthError.INVALID_GRANT, CODE_SPENT)
        return mint.write(
            SystemCredential(
                type = type,
                familyId = familyId,
                authority = authority,
                pins = pins.copy(actions = actions),
                authorizationEpoch = code.authorizationEpoch,
                issuedAt = issuedAt,
                expiresAt = expiresAt,
                codeId = code.id,
                entry = entry,
                origins = authorities,
            ),
        )
    }

    /**
     * A verified second presentation. The entry is checked again first, so an entry that ended gives nobody a way to act on
     * the family; then only that family closes. While its closure cannot be settled the answer stays retryable.
     */
    private fun replay(
        presented: SystemCode,
        correlationId: String,
    ): Step<TokenOutcome.Issued> {
        val minted =
            parts.transactions.read {
                val code = requireNotNull(parts.codes.find(presented.id)) { "a spent code outlives its grants" }
                val entry = requireNotNull(SystemFlowPinsCodec.decode(code.pinsJson).entry) { "a code pins its entry" }
                parts.checks.requireEntry(entry, OauthError.INVALID_GRANT)
                code.mintedFamilyId ?: refuse(OauthError.INVALID_GRANT, "code_not_usable")
            }
        return when (minted) {
            is Step.Refused -> {
                minted
            }

            is Step.Unavailable -> {
                minted
            }

            is Step.Done -> {
                when (val ended = ending.end(OauthTrigger.CODE_REPLAY, presented.id, minted.value, correlationId)) {
                    is Step.Done -> Step.Refused(OauthError.INVALID_GRANT, "code_replayed")
                    is Step.Refused -> ended
                    is Step.Unavailable -> ended
                }
            }
        }
    }

    private companion object {
        const val CODE_SPENT = "code_spent"
    }
}
