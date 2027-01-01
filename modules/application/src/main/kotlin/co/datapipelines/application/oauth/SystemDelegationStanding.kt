package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.GrantEntryPin
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.OriginAuthorityRow
import co.datapipelines.auth.oauth.SignInPin
import co.datapipelines.auth.oauth.SystemConsentFamily
import co.datapipelines.authorization.EntryPins
import co.datapipelines.authorization.LockedSystemConsent
import co.datapipelines.authorization.SystemConsentDecision
import co.datapipelines.authorization.SystemDelegationParty
import co.datapipelines.authorization.SystemMintAuthority
import co.datapipelines.authorization.SystemSubject
import java.time.Instant

/** The member's own side of a delegation: the sign-in with its evidence and the entry it came through. */
internal class DelegatingSignIn(
    val login: LoginEvidence,
    val entry: EntryPins,
)

/** Everything one confirmation rests on, live and held until the caller's transaction ends. */
internal class LiveDelegation(
    val consent: LockedSystemConsent,
    val origin: SystemMintAuthority,
    val backend: SystemMintAuthority,
    val authority: OriginAuthorityRow,
    val family: SystemConsentFamily,
    signInEnd: Instant,
) {
    /** The earliest end of any part. A credential of this confirmation never outlives it, whichever part comes first. */
    val end: Instant =
        earliestEnd(
            consent.expiresAt,
            signInEnd,
            family.expiresAt,
            origin.expiresAt,
            backend.expiresAt,
            consent.origin.action.expiresAt,
            consent.backend.action.expiresAt,
        )

    /** The sign-in and entry a credential of this confirmation keeps. */
    fun entryPin(entry: EntryPins) = GrantEntryPin(consent.member.pin(), entry.entryId, entry.providerId)
}

/**
 * Checks a member's confirmation again before anything is issued under it (#1239 §A.2; client-administration R4). Both
 * applications must still be allowed the confirmed action for this member, the member's own access through the first one must
 * not have ended, and the confirmation itself must be exactly the one that was reviewed. The caller holds the System
 * registry; the locks follow the order of [SystemMintChecks], then the originating authority, then its family.
 */
internal class SystemDelegationStanding(
    private val parts: SystemOauthParts,
) {
    fun requireLive(
        active: SystemOauthActivation,
        consent: LockedSystemConsent,
        signIn: DelegatingSignIn,
        denied: OauthError,
    ): LiveDelegation {
        val pin = consent.member.pin()
        val ceremony = parts.checks.requireLiveSignIn(pin, signIn.login, denied)
        parts.checks.requireProvider(signIn.login, signIn.entry, denied)
        val origin = requireParty(active, consent, consent.origin, denied)
        val backend = requireParty(active, consent, consent.backend, denied)
        parts.checks.requireEntry(signIn.entry, denied)
        requireBackendKey(consent, denied)
        requireUnmoved(active, consent, denied)
        val authority = requireOrigin(consent, signIn.entry, denied)
        val family = parts.confirmations.findForUpdate(consent.familyId)?.takeIf { it.live } ?: refuse(denied, "confirmation_over")
        if (!family.belongsTo(consent)) refuse(denied, "confirmation_family_mismatch")
        val live = LiveDelegation(consent, origin, backend, authority, family, ceremony.expiresAt)
        if (!live.end.isAfter(parts.attempts.primaryNow())) refuse(denied, "authority_expired")
        return live
    }

    /** One application of the confirmation: the same registration and admission, still allowed the same approved action. */
    private fun requireParty(
        active: SystemOauthActivation,
        consent: LockedSystemConsent,
        party: SystemDelegationParty,
        denied: OauthError,
    ): SystemMintAuthority {
        val client = parts.checks.requireClient(party.clientId, party.incarnation, active.ownerEpochs, denied)
        val workspace = consent.selectors.workspaceId
        val authority = active.access.resolveForMint(client, consent.member, consent.audience, workspace).orStop(denied)
        parts.checks.requireAdmission(authority, SystemMintRequest(client, consent.member, workspace), denied)
        val same =
            client.resource == consent.audience && authority.admissionId == party.admissionId &&
                authority.admissionRevision == party.admissionRevision
        if (!same) refuse(denied, "admission_moved")
        if (party.action !in authority.actions) refuse(denied, "action_not_approved")
        return authority
    }

    fun requireBackendKey(
        consent: LockedSystemConsent,
        denied: OauthError,
    ) {
        val key = parts.credentials.findDelegationKeyForShare(consent.backend.clientId, consent.selectors.kid)
        if (key == null || !key.usable || key.revision != consent.backendKeyRevision) refuse(denied, "client_key_retired")
    }

    /** The confirmation as its registry holds it now, which must be what this flow has pinned, all of it. */
    fun requireUnmoved(
        active: SystemOauthActivation,
        consent: LockedSystemConsent,
        denied: OauthError,
    ) {
        when (val now = active.consents.current(consent.authorizationId)) {
            is SystemConsentDecision.Live -> if (now.consent != consent) refuse(denied, "confirmation_moved")
            is SystemConsentDecision.Denied -> refuse(denied, now.reason)
            is SystemConsentDecision.Unavailable -> unavailable(now.reason)
        }
    }

    private fun requireOrigin(
        consent: LockedSystemConsent,
        entry: EntryPins,
        denied: OauthError,
    ): OriginAuthorityRow {
        val authority = parts.confirmations.originForShare(consent.originAuthorityId, consent.originAuthorityRevision)
        val same = authority != null && authority.live && authority.actionGrantId == consent.origin.action.grantId
        if (!same || authority.action != consent.selectors.action) refuse(denied, "originating_authority_ended")
        if (parts.confirmations.entryOfOrigin(authority.id) != entry.entryId) refuse(denied, "entry_mismatch")
        return authority
    }

    private fun SystemConsentFamily.belongsTo(consent: LockedSystemConsent): Boolean {
        val confirmation = authorizationId == consent.authorizationId && authorizationRevision == consent.authorizationRevision
        val clients = originClientId == consent.origin.clientId && backendClientId == consent.backend.clientId
        return confirmation && clients && authorityId == consent.originAuthorityId && signIn == consent.member.pin()
    }
}

internal fun SystemSubject.Member.pin() = SignInPin(userId, ceremonyId, factorEpoch, revocationEpoch)

/** The member a sign-in record speaks for, with the account the record holds copied as it is. */
internal fun SignInPin.member() = SystemSubject.Member(memberId, ceremonyId, factorEpoch, revocationEpoch)
