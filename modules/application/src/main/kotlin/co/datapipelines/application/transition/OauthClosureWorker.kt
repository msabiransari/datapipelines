package co.datapipelines.application.transition

import co.datapipelines.auth.oauth.OauthPendingTarget
import co.datapipelines.auth.oauth.OauthReceiptLease
import co.datapipelines.auth.oauth.OauthReceiptRow
import co.datapipelines.auth.oauth.OauthRevocationRepository
import co.datapipelines.auth.oauth.SignInClosureNudge
import co.datapipelines.authorization.Digest32
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.transaction.TransactionException
import java.time.Duration
import java.util.UUID

/** How much one worker turn may do. A receipt that does not finish is due again after a growing, bounded delay. */
data class OauthClosureLimits(
    val receiptsPerRun: Int = 50,
    val batchesPerReceipt: Int = 20,
    val lease: Duration = LEASE,
    val firstRetry: Duration = FIRST_RETRY,
    val maximumRetry: Duration = Duration.ofHours(1),
) {
    init {
        require(receiptsPerRun in 1..MAX_RECEIPTS && batchesPerReceipt in 1..MAX_BATCHES) { "a closure turn is bounded" }
        require(lease > Duration.ZERO && firstRetry > Duration.ZERO && maximumRetry >= firstRetry) { "closure delays are positive" }
    }

    private companion object {
        const val MAX_RECEIPTS = 500
        const val MAX_BATCHES = 100
        val LEASE: Duration = Duration.ofMinutes(2)
        val FIRST_RETRY: Duration = Duration.ofSeconds(5)
    }
}

/** What one worker turn did. [deferred] receipts keep their closed fences and wait for writes or for the primary. */
data class OauthClosureReport(
    val settled: Int = 0,
    val deferred: Int = 0,
) {
    operator fun plus(other: OauthClosureReport) = OauthClosureReport(settled + other.settled, deferred + other.deferred)
}

/**
 * Completes the durable receipts of one side (#1239 §A.4): closes what a logout, factor change or withdrawal left under it
 * through the fences, then settles the receipt once every write admitted before the close has ended.
 *
 * It holds a short lease per receipt, so two instances never repeat one another's work, and it holds no metadata
 * transaction across receipts. Every step is an exact retry of the receipt's own command: a lost instance is resumed.
 */
internal class OauthClosureWorker(
    private val coordinator: OauthClosureCoordinator,
    private val repository: OauthRevocationRepository,
    private val transactions: MetadataTransactions,
    private val limits: OauthClosureLimits,
) {
    fun runOnce(): OauthClosureReport = run(limits.receiptsPerRun, only = null)

    fun runReceipt(receiptId: UUID): OauthClosureReport = run(1, receiptId)

    private fun run(
        limit: Int,
        only: UUID?,
    ): OauthClosureReport {
        val leases = transactions.run { repository.lease(limit, limits.lease, only) }
        return leases.fold(OauthClosureReport()) { report, lease ->
            report + if (complete(lease)) OauthClosureReport(settled = 1) else OauthClosureReport(deferred = 1)
        }
    }

    private fun complete(lease: OauthReceiptLease): Boolean {
        val settled =
            try {
                advance(lease.receiptId)
            } catch (e: DataAccessException) {
                deferred(lease.receiptId, e)
            } catch (e: TransactionException) {
                deferred(lease.receiptId, e)
            }
        if (!settled) transactions.run { repository.release(lease, limits.firstRetry, limits.maximumRetry) }
        return settled
    }

    private fun advance(receiptId: UUID): Boolean {
        val receipt = repository.find(receiptId) ?: return false
        if (!receipt.sealed) closeDerived(receipt)?.let { return it }
        return transactions.run { repository.reconcile(receiptId) }
    }

    /** Closes the derived rows in batches; null once the receipt is sealed, otherwise what this turn ends with. */
    private fun closeDerived(receipt: OauthReceiptRow): Boolean? {
        repeat(limits.batchesPerReceipt) {
            val found = repository.unattachedTargets(receipt, OauthClosureCommand.MAX_TARGETS + 1)
            if (found.isEmpty()) return finishWithoutTargets(receipt)
            val last = found.size <= OauthClosureCommand.MAX_TARGETS
            val stopped =
                when (val outcome = coordinator.begin(commandOf(receipt, found.take(OauthClosureCommand.MAX_TARGETS), last))) {
                    is OauthClosureOutcome.Closed -> null
                    is OauthClosureOutcome.Refused -> refused(receipt.id, outcome.reason)
                    is OauthClosureOutcome.Unavailable -> refused(receipt.id, outcome.reason)
                }
            if (stopped != null || last) return stopped
        }
        return false
    }

    /** Nothing derived is left: an earlier turn attached everything without sealing, or there was never anything to close. */
    private fun finishWithoutTargets(receipt: OauthReceiptRow): Boolean? =
        if (transactions.run { repository.settleEmpty(receipt.id) } == 1) {
            true
        } else {
            transactions.run { repository.seal(receipt.id) }
            null
        }

    private fun commandOf(
        receipt: OauthReceiptRow,
        found: List<OauthPendingTarget>,
        last: Boolean,
    ) = OauthClosureCommand(
        side = repository.side,
        namespace = repository.side.namespace,
        trigger = receipt.trigger,
        commandKey = Digest32.of(receipt.commandKey),
        originDigest = Digest32.of(receipt.commandDigest),
        origin = receipt.origin,
        correlationId = receipt.correlationId,
        targets = found.map { OauthClosureTarget(it.kind, it.id, it.revision) },
        finalBatch = last,
    )

    private fun refused(
        receiptId: UUID,
        reason: String,
    ): Boolean {
        LOG.warn("event=auth.oauth_closure_deferred receipt_id={} reason={}", receiptId, reason)
        return false
    }

    private fun deferred(
        receiptId: UUID,
        cause: RuntimeException,
    ): Boolean = refused(receiptId, cause.javaClass.simpleName)

    private companion object {
        val LOG = LoggerFactory.getLogger(OauthClosureWorker::class.java)
    }
}

/**
 * The closure work a running instance owes, as the retention tick and a finished logout see it: application and JDK types
 * only. Without an active write-recovery runtime it is inactive and touches nothing; receipts wait durably (#1327 installs
 * the runtime).
 */
class OauthClosureMaintenance internal constructor(
    private val workers: List<OauthClosureWorker>,
) : SignInClosureNudge {
    val isActive: Boolean get() = workers.isNotEmpty()

    fun runOnce(): OauthClosureReport = workers.fold(OauthClosureReport()) { report, worker -> report + worker.runOnce() }

    override fun due(receiptId: UUID) {
        workers.forEach { it.runReceipt(receiptId) }
    }

    companion object {
        fun inactive(): OauthClosureMaintenance = OauthClosureMaintenance(emptyList())
    }
}
