package co.datapipelines.application.admission

import co.datapipelines.authorization.LiveWriteAuthority
import co.datapipelines.authorization.WriteAdmissionCommand
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteAdmissionRecord
import co.datapipelines.authorization.WriteAuthorityContext
import co.datapipelines.authorization.WriterLookupOutcome
import co.datapipelines.authorization.WriterSettlementOutcome
import co.datapipelines.executor.CommitLedger
import co.datapipelines.executor.ExecutorDispatcher
import co.datapipelines.executor.ExecutorMetrics
import co.datapipelines.executor.LocalWriteTransaction
import co.datapipelines.typesystem.DatapipelinesException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.sql.Connection
import java.sql.SQLException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Settlement wrapper over DAG's [LocalWriteTransaction] (#1285 §A.3).
 *
 * Runs `dp_settlement.claim`, the locked domain predicate (including both people when acting), domain
 * effect, domain audit, and `dp_settlement.finish` inside ONE `withParticipant` span on ONE registered
 * PostgreSQL connection: the one [settlement] verified. Preserves V66 [CommitLedger] attempt/confirmation
 * and `OUTCOME_UNKNOWN` independently.
 *
 * Three paths, chosen by the admission itself: a fresh admission dispatches; a terminal one replays its
 * receipt without touching the writer; a retry of an unsettled one only looks up or settles, and never runs
 * the domain operation, because the first attempt may still be in flight.
 */
