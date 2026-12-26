package co.datapipelines.application.oauth

import co.datapipelines.application.transition.OauthFences
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.auth.oauth.OriginAuthorityRow
import co.datapipelines.auth.oauth.StoredSystemGrant
import co.datapipelines.auth.oauth.SystemCeremony
import co.datapipelines.auth.oauth.SystemGrantRow
import co.datapipelines.auth.oauth.SystemGrantType
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.OauthGrantReference
import co.datapipelines.authorization.RegistrySide
import co.datapipelines.authorization.SideClearance
import co.datapipelines.authorization.SystemActionPin
import co.datapipelines.authorization.SystemClientPins
import co.datapipelines.authorization.SystemGrantLineage
import co.datapipelines.authorization.SystemGrantScope
import co.datapipelines.authorization.SystemGrantSession
import co.datapipelines.authorization.SystemSubject
import co.datapipelines.authorization.SystemUseDecision
import co.datapipelines.authorization.SystemUseTarget
import co.datapipelines.authorization.VerifiedSystemGrant
import co.datapipelines.authorization.WriteFenceTargets
import java.time.Instant

/** Why a stored grant is judged. */
internal enum class GrantBasis {
    /** The caller presents its token now. */
    PRESENTED,

    /**
     * The grant admitted a write whose result is asked for again. That its short token has expired since ended nothing it
     * did; a revocation, a closed family, an ended sign-in or a moved pin still does.
     */
    ORIGINAL,
}

/** One stored grant asked for one action on one target. */
internal class GrantUse(
    val stored: StoredSystemGrant,
    val target: SystemUseTarget,
    val action: String,
    val basis: GrantBasis,
)

/**
 * Judges one stored System grant for one use (#1239 §A.2/§A.4). Every fact it was minted under is read again on primary and
 * held in share mode as far as the caller's transaction lasts: the sign-in, or the service and its key; the registration
 * and its owner; the entry; the admission, workspace and membership; the approved action; the originating authority; the
 * family. A fact that ended refuses the credential, an action that is not covered denies the use, and a source that
 * cannot answer is an outage. Nothing here looks at the Business side.
 */
