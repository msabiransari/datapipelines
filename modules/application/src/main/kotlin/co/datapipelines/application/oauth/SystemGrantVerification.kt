package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.StoredSystemGrant
import co.datapipelines.auth.oauth.SystemTokenClaims
import co.datapipelines.authorization.SystemGrantVerdict
import co.datapipelines.authorization.SystemGrantVerifier
import co.datapipelines.authorization.SystemUseTarget

/**
 * The [SystemGrantVerifier] over the stored grants (#1239 §A.2). A signature only finds the row: the claims must be exactly
 * what the row says, and the row's whole lineage is judged again. Each call is one short primary transaction.
 */
internal class SystemGrantVerification(
    private val parts: SystemOauthParts,
    private val judge: SystemGrantJudge = SystemGrantJudge(parts),
) : SystemGrantVerifier {
    override fun verify(
        bearer: String,
        audience: String,
        target: SystemUseTarget,
        action: String,
    ): SystemGrantVerdict {
        val step =
            parts.transactions.run {
                val stored = requireStored(bearer, audience)
                val active = parts.activation ?: unavailable(SystemOauthParts.INACTIVE)
                val clearance = active.requireOpen()
                judge.judge(active, clearance, GrantUse(stored, target, action, GrantBasis.PRESENTED))
            }
        return when (step) {
            is Step.Done -> {
                SystemGrantVerdict.Active(step.value)
            }

            is Step.Refused -> {
                SystemOauthParts.noteRefusal("use", step.error, step.reason)
                if (step.error == SystemGrantJudge.UNCOVERED) {
                    SystemGrantVerdict.Denied(step.reason)
                } else {
                    SystemGrantVerdict.Refused(step.reason)
                }
            }

            is Step.Unavailable -> {
                SystemGrantVerdict.Unavailable(step.reason)
            }
        }
    }

    private fun requireStored(
        bearer: String,
        audience: String,
    ): StoredSystemGrant {
        val dead = SystemGrantJudge.DEAD
        val proven = parts.tokens.prove(bearer, parts.attempts.primaryNow()) ?: refuse(dead, "token_not_proven")
        if (proven.claims.audience != audience) refuse(dead, "token_for_another_resource")
        val stored = parts.grants.find(proven.claims.grantId) ?: refuse(dead, "grant_missing")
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
