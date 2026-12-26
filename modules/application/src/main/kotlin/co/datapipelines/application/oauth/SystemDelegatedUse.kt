package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.StoredSystemGrant
import co.datapipelines.auth.oauth.SystemGrantRow
import co.datapipelines.auth.oauth.SystemGrantType
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.LockedSystemConsent
import co.datapipelines.authorization.SystemActionPin
import co.datapipelines.authorization.SystemGrantDelegation
import co.datapipelines.authorization.SystemSubject
import co.datapipelines.authorization.SystemUseDecision
import java.time.Instant
import java.util.UUID

/** What stands behind a use by a delegated backend beside the backend's own credential. */
internal class DelegatedUse(
    val delegation: SystemGrantDelegation,
    /** The member's own approved action through the application they signed in to. */
    val originAction: SystemActionPin,
    val fenceTargets: Set<FenceTarget>,
)

/**
 * The member's half of a delegated use (#1239 §A.2; client-administration R4 step 4). A backend's credential works only for
 * the one confirmed operation, and only while the application the member confirmed it from could still do the same thing
 * itself: its registration, admission and approved action are judged as for a use of its own.
 */
internal class SystemDelegatedUse(
    private val parts: SystemOauthParts,
    private val standing: SystemDelegationStanding,
) {
    fun judge(
        active: SystemOauthActivation,
        use: GrantUse,
        subject: SystemSubject,
        now: Instant,
    ): DelegatedUse {
        val grant = use.stored.row
        val pinned = requireNotNull(grant.delegation) { "a delegated grant names its generation" }
        val consent = requireNotNull(SystemFlowPinsCodec.decode(grant.pinsJson).delegation) { "a delegated grant pins its confirmation" }
        if (!consent.selectors.covers(use.target, use.action)) refuse(SystemGrantJudge.UNCOVERED, "operation_not_confirmed")
        if (!consent.expiresAt.isAfter(now)) refuse(SystemGrantJudge.DEAD, "confirmation_over")
        if (use.stored.familyGeneration != pinned.generation) refuse(SystemGrantJudge.DEAD, "generation_replaced")
        standing.requireBackendKey(consent, SystemGrantJudge.DEAD)
        standing.requireUnmoved(active, consent, SystemGrantJudge.DEAD)
        val parent = requireParent(requireNotNull(pinned.subjectTokenId) { "an exchanged grant names its subject token" })
        val decision = requireOriginAllows(active, parent, consent, subject, use, now)
        val delegation = SystemGrantDelegation(consent, pinned.generation)
        return DelegatedUse(delegation, decision.action, decision.fenceTargets)
    }

    private fun requireParent(id: UUID): StoredSystemGrant {
        val parent = parts.grants.find(id)?.takeIf { it.active } ?: refuse(SystemGrantJudge.DEAD, "subject_token_ended")
        check(parent.row.type == SystemGrantType.DELEGATION_SUBJECT) { "an exchange starts from a subject token" }
        if (parts.keys.pinOf(parent.row.signingKeyId)?.stands != true) refuse(SystemGrantJudge.DEAD, "issuer_key_withdrawn")
        return parent
    }

    @Suppress("LongParameterList") // one use, judged against the other half of its confirmation
    private fun requireOriginAllows(
        active: SystemOauthActivation,
        parent: StoredSystemGrant,
        consent: LockedSystemConsent,
        subject: SystemSubject,
        use: GrantUse,
        now: Instant,
    ): SystemUseDecision.Allowed {
        val row: SystemGrantRow = parent.row
        val client = parts.checks.requireClient(row.clientId, row.clientIncarnation, active.ownerEpochs, SystemGrantJudge.DEAD)
        val same = client.resource == consent.audience && client.ownerUserId == row.ownerUserId && client.ownerEpoch == row.ownerEpoch
        if (!same) refuse(SystemGrantJudge.DEAD, "client_registration_replaced")
        parts.checks.requireStoredAdmission(row, subject, SystemGrantJudge.DEAD)
        val lineage = SystemGrantJudge.lineageOf(row, client, subject, listOf(consent.origin.action))
        val decision = active.access.authorizeUse(lineage, use.target, use.action)
        return SystemGrantJudge.allowed(decision, lineage, use.action, now)
    }
}