class SettledLocalWriteExecutor(
    private val admissionStore: WriteAdmissionStore,
    liveAuthority: LiveWriteAuthority,
    private val settlement: PostgresWriterSettlement,
    private val metrics: ExecutorMetrics,
    private val dispatcher: ExecutorDispatcher,
    private val commitLedger: CommitLedger = CommitLedger.NONE,
    private val clock: Clock = Clock.systemUTC(),
    private val barrier: WriterHandoffBarrier = WriterHandoffBarrier.NOOP,
    lateAuditor: LateCompletionAuditor = LateCompletionAuditor.NOOP,
) {
    private val disclosure = SettledOutcomeDisclosure(admissionStore, liveAuthority, lateAuditor, clock)

    /** Admits [command] and executes [operation] when, and only when, it was admitted. */
    suspend fun admitAndExecute(
        command: WriteAdmissionCommand,
        operation: SettledDomainOperation,
    ): AdmittedWriteResult =
        when (val outcome = withContext(dispatcher.context) { admissionStore.admit(command) }) {
            is WriteAdmissionOutcome.Admitted -> {
                AdmittedWriteResult.Executed(execute(outcome, operation, command.authority, command.deadline))
            }

            else -> {
                AdmittedWriteResult.NotAdmitted(outcome)
            }
        }

    /**
     * Executes [operation] for a fresh admission, or recovers the outcome of one that was already dispatched.
     *
     * @param currentAuthority the caller's authority now; it decides dispatch and disclosure.
     * @param operationDeadline bounds this call. A retry after the admission's own deadline passes a later one.
     */
    suspend fun execute(
        admitted: WriteAdmissionOutcome.Admitted,
        operation: SettledDomainOperation,
        currentAuthority: WriteAuthorityContext = admitted.record.authority,
        operationDeadline: Instant = admitted.record.deadlineAt,
    ): SettledWriteExecutionOutcome {
        val record = admitted.record
        return when {
            record.state.isTerminal -> {
                withContext(dispatcher.context) { disclosure.replayTerminal(record, currentAuthority) }
            }

            admitted.replayed -> {
                withContext(dispatcher.context) { recoverUncertain(record, currentAuthority, operationDeadline) }
            }

            else -> {
                dispatchFresh(record, operation, currentAuthority, minOf(operationDeadline, record.deadlineAt))
            }
        }
    }

    private fun recoverUncertain(
        record: WriteAdmissionRecord,
        authority: WriteAuthorityContext,
        deadline: Instant,
    ): SettledWriteExecutionOutcome {
        val budget = OperationBudget.until(clock, deadline)
        if (budget.expired) return SettledWriteExecutionOutcome.OutcomeUnknown(record.decisionId, "deadline_exceeded")
        disclosure.accessRefusal(authority, record.decisionId, budget)?.let { return it }
        val progress =
            try {
                admissionStore.readProgress(record.decisionId, deadline)
            } catch (
                @Suppress("TooGenericExceptionCaught") _: RuntimeException,
            ) {
                return SettledWriteExecutionOutcome.OutcomeUnknown(record.decisionId, "metadata_unavailable")
            }
        return when {
            progress == null || progress.record.commandDigest != record.commandDigest -> {
                SettledWriteExecutionOutcome.Quarantined(record.decisionId, "admission_mismatch")
            }

            progress.record.state.isTerminal -> {
                disclosure.replayTerminal(progress.record, authority)
            }

            else -> {
                recoverFromWriter(progress, authority, deadline)
            }
        }
    }

    private fun recoverFromWriter(
        progress: AdmissionProgress,
        authority: WriteAuthorityContext,
        deadline: Instant,
    ): SettledWriteExecutionOutcome {
        val record = progress.record
        return when (val found = settlement.lookup(record.decisionId, record.commandDigest, record.authority.datasourceId, deadline)) {
            is WriterLookupOutcome.Found -> {
                disclosure.recordAndDisclose(record, found.outcome, authority, replayed = true)
            }

            is WriterLookupOutcome.Quarantined -> {
                SettledWriteExecutionOutcome.Quarantined(record.decisionId, found.reason)
            }

            is WriterLookupOutcome.WriterUnavailable -> {
                SettledWriteExecutionOutcome.OutcomeUnknown(record.decisionId, found.reason)
            }

            WriterLookupOutcome.NotFound -> {
                settleAbsent(progress, authority, deadline)
            }
        }
    }

    /** No receipt yet: wait while the first attempt may still run, otherwise settle so it never can. */
    private fun settleAbsent(
        progress: AdmissionProgress,
        authority: WriteAuthorityContext,
        deadline: Instant,
    ): SettledWriteExecutionOutcome {
        val record = progress.record
        if (!progress.anyFenceClosed && clock.instant().isBefore(record.deadlineAt)) {
            return SettledWriteExecutionOutcome.OutcomeUnknown(record.decisionId, "settlement_pending")
        }
        val settled = settlement.settle(record.decisionId, record.commandDigest, record.authority.datasourceId, deadline)
        return disclosure.recordAndDisclose(record, settled, authority, replayed = true)
    }

    private suspend fun dispatchFresh(
        record: WriteAdmissionRecord,
        operation: SettledDomainOperation,
        authority: WriteAuthorityContext,
        deadline: Instant,
    ): SettledWriteExecutionOutcome {
        val acquired =
            // Not cancellable: a cancelled caller would otherwise drop the lease this block returns.
            withContext(NonCancellable) {
                withContext(dispatcher.context) {
                    settlement.acquireVerifiedLease(record.authority.datasourceId, record.authority.resourceWorkspaceId, deadline)
                }
            }
        val lease =
            when (acquired) {
                is VerifiedLeaseOutcome.Refused -> {
                    return SettledWriteExecutionOutcome.Unavailable(record.decisionId, reason = acquired.reason)
                }

                is VerifiedLeaseOutcome.Leased -> {
                    acquired.lease
                }
            }
        val tx =
            LocalWriteTransaction(
                rootExecutionId = record.decisionId,
                workspaceId = lease.binding.workspaceId,
                registration = lease.binding.registrationName,
                registry = SingleLeaseWriterRegistry(lease, trackCommit = true) { settlement.isRegistrationCurrent(lease) },
                metrics = metrics,
                dispatcher = dispatcher,
                deadline = deadline,
                ledger = commitLedger,
            )
        try {
            val span = runSpan(tx, SettledWriteSpan(settlement, disclosure, barrier, lease, record, authority, operation), deadline)
            return if (span is SpanResult.ReadyToCommit) {
                commitAndDisclose(tx, lease, record, authority, span, deadline)
            } else {
                rollback(tx)
                withContext(NonCancellable + dispatcher.context) { concludeUncommitted(record, authority, span) }
            }
        } finally {
            withContext(NonCancellable) { tx.close() }
            lease.releaseUnused()
        }
    }

    /** Runs the span on the executor's own threads. Every failure here is before the commit, so it can be rolled back. */
    private suspend fun runSpan(
        tx: LocalWriteTransaction,
        span: SettledWriteSpan,
        deadline: Instant,
    ): SpanResult {
        val budget = OperationBudget.until(clock, deadline)
        return try {
            withContext(dispatcher.context) { tx.withParticipant { conn -> span.run(conn, budget) } }
        } catch (e: CancellationException) {
            rollback(tx)
            throw e
        } catch (e: DatapipelinesException) {
            SpanResult.Unavailable(e.details["reason"]?.toString() ?: e.code)
        } catch (_: WriterDeadlineExceededException) {
            SpanResult.Unavailable("deadline_exceeded")
        } catch (e: SQLException) {
            when {
                budget.expired -> SpanResult.Unavailable("deadline_exceeded")
                e.sqlState == PG_LOCK_NOT_AVAILABLE -> SpanResult.Unavailable("lock_timeout")
                else -> SpanResult.Failed("sql_execution_failed")
            }
        } catch (
            @Suppress("TooGenericExceptionCaught") _: RuntimeException,
        ) {
            if (budget.expired) SpanResult.Unavailable("deadline_exceeded") else SpanResult.Failed("operation_failed")
        }
    }

    private fun concludeUncommitted(
        record: WriteAdmissionRecord,
        authority: WriteAuthorityContext,
        span: SpanResult,
    ): SettledWriteExecutionOutcome =
        when (span) {
            is SpanResult.ReadyToCommit -> error("a completed span is committed, not concluded")
            is SpanResult.ExistingTerminal -> disclosure.recordAndDisclose(record, span.outcome, authority, replayed = true)
            is SpanResult.AccessRefused -> span.outcome
            is SpanResult.Quarantined -> SettledWriteExecutionOutcome.Quarantined(record.decisionId, span.reason)
            is SpanResult.Unavailable -> SettledWriteExecutionOutcome.Unavailable(record.decisionId, reason = span.reason)
            is SpanResult.Failed -> SettledWriteExecutionOutcome.FailedRolledBack(record.decisionId, span.reason)
        }

    /**
     * The commit boundary. Acquires a durable Stage-2 restore-hold permit immediately before writer `COMMIT`: if a
     * hold arrived meanwhile, rolls back with zero effects. After confirmed `COMMIT` or confirmed non-entry rollback,
     * deletes the permit. An unanswered submission keeps its driver callback armed. A failed driver exit records
     * quiescence, even when the caller has already received an unknown outcome.
     */
    private suspend fun commitAndDisclose(
        tx: LocalWriteTransaction,
        lease: VerifiedWriterLease,
        record: WriteAdmissionRecord,
        authority: WriteAuthorityContext,
        span: SpanResult.ReadyToCommit,
        deadline: Instant,
    ): SettledWriteExecutionOutcome {
        val remaining = Duration.between(clock.instant(), deadline).takeIf { !it.isNegative && !it.isZero } ?: Duration.ofMillis(1L)
        val permit =
            try {
                withContext(NonCancellable + dispatcher.context) {
                    settlement.enterWriteCommitWindow(lease, record.decisionId, record.commandDigest, remaining)
                }
            } catch (
                @Suppress("TooGenericExceptionCaught") _: RuntimeException,
            ) {
                rollback(tx)
                return SettledWriteExecutionOutcome.Unavailable(record.decisionId, reason = "hold_gate_unavailable")
            }
        if (permit == null) {
            rollback(tx)
            return SettledWriteExecutionOutcome.Unavailable(record.decisionId, reason = WriterHoldGate.REASON_RESTORE_HOLD)
        }
        lease.attachCommitOutcome { committed ->
            if (committed) {
                runCatching { settlement.completeWriteCommitWindow(permit) }
            } else {
                runCatching { settlement.markWriteCommitWindowQuiesced(permit) }
            }
        }
        val barrierFailure =
            try {
                runCommitBarrier(record.authority.datasourceId, record.decisionId)
            } catch (e: CancellationException) {
                discardUnsubmittedPermit(tx, lease, permit)
                throw e
            }
        if (barrierFailure != null) {
            discardUnsubmittedPermit(tx, lease, permit)
            return SettledWriteExecutionOutcome.Unavailable(record.decisionId, reason = barrierFailure)
        }
        val failure = commitFailure(tx)
        return finishCommittedOrUncertain(tx, lease, permit, record, authority, span, failure)
    }

    private suspend fun runCommitBarrier(
        datasourceId: String,
        decisionId: UUID,
    ): String? =
        try {
            withContext(dispatcher.context) { barrier.afterCommitPermitAcquired(datasourceId, decisionId, WriterHoldGate.OP_WRITE) }
            null
        } catch (e: CancellationException) {
            throw e
        } catch (
            @Suppress("TooGenericExceptionCaught") _: RuntimeException,
        ) {
            "commit_barrier_failed"
        }

    private suspend fun finishCommittedOrUncertain(
        tx: LocalWriteTransaction,
        lease: VerifiedWriterLease,
        permit: WriteCommitPermit,
        record: WriteAdmissionRecord,
        authority: WriteAuthorityContext,
        span: SpanResult.ReadyToCommit,
        failure: String?,
    ): SettledWriteExecutionOutcome =
        when {
            tx.commitConfirmed -> {
                withContext(NonCancellable + dispatcher.context) {
                    runCatching { settlement.completeWriteCommitWindow(permit) }
                    disclosure.recordAndDisclose(record, span.outcome, authority, replayed = false, onWithheld = tx::markResultUnavailable)
                }
            }

            tx.commitAttempted -> {
                // The driver task may still be waiting to enter commit on COMMIT_THREADS.
                withContext(NonCancellable + dispatcher.context) {
                    runCatching { settlement.markWriteCommitWindowUncertain(permit) }
                }
                SettledWriteExecutionOutcome.OutcomeUnknown(record.decisionId, failure ?: "commit_confirmation_lost")
            }

            else -> {
                discardUnsubmittedPermit(tx, lease, permit)
                SettledWriteExecutionOutcome.Unavailable(record.decisionId, reason = failure ?: "commit_not_attempted")
            }
        }

    private suspend fun discardUnsubmittedPermit(
        tx: LocalWriteTransaction,
        lease: VerifiedWriterLease,
        permit: WriteCommitPermit,
    ) {
        lease.clearCommitOutcome()
        rollback(tx)
        withContext(NonCancellable + dispatcher.context) {
            runCatching { settlement.completeWriteCommitWindow(permit) }
        }
    }

    /** Commits without letting a cancelled caller hide whether the driver confirmed; returns the failure reason. */
    private suspend fun commitFailure(tx: LocalWriteTransaction): String? =
        try {
            withContext(NonCancellable) { tx.commit() }
            null
        } catch (e: DatapipelinesException) {
            e.details["reason"]?.toString() ?: e.code
        } catch (
            @Suppress("TooGenericExceptionCaught") _: RuntimeException,
        ) {
            "commit_confirmation_lost"
        }

    private suspend fun rollback(tx: LocalWriteTransaction) {
        withContext(NonCancellable) { tx.rollbackQuietly() }
    }

    private companion object {
        const val PG_LOCK_NOT_AVAILABLE = "55P03"
    }
}

