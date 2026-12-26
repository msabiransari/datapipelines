package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.BusinessOauthGrantRepository
import co.datapipelines.auth.oauth.BusinessOauthGrantRow
import co.datapipelines.auth.oauth.BusinessResourceTokens
import co.datapipelines.auth.oauth.BusinessTokenClaims
import co.datapipelines.auth.oauth.StoredBusinessGrant

/**
 * Finds the stored grant of a presented Business token. A signature only finds the row: the claims must be exactly what the
 * row says, and what the row still stands for is judged after it.
 */
internal class BusinessStoredGrants(
    private val tokens: BusinessResourceTokens,
    private val grants: BusinessOauthGrantRepository,
) {
    fun requireStored(
        bearer: String,
        audience: String,
    ): StoredBusinessGrant {
        val dead = BusinessGrantJudge.DEAD
        val proven = tokens.prove(bearer, grants.primaryNow()) ?: refuse(dead, "token_not_proven")
        if (proven.claims.audience != audience) refuse(dead, "token_for_another_resource")
        val stored = grants.find(proven.claims.grantId) ?: refuse(dead, "grant_missing")
        if (stored.row.signingKeyId != proven.signingKeyId || !proven.claims.describe(stored.row)) refuse(dead, "claims_mismatch")
        return stored
    }

    private fun BusinessTokenClaims.describe(grant: BusinessOauthGrantRow): Boolean {
        val sameSession =
            session?.sid == grant.signIn?.sid && session?.sessionRevision == grant.signIn?.sessionRevision &&
                session?.contextRevision == grant.signIn?.contextRevision && session?.actorId == grant.actorPrincipalId
        val sameSubject = clientId == grant.issuedTo && subjectId == grant.subjectPrincipalId && (session == null) == grant.service
        val sameAuthority = audience == grant.audience && role == grant.roleCode && tenantId == grant.tenantId
        return sameSession && sameSubject && sameAuthority && issuedAt == grant.issuedAt && expiresAt == grant.expiresAt
    }
}
