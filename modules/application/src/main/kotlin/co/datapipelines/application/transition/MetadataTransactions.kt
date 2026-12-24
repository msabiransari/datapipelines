package co.datapipelines.application.transition

import co.datapipelines.application.admission.WriteAdmissionRepository
import co.datapipelines.application.business.BusinessAssignmentRecoveryReads
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.TransactionStatus
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Duration
import javax.sql.DataSource

/**
 * Short READ COMMITTED transactions on the metadata primary (#1286). Every transaction re-bounds itself with #1285's
 * `applyLocalBudget`: lock waits and statements end within [statementBound] and the JDBC query timeout follows, so a
 * transaction never waits on a lock or statement longer than that and never spans writer I/O.
 *
 * The transaction manager must be the one the admission store's proxy uses, so that `closeJoining` joins it.
 *
 * [joined] is set only for the worker's own pool. The domain adapters a finalization calls know the request-side
 * metadata DataSource; for the length of a worker transaction that DataSource answers with the worker's connection, so
 * their reads and writes are part of the worker's one transaction and take nothing from the request pool.
 */
internal class MetadataTransactions(
    private val transactionManager: PlatformTransactionManager,
    private val admissionRepository: WriteAdmissionRepository,
    private val statementBound: Duration = Duration.ofMillis(DEFAULT_BOUND_MS),
    private val clock: Clock = Clock.systemUTC(),
    private val joined: JoinedDataSource? = null,
) : BusinessAssignmentRecoveryReads {
    override fun <T> read(block: () -> T): T = run { block() }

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
            if (joined == null) block(status) else joined.during { block(status) }
        } as T
    }

    companion object {
        /** The worker's checkout and statement bound (§A.2.1): two seconds. */
        const val DEFAULT_BOUND_MS = 2_000L
    }
}

/** Makes [alias] resolve to the connection the current transaction already holds on [owner]. */
internal class JoinedDataSource(
    private val owner: DataSource,
    private val alias: DataSource,
) {
    /**
     * Binds the owner's active connection holder under [alias] for [block]. The holder stays the owner's: it is unbound
     * here, before the owner's transaction manager commits or rolls back and returns the connection to its pool.
     */
    fun <T> during(block: () -> T): T {
        val holder = checkNotNull(TransactionSynchronizationManager.getResource(owner)) { "No transaction on the owning DataSource" }
        if (TransactionSynchronizationManager.hasResource(alias)) return block()
        TransactionSynchronizationManager.bindResource(alias, holder)
        return try {
            block()
        } finally {
            TransactionSynchronizationManager.unbindResource(alias)
        }
    }
}
