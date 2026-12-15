package co.datapipelines.application.transition

import co.datapipelines.application.admission.WriteCommitPermit
import co.datapipelines.application.admission.WriterHoldGate
import co.datapipelines.application.admission.WriterHoldScope
import co.datapipelines.authorization.Digest32
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Routes restore-hold queries to the worker metadata pool whenever running inside `WriteRecoverySweep` (including
 * `dp-write-recovery-*` and supervised writer threads spawned by it) and to the request metadata pool on request or
 * operator threads (#1286 D1.2).
 */
internal class RoutingRestoreHoldStore(
    private val requestStore: RestoreHoldStore,
    private val workerStore: RestoreHoldStore,
) : RestoreHoldStore {
    private fun delegate(): RestoreHoldStore = if (WriterHoldScope.isWorkerThread()) workerStore else requestStore

    override fun hold(
        datasourceId: String,
        reason: String,
    ): ActiveHold = delegate().hold(datasourceId, reason)

    override fun isHeld(datasourceId: String): Boolean = delegate().isHeld(datasourceId)

    override fun heldDatasources(): List<String> = delegate().heldDatasources()

    override fun <T> inspect(
        datasourceId: String,
        block: (ActiveHold, Set<UUID>) -> T,
    ): T? = delegate().inspect(datasourceId, block)

    override fun release(
        datasourceId: String,
        expected: ActiveHold,
        evidence: PairedCheckpointEvidence,
        refusal: (Set<UUID>) -> ReactivationOutcome.Refused?,
        isPermitLive: (UUID) -> Boolean,
    ): ReactivationOutcome = delegate().release(datasourceId, expected, evidence, refusal, isPermitLive)

    override fun currentEpochIfOpen(datasourceId: String): Long? = delegate().currentEpochIfOpen(datasourceId)

    override fun enterCommitWindow(
        datasourceId: String,
        expectedEpoch: Long,
        decisionId: UUID,
        commandDigest: Digest32,
        operationKind: String,
        window: Duration,
    ): WriteCommitPermit? = delegate().enterCommitWindow(datasourceId, expectedEpoch, decisionId, commandDigest, operationKind, window)

    override fun deletePermit(
        permitId: UUID,
        datasourceId: String,
        holdEpoch: Long,
    ) = delegate().deletePermit(permitId, datasourceId, holdEpoch)

    override fun markPermitUncertain(
        permitId: UUID,
        datasourceId: String,
        holdEpoch: Long,
    ) = delegate().markPermitUncertain(permitId, datasourceId, holdEpoch)

    override fun readDrainSnapshot(datasourceId: String): DrainSnapshot = delegate().readDrainSnapshot(datasourceId)
}

/**
 * Primary-backed [WriterHoldGate] wired by `WriteRecoveryAssembly.create` (#1286 D1.2).
 *
 * Tracks [livePermitIds] in-process from permit acquisition until the JDBC `commit()` call actually returns (even
 * across abandoned commit timeouts), enforces `!TransactionSynchronizationManager.isActualTransactionActive()`,
 * and notifies local hold closure immediately whenever an active hold is observed.
 */
internal class PrimaryWriterHoldGate(
    private val store: RestoreHoldStore,
    private val maxPermitWindow: Duration = WriteRecoveryLimits.MAX_COMMIT_PERMIT_WINDOW,
    private val onHoldObserved: (String) -> Unit,
) : WriterHoldGate {
    private val livePermitIds: MutableSet<UUID> = ConcurrentHashMap.newKeySet()

    override fun currentEpochIfOpen(datasourceId: String): Long? {
        WriterHoldGate.requireNoActiveMetadataTransaction()
        val epoch = store.currentEpochIfOpen(datasourceId)
        if (epoch == null) onHoldObserved(datasourceId)
        return epoch
    }

    override fun enterCommitWindow(
        datasourceId: String,
        expectedEpoch: Long,
        decisionId: UUID,
        commandDigest: Digest32,
        operationKind: String,
        remainingWindow: Duration,
    ): WriteCommitPermit? {
        WriterHoldGate.requireNoActiveMetadataTransaction()
        val maxAllowedMs = WriteRecoveryLimits.MAX_COMMIT_PERMIT_WINDOW.toMillis()
        val boundedMs = minOf(remainingWindow.toMillis(), maxPermitWindow.toMillis()).coerceIn(1L, maxAllowedMs)
        val permit =
            store.enterCommitWindow(
                datasourceId = datasourceId,
                expectedEpoch = expectedEpoch,
                decisionId = decisionId,
                commandDigest = commandDigest,
                operationKind = operationKind,
                window = Duration.ofMillis(boundedMs),
            )
        if (permit == null) {
            onHoldObserved(datasourceId)
            return null
        }
        livePermitIds += permit.permitId
        return permit
    }

    override fun completeCommitWindow(permit: WriteCommitPermit) {
        WriterHoldGate.requireNoActiveMetadataTransaction()
        store.deletePermit(permit.permitId, permit.datasourceId, permit.holdEpoch)
    }

    override fun markCommitWindowUncertain(permit: WriteCommitPermit) {
        WriterHoldGate.requireNoActiveMetadataTransaction()
        store.markPermitUncertain(permit.permitId, permit.datasourceId, permit.holdEpoch)
    }

    override fun finishPermitExecution(permitId: UUID) {
        livePermitIds.remove(permitId)
    }

    override fun isPermitLiveInProcess(permitId: UUID): Boolean = permitId in livePermitIds
}
