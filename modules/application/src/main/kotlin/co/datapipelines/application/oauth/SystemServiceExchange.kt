package co.datapipelines.application.oauth

import co.datapipelines.auth.OauthSystemClientRow
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.PreparedIssuerKey
import co.datapipelines.auth.oauth.SystemGrantType
import co.datapipelines.auth.oauth.SystemResourceTokens
import co.datapipelines.auth.oauth.TokenOutcome
import co.datapipelines.auth.oauth.TokenRequest
import co.datapipelines.auth.oauth.VerifiedClientAssertion
import co.datapipelines.authorization.SideClearance
import co.datapipelines.authorization.SystemSubject
import java.util.UUID

/**
 * `client_credentials` for a registered System service (#1239 §A.2). The client proves one exact registered key; the
 * service identity bound to that client is the subject, never a member. An assertion id works once on every replica: a
 * decided refusal spends it as an issued token does, and only an outage leaves it for the retry.
 */
internal class SystemServiceExchange(
    private val parts: SystemOauthParts,
    private val mint: SystemMint,
) {
    fun exchange(request: TokenRequest.ClientCredentials): Step<TokenOutcome.Issued> {
        val proved =
            when (val read = parts.transactions.read { prove(request) }) {
                is Step.Done -> read.value
                is Step.Refused -> return read
                is Step.Unavailable -> return read
            }
        val step = parts.gated { active, clearance -> issue(active, clearance, request, proved) }
        if (step is Step.Refused) {
            val spent = parts.transactions.run { spend(proved.assertion) }
            if (spent is Step.Unavailable) return spent
        }
        return step
    }

    private class Proved(
        val assertion: VerifiedClientAssertion,
        val client: OauthSystemClientRow,
        val first: PreparedIssuerKey?,
    )

    private fun prove(request: TokenRequest.ClientCredentials): Proved {
        val assertion =
            parts.assertions.verify(request.assertion, parts.endpoints.token, parts.attempts.primaryNow())
                ?: refuse(OauthError.INVALID_CLIENT, "client_not_authenticated")
        if (request.clientId != null && request.clientId != assertion.clientId) refuse(OauthError.INVALID_CLIENT, "client_id_mismatch")
        val client =
            parts.clients.find(assertion.clientId)?.takeIf { it.state == SystemMintChecks.ACTIVE && it.kind == CONFIDENTIAL }
                ?: refuse(OauthError.INVALID_CLIENT, "client_not_active")
        if (client.resource != request.resource) refuse(OauthError.INVALID_TARGET, SystemInteractiveClients.RESOURCE_MISMATCH)
        if (request.scope != null && request.scope !in SCOPES) refuse(OauthError.INVALID_SCOPE, "scope_unknown")
        if (request.workspaceId != null && !client.profile.startsWith(SystemInteractiveClients.SERVING_PREFIX)) {
            refuse(OauthError.INVALID_REQUEST, "workspace_selector_not_allowed")
        }
        return Proved(assertion, client, parts.keys.prepareFirst())
    }

    private fun issue(
        active: SystemOauthActivation,
        clearance: SideClearance,
        request: TokenRequest.ClientCredentials,
        proved: Proved,
    ): TokenOutcome.Issued {
        val denied = OauthError.UNAUTHORIZED_CLIENT
        if (!parts.keys.openForMint(proved.first)) unavailable("issuer_key_unavailable")
        val clientId = proved.assertion.clientId
        val service =
            parts.credentials.findServiceForShare(clientId)?.takeIf { it.active } ?: refuse(OauthError.INVALID_CLIENT, "service_not_active")
        val client = parts.checks.requireClient(clientId, proved.client.incarnation, active.ownerEpochs, OauthError.INVALID_CLIENT)
        val subject = SystemSubject.Service(service.userId, service.revision, proved.assertion.kid, proved.assertion.keyRevision)
        val authority = active.access.resolveForMint(client, subject, request.resource, request.workspaceId).orStop(denied)
        parts.checks.requireAdmission(authority, SystemMintRequest(client, subject, request.workspaceId), denied)
        SystemMintChecks.requireScope(request.scope, authority.scope)
        requireKey(proved.assertion)
        if (!spend(proved.assertion)) refuse(OauthError.INVALID_CLIENT, "assertion_replayed")
        val issuedAt = SystemMint.tokenStart(parts.attempts.primaryNow())
        val expiresAt = SystemMint.tokenEnd(issuedAt, authority.actions, denied, authority.expiresAt)
        val familyId = UUID.randomUUID()
        val type = SystemGrantType.CLIENT_CREDENTIALS
        parts.grants.insertFamily(familyId, type, clientId, service.userId, null, issuedAt, expiresAt)
        val pins =
            SystemFlowPins(
                entry = null,
                admissionRevision = authority.admissionRevision,
                actions = authority.actions,
                clientKeyRevision = proved.assertion.keyRevision,
                serviceRevision = service.revision,
            )
        return mint.write(SystemCredential(type, familyId, authority, pins, clearance.epoch, issuedAt, expiresAt))
    }

    /** The key that proved the client, still registered at the same revision when the token is written. */
    private fun requireKey(assertion: VerifiedClientAssertion) {
        val key = parts.credentials.findServiceKeyForShare(assertion.clientId, assertion.kid)
        if (key == null || !key.usable || key.revision != assertion.keyRevision) refuse(OauthError.INVALID_CLIENT, "client_key_retired")
    }

    private fun spend(assertion: VerifiedClientAssertion): Boolean =
        parts.spentAssertions.consumeAssertion(assertion.clientId, assertion.jtiDigest, assertion.expiresAt)

    private companion object {
        const val CONFIDENTIAL = "confidential"
        val SCOPES = setOf(SystemResourceTokens.WORKSPACE_SCOPE, SystemResourceTokens.SYSTEM_SCOPE)
    }
}