internal class SystemGrantJudge(
    private val parts: SystemOauthParts,
    private val delegated: SystemDelegatedUse = SystemDelegatedUse(parts, SystemDelegationStanding(parts)),
) {
    fun judge(
        active: SystemOauthActivation,
        clearance: SideClearance,
        use: GrantUse,
    ): VerifiedSystemGrant {
        val grant = use.stored.row
        if (grant.type == SystemGrantType.DELEGATION_SUBJECT) refuse(DEAD, "subject_token_opens_no_resource")
        val pins = SystemFlowPinsCodec.decode(grant.pinsJson)
        SystemOauthParts.requireEpoch(clearance, grant.authorizationEpoch, DEAD)
        val holder = requireHolder(grant, pins)
        val client = parts.checks.requireClient(grant.clientId, grant.clientIncarnation, active.ownerEpochs, DEAD)
        requireSameRegistration(client, grant)
        val entryFences = pins.entry?.let { parts.checks.requireEntry(it, DEAD).fenceTargets }.orEmpty()
        parts.checks.requireStoredAdmission(grant, holder.subject, DEAD)
        if (grant.workspaceId != null && grant.workspaceId != use.target.workspaceId) refuse(UNCOVERED, "target_outside_workspace")
        val lineage = lineageOf(grant, client, holder.subject, pins.actions)
        val now = parts.attempts.primaryNow()
        val decision = allowed(active.access.authorizeUse(lineage, use.target, use.action), lineage, use.action, now)
        val behind = grant.delegation?.let { delegated.judge(active, use, holder.subject, now) }
        val origin = holder.ceremony?.let { requireOrigin(grant, behind?.originAction ?: decision.action) }
        val signedBy = parts.keys.pinOf(grant.signingKeyId)?.takeIf { it.stands } ?: refuse(DEAD, "issuer_key_withdrawn")
        requireStillOpen(use)
        if (active.requireOpen() != clearance) unavailable("side_clearance_moved")
        return VerifiedSystemGrant(
            reference = OauthGrantReference(RegistrySide.SYSTEM, grant.id),
            lineage = lineage,
            action = decision.action,
            target = use.target,
            grantRevision = use.stored.revision,
            session = sessionOf(holder.ceremony, origin),
            fenceTargets =
                decision.fenceTargets + entryFences + ownFences(grant, origin, signedBy.kid) + behind?.fenceTargets.orEmpty(),
            verifiedAt = now,
            delegation = behind?.delegation,
        )
    }

    private class Holder(
        val subject: SystemSubject,
        val ceremony: SystemCeremony?,
    )

    private fun requireHolder(
        grant: SystemGrantRow,
        pins: SystemFlowPins,
    ): Holder {
        val entry = grant.entry
        if (entry != null) {
            val login = requireNotNull(pins.login) { "a member's grant pins its login" }
            requireNotNull(pins.entry) { "a member's grant pins its entry" }
            val ceremony = parts.checks.requireLiveSignIn(entry.signIn, login, DEAD)
            return Holder(SystemSubject.Member(entry.signIn.memberId, entry.signIn.ceremonyId, entry.signIn.factorEpoch), ceremony)
        }
        val service =
            SystemSubject.Service(
                userId = grant.subjectUserId,
                serviceRevision = requireNotNull(pins.serviceRevision) { "a service grant pins its service" },
                kid = requireNotNull(grant.clientKid) { "a service grant names its key" },
                keyRevision = requireNotNull(pins.clientKeyRevision) { "a service grant pins its key" },
            )
        parts.checks.requireService(grant.clientId, service, DEAD)
        return Holder(service, null)
    }

    private fun requireSameRegistration(
        client: SystemClientPins,
        grant: SystemGrantRow,
    ) {
        val same = client.resource == grant.audience && client.ownerUserId == grant.ownerUserId && client.ownerEpoch == grant.ownerEpoch
        if (!same) refuse(DEAD, "client_registration_replaced")
    }

    /** The one originating authority the performed action was minted from; another action's end does not matter here. */
    private fun requireOrigin(
        grant: SystemGrantRow,
        action: SystemActionPin,
    ): OriginAuthorityRow =
        parts.grants
            .authoritiesOf(grant.id)
            .singleOrNull { it.action == action.action && it.actionGrantId == action.grantId }
            ?.takeIf { it.live }
            ?: refuse(UNCOVERED, "originating_authority_ended")

    /** Read last and held: whatever ended the family while the other facts were read is seen here. */
    private fun requireStillOpen(use: GrantUse) {
        val now = parts.grants.findForShare(use.stored.row.id) ?: refuse(DEAD, "grant_missing")
        val alive = if (use.basis == GrantBasis.PRESENTED) now.usable else now.active
        if (!alive || !now.familyOpen || now.revision != use.stored.revision) refuse(DEAD, "grant_ended")
        if (now.familyGeneration != use.stored.familyGeneration) refuse(DEAD, "generation_replaced")
    }

    private fun sessionOf(
        ceremony: SystemCeremony?,
        origin: OriginAuthorityRow?,
    ): SystemGrantSession? {
        if (ceremony == null || origin == null) return null
        return SystemGrantSession(ceremony.id, ceremony.revision, origin.id, origin.revision)
    }

    /** The fences of what this issuer itself can end; the registry's and the projection's come with their own answers. */
    private fun ownFences(
        grant: SystemGrantRow,
        origin: OriginAuthorityRow?,
        issuerKid: String,
    ): Set<FenceTarget> =
        buildSet {
            val family =
                when (grant.type) {
                    SystemGrantType.AUTHORIZATION_CODE -> OauthFences.codeChild(NAMESPACE, grant.familyId)
                    SystemGrantType.CLIENT_CREDENTIALS -> OauthFences.service(NAMESPACE, grant.familyId)
                    SystemGrantType.DELEGATION_SUBJECT, SystemGrantType.TOKEN_EXCHANGE -> OauthFences.consent(NAMESPACE, grant.familyId)
                }
            addAll(family.fenceTargets(NAMESPACE))
            origin?.let { addAll(OauthFences.originatingAction(NAMESPACE, it.id).fenceTargets(NAMESPACE)) }
            addAll(OauthFences.signingKey(NAMESPACE, OauthSide.SYSTEM.jwtType, issuerKid).fenceTargets(NAMESPACE))
            grant.clientKid?.let { add(WriteFenceTargets.serviceKey(NAMESPACE, grant.clientId, it)) }
        }

    companion object {
        /** The credential itself is over. */
        val DEAD = OauthError.INVALID_GRANT

        /** The credential lives but does not cover this use. */
        val UNCOVERED = OauthError.ACCESS_DENIED
        private val NAMESPACE = OauthSide.SYSTEM.namespace

        fun lineageOf(
            grant: SystemGrantRow,
            client: SystemClientPins,
            subject: SystemSubject,
            actions: List<SystemActionPin>,
        ) = SystemGrantLineage(
            grantId = grant.id,
            client = client,
            subject = subject,
            scope = SystemGrantScope.fromWire(grant.scope),
            workspaceId = grant.workspaceId,
            role = grant.role,
            admissionId = grant.admissionId,
            admissionRevision = grant.admissionRevision,
            actions = actions,
            expiresAt = grant.expiresAt,
        )

        /** The projection's answer, which must name one of the actions the grant pinned, inside its own deadline. */
        fun allowed(
            decision: SystemUseDecision,
            lineage: SystemGrantLineage,
            action: String,
            now: Instant,
        ): SystemUseDecision.Allowed =
            when (decision) {
                is SystemUseDecision.Allowed -> {
                    val pinned = decision.action.action == action && decision.action in lineage.actions
                    if (!pinned) refuse(UNCOVERED, "projection_answered_another_action")
                    if (decision.action.expiresAt?.isAfter(now) == false) refuse(UNCOVERED, "action_expired")
                    decision
                }

                is SystemUseDecision.Denied -> {
                    refuse(UNCOVERED, decision.reason)
                }

                is SystemUseDecision.Stale -> {
                    refuse(UNCOVERED, decision.reason)
                }

                is SystemUseDecision.Unavailable -> {
                    unavailable(decision.reason)
                }
            }
    }
}
