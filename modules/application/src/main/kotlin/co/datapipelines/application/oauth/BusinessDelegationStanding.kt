package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.BusinessConsentFamily
import co.datapipelines.auth.oauth.BusinessConsentPins
import co.datapipelines.auth.oauth.BusinessDelegationClientRow
import co.datapipelines.auth.oauth.BusinessDelegationKeyRow
import co.datapipelines.auth.oauth.BusinessDelegationOperationRow
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.DelegatedOperation
import co.datapipelines.authorization.DelegationConsentState
import co.datapipelines.authorization.LockedDelegationConsent
import co.datapipelines.authorization.RegistrySide
import java.time.Instant

/** The backend a confirmation names, with its key and its approved operation, held until the transaction ends. */
internal class LiveBackend(
    val client: BusinessDelegationClientRow,
    val key: BusinessDelegationKeyRow,
    private val operation: BusinessDelegationOperationRow,
) {
    val end: Instant = earliestEnd(key.validUntil, operation.validUntil)

    /** The approval holds for one exact scope: an authority over more than it gives nothing here either. */
    fun requireScope(
        scope: BusinessScope,
        denied: OauthError,
    ) {
        if (operation.tenantId != scope.tenantId) refuse(denied, "operation_outside_scope")
    }
}

/**
 * Checks a person's confirmation again before anything is issued or done under it (#1239 §A.2; client-administration R4).
 * The caller holds the installation row, or repeats the checks before each disclosure. The locks follow one order: the
 * backend with its owner, key and operation, then the caller's session, then the confirmation, then its family.
 */
internal class BusinessDelegationStanding(
    private val parts: BusinessOauthParts,
) {
    fun requireBackend(
        operation: BusinessOperation,
        consent: LockedDelegationConsent,
        denied: OauthError,
    ): LiveBackend {
        val client = parts.delegations.findClientForShare(consent.delegationClientId)
        if (client == null || !client.live || client.audience != consent.targetAudience) refuse(denied, "delegation_client_not_active")
        requireOwner(operation, client, consent, denied)
        val key = parts.delegations.findKeyForShare(client.id, consent.delegationKeyId)
        if (key == null || !key.usable) refuse(denied, "client_key_retired")
        val approved = parts.delegations.findOperationForShare(consent.operationGrantId)
        if (approved == null || !approved.live || !approved.approves(consent)) refuse(denied, "operation_not_approved")
        return LiveBackend(client, key, approved)
    }

    /** The owner's epoch as captured by the backend and as it is now; both must be the one that was confirmed. */
    private fun requireOwner(
        operation: BusinessOperation,
        client: BusinessDelegationClientRow,
        consent: LockedDelegationConsent,
        denied: OauthError,
    ) {
        val now =
            operation.active.delegation.ownerEpochs
                .currentEpoch(RegistrySide.BUSINESS, client.ownerPrincipalId)
                ?: unavailable("owner_epoch_unavailable")
        if (client.ownerEpoch != consent.ownerEpoch || now != consent.ownerEpoch) refuse(denied, "client_owner_moved")
    }

    /** The confirmation as its registry holds it now, which must be what was confirmed, all of it. */
    fun requireUnmoved(
        operation: BusinessOperation,
        consent: LockedDelegationConsent,
        denied: OauthError,
    ) {
        when (
            val now =
                operation.active.delegation.consents
                    .current(consent.authorizationId)
        ) {
            is DelegationConsentState.Live -> if (now.consent != consent) refuse(denied, "confirmation_moved")
            is DelegationConsentState.Ended -> refuse(denied, now.reason)
            is DelegationConsentState.Unavailable -> unavailable(now.reason)
        }
    }

    /** The confirmation's own family, held exclusively. */
    fun requireFamily(
        consent: LockedDelegationConsent,
        denied: OauthError,
    ): BusinessConsentFamily {
        val family =
            parts.confirmations.findForUpdate(consent.authorizationId)?.takeIf { it.live } ?: refuse(denied, "confirmation_over")
        if (family.pins != consent.pins()) refuse(denied, "confirmation_family_mismatch")
        return family
    }

    private fun BusinessDelegationOperationRow.approves(consent: LockedDelegationConsent): Boolean =
        delegationClientId == consent.delegationClientId && audience == consent.targetAudience &&
            revision == consent.operationGrantRevision &&
            DelegatedOperation(operationId, version, channel, action, resourceId) == consent.operation
}

/** The part of a confirmation its family is fixed to. */
internal fun LockedDelegationConsent.pins() =
    BusinessConsentPins(
        authorizationId = authorizationId,
        authorizationRevision = authorizationRevision,
        principalId = principalId,
        sid = sid,
        clientId = clientId,
        delegationClientId = delegationClientId,
        delegationKeyId = delegationKeyId,
        operationGrantId = operationGrantId,
    )
