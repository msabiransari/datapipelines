package co.datapipelines.application.business

import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.TransactionStatus
import org.springframework.transaction.support.TransactionTemplate

/**
 * Explicit transactions on the metadata primary for the Business administration classes (#1292). They are opened in code
 * and not by a proxy, so a class built without a Spring context can never run its statements outside one.
 */
internal class BusinessTransactions(
    private val transactionManager: PlatformTransactionManager,
) {
    /** One new READ COMMITTED transaction. The block marks the status rollback-only to leave nothing behind. */
    fun <T : Any> run(block: (TransactionStatus) -> T): T =
        requireNotNull(template(TransactionDefinition.ISOLATION_READ_COMMITTED).execute(block)) {
            "A Business transaction returned nothing"
        }

    /** One new read-only transaction in which every statement sees the same state. */
    fun <T : Any> readConsistently(block: () -> T): T =
        requireNotNull(
            template(TransactionDefinition.ISOLATION_REPEATABLE_READ).apply { isReadOnly = true }.execute { block() },
        ) { "A Business read returned nothing" }

    private fun template(isolation: Int): TransactionTemplate =
        TransactionTemplate(transactionManager).apply {
            isolationLevel = isolation
            propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
        }
}
