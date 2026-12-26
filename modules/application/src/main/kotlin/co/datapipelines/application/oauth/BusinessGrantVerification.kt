package co.datapipelines.application.oauth

import co.datapipelines.application.transition.OauthFences
import co.datapipelines.auth.oauth.BusinessOauthGrantRow
import co.datapipelines.auth.oauth.BusinessTokenClaims
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.auth.oauth.OauthTargetKind
import co.datapipelines.auth.oauth.StoredBusinessGrant
import co.datapipelines.authorization.BusinessBearerMode
import co.datapipelines.authorization.BusinessGrantVerdict
import co.datapipelines.authorization.BusinessPrincipalKind
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.GrantVerifier
import co.datapipelines.authorization.OauthGrantReference
import co.datapipelines.authorization.RegistrySide
import co.datapipelines.authorization.VerifiedBusinessGrant
import co.datapipelines.authorization.WriteFenceTargets

/**
 * The [GrantVerifier] over the stored grants (#1239 §A.3). A signature only finds the row: the claims must be exactly what the
 * row says, and the row's whole lineage is judged again. Each call is one short primary transaction and keeps nothing.
 */
internal class BusinessGrantVerification(
    private val parts: BusinessOauthParts,
    private val judge: BusinessGrantJudge = BusinessGrantJudge(parts),
) : GrantVerifier {
    override fun verify(
        bearer: String,
        audience: String,
        mode: BusinessBearerMode,
    ): BusinessGrantVerdict {
        val step = parts.gated { operation -> judge.judge(operation, requireStored(bearer, audience, mode), GrantBasis.PRESENTED) }
        return when (step) {
            is Step.Done -> {
                BusinessGrantVerdict.Active(step.value)
            }

            is Step.Refused -> {
                SystemOauthParts.noteRefusal("business_use", step.error, step.reason)
                BusinessGrantVerdict.Denied(step.reason)
            }

            is Step.Unavailable -> {
                BusinessGrantVerdict.Impaired(step.reason)
            }
        }
    }

    private fun requireStored(
        bearer: String,
        audience: String,
        mode: BusinessBearerMode,
    ): StoredBusinessGrant {
        val dead = BusinessGrantJudge.DEAD
        val proven = parts.tokens.prove(bearer, parts.grants.primaryNow()) ?: refuse(dead, "token_not_proven")
        if (proven.claims.audience != audience) refuse(dead, "token_for_another_resource")
        val stored = parts.grants.find(proven.claims.grantId) ?: refuse(dead, "grant_missing")
        if (stored.row.signingKeyId != proven.signingKeyId || !proven.claims.describe(stored.row)) refuse(dead, "claims_mismatch")
        if (stored.row.type.delegated != (mode == BusinessBearerMode.DELEGATED)) refuse(dead, "bearer_mode_mismatch")
        return stored
    }

    private fun BusinessTokenClaims.describe(grant: BusinessOauthGrantRow): Boolean {
        val sameSession =
            session?.sid == grant.signIn?.sid && session?.sessionRevision == grant.signIn?.sessionRevision &&
                session?.contextRevision == grant.signIn?.contextRevision && session?.actorId == grant.actorPrincipalId
        val sameSubject = clientId == grant.clientId && subjectId == grant.subjectPrincipalId && (session == null) == grant.service
        val sameAuthority = audience == grant.audience && role == grant.roleCode && tenantId == grant.tenantId
        return sameSession && sameSubject && sameAuthority && issuedAt == grant.issuedAt && expiresAt == grant.expiresAt
    }
}

/**
 * Judges one stored Business grant (#1239 §A.2 to §A.4). Every fact it was minted under is read again on primary and must
 * still have its pinned revision: a moved role, generation, admission or assignment ends the credential, and the client
 * asks for a new one.
 */
