package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.OauthTrigger
import co.datapipelines.auth.oauth.RevokeOutcome
import co.datapipelines.auth.oauth.RevokeRequest
import java.util.UUID

/**
 * RFC 7009 for System tokens (#1239 §A.4). The client is authenticated first. An unknown, foreign, expired or already ended
 * token then answers exactly like a revoked one; only a closure of the client's own token that cannot finish yet is told
 * apart, so the client knows to repeat it.
 */
internal class SystemRevocationFlow(
    private val parts: SystemOauthParts,
    private val ending: OauthFamilyEnd,
) {
    fun revoke(
        request: RevokeRequest,
        correlationId: String,
    ): RevokeOutcome {
        val owned = parts.transactions.run { Owned(ownedGrant(request, authenticate(request))) }
        val step =
            when (owned) {
                is Step.Refused -> {
                    owned
                }

                is Step.Unavailable -> {
                    owned
                }

                is Step.Done -> {
                    val grant = owned.value.grant ?: return RevokeOutcome.Done
                    ending.end(OauthTrigger.TOKEN_REVOKE, grant.id, grant.familyId, correlationId)
                }
            }
        return when (step) {
            is Step.Done -> {
                RevokeOutcome.Done
            }

            is Step.Unavailable -> {
                RevokeOutcome.Refused(OauthError.TEMPORARILY_UNAVAILABLE)
            }

            is Step.Refused -> {
                SystemOauthParts.noteRefusal("revoke", step.error, step.reason)
                RevokeOutcome.Refused(step.error)
            }
        }
    }

    private class GrantRef(
        val id: UUID,
        val familyId: UUID,
    )

    private class Owned(
        val grant: GrantRef?,
    )

    /** A public client by its registration, a confidential one by an assertion for this endpoint, spent here. */
    private fun authenticate(request: RevokeRequest): UUID {
        val assertion = request.assertion ?: return publicClient(request.clientId)
        val proved =
            parts.assertions.verify(assertion, parts.endpoints.revoke, parts.attempts.primaryNow())
                ?: refuse(OauthError.INVALID_CLIENT, "client_not_authenticated")
        if (request.clientId != null && request.clientId != proved.clientId) refuse(OauthError.INVALID_CLIENT, "client_id_mismatch")
        if (!parts.spentAssertions.consumeAssertion(proved.clientId, proved.jtiDigest, proved.expiresAt)) {
            refuse(OauthError.INVALID_CLIENT, "assertion_replayed")
        }
        return proved.clientId
    }

    private fun publicClient(clientId: UUID?): UUID {
        val row = clientId?.let(parts.clients::find)
        if (row == null || row.kind !in PUBLIC_KINDS) refuse(OauthError.INVALID_CLIENT, "client_not_public")
        return row.id
    }

    private fun ownedGrant(
        request: RevokeRequest,
        clientId: UUID,
    ): GrantRef? {
        val token = parts.tokens.prove(request.token, parts.attempts.primaryNow()) ?: return null
        val stored = parts.grants.find(token.claims.grantId) ?: return null
        return GrantRef(stored.row.id, stored.row.familyId).takeIf { stored.row.clientId == clientId }
    }

    private companion object {
        val PUBLIC_KINDS = setOf("browser", "native")
    }
}
