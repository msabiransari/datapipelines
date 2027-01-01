package co.datapipelines.authorization

import java.util.UUID

/** A person takes one confirmation back. The caller verified the person; every other part must match the stored family. */
data class DelegationWithdrawal(
    val authorizationId: UUID,
    /** The revision under which it was confirmed. */
    val authorizationRevision: Long,
    val subjectId: UUID,
    val correlationId: String,
)

sealed interface DelegationWithdrawalOutcome {
    /** Nothing of the confirmation can take effect any more. A repeated withdrawal answers this too. */
    data object Ended : DelegationWithdrawalOutcome

    /** Closed for everything new; writes it had admitted still settle. The same withdrawal may be repeated. */
    data object Settling : DelegationWithdrawalOutcome

    /** This person has no such confirmation. */
    data object Unknown : DelegationWithdrawalOutcome

    /** Nobody can say how far it got; the same withdrawal may be repeated. */
    data class Unavailable(
        val reason: String,
    ) : DelegationWithdrawalOutcome
}

/**
 * Ends the dedicated family of one confirmation and nothing else (#1239 §A.4; #1296 on the Business side, #1333 on the
 * System side). It needs no token and works before the first pickup. It runs its own transactions, so the caller has
 * committed the end of its own record first and holds no lock.
 */
fun interface DelegationWithdrawals {
    fun withdraw(withdrawal: DelegationWithdrawal): DelegationWithdrawalOutcome
}
