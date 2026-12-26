package co.datapipelines.application.oauth

import co.datapipelines.auth.business.BusinessServiceMappingRow
import co.datapipelines.auth.oauth.BusinessGrantType
import co.datapipelines.auth.oauth.BusinessResourceTokens
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.PreparedIssuerKey
import co.datapipelines.auth.oauth.TokenOutcome
import co.datapipelines.auth.oauth.TokenRequest
import co.datapipelines.auth.oauth.VerifiedClientAssertion
import java.util.UUID

/**
 * `client_credentials` for a registered Business service (#1239 §A.2). The client proves one exact registered key and acts
 * as its mapped service principal, never as a person and never for an actor. The request cannot name a tenant, so exactly
 * one live assignment must remain; the eligibility rules of people are not asked. A decided refusal spends the assertion
 * as an issued token does, and only an outage leaves it for the retry.
 */
internal class BusinessServiceExchange(
    private val parts: BusinessOauthParts,
    private val mint: BusinessMint,
) {
    fun exchange(
        request: TokenRequest.ClientCredentials,
        correlationId: String,
    ): Step<TokenOutcome.Issued> {
        val proved =
            when (val read = parts.transactions.read { prove(request) }) {
                is Step.Done -> read.value
                is Step.Refused -> return read
                is Step.Unavailable -> return read
            }
        val step = parts.gated { operation -> issue(operation, request, proved, correlationId) }
        if (step is Step.Refused) {
            val spent = parts.transactions.run { parts.revocable.spend(proved.assertion) }
            if (spent is Step.Unavailable) return spent
        }
        return step
    }

    private class Proved(
        val assertion: VerifiedClientAssertion,
        val first: PreparedIssuerKey?,
    )

    private fun prove(request: TokenRequest.ClientCredentials): Proved {
        val assertion =
            parts.assertions.verify(request.assertion, parts.endpoints.token, parts.grants.primaryNow())
                ?: refuse(OauthError.INVALID_CLIENT, "client_not_authenticated")
        if (request.clientId != null && request.clientId != assertion.clientId) refuse(OauthError.INVALID_CLIENT, "client_id_mismatch")
        parts.credentials.findClient(assertion.clientId)?.takeIf { it.live && it.kind == CONFIDENTIAL }
            ?: refuse(OauthError.INVALID_CLIENT, "client_not_active")
        val target = request.resource
        if (target == parts.endpoints.systemResource || !parts.credentials.approvesAudience(assertion.clientId, target)) {
            refuse(OauthError.INVALID_TARGET, "audience_not_approved")
        }
        if (request.scope != null && request.scope !in SCOPES) refuse(OauthError.INVALID_SCOPE, "scope_unknown")
        if (request.workspaceId != null) refuse(OauthError.INVALID_REQUEST, "workspace_selector_not_allowed")
        return Proved(assertion, parts.keys.prepareFirst())
    }

    private fun issue(
        operation: BusinessOperation,
        request: TokenRequest.ClientCredentials,
        proved: Proved,
        correlationId: String,
    ): TokenOutcome.Issued {
        parts.requireSigner(proved.first)
        val assertion = proved.assertion
        val service = requireService(assertion.clientId)
        requireKey(assertion)
        val authority = requireOneAuthority(operation, request, service)
        if (!parts.revocable.spend(assertion)) refuse(OauthError.INVALID_CLIENT, "assertion_replayed")
        val issuedAt = SystemMint.tokenStart(parts.grants.primaryNow())
        val expiresAt = BusinessMint.tokenEnd(issuedAt, OauthError.UNAUTHORIZED_CLIENT, authority.validUntil)
        val familyId = UUID.randomUUID()
        parts.grants.insertServiceFamily(familyId, assertion.clientId, service.servicePrincipalId, issuedAt, expiresAt)
        val minted =
            mint.write(
                BusinessCredential(
                    type = BusinessGrantType.CLIENT_CREDENTIALS,
                    familyId = familyId,
                    authority = authority,
                    audience = request.resource,
                    pins =
                        BusinessFlowPins(
                            authority = authority.pins,
                            serviceMappingRevision = service.revision,
                            clientKeyRevision = assertion.keyRevision,
                        ),
                    epochs = operation.epochs,
                    issuedAt = issuedAt,
                    expiresAt = expiresAt,
                    correlationId = correlationId,
                    clientKid = assertion.kid,
                ),
            )
        return TokenOutcome.Issued(assertion.clientId, minted.value, minted.seconds, minted.scope)
    }

    private fun requireService(clientId: UUID): BusinessServiceMappingRow =
        parts.identity.findServiceMappingByClient(clientId) ?: refuse(OauthError.INVALID_CLIENT, "service_mapping_missing")

    /** The key that proved the client, still registered at the same revision when the token is written. */
    private fun requireKey(assertion: VerifiedClientAssertion) {
        val key = parts.credentials.findServiceKeyForShare(assertion.clientId, assertion.kid)
        if (key == null || !key.usable || key.revision != assertion.keyRevision) refuse(OauthError.INVALID_CLIENT, "client_key_retired")
    }

    private fun requireOneAuthority(
        operation: BusinessOperation,
        request: TokenRequest.ClientCredentials,
        service: BusinessServiceMappingRow,
    ): BusinessAuthority {
        val holder = BusinessHolder(service.servicePrincipalId, service.clientId, request.resource)
        val answers =
            parts.authorities.readAll(holder, operation.active.tenantAccess) { request.scope == null || request.scope == it.kind.wire }
        answers.filterIsInstance<BusinessAuthorityAnswer.Unknown>().firstOrNull()?.let { unavailable(it.reason) }
        val live = answers.filterIsInstance<BusinessAuthorityAnswer.Live>()
        return when (live.size) {
            1 -> {
                live.single().authority
            }

            0 -> {
                val reason = answers.filterIsInstance<BusinessAuthorityAnswer.None>().firstOrNull()?.reason
                refuse(OauthError.UNAUTHORIZED_CLIENT, reason ?: "no_assignment")
            }

            else -> {
                refuse(OauthError.UNAUTHORIZED_CLIENT, "assignment_ambiguous")
            }
        }
    }

    private companion object {
        const val CONFIDENTIAL = "confidential"
        val SCOPES = setOf(BusinessResourceTokens.TENANT_SCOPE, BusinessResourceTokens.BUSINESS_SCOPE)
    }
}
