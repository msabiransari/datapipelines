package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.BusinessCode
import co.datapipelines.auth.oauth.BusinessCodeHolder
import co.datapipelines.auth.oauth.BusinessGrantType
import co.datapipelines.auth.oauth.BusinessResourceTokens
import co.datapipelines.auth.oauth.NewCodeFamily
import co.datapipelines.auth.oauth.OauthCodeState
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.OauthTrigger
import co.datapipelines.auth.oauth.OpaqueSecrets
import co.datapipelines.auth.oauth.OpeningGrantRow
import co.datapipelines.auth.oauth.Pkce
import co.datapipelines.auth.oauth.PreparedIssuerKey
import co.datapipelines.auth.oauth.TokenOutcome
import co.datapipelines.auth.oauth.TokenRequest
import java.time.Duration
import java.util.UUID

/** The person a code, an opening grant or a session was issued for, read again under everything it stays pinned to. */
internal fun BusinessPeople.requireHolder(
    parts: BusinessOauthParts,
    operation: BusinessOperation,
    code: BusinessCode,
    denied: OauthError,
): BusinessPerson {
    operation.epochs.requireSame(code.epochs.authorization, code.epochs.restore, denied)
    val holder = code.holder as? BusinessCodeHolder.Linked ?: refuse(denied, "identity_not_linked")
    parts.requireInteractive(code.request.clientId, code.request.resource, denied)
    return require(BusinessFlowPinsCodec.decode(code.pinsJson), holder.principalId, holder.identityLinkId, denied)
}

/**
 * The code exchange of a Business application (#1239 §A.2, step 2). A browser gets only a credential that opens one session,
 * and no cookie. A native application gets its resource grant at once, on a session it never sees a locator of. A spent
 * code presented again with everything right closes the one family it minted.
 */