/** What one writer transaction span decided, before anything is committed. */
internal sealed interface SpanResult {
    data class ReadyToCommit(
        val outcome: WriterSettlementOutcome,
    ) : SpanResult

    data class ExistingTerminal(
        val outcome: WriterSettlementOutcome,
    ) : SpanResult

    data class AccessRefused(
        val outcome: SettledWriteExecutionOutcome,
    ) : SpanResult

    data class Quarantined(
        val reason: String,
    ) : SpanResult

    data class Unavailable(
        val reason: String,
    ) : SpanResult

    data class Failed(
        val reason: String,
    ) : SpanResult
}

/** The single participant span: last rechecks, claim, domain operation, finish. */
internal class SettledWriteSpan(
    private val settlement: PostgresWriterSettlement,
    private val disclosure: SettledOutcomeDisclosure,
    private val barrier: WriterHandoffBarrier,
    private val lease: VerifiedWriterLease,
    private val record: WriteAdmissionRecord,
    private val authority: WriteAuthorityContext,
    private val operation: SettledDomainOperation,
) {
    private val decisionId: UUID = record.decisionId

    fun run(
        conn: Connection,
        budget: OperationBudget,
    ): SpanResult {
        if (conn !== lease.enlistedConnection) return SpanResult.Quarantined("writer_connection_substituted")
        val raw = lease.connection
        val writer = WriterOperation(budget)
        return WriterOperationSupervisor.superviseSpan(writer, lease) {
            barrier.beforeClaim(decisionId)
            writer.applyLocalTimeouts(raw)
            handoffProblem(writer, raw, budget) ?: claimAndApply(writer, raw)
        }
    }

    /** Everything that may have changed since verification, checked last thing before the claim. */
    private fun handoffProblem(
        writer: WriterOperation,
        conn: Connection,
        budget: OperationBudget,
    ): SpanResult? {
        if (!settlement.isRegistrationCurrent(lease)) {
            return SpanResult.Unavailable(PostgresWriterSettlement.REASON_REGISTRATION_CHANGED)
        }
        settlement.identityProblem(writer, conn, lease.pin)?.let { return SpanResult.Quarantined(it) }
        return disclosure.accessRefusal(authority, decisionId, budget)?.let(SpanResult::AccessRefused)
    }

    private fun claimAndApply(
        writer: WriterOperation,
        conn: Connection,
    ): SpanResult =
        when (val claim = WriterStatements.claim(writer, conn, decisionId, record.commandDigest)) {
            is WriterStatements.ClaimResult.Claimed -> {
                val (wire, receiptRef, outcome) =
                    when (val step = operation.execute(conn, record)) {
                        is DomainWriteStep.Applied -> {
                            Triple("committed", step.receiptRef, WriterSettlementOutcome.Committed(step.receiptRef))
                        }

                        is DomainWriteStep.Refused -> {
                            Triple("refused", step.receiptRef, WriterSettlementOutcome.Refused(step.receiptRef))
                        }
                    }
                WriterStatements.finish(writer, conn, decisionId, record.commandDigest, wire, receiptRef)
                SpanResult.ReadyToCommit(outcome)
            }

            is WriterStatements.ClaimResult.Existing -> {
                SpanResult.ExistingTerminal(claim.outcome)
            }

            is WriterStatements.ClaimResult.Rejected -> {
                SpanResult.Quarantined(claim.reason)
            }
        }
}
