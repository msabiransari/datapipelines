package co.datapipelines.application.oauth

import co.datapipelines.application.transition.OauthFences
import co.datapipelines.auth.oauth.BusinessGrantType
import co.datapipelines.auth.oauth.BusinessOauthGrantRow
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.authorization.BusinessDelegationPin
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.LockedDelegationConsent
import co.datapipelines.authorization.WriteFenceTargets
import java.util.UUID

/** What stands behind a use by a delegation backend beside the person's own sign-in and authority. */
internal class BusinessDelegatedFacts(
    val pin: BusinessDelegationPin,
    val fenceTargets: Set<FenceTarget>,
)

/**
 * The backend's half of a delegated use (#1239 §A.2/§A.3; client-administration R4). The credential works only while the
 * backend, its key, its approval, the confirmation and the subject token it was exchanged for all still stand. The caller
 * confines the use to the one operation in the returned pin.
 */
internal class BusinessDelegatedUse(
    private val parts: BusinessOauthParts,
    private val standing: BusinessDelegationStanding,
) {
    fun requireBackend(
        operation: BusinessOperation,
        grant: BusinessOauthGrantRow,
        pins: BusinessFlowPins,
    ): LiveBackend {
        if (grant.type != BusinessGrantType.TOKEN_EXCHANGE) refuse(DEAD, "subject_token_opens_no_resource")
        val backend = standing.requireBackend(operation, consentOf(pins), DEAD)
        if (backend.key.kid != grant.clientKid || backend.key.revision != pins.clientKeyRevision) refuse(DEAD, "client_key_retired")
        return backend
    }

    fun judge(
        operation: BusinessOperation,
        grant: BusinessOauthGrantRow,
        pins: BusinessFlowPins,
        backend: LiveBackend,
        scope: BusinessScope,
    ): BusinessDelegatedFacts {
        val consent = consentOf(pins)
        val pinned = requireNotNull(grant.delegation) { "a delegated grant names its generation" }
        backend.requireScope(scope, DEAD)
        standing.requireUnmoved(operation, consent, DEAD)
        val parentKid = requireParent(requireNotNull(pinned.parentGrantId) { "an exchanged grant names its subject token" })
        val fences =
            setOf(
                WriteFenceTargets.client(NAMESPACE, backend.client.id.toString()),
                WriteFenceTargets.principal(NAMESPACE, backend.client.ownerPrincipalId.toString()),
                WriteFenceTargets.delegatedOperation(NAMESPACE, backend.client.id, consent.operationGrantId),
            ) + OauthFences.signingKey(NAMESPACE, OauthSide.BUSINESS.jwtType, parentKid).fenceTargets(NAMESPACE)
        val pin =
            BusinessDelegationPin(
                authorizationId = consent.authorizationId,
                delegationClientId = backend.client.id,
                operationGrantId = consent.operationGrantId,
                generation = pinned.generation,
                operation = consent.operation,
            )
        return BusinessDelegatedFacts(pin, fences)
    }

    /** The subject token may have expired, but it was never ended and the key that signed it still stands; returns that key. */
    private fun requireParent(id: UUID): String {
        val parent = parts.grants.find(id)?.takeIf { it.active } ?: refuse(DEAD, "subject_token_ended")
        check(parent.row.type == BusinessGrantType.DELEGATION_SUBJECT) { "an exchange starts from a subject token" }
        val signedBy = parts.keys.pinOf(parent.row.signingKeyId)?.takeIf { it.stands } ?: refuse(DEAD, "issuer_key_withdrawn")
        return signedBy.kid
    }

    private fun consentOf(pins: BusinessFlowPins): LockedDelegationConsent =
        requireNotNull(pins.delegation) { "a delegated grant pins its confirmation" }

    private companion object {
        val DEAD = BusinessGrantJudge.DEAD
        val NAMESPACE = OauthSide.BUSINESS.namespace
    }
}
