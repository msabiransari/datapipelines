package co.datapipelines.auth

import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant

/**
 * Decides a System sign-in through a provider against its pinned provider row (#1293 round 5, R5-D2, R5-D3).
 *
 * The row is read `FOR SHARE` in a transaction a provider change must wait for (a change takes the row `FOR UPDATE`), so
 * the change either commits first and the sign-in is refused, or waits until the sign-in's work is committed. The work
 * runs while that lock is held, with the locking transaction suspended (`PROPAGATION_NOT_SUPPORTED`): first-login
 * provisioning recovers from a lost insert race by catching a duplicate key and reading again, which only works when each
 * statement commits on its own, as it did before the pin existed.
 */
class ProviderSignInGate(
    private val repository: AuthProviderRepository,
    transactionManager: PlatformTransactionManager,
    private val clock: () -> Instant = Instant::now,
) {
    private val locking = TransactionTemplate(transactionManager)
    private val outside =
        TransactionTemplate(transactionManager).apply { propagationBehavior = TransactionDefinition.PROPAGATION_NOT_SUPPORTED }

    /** The gate's answer: the work's value while the pin held, or a refusal before any work ran. */
    sealed interface Decision<out T> {
        data class Held<T>(
            val value: T,
        ) : Decision<T>

        data object Refused : Decision<Nothing>
    }

    /**
     * Runs [work] only when [pin] is complete and its row is usable for System at exactly the pinned revision (and, when
     * given, carries [registrationId]); the row stays share-locked until [work] has returned.
     */
    fun <T> underPin(
        pin: ProviderPin?,
        registrationId: String?,
        work: () -> T,
    ): Decision<T> {
        if (pin == null) return Decision.Refused
        return requireNotNull(
            locking.execute {
                val row = repository.findProviderByIdForShare(pin.id)
                if (row == null || !matches(row, pin, registrationId)) {
                    Decision.Refused
                } else {
                    requireNotNull(outside.execute { Decision.Held(work()) })
                }
            },
        )
    }

    private fun matches(
        row: AuthProviderRow,
        pin: ProviderPin,
        registrationId: String?,
    ): Boolean =
        row.isUsableForSystem(clock()) &&
            row.revision == pin.revision &&
            (registrationId == null || row.registrationId == registrationId)
}
