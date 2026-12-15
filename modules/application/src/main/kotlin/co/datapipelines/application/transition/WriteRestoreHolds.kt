package co.datapipelines.application.transition

import co.datapipelines.application.admission.PostgresWriterSettlement
import co.datapipelines.application.admission.WriterHoldGate
import co.datapipelines.authorization.WriterLookupOutcome
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * Independent evidence an operator pairs after a restore (#1286 §A.2.4, D1): the metadata and writer checkpoints,
 * the decision ids the metadata checkpoint holds, the decision ids the writer checkpoint holds receipts for, the
 * admission key pin of the restored deployment, decisions attested absent from the writer checkpoint, and any
 * unresolved commit-window permit IDs explicitly attested as quiescent at [writerCheckpointAt].
 */
data class PairedCheckpointEvidence(
    val metadataCheckpointAt: Instant,
    val writerCheckpointAt: Instant,
    val metadataDecisionIds: Set<UUID>,
    val writerReceiptDecisionIds: Set<UUID>,
    val keyPinHex: String,
    /** Decisions the operator attests absent from the writer checkpoint; settled by the worker only after release. */
    val reconciledAbsent: Set<UUID> = emptySet(),
    /** Unresolved commit-window permits attested quiescent at [writerCheckpointAt] (`>= permit.quiescedAt`). */
    val reconciledPermits: Set<UUID> = emptySet(),
)

/** One commit-window permit whose writer commit has not yet resolved durably (#1286 D1.3). */
data class UnresolvedHoldPermit(
    val permitId: UUID,
    val decisionId: UUID,
    val operationKind: String,
    val holdEpoch: Long,
    val state: String,
    val acquiredAt: Instant,
    val deadlineAt: Instant,
    val quiescedAt: Instant? = null,
)

/** Immediate outcome of placing a restore hold (#1286 D1.3): always blocks new protected work immediately. */
sealed interface RestoreHoldOutcome {
    val datasourceId: String
    val holdEpoch: Long

    data class Drained(
        override val datasourceId: String,
        override val holdEpoch: Long,
    ) : RestoreHoldOutcome

    data class Draining(
        override val datasourceId: String,
        override val holdEpoch: Long,
        val unresolvedPermits: List<UnresolvedHoldPermit>,
    ) : RestoreHoldOutcome
}

/** Observed quiescence status of a datasource's restore hold (#1286 D1.3). */
sealed interface HoldDrainStatus {
    data object NotHeld : HoldDrainStatus

    data class Drained(
        val holdEpoch: Long,
    ) : HoldDrainStatus

    data class Draining(
        val holdEpoch: Long,
        val unresolvedPermits: List<UnresolvedHoldPermit>,
    ) : HoldDrainStatus
}

/** What an explicit reactivation request decided. */
sealed interface ReactivationOutcome {
    data object Reactivated : ReactivationOutcome

    data class Refused(
        val reason: String,
        val unreconciled: Int = 0,
    ) : ReactivationOutcome
}

/**
 * The registration side of a restore hold (#1286 D1.3): verification runs outside any metadata transaction while
 * keeping the writer registration CLOSED, and local hold state opens ONLY after the durable primary release commits.
 */
interface RestoreHoldListener {
    /** Closes local writer hold state in this process. Idempotent. */
    fun onHold(datasourceId: String)

    /** Verifies the writer read-only OUTSIDE any metadata transaction while keeping the registration CLOSED. */
    fun verifyWriter(datasourceId: String): Boolean

    /** Opens local hold state ONLY after the durable release of [holdEpoch] committed on the metadata primary. */
    fun onReleased(
        datasourceId: String,
        holdEpoch: Long,
    ) = Unit
}

/**
 * Durable restore holds per writer datasource (#1286 §A.2.4, D1).
 *
 * Placing a hold immediately persists `active = TRUE` and advances `hold_epoch` on the metadata primary so every
 * replica refuses new protected activations, writes, replays and cancellations at the writer boundary even before
 * its next recovery tick. Pre-hold commits that already entered Stage 2 retain non-expiring decision-linked
 * `write_hold_permits` rows across timeouts and lost acknowledgements: [hold] returns [RestoreHoldOutcome.Drained]
 * only when zero unresolved permits remain and otherwise returns [RestoreHoldOutcome.Draining], blocking [reactivate]
 * (`REASON_DRAIN_PENDING`) until every permit either resolves on the pinned writer or has durable quiescence
 * covered by the checkpoint and is named in [PairedCheckpointEvidence.reconciledPermits].
 */
class WriteRestoreHolds internal constructor(
    private val keyPinHex: String,
    private val listener: RestoreHoldListener,
    private val store: RestoreHoldStore,
    private val clock: Clock = Clock.systemUTC(),
    maxPermitWindow: Duration = WriteRecoveryLimits.MAX_COMMIT_PERMIT_WINDOW,
) {
    private val governedSettlements = CopyOnWriteArrayList<PostgresWriterSettlement>()
    internal val holdGate: WriterHoldGate = PrimaryWriterHoldGate(store, maxPermitWindow, ::notifyHold)

    /**
     * Binds [settlement] to this process's durable primary-backed [WriterHoldGate] and registers it for read-only
     * permit-drain receipt checks and local hold-closure notifications (#1286 D1.2).
     */
    fun govern(settlement: PostgresWriterSettlement) {
        settlement.attachHoldGate(holdGate)
        if (governedSettlements.none { it === settlement }) {
            governedSettlements += settlement
        }
    }

    /**
     * Places a restore hold immediately across all replicas (closing local hold state even if primary fails) and
     * waits up to [drainTimeout] for pre-hold commit-window permits to drain. Never expires permits by clock time.
     */
    fun hold(
        datasourceId: String,
        reason: String,
        drainTimeout: Duration = DEFAULT_DRAIN_TIMEOUT,
    ): RestoreHoldOutcome {
        val deadlineNanos = drainDeadline(drainTimeout)
        WriterHoldGate.requireNoActiveMetadataTransaction()
        val placed =
            try {
                store.hold(datasourceId, reason)
            } finally {
                notifyHold(datasourceId)
            }
        return when (val status = awaitDrainUntil(datasourceId, deadlineNanos)) {
            is HoldDrainStatus.Drained -> RestoreHoldOutcome.Drained(datasourceId, status.holdEpoch)
            is HoldDrainStatus.Draining -> RestoreHoldOutcome.Draining(datasourceId, status.holdEpoch, status.unresolvedPermits)
            HoldDrainStatus.NotHeld -> RestoreHoldOutcome.Drained(datasourceId, placed.holdEpoch)
        }
    }

    /** Reads the primary; a hold another replica placed closes this process's hold state too. */
    fun isHeld(datasourceId: String): Boolean = store.isHeld(datasourceId).also { if (it) notifyHold(datasourceId) }

    /** Closes this process's hold state for every held datasource, whether or not it owes that datasource anything. */
    fun observe() = store.heldDatasources().forEach(::notifyHold)

    /** Returns the current drained-vs-draining status of [datasourceId] from the metadata primary. */
    fun drainStatus(datasourceId: String): HoldDrainStatus = toDrainStatus(store.readDrainSnapshot(datasourceId))

    /** Checks eligible permits on pinned writers within one [timeout]. Only a terminal receipt removes a permit. */
    @JvmOverloads
    fun reconcilePermits(
        datasourceId: String,
        timeout: Duration = PERMIT_PROBE_TIMEOUT,
    ): HoldDrainStatus {
        WriterHoldGate.requireNoActiveMetadataTransaction()
        return reconcilePermitsUntil(datasourceId, drainDeadline(timeout))
    }

    private fun reconcilePermitsUntil(
        datasourceId: String,
        deadlineNanos: Long,
    ): HoldDrainStatus {
        val snapshot = store.readDrainSnapshot(datasourceId)
        if (snapshot.activeHold == null || snapshot.permits.isEmpty()) return toDrainStatus(snapshot)
        var deletedAny = false
        val eligible =
            snapshot.permits
                .asSequence()
                .filter {
                    it.permit.state != RestoreHoldRepository.STATE_IN_FLIGHT || !snapshot.databaseNow.isBefore(it.permit.deadlineAt)
                }.iterator()
        while (deadlineNanos - System.nanoTime() > 0L && eligible.hasNext()) {
            val stored = eligible.next()
            val permit = stored.permit
            when (probePermit(datasourceId, stored, deadlineNanos)) {
                is WriterLookupOutcome.Found -> {
                    store.deletePermit(permit.permitId, datasourceId, permit.holdEpoch)
                    deletedAny = true
                }

                is WriterLookupOutcome.WriterUnavailable -> {
                    break
                }

                else -> {
                    Unit
                }
            }
        }
        return if (deletedAny) drainStatus(datasourceId) else toDrainStatus(snapshot)
    }

    /** Polls permit receipts outside metadata locks until drained, released, or [timeout] elapses. */
    fun awaitDrain(
        datasourceId: String,
        timeout: Duration = DEFAULT_DRAIN_TIMEOUT,
    ): HoldDrainStatus {
        WriterHoldGate.requireNoActiveMetadataTransaction()
        return awaitDrainUntil(datasourceId, drainDeadline(timeout))
    }

    private fun awaitDrainUntil(
        datasourceId: String,
        deadlineNanos: Long,
    ): HoldDrainStatus {
        while (true) {
            val status = reconcilePermitsUntil(datasourceId, deadlineNanos)
            if (status !is HoldDrainStatus.Draining) return status
            val remainingNanos = deadlineNanos - System.nanoTime()
            if (remainingNanos <= 0L) return status
            val sleepNanos = minOf(DRAIN_POLL_INTERVAL_NANOS, remainingNanos)
            try {
                TimeUnit.NANOSECONDS.sleep(sleepNanos)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return status
            }
        }
    }

    /**
     * Releases a hold only with verified writer compatibility, drained or reconciled commit permits, and paired
     * checkpoint evidence. Writer verification and permit reconciliation run outside any metadata transaction while
     * keeping the local writer registration CLOSED until the primary release commits `active = FALSE`.
     */
    fun reactivate(
        datasourceId: String,
        evidence: PairedCheckpointEvidence,
        outstanding: Set<UUID>,
    ): ReactivationOutcome {
        WriterHoldGate.requireNoActiveMetadataTransaction()
        val refusal = { admitted: Set<UUID> -> refusalOf(evidence, outstanding + admitted) }
        val inspected =
            store.inspect(datasourceId) { hold, admitted -> hold to refusal(admitted) }
                ?: return ReactivationOutcome.Refused(REASON_NOT_HELD)
        val (hold, refused) = inspected
        return refused ?: verifyAndRelease(datasourceId, hold, evidence, refusal)
    }

    private fun verifyAndRelease(
        datasourceId: String,
        hold: ActiveHold,
        evidence: PairedCheckpointEvidence,
        refusal: (Set<UUID>) -> ReactivationOutcome.Refused?,
    ): ReactivationOutcome {
        var released = false
        try {
            if (!listener.verifyWriter(datasourceId)) return ReactivationOutcome.Refused(REASON_VERIFICATION_FAILED)
            reconcilePermits(datasourceId)
            val outcome = store.release(datasourceId, hold, evidence, refusal)
            if (outcome is ReactivationOutcome.Reactivated) {
                released = true
                listener.onReleased(datasourceId, hold.holdEpoch)
                governedSettlements.forEach { it.releaseRestoreHold(datasourceId, hold.holdEpoch) }
            }
            return outcome
        } finally {
            if (!released) notifyHold(datasourceId)
        }
    }

    private fun probePermit(
        datasourceId: String,
        stored: StoredHoldPermit,
        deadlineNanos: Long,
    ): WriterLookupOutcome? {
        for (settlement in governedSettlements) {
            val remainingNanos = deadlineNanos - System.nanoTime()
            if (remainingNanos <= 0L) break
            val probeDeadline = clock.instant().plusNanos(minOf(remainingNanos, PERMIT_PROBE_TIMEOUT.toNanos()))
            val outcome =
                runCatching {
                    settlement.lookupForPermitDrain(stored.permit.decisionId, stored.commandDigest, datasourceId, probeDeadline)
                }.getOrElse { WriterLookupOutcome.WriterUnavailable("writer_unavailable") }
            if (outcome is WriterLookupOutcome.Found || outcome is WriterLookupOutcome.WriterUnavailable) return outcome
        }
        return null
    }

    private fun drainDeadline(timeout: Duration): Long = System.nanoTime() + timeout.toNanos().coerceAtLeast(0L)

    private fun notifyHold(datasourceId: String) {
        listener.onHold(datasourceId)
        governedSettlements.forEach { it.markRestoreHeld(datasourceId) }
    }

    private fun toDrainStatus(snapshot: DrainSnapshot): HoldDrainStatus {
        val active = snapshot.activeHold ?: return HoldDrainStatus.NotHeld
        return if (snapshot.permits.isEmpty()) {
            HoldDrainStatus.Drained(active.holdEpoch)
        } else {
            HoldDrainStatus.Draining(active.holdEpoch, snapshot.permits.map { it.permit })
        }
    }

    private fun refusalOf(
        evidence: PairedCheckpointEvidence,
        outstanding: Set<UUID>,
    ): ReactivationOutcome.Refused? {
        val unreconciled =
            outstanding.count {
                it !in evidence.metadataDecisionIds || (it !in evidence.writerReceiptDecisionIds && it !in evidence.reconciledAbsent)
            }
        val reason =
            when {
                evidence.keyPinHex != keyPinHex -> REASON_KEY_DISCONTINUITY
                evidence.writerCheckpointAt.isBefore(evidence.metadataCheckpointAt) -> REASON_WRITER_EARLIER
                unreconciled > 0 -> REASON_UNRECONCILED
                else -> null
            }
        return reason?.let { ReactivationOutcome.Refused(it, unreconciled) }
    }

    companion object {
        const val REASON_NOT_HELD = "not_held"
        const val REASON_KEY_DISCONTINUITY = "key_discontinuity"
        const val REASON_WRITER_EARLIER = "writer_checkpoint_earlier"
        const val REASON_UNRECONCILED = "unreconciled_decisions"
        const val REASON_VERIFICATION_FAILED = "writer_verification_failed"
        const val REASON_HOLD_CHANGED = "hold_changed"
        const val REASON_DRAIN_PENDING = "drain_pending"
        val DEFAULT_DRAIN_TIMEOUT: Duration = Duration.ofSeconds(2)
        private val PERMIT_PROBE_TIMEOUT: Duration = Duration.ofSeconds(2)
        private val DRAIN_POLL_INTERVAL_NANOS = TimeUnit.MILLISECONDS.toNanos(10L)

        /** A process with no writer registration of its own to close or verify. */
        internal val NO_REGISTRATION =
            object : RestoreHoldListener {
                override fun onHold(datasourceId: String) = Unit

                override fun verifyWriter(datasourceId: String): Boolean = true
            }

        /** No datasource held and nothing persisted; for unit tests without a metadata database. */
        fun none(keyPinHex: String): WriteRestoreHolds = WriteRestoreHolds(keyPinHex, NO_REGISTRATION, InMemoryRestoreHoldStore())
    }
}