internal class BusinessCodeExchange(
    private val parts: BusinessOauthParts,
    private val people: BusinessPeople,
    private val selections: BusinessSelections,
    private val native: BusinessNativeGrant,
    private val ending: OauthFamilyEnd,
) {
    fun exchange(
        request: TokenRequest.Code,
        correlationId: String,
    ): Step<TokenOutcome.Issued> =
        parts.transactions.read { verifiedCode(request) }.then { code ->
            if (code.state == OauthCodeState.CONSUMED) return replay(code, correlationId)
            val step = if (code.request.origin != null) browser(code) else native(code, correlationId)
            if (step is Step.Refused && step.reason == CODE_SPENT) replay(code, correlationId) else step
        }

    /** Everything about the request that needs no lock. A wrong value never says which one it was. */
    private fun verifiedCode(request: TokenRequest.Code): BusinessCode {
        val client = parts.requireInteractive(request.clientId, request.resource, OauthError.INVALID_CLIENT)
        if (client.origin != request.origin) refuse(OauthError.INVALID_REQUEST, "origin_mismatch")
        val code = parts.signIn.codes.findByDigest(OpaqueSecrets.codeDigest(request.code)) ?: refuse(DENIED, "code_unknown")
        val pinned = code.request
        val sameRequest = pinned.clientId == client.clientId && pinned.redirectUri == request.redirectUri && pinned.origin == client.origin
        val verified = pinned.codeChallenge?.let { Pkce.matches(request.codeVerifier, it) } == true
        if (!sameRequest || pinned.resource != request.resource || !verified) {
            refuse(DENIED, "code_mismatch")
        }
        val spent = code.state == OauthCodeState.CONSUMED
        if (!spent && (code.state != OauthCodeState.ISSUED || !code.current)) refuse(DENIED, "code_not_usable")
        return code
    }

    private fun browser(code: BusinessCode): Step<TokenOutcome.Issued> =
        parts.gated { operation ->
            parts.holdInstallation()
            val principalId = requireBearer(operation, code)
            val now = parts.grants.primaryNow()
            val expiresAt = now.plus(OPENING)
            val familyId = UUID.randomUUID()
            parts.grants.insertCodeFamily(NewCodeFamily(familyId, code.request.clientId, principalId, null, now, expiresAt))
            if (!parts.signIn.codes.consume(code.id, familyId)) refuse(DENIED, CODE_SPENT)
            val value = OPENING_PREFIX + OpaqueSecrets.generate()
            parts.signIn.openings.insert(
                OpeningGrantRow(
                    id = UUID.randomUUID(),
                    codeId = code.id,
                    familyId = familyId,
                    clientId = code.request.clientId,
                    origin = requireNotNull(code.request.origin) { "a browser code has an origin" },
                    audience = code.request.resource,
                    principalId = principalId,
                    restoreEpoch = operation.epochs.restore,
                    createdAt = now,
                    expiresAt = expiresAt,
                ),
                grantDigest = OpaqueSecrets.openingDigest(value),
                browserDigest = code.browserDigest,
            )
            TokenOutcome.Issued(code.request.clientId, value, OPENING.seconds, BusinessResourceTokens.SESSION_SCOPE)
        }

    /** The person of a linked code, or null for a verified identity whose evidence and onboarding still stand. */
    private fun requireBearer(
        operation: BusinessOperation,
        code: BusinessCode,
    ): UUID? {
        val holder = code.holder
        if (holder is BusinessCodeHolder.Unbound) {
            people.requireUnbound(operation, code, holder.evidenceProofId, DENIED)
            return null
        }
        return people.requireHolder(parts, operation, code, DENIED).principalId
    }

    private fun native(
        code: BusinessCode,
        correlationId: String,
    ): Step<TokenOutcome.Issued> =
        selections.choose { operation -> people.requireHolder(parts, operation, code, DENIED) }.then { choice ->
            parts.transactions.read { FirstKey(parts.keys.prepareFirst()) }.then { first ->
                parts.gated { operation ->
                    parts.requireSigner(first.prepared)
                    val person = people.requireHolder(parts, operation, code, DENIED)
                    val confirmed = selections.confirm(operation, person, choice, DENIED)
                    if (confirmed.eligible.size > 1) refuse(DENIED, "selection_ambiguous")
                    val selected = confirmed.eligible.singleOrNull() ?: refuse(DENIED, confirmed.absent ?: "no_assignment")
                    native.write(operation, NativeSignIn(code, person, selected, correlationId))
                }
            }
        }

    private class FirstKey(
        val prepared: PreparedIssuerKey?,
    )

    /**
     * A verified second presentation. The entry is checked again first, so an entry that ended gives nobody a way to act on
     * the family; then only that family closes, and with it the opening grant or the session it led to.
     */
    private fun replay(
        presented: BusinessCode,
        correlationId: String,
    ): Step<TokenOutcome.Issued> =
        parts.transactions
            .read {
                val code = requireNotNull(parts.signIn.codes.find(presented.id)) { "a spent code outlives its grants" }
                val entry = requireNotNull(BusinessFlowPinsCodec.decode(code.pinsJson).entry) { "a code pins its entry" }
                people.requireEntry(entry, DENIED)
                code.mintedFamilyId ?: refuse(DENIED, "code_not_usable")
            }.then { familyId -> ending.end(OauthTrigger.CODE_REPLAY, presented.id, familyId, correlationId) }
            .then { Step.Refused(DENIED, "code_replayed") }

    companion object {
        const val CODE_SPENT = "code_spent"
        const val OPENING_PREFIX = "dpa_open_"

        /** No opening credential lives longer than this. */
        val OPENING: Duration = Duration.ofSeconds(60)
        private val DENIED = OauthError.INVALID_GRANT
    }
}

/** A native code with the person and the one selection it was confirmed for. */
internal class NativeSignIn(
    val code: BusinessCode,
    val person: BusinessPerson,
    val selected: EligibleAuthority,
    val correlationId: String,
)

/** Writes a native sign-in: a session without a browser, its family and the first resource grant, together. */
internal class BusinessNativeGrant(
    private val parts: BusinessOauthParts,
    private val writer: OAuthBrowserSessionWriter,
    private val mint: BusinessMint,
) {
    fun write(
        operation: BusinessOperation,
        signIn: NativeSignIn,
    ): TokenOutcome.Issued {
        val code = signIn.code
        val session = writer.insertNative(operation, signIn.person, signIn.selected)
        val familyId = UUID.randomUUID()
        val clientId = code.request.clientId
        parts.grants.insertCodeFamily(
            NewCodeFamily(familyId, clientId, signIn.person.principalId, session.sid, session.createdAt, session.expiresAt),
        )
        if (!parts.signIn.codes.consume(code.id, familyId)) refuse(OauthError.INVALID_GRANT, BusinessCodeExchange.CODE_SPENT)
        val source = SessionGrantSource(BusinessGrantType.AUTHORIZATION_CODE, session, familyId, code.id, signIn.correlationId)
        val minted = mint.write(source.credential(operation, signIn.person, signIn.selected, parts.grants.primaryNow()))
        return TokenOutcome.Issued(clientId, minted.value, minted.seconds, minted.scope)
    }
}
