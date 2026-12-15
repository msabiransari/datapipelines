package co.datapipelines.application.admission

import co.datapipelines.authorization.Digest32
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.Duration
import java.util.UUID

/** One durable commit-window permit acquired immediately before an irreversible writer COMMIT (#1286 D1). */
data class WriteCommitPermit(
    val permitId: UUID,
    val datasourceId: String,
    val decisionId: UUID,
    val holdEpoch: Long,
    val operationKind: String,
)

/**
 * Thread-local routing marker distinguishing recovery-worker threads (`dp-write-recovery-*` and supervised writer
 * threads spawned by them) from request/operator threads so durable hold-gate queries take zero request-pool leases
 * during `WriteRecoverySweep.runOnce()` while request threads stay off the 4-connection worker pool (#1286 D1.2).
 */
internal object WriterHoldScope {
    private val workerThread = ThreadLocal.withInitial { false }

    fun isWorkerThread(): Boolean = workerThread.get()

    fun <T> withWorkerScope(
        worker: Boolean,
        block: () -> T,
    ): T {
        val previous = workerThread.get()
        workerThread.set(worker)
        return try {
            block()
        } finally {
            workerThread.set(previous)
        }
    }
}

/**
 * Durable restore-hold gate at the writer boundary (#1286 D1).
 *
 * Each method runs its own short bounded metadata transaction and commits before returning — never spanning writer I/O.
 * Standalone `#1285` tests without V73 use [NONE]; `WriteRecoveryAssembly.create` wires the primary-backed gate and
 * binds every governed [PostgresWriterSettlement] via `WriteRestoreHolds.govern`.
 */
interface WriterHoldGate {
    /**
     * Stage 1 pre-I/O check: returns the open `hold_epoch` (`0` before any hold row exists, otherwise the last
     * released epoch) or `null` when an active restore hold blocks [datasourceId].
     */
    fun currentEpochIfOpen(datasourceId: String): Long?

    /**
     * Stage 2 commit-window permit: under shared advisory lock on [datasourceId], verifies no hold is active and the
     * epoch still equals [expectedEpoch], persists a non-expiring decision-linked `write_hold_permits` row, registers
     * the permit as live in this process, and returns it; returns `null` if a hold arrived or cycled.
     */
    fun enterCommitWindow(
        datasourceId: String,
        expectedEpoch: Long,
        decisionId: UUID,
        commandDigest: Digest32,
        operationKind: String,
        remainingWindow: Duration,
    ): WriteCommitPermit?

    /** Deletes [permit] after driver-confirmed COMMIT or confirmed non-entry rollback. */
    fun completeCommitWindow(permit: WriteCommitPermit)

    /** Retains [permit] as `'uncertain'` when writer COMMIT was entered without a confirmed outcome. */
    fun markCommitWindowUncertain(permit: WriteCommitPermit)

    /** Marks [permitId] as no longer executing an in-process JDBC `commit()` call. */
    fun finishPermitExecution(permitId: UUID) = Unit

    /** True while [permitId]'s JDBC commit execution is still in progress in this JVM. */
    fun isPermitLiveInProcess(permitId: UUID): Boolean = false

    companion object {
        const val REASON_RESTORE_HOLD = "restore_hold_active"
        const val OP_WRITE = "write"
        const val OP_CANCEL = "cancel"

        /** Asserts no metadata transaction is active before writer-boundary hold checks or writer I/O. */
        internal fun requireNoActiveMetadataTransaction() {
            check(!TransactionSynchronizationManager.isActualTransactionActive()) {
                "Metadata transaction must not span writer hold gate or writer I/O"
            }
        }

        /** No-op gate for standalone `#1285` tests where V73 is not installed. */
        val NONE: WriterHoldGate =
            object : WriterHoldGate {
                override fun currentEpochIfOpen(datasourceId: String): Long = 0L

                override fun enterCommitWindow(
                    datasourceId: String,
                    expectedEpoch: Long,
                    decisionId: UUID,
                    commandDigest: Digest32,
                    operationKind: String,
                    remainingWindow: Duration,
                ): WriteCommitPermit =
                    WriteCommitPermit(
                        permitId = UUID.randomUUID(),
                        datasourceId = datasourceId,
                        decisionId = decisionId,
                        holdEpoch = expectedEpoch,
                        operationKind = operationKind,
                    )

                override fun completeCommitWindow(permit: WriteCommitPermit) = Unit

                override fun markCommitWindowUncertain(permit: WriteCommitPermit) = Unit
            }
    }
}
