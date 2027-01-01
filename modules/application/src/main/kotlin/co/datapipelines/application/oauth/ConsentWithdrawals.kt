package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.OauthTrigger
import co.datapipelines.authorization.DelegationWithdrawal
import co.datapipelines.authorization.DelegationWithdrawalOutcome
import co.datapipelines.authorization.DelegationWithdrawals
import java.util.UUID

/** The stored family of a confirmation, as far as a withdrawal has to match it. */
internal class ConfirmedFamily(
    val familyId: UUID,
    val authorizationRevision: Long,
    val subjectId: UUID,
)

/**
 * The withdrawal entry of one side (#1239 §A.4). The confirmation names its family; the person and the revision only have
 * to agree with it. The command key is the confirmation, so every retry joins the first closure and finds the same end.
 */
internal class ConsentWithdrawals(
    private val transactions: OauthTransactions,
    private val ending: OauthFamilyEnd,
    private val families: (authorizationId: UUID) -> ConfirmedFamily?,
) : DelegationWithdrawals {
    override fun withdraw(withdrawal: DelegationWithdrawal): DelegationWithdrawalOutcome {
        val step =
            transactions.read { requireOwn(withdrawal) }.then { family ->
                ending.end(OauthTrigger.CONSENT_WITHDRAWAL, withdrawal.authorizationId, family.familyId, withdrawal.correlationId)
            }
        return when (step) {
            is Step.Done -> {
                DelegationWithdrawalOutcome.Ended
            }

            is Step.Refused -> {
                DelegationWithdrawalOutcome.Unknown
            }

            is Step.Unavailable -> {
                if (step.reason == OauthFamilyEnd.PENDING) {
                    DelegationWithdrawalOutcome.Settling
                } else {
                    DelegationWithdrawalOutcome.Unavailable(step.reason)
                }
            }
        }
    }

    private fun requireOwn(withdrawal: DelegationWithdrawal): ConfirmedFamily =
        families(withdrawal.authorizationId)
            ?.takeIf { it.subjectId == withdrawal.subjectId && it.authorizationRevision == withdrawal.authorizationRevision }
            ?: refuse(OauthError.ACCESS_DENIED, "no_such_confirmation")
}