internal class BusinessGrantJudge(
    private val parts: BusinessOauthParts,
) {
    fun judge(
        operation: BusinessOperation,
        stored: StoredBusinessGrant,
        basis: GrantBasis,
    ): VerifiedBusinessGrant {
        val grant = stored.row
        val pins = BusinessFlowPinsCodec.decode(grant.pinsJson)
        operation.epochs.requireSame(grant.authorizationEpoch, grant.restoreEpoch, DEAD)
        if (!grant.service) refuse(DEAD, "grant_type_not_supported")
        requireService(grant, pins)
        val authority = requireAuthority(operation, grant, pins)
        val signedBy = parts.keys.pinOf(grant.signingKeyId)?.takeIf { it.stands } ?: refuse(DEAD, "issuer_key_withdrawn")
        requireStillOpen(stored, basis)
        return VerifiedBusinessGrant(
            reference = OauthGrantReference(RegistrySide.BUSINESS, grant.id),
            clientId = grant.clientId,
            audience = grant.audience,
            subjectPrincipalId = grant.subjectPrincipalId,
            subjectKind = BusinessPrincipalKind.SERVICE,
            actorPrincipalId = null,
            selection = authority.selection,
            session = null,
            lineage = null,
            delegation = null,
            fenceTargets = authority.fenceTargets(grant.clientKid) + ownFences(grant, signedBy.kid),
            expiresAt = grant.expiresAt,
            verifiedAt = parts.grants.primaryNow(),
        )
    }

    private fun requireService(
        grant: BusinessOauthGrantRow,
        pins: BusinessFlowPins,
    ) {
        val kid = requireNotNull(grant.clientKid) { "a service grant names its key" }
        val key = parts.credentials.findServiceKeyForShare(grant.clientId, kid)
        if (key == null || !key.usable || key.revision != pins.clientKeyRevision) refuse(DEAD, "client_key_retired")
        val service = parts.identity.findServiceMappingByClient(grant.clientId) ?: refuse(DEAD, "service_mapping_missing")
        if (service.servicePrincipalId != grant.subjectPrincipalId || service.revision != pins.serviceMappingRevision) {
            refuse(DEAD, "service_mapping_moved")
        }
    }

    private fun requireAuthority(
        operation: BusinessOperation,
        grant: BusinessOauthGrantRow,
        pins: BusinessFlowPins,
    ): BusinessAuthority {
        val holder = BusinessHolder(grant.subjectPrincipalId, grant.clientId, grant.audience)
        return when (val answer = parts.authorities.read(holder, grant.assignmentId, operation.active.tenantAccess)) {
            is BusinessAuthorityAnswer.Unknown -> {
                unavailable(answer.reason)
            }

            is BusinessAuthorityAnswer.None -> {
                refuse(DEAD, answer.reason)
            }

            is BusinessAuthorityAnswer.Live -> {
                answer.authority.takeIf { it.pins == pins.authority }
                    ?: refuse(DEAD, "original_pins_changed")
            }
        }
    }

    /** Read last and held: whatever ended the family while the other facts were read is seen here. */
    private fun requireStillOpen(
        stored: StoredBusinessGrant,
        basis: GrantBasis,
    ) {
        val now = parts.grants.findForShare(stored.row.id) ?: refuse(DEAD, "grant_missing")
        val alive = if (basis == GrantBasis.PRESENTED) now.usable else now.active
        if (!alive || !now.familyOpen || now.revision != stored.revision) refuse(DEAD, "grant_ended")
    }

    private fun ownFences(
        grant: BusinessOauthGrantRow,
        issuerKid: String,
    ): Set<FenceTarget> =
        buildSet {
            val family =
                when (grant.type.familyKind) {
                    OauthTargetKind.SERVICE -> OauthFences.service(NAMESPACE, grant.familyId)
                    OauthTargetKind.CONSENT -> OauthFences.consent(NAMESPACE, grant.familyId)
                    else -> OauthFences.codeChild(NAMESPACE, grant.familyId)
                }
            addAll(family.fenceTargets(NAMESPACE))
            addAll(OauthFences.signingKey(NAMESPACE, OauthSide.BUSINESS.jwtType, issuerKid).fenceTargets(NAMESPACE))
            grant.clientKid?.let { add(WriteFenceTargets.serviceKey(NAMESPACE, grant.clientId, it)) }
        }

    companion object {
        /** The credential itself is over. */
        val DEAD = OauthError.INVALID_GRANT
        private val NAMESPACE = OauthSide.BUSINESS.namespace
    }
}
