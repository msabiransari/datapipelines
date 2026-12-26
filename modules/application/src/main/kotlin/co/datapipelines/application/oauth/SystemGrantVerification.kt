package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.StoredSystemGrant
import co.datapipelines.auth.oauth.SystemTokenClaims
import co.datapipelines.authorization.OauthGrantReference
import co.datapipelines.authorization.RegistrySide
import co.datapipelines.authorization.SystemGrantVerdict
import co.datapipelines.authorization.SystemGrantVerifier
import co.datapipelines.authorization.SystemOriginalGrantVerifier
import co.datapipelines.authorization.SystemUseTarget

/**
 * The [SystemGrantVerifier] over the stored grants (#1239 §A.2). A signature only finds the row: the claims must be exactly
 * what the row says, and the row's whole lineage is judged again. Each call is one short primary transaction.
 */
internal class SystemGrantVerification(
    private val parts: SystemOauthParts,
    private val judge: SystemGrantJudge = SystemGrantJudge(parts),
) : SystemGrantVerifier,
    SystemOriginalGrantVerifier {
    override fun verify(
        bearer: String,
        audience: String,
        target: SystemUseTarget,
        action: String,
    ): SystemGrantVerdict = judged(target, action, GrantBasis.PRESENTED) { parts.stored.requireStored(bearer, audience) }

    override fun verifyOriginal(
        reference: OauthGrantReference,
        target: SystemUseTarget,
        action: String,
    ): SystemGrantVerdict =
        judged(target, action, GrantBasis.ORIGINAL) {
            if (reference.side != RegistrySide.SYSTEM) refuse(SystemGrantJudge.DEAD, "grant_of_another_side")
            parts.grants.find(reference.grantId) ?: refuse(SystemGrantJudge.DEAD, "grant_missing")
        }

    private fun judged(
        target: SystemUseTarget,
        action: String,
        basis: GrantBasis,
        find: () -> StoredSystemGrant,
    ): SystemGrantVerdict {
        val step =
            parts.transactions.run {
                val stored = find()
                val active = parts.activation ?: unavailable(SystemOauthParts.INACTIVE)
                judge.judge(active, active.requireOpen(), GrantUse(stored, target, action, basis))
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
}
