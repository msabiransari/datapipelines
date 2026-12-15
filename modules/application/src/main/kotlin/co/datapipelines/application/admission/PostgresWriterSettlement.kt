package co.datapipelines.application.admission

import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.WriterLookupOutcome
import co.datapipelines.authorization.WriterSettlement
import co.datapipelines.authorization.WriterSettlementOutcome
import co.datapipelines.datasources.DatasourceRegistry
import java.sql.Connection
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/** Result of acquiring one verified connection for a settled write. */
internal sealed interface VerifiedLeaseOutcome {
    data class Leased(
        val lease: VerifiedWriterLease,
    ) : VerifiedLeaseOutcome

    data class Refused(
        val reason: String,
    ) : VerifiedLeaseOutcome
}

/**
 * PostgreSQL implementation of [WriterSettlement] (#1285 §A.3, #1286 D1).
 *
 * Enforces:
 * - An established or explicit registration + database-identity pin before any protected use; a missing,
 *   closed or drifted pin fails closed and never adopts the writer it finds.
 * - Durable restore-hold enforcement on every replica via [WriterHoldGate] (Stage-1 pre-I/O check before leasing
 *   any writer connection, and Stage-2 decision-linked commit-window permits around irreversible writer COMMITs),
 *   never holding a metadata transaction across writer I/O.
 * - One leased physical connection per operation: the connection that was verified is the one that settles,
 *   looks up or is handed to the settled local write.
 * - One remaining deadline over resolution, pool wait, verification, statements and commit.
 * - No cancellation inferred from a timeout, a lost acknowledgement or an unavailable writer; a pinned writer
 *   that answers with another identity, version or digest is quarantined.
 */
