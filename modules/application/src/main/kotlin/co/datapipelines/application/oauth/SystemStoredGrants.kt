package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.StoredSystemGrant
import co.datapipelines.auth.oauth.SystemAttemptRepository
import co.datapipelines.auth.oauth.SystemGrantRepository
import co.datapipelines.auth.oauth.SystemResourceTokens
import co.datapipelines.auth.oauth.SystemTokenClaims

/**
 * Finds the stored grant of a presented System token. A signature only finds the row: the claims must be exactly what the
 * row says, and what the row still stands for is judged after it.
 */
internal class SystemStoredGrants(
    private val tokens: SystemResourceTokens,
    private val grants: SystemGrantRepository,
    private val attempts: SystemAttemptRepository,
) {
    fun requireStored(
        bearer: String,
        audience: String,
    ): StoredSystemGrant {
        val dead = SystemGrantJudge.DEAD
        val proven = tokens.prove(bearer, attempts.primaryNow()) ?: refuse(dead, "token_not_proven")
        if (proven.claims.audience != audience) refuse(dead, "token_for_another_resource")
        val stored = grants.find(proven.claims.grantId) ?: refuse(dead, "grant_missing")
        if (stored.row.signingKeyId != proven.signingKeyId || !proven.claims.describe(stored)) refuse(dead, "claims_mismatch")
        return stored
    }

    private fun SystemTokenClaims.describe(stored: StoredSystemGrant): Boolean {
        val grant = stored.row
        return clientId == grant.clientId && subjectId == grant.subjectUserId && service == (grant.entry == null) &&
            audience == grant.audience && scope == grant.scope && workspace?.workspaceId == grant.workspaceId &&
            workspace?.role == grant.role && issuedAt == grant.issuedAt && expiresAt == grant.expiresAt
    }
}
