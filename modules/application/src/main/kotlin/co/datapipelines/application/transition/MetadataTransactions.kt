package co.datapipelines.application.transition

import co.datapipelines.application.admission.WriteAdmissionRepository
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.TransactionStatus
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Duration

/**
 * Short READ COMMITTED transactions on the metadata primary (#1286). Every transaction re-bounds itself with #1285's
 * `applyLocalBudget`: lock waits and statements end within [statementBound] and the JDBC query timeout follows, so a
 * transaction never waits on a lock or statement longer than that and never spans writer I/O.
 *
 * The transaction manager must be the one the admission store's proxy uses, so that `closeJoining` joins it.
 */
internal class MetadataTransactions(
    private val transactionManager: PlatformTransactionManager,
    private val admissionRepository: WriteAdmissionRepository,
    private val statementBound: Duration = Duration.ofMillis(DEFAULT_BOUND_MS),
    private val clock: Clock = Clock.systemUTC(),
) {
    /** Runs [block] in one transaction; a block that decides against its writes marks the status rollback-only. */
    @Suppress("UNCHECKED_CAST")
    fun <T> run(block: (TransactionStatus) -> T): T {
        val template =
            TransactionTemplate(transactionManager).apply {
                isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED
                propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRED
            }
        val startedAt = clock.instant()
        return template.execute { status ->
            val spent = Duration.between(startedAt, clock.instant()).toMillis()
            admissionRepository.applyLocalBudget((statementBound.toMillis() - spent).coerceAtLeast(1L))
            block(status)
        } as T
    }

    companion object {
        /** The worker's checkout and statement bound (§A.2.1): two seconds. */
        const val DEFAULT_BOUND_MS = 2_000L
    }
}