class PostgresWriterSettlement(
    registry: DatasourceRegistry,
    bindings: WriterBindingResolver,
    private val verifier: WriterSettlementVerifier = WriterSettlementVerifier(),
    private val clock: Clock = Clock.systemUTC(),
    private val barrier: WriterHandoffBarrier = WriterHandoffBarrier.NOOP,
    holdGate: WriterHoldGate = WriterHoldGate.NONE,
) : WriterSettlement {
    private val activations = WriterActivations()
    private val support = WriterSettlementSupport(registry, bindings, verifier, activations)
    private val gate = AtomicReference(holdGate)

    /** Binds this settlement instance to a durable primary-backed [WriterHoldGate] (#1286 D1.2). */
    internal fun attachHoldGate(holdGate: WriterHoldGate) {
        gate.set(holdGate)
    }

    /**
     * Verifies a writer registration and opens its activation, establishing the pin on first success. Any other
     * result closes the activation and keeps an earlier pin, so a repeated call cannot adopt a swapped database.
     */
    fun verifyForActivation(
        datasourceId: String,
        timeout: Duration = ACTIVATION_TIMEOUT,
    ): WriterVerificationReport {
        WriterHoldGate.requireNoActiveMetadataTransaction()
        if (checkOpenHoldEpoch(datasourceId) == null) {
            return WriterVerificationReport.unavailable(WriterHoldGate.REASON_RESTORE_HOLD)
        }
        val report =
            WriterOperationSupervisor.run(
                budget = OperationBudget.ofDuration(clock, timeout),
                onExpired = { WriterVerificationReport.unavailable("deadline_exceeded") },
                onFailure = { WriterVerificationReport.unavailable("writer_pool_unavailable") },
            ) { operation -> activate(operation, datasourceId, openImmediately = true) }
        if (!report.isCompatible) activations.close(datasourceId, report.compatibility.reason ?: "writer_incompatible")
        return report
    }

    /**
     * Verifies a held writer read-only outside any metadata transaction while keeping the registration CLOSED until
     * [releaseRestoreHold] is invoked after the primary commits `active = FALSE` (#1286 D1.3).
     */
    fun verifyForHoldRelease(
        datasourceId: String,
        timeout: Duration = ACTIVATION_TIMEOUT,
    ): WriterVerificationReport {
        WriterHoldGate.requireNoActiveMetadataTransaction()
        return WriterOperationSupervisor.run(
            budget = OperationBudget.ofDuration(clock, timeout),
            onExpired = { WriterVerificationReport.unavailable("deadline_exceeded") },
            onFailure = { WriterVerificationReport.unavailable("writer_pool_unavailable") },
        ) { operation -> activate(operation, datasourceId, openImmediately = false) }
    }

    /** Closes local restore-hold state in this process without erasing the established pin. Idempotent. */
    fun markRestoreHeld(datasourceId: String) {
        activations.markHeld(datasourceId)
    }

    /** Opens the stashed verified pin and clears local hold state ONLY after primary release of [holdEpoch]. */
    fun releaseRestoreHold(
        datasourceId: String,
        holdEpoch: Long,
    ) {
        WriterHoldGate.requireNoActiveMetadataTransaction()
        val currentGate = gate.get()
        if (currentGate !== WriterHoldGate.NONE && currentGate.currentEpochIfOpen(datasourceId) != holdEpoch) {
            activations.markHeld(datasourceId)
            return
        }
        activations.releaseHold(datasourceId)
    }

    /**
     * Forgets the established pin for explicit operator recovery, for example after a reinstall. Protected use
     * stays refused until [verifyForActivation] establishes the new one.
     */
    fun clearVerifiedCache(datasourceId: String) {
        activations.forget(datasourceId)
    }

    /**
     * Closes the activation for operator quarantine/incompatibility and keeps the pin, so protected use stays
     * refused until [verifyForActivation] succeeds again against the same database.
     */
    fun closeActivation(
        datasourceId: String,
        reason: String,
    ) {
        activations.close(datasourceId, reason)
    }

    override fun settle(
        decisionId: UUID,
        commandDigest: Digest32,
        datasourceId: String,
        deadline: Instant,
    ): WriterSettlementOutcome {
        WriterHoldGate.requireNoActiveMetadataTransaction()
        val capturedEpoch =
            checkOpenHoldEpoch(datasourceId)
                ?: return WriterSettlementOutcome.WriterUnavailable(WriterHoldGate.REASON_RESTORE_HOLD)
        val activePermit = AtomicReference<WriteCommitPermit?>(null)
        return WriterOperationSupervisor.run(
            budget = OperationBudget.until(clock, deadline),
            onExpired = { committing ->
                if (committing) markPermitUncertainQuietly(activePermit.get())
                WriterSettlementOutcome.WriterUnavailable(if (committing) "commit_timeout_outcome_unknown" else "deadline_exceeded")
            },
            onFailure = { committing ->
                if (committing) markPermitUncertainQuietly(activePermit.get())
                WriterSettlementOutcome.WriterUnavailable(if (committing) "commit_outcome_unknown" else "writer_unavailable")
            },
        ) { operation ->
            when (val resolved = support.resolvePinned(datasourceId)) {
                is WriterSettlementSupport.PinnedWriter.Refused -> {
                    WriterSettlementOutcome.WriterUnavailable(resolved.reason)
                }

                is WriterSettlementSupport.PinnedWriter.Resolved -> {
                    support.onLease(operation, resolved) { conn ->
                        settleOn(operation, conn, resolved, decisionId, commandDigest, capturedEpoch, activePermit)
                    }
                }
            }
        }
    }

    override fun lookup(
        decisionId: UUID,
        commandDigest: Digest32,
        datasourceId: String,
        deadline: Instant,
    ): WriterLookupOutcome {
        WriterHoldGate.requireNoActiveMetadataTransaction()
        if (checkOpenHoldEpoch(datasourceId) == null) {
            return WriterLookupOutcome.WriterUnavailable(WriterHoldGate.REASON_RESTORE_HOLD)
        }
        return runLookup(decisionId, commandDigest, datasourceId, deadline, allowHeld = false)
    }

    /**
     * Strictly read-only receipt check for restore-hold permit drain (`SET LOCAL transaction_read_only = on`,
     * exact established `VerifiedWriterPin` verification) bypassing only the hold-closure flag (#1286 D1.3).
     * A settlement without a binding for this datasource returns null.
     */
    internal fun lookupForPermitDrain(
        decisionId: UUID,
        commandDigest: Digest32,
        datasourceId: String,
        deadline: Instant,
    ): WriterLookupOutcome? {
        WriterHoldGate.requireNoActiveMetadataTransaction()
        return runLookup(decisionId, commandDigest, datasourceId, deadline, allowHeld = true)
            .takeUnless { it is WriterLookupOutcome.WriterUnavailable && it.reason == WriterSettlementSupport.REASON_NO_BINDING }
    }

    /** Leases and verifies the one connection a settled write will run on, inside the remaining [deadline]. */
    internal fun acquireVerifiedLease(
        datasourceId: String,
        resourceWorkspaceId: String,
        deadline: Instant,
    ): VerifiedLeaseOutcome {
        WriterHoldGate.requireNoActiveMetadataTransaction()
        val capturedEpoch =
            checkOpenHoldEpoch(datasourceId)
                ?: return VerifiedLeaseOutcome.Refused(WriterHoldGate.REASON_RESTORE_HOLD)
        return WriterOperationSupervisor.run(
            budget = OperationBudget.until(clock, deadline),
            onExpired = { VerifiedLeaseOutcome.Refused("deadline_exceeded") },
            onFailure = { VerifiedLeaseOutcome.Refused("writer_unavailable") },
        ) { operation ->
            when (val resolved = support.resolvePinned(datasourceId)) {
                is WriterSettlementSupport.PinnedWriter.Refused -> {
                    VerifiedLeaseOutcome.Refused(resolved.reason)
                }

                is WriterSettlementSupport.PinnedWriter.Resolved -> {
                    if (resolved.binding.workspaceId.toString() != resourceWorkspaceId) {
                        VerifiedLeaseOutcome.Refused("writer_workspace_mismatch")
                    } else {
                        support.leaseVerified(operation, resolved, capturedEpoch, barrier)
                    }
                }
            }
        }
    }

    internal fun enterWriteCommitWindow(
        lease: VerifiedWriterLease,
        decisionId: UUID,
        commandDigest: Digest32,
        remainingWindow: Duration,
    ): WriteCommitPermit? {
        WriterHoldGate.requireNoActiveMetadataTransaction()
        val permit =
            gate.get().enterCommitWindow(
                datasourceId = lease.binding.datasourceId,
                expectedEpoch = lease.capturedHoldEpoch,
                decisionId = decisionId,
                commandDigest = commandDigest,
                operationKind = WriterHoldGate.OP_WRITE,
                remainingWindow = remainingWindow,
            )
        if (permit == null) activations.markHeld(lease.binding.datasourceId)
        return permit
    }

    internal fun completeWriteCommitWindow(permit: WriteCommitPermit) {
        gate.get().completeCommitWindow(permit)
    }

    internal fun markWriteCommitWindowUncertain(permit: WriteCommitPermit) {
        gate.get().markCommitWindowUncertain(permit)
    }

    internal fun markWriteCommitWindowQuiesced(permit: WriteCommitPermit) {
        gate.get().markCommitWindowQuiesced(permit)
    }

    /** True while the live binding and registration still match what [lease] was verified under. */
    internal fun isRegistrationCurrent(lease: VerifiedWriterLease): Boolean = support.isCurrent(lease.binding, lease.pin.registration)

    /** Re-reads the version and identity on the verified connection right before it is used. */
    internal fun identityProblem(
        operation: WriterOperation,
        conn: Connection,
        pin: VerifiedWriterPin,
    ): String? {
        val observed = verifier.readVersionAndIdentity(operation, conn)
        return when {
            observed == null -> WriterSettlementVerifier.REASON_VERSION_MISMATCH
            observed.first != WriterSettlementPackage.EXPECTED_WRITER_CONTRACT_VERSION -> WriterSettlementVerifier.REASON_VERSION_MISMATCH
            observed.second != pin.identity -> WriterSettlementVerifier.REASON_IDENTITY_CHANGED
            else -> null
        }
    }

    private fun checkOpenHoldEpoch(datasourceId: String): Long? {
        val currentGate = gate.get()
        if (currentGate === WriterHoldGate.NONE) {
            return if (activations.isHeld(datasourceId)) null else 0L
        }
        val openEpoch = currentGate.currentEpochIfOpen(datasourceId)
        if (openEpoch == null) {
            activations.markHeld(datasourceId)
            return null
        }
        activations.clearHeld(datasourceId)
        return openEpoch
    }

    private fun runLookup(
        decisionId: UUID,
        commandDigest: Digest32,
        datasourceId: String,
        deadline: Instant,
        allowHeld: Boolean,
    ): WriterLookupOutcome =
        WriterOperationSupervisor.run(
            budget = OperationBudget.until(clock, deadline),
            onExpired = { WriterLookupOutcome.WriterUnavailable("deadline_exceeded") },
            onFailure = { WriterLookupOutcome.WriterUnavailable("writer_unavailable") },
        ) { operation ->
            when (val resolved = support.resolvePinned(datasourceId, allowHeld = allowHeld)) {
                is WriterSettlementSupport.PinnedWriter.Refused -> {
                    WriterLookupOutcome.WriterUnavailable(resolved.reason)
                }

                is WriterSettlementSupport.PinnedWriter.Resolved -> {
                    support.onLease(operation, resolved) { conn ->
                        lookupOn(operation, conn, resolved, decisionId, commandDigest, allowHeld)
                    }
                }
            }
        }

    private fun activate(
        operation: WriterOperation,
        datasourceId: String,
        openImmediately: Boolean,
    ): WriterVerificationReport {
        val candidate =
            when (val resolved = support.resolveRegistration(datasourceId)) {
                is WriterSettlementSupport.RegistrationLookup.Missing -> return WriterVerificationReport.unavailable(resolved.reason)
                is WriterSettlementSupport.RegistrationLookup.Found -> resolved
            }
        val established = activations.establishedPin(datasourceId)
        val problem = candidate.registration.shapeProblem() ?: support.pinProblem(candidate, established)
        if (problem != null) return WriterVerificationReport.incompatible(problem)

        val report =
            support.verifyAndRelease(operation, candidate.datasource, candidate.binding.expectedIdentity ?: established?.identity)
        val identity = report.identity
        return when {
            !report.isCompatible || identity == null -> {
                report
            }

            openImmediately && !activations.open(datasourceId, VerifiedWriterPin(candidate.registration, identity)) -> {
                WriterVerificationReport.incompatible("writer_identity_pin_conflict")
            }

            !openImmediately && !activations.stashVerifiedCandidate(datasourceId, VerifiedWriterPin(candidate.registration, identity)) -> {
                WriterVerificationReport.incompatible("writer_identity_pin_conflict")
            }

            else -> {
                report
            }
        }
    }

    private fun settleOn(
        operation: WriterOperation,
        conn: Connection,
        writer: WriterSettlementSupport.PinnedWriter.Resolved,
        decisionId: UUID,
        commandDigest: Digest32,
        capturedEpoch: Long,
        activePermit: AtomicReference<WriteCommitPermit?>,
    ): WriterSettlementOutcome {
        val report = verifier.verifyReadOnly(operation, conn, writer.pin.identity)
        if (!report.isCompatible) return support.settlementRefusal(report)
        barrier.afterVerification(writer.binding.datasourceId)

        val priorAutoCommit = conn.autoCommit
        conn.autoCommit = false
        operation.applyLocalTimeouts(conn)
        val outcome =
            when {
                !support.isCurrent(writer.binding, writer.pin.registration) -> {
                    conn.rollback()
                    WriterSettlementOutcome.WriterUnavailable(REASON_REGISTRATION_CHANGED)
                }

                else -> {
                    val problem = identityProblem(operation, conn, writer.pin)
                    if (problem != null) {
                        conn.rollback()
                        WriterSettlementOutcome.Quarantined(problem)
                    } else {
                        commitCancelIfNew(operation, conn, writer, decisionId, commandDigest, capturedEpoch, activePermit)
                    }
                }
            }
        conn.autoCommit = priorAutoCommit
        return outcome
    }

    @Suppress("TooGenericExceptionCaught")
    private fun commitCancelIfNew(
        operation: WriterOperation,
        conn: Connection,
        writer: WriterSettlementSupport.PinnedWriter.Resolved,
        decisionId: UUID,
        commandDigest: Digest32,
        capturedEpoch: Long,
        activePermit: AtomicReference<WriteCommitPermit?>,
    ): WriterSettlementOutcome {
        val cancelled = WriterStatements.cancel(operation, conn, decisionId, commandDigest)
        return when (cancelled) {
            is WriterStatements.CancelResult.Rejected -> {
                conn.rollback()
                cancelled.outcome
            }

            is WriterStatements.CancelResult.Existing -> {
                conn.rollback()
                cancelled.outcome
            }

            is WriterStatements.CancelResult.Cancelled -> {
                operation.requireBudget()
                val dsId = writer.binding.datasourceId
                val remaining = Duration.ofMillis(operation.remainingMs().coerceAtLeast(1L))
                val permit =
                    gate.get().enterCommitWindow(dsId, capturedEpoch, decisionId, commandDigest, WriterHoldGate.OP_CANCEL, remaining)
                if (permit == null) {
                    activations.markHeld(dsId)
                    conn.rollback()
                    return WriterSettlementOutcome.WriterUnavailable(WriterHoldGate.REASON_RESTORE_HOLD)
                }
                activePermit.set(permit)
                try {
                    barrier.afterCommitPermitAcquired(dsId, decisionId, WriterHoldGate.OP_CANCEL)
                    operation.enterCommit()
                    conn.commit()
                    runCatching { gate.get().completeCommitWindow(permit) }
                } catch (t: Throwable) {
                    if (operation.commitEntered) {
                        runCatching { gate.get().markCommitWindowQuiesced(permit) }
                    } else {
                        runCatching { conn.rollback() }
                        runCatching { gate.get().completeCommitWindow(permit) }
                    }
                    throw t
                }
                cancelled.outcome
            }
        }
    }

    private fun markPermitUncertainQuietly(permit: WriteCommitPermit?) {
        if (permit != null) runCatching { gate.get().markCommitWindowUncertain(permit) }
    }

    private fun lookupOn(
        operation: WriterOperation,
        conn: Connection,
        writer: WriterSettlementSupport.PinnedWriter.Resolved,
        decisionId: UUID,
        commandDigest: Digest32,
        allowHeld: Boolean,
    ): WriterLookupOutcome {
        val priorAutoCommit = conn.autoCommit
        conn.autoCommit = false
        WriterStatements.beginReadOnly(operation, conn)
        val report = verifier.verifyInTransaction(operation, conn, writer.pin.identity)
        val outcome =
            if (report.isCompatible) {
                if (!allowHeld) barrier.afterVerification(writer.binding.datasourceId)
                if (support.isCurrent(writer.binding, writer.pin.registration, allowHeld = allowHeld)) {
                    WriterStatements.lookup(operation, conn, decisionId, commandDigest)
                } else {
                    WriterLookupOutcome.WriterUnavailable(REASON_REGISTRATION_CHANGED)
                }
            } else {
                when (val refusal = support.settlementRefusal(report)) {
                    is WriterSettlementOutcome.Quarantined -> WriterLookupOutcome.Quarantined(refusal.reason)
                    else -> WriterLookupOutcome.WriterUnavailable(report.compatibility.reason ?: "writer_incompatible")
                }
            }
        conn.rollback()
        conn.autoCommit = priorAutoCommit
        return outcome
    }

    companion object {
        const val MAX_LOCK_TIMEOUT_MS = OperationBudget.MAX_LOCK_TIMEOUT_MS
        const val MAX_STATEMENT_TIMEOUT_MS = OperationBudget.MAX_STATEMENT_TIMEOUT_MS
        val ACTIVATION_TIMEOUT: Duration = Duration.ofSeconds(WriterSettlement.DEFAULT_SETTLE_DEADLINE_SECONDS)
        internal const val REASON_REGISTRATION_CHANGED = "writer_registration_changed"
    }
}
