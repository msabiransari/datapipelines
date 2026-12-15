package co.datapipelines.application.admission

import co.datapipelines.authorization.LiveAuthorityVerdict
import co.datapipelines.authorization.LiveWriteAuthority
import co.datapipelines.authorization.WriteAdmissionRecord
import co.datapipelines.authorization.WriteAdmissionState
import co.datapipelines.authorization.WriterSettlementOutcome
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.executor.CommitLedger
import co.datapipelines.executor.ExecutorDispatcher
import co.datapipelines.executor.ExecutorMetrics
import co.datapipelines.executor.LocalWriteTransaction
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.Dialect
import java.sql.Connection
import java.sql.SQLException
import java.time.Clock
import java.time.Duration
import java.util.UUID

/** Outcome of the domain predicate + effect + domain audit step inside one writer transaction span. */
sealed interface DomainWriteStep {
    data class Applied(
        val receiptRef: UUID,
    ) : DomainWriteStep

    data class Refused(
        val receiptRef: UUID,
    ) : DomainWriteStep
}

/** Domain callback executed inside `LocalWriteTransaction.withParticipant` on the single writer connection. */
fun interface SettledDomainOperation {
    fun execute(
        connection: Connection,
        admission: WriteAdmissionRecord,
    ): DomainWriteStep
}

/** Safe audit callback for late completions (including when access revocation suppresses disclosure). */
fun interface LateCompletionAuditor {
    fun recordLateCompletion(
        decisionId: UUID,
        state: WriteAdmissionState,
        disclosureSuppressed: Boolean,
    )

    companion object {
        val NOOP = LateCompletionAuditor { _, _, _ -> }
    }
}

/** Result of executing one admitted write through the settled PostgreSQL `LocalWriteTransaction` wrapper. */
sealed interface SettledWriteExecutionOutcome {
    data class Committed(
        val decisionId: UUID,
        val receiptRef: UUID,
        val replayed: Boolean,
    ) : SettledWriteExecutionOutcome

    data class Refused(
        val decisionId: UUID,
        val receiptRef: UUID,
        val replayed: Boolean,
    ) : SettledWriteExecutionOutcome

    data class Cancelled(
        val decisionId: UUID,
    ) : SettledWriteExecutionOutcome

    data class Denied(
        val decisionId: UUID,
        val code: String = "application.not_allowed",
        val reason: String,
        val lateCompletionRecorded: Boolean = false,
    ) : SettledWriteExecutionOutcome

    data class OutcomeUnknown(
        val decisionId: UUID,
        val reason: String,
    ) : SettledWriteExecutionOutcome

    data class FailedRolledBack(
        val decisionId: UUID,
        val reason: String,
    ) : SettledWriteExecutionOutcome

    data class Quarantined(
        val decisionId: UUID,
        val reason: String,
    ) : SettledWriteExecutionOutcome

    data class Unavailable(
        val decisionId: UUID,
        val code: String = "application.unavailable",
        val reason: String,
    ) : SettledWriteExecutionOutcome
}

/**
 * Settlement wrapper over DAG's [LocalWriteTransaction] (#1285 §A.3).
 *
 * Runs `dp_settlement.claim`, the locked domain predicate (including both people when acting), domain
 * effect, domain audit, and `dp_settlement.finish` inside ONE `withParticipant` span on ONE fresh
 * registered PostgreSQL `LocalWriteTransaction`. Preserves V66 [CommitLedger] attempt/confirmation
 * and `OUTCOME_UNKNOWN` independently.
 */
class SettledLocalWriteExecutor(
    private val admissionStore: WriteAdmissionStore,
    private val liveAuthority: LiveWriteAuthority,
    private val registry: DatasourceRegistry,
    private val bindings: WriterBindingResolver,
    private val settlement: PostgresWriterSettlement,
    private val metrics: ExecutorMetrics,
    private val dispatcher: ExecutorDispatcher,
    private val commitLedger: CommitLedger = CommitLedger.NONE,
    private val clock: Clock = Clock.systemUTC(),
    private val lateAuditor: LateCompletionAuditor = LateCompletionAuditor.NOOP,
) {
    /**
     * Executes [operation] for an already-admitted [admission] record.
     * Rechecks live access at dispatch and before receipt disclosure; verifies writer v1 contract before leasing.
     */
    suspend fun execute(
        admission: WriteAdmissionRecord,
        operation: SettledDomainOperation,
    ): SettledWriteExecutionOutcome {
        val precheck = precheckExecution(admission)
        if (precheck != null) return precheck
        val binding =
            bindings.resolve(admission.authority.datasourceId)
                ?: return SettledWriteExecutionOutcome.Unavailable(admission.decisionId, reason = "unknown_writer_binding")
        val verification = settlement.verifyForActivation(admission.authority.datasourceId)
        if (!verification.isCompatible) {
            return SettledWriteExecutionOutcome.Unavailable(
                decisionId = admission.decisionId,
                reason = verification.compatibility.reason ?: "writer_incompatible",
            )
        }
        val tx =
            LocalWriteTransaction(
                rootExecutionId = admission.decisionId,
                workspaceId = binding.workspaceId,
                registration = binding.registrationName,
                registry = registry,
                metrics = metrics,
                dispatcher = dispatcher,
                deadline = admission.deadlineAt,
                ledger = commitLedger,
            )
        return runInLocalWriteTransaction(tx, admission, operation)
    }

    private fun precheckExecution(admission: WriteAdmissionRecord): SettledWriteExecutionOutcome? {
        val dispatchCheck = checkDispatchAccess(admission)
        return when {
            dispatchCheck != null -> dispatchCheck
            admission.state.isTerminal -> discloseTerminal(admission.decisionId, admission.state, admission.receiptRef, replayed = true)
            else -> null
        }
    }

    private suspend fun runInLocalWriteTransaction(
        tx: LocalWriteTransaction,
        admission: WriteAdmissionRecord,
        operation: SettledDomainOperation,
    ): SettledWriteExecutionOutcome {
        try {
            val spanResult =
                tx.withParticipant { conn ->
                    if (tx.dialect != Dialect.POSTGRES) {
                        return@withParticipant SpanResult.Unavailable("non_postgresql_dialect")
                    }
                    executeParticipantSpan(conn, admission, operation)
                }
            return finalizeTransaction(tx, admission, spanResult)
        } catch (e: DatapipelinesException) {
            if (!tx.commitAttempted) tx.rollbackQuietly()
            return mapExecutorException(admission.decisionId, tx, e)
        } catch (_: SQLException) {
            if (!tx.commitAttempted) tx.rollbackQuietly()
            return if (tx.commitAttempted && !tx.commitConfirmed) {
                SettledWriteExecutionOutcome.OutcomeUnknown(admission.decisionId, "commit_acknowledgement_lost")
            } else {
                SettledWriteExecutionOutcome.FailedRolledBack(admission.decisionId, "sql_execution_failed")
            }
        } catch (
            @Suppress("TooGenericExceptionCaught") _: RuntimeException,
        ) {
            if (!tx.commitAttempted) tx.rollbackQuietly()
            return if (tx.commitAttempted && !tx.commitConfirmed) {
                SettledWriteExecutionOutcome.OutcomeUnknown(admission.decisionId, "commit_confirmation_lost")
            } else {
                SettledWriteExecutionOutcome.FailedRolledBack(admission.decisionId, "operation_failed")
            }
        } finally {
            tx.close()
        }
    }

    private fun executeParticipantSpan(
        conn: Connection,
        admission: WriteAdmissionRecord,
        operation: SettledDomainOperation,
    ): SpanResult {
        val remainingMs = Duration.between(clock.instant(), admission.deadlineAt).toMillis()
        if (remainingMs <= 0L) return SpanResult.Unavailable("deadline_exceeded")
        applyLocalTimeouts(conn, remainingMs)

        val claim = callClaim(conn, admission)
        return when (claim) {
            is ClaimResult.Claimed -> {
                val step = operation.execute(conn, admission)
                val (outcomeWire, receiptRef) =
                    when (step) {
                        is DomainWriteStep.Applied -> "committed" to step.receiptRef
                        is DomainWriteStep.Refused -> "refused" to step.receiptRef
                    }
                callFinish(conn, admission, outcomeWire, receiptRef)
                SpanResult.ReadyToCommit(WriteAdmissionState.fromWire(outcomeWire), receiptRef)
            }

            is ClaimResult.Existing -> {
                SpanResult.ExistingTerminal(claim.outcome)
            }

            is ClaimResult.DigestMismatch -> {
                SpanResult.Quarantined("command_digest_mismatch")
            }
        }
    }

    private suspend fun finalizeTransaction(
        tx: LocalWriteTransaction,
        admission: WriteAdmissionRecord,
        spanResult: SpanResult,
    ): SettledWriteExecutionOutcome =
        when (spanResult) {
            is SpanResult.ReadyToCommit -> {
                commitAndDisclose(tx, admission, spanResult.state, spanResult.receiptRef)
            }

            is SpanResult.ExistingTerminal -> {
                tx.rollbackQuietly()
                handleExistingWinner(admission, spanResult.outcome)
            }

            is SpanResult.Quarantined -> {
                tx.rollbackQuietly()
                SettledWriteExecutionOutcome.Quarantined(admission.decisionId, spanResult.reason)
            }

            is SpanResult.Unavailable -> {
                tx.rollbackQuietly()
                SettledWriteExecutionOutcome.Unavailable(admission.decisionId, reason = spanResult.reason)
            }
        }

    private suspend fun commitAndDisclose(
        tx: LocalWriteTransaction,
        admission: WriteAdmissionRecord,
        state: WriteAdmissionState,
        receiptRef: UUID,
    ): SettledWriteExecutionOutcome {
        tx.commit()
        val settlementOutcome =
            when (state) {
                WriteAdmissionState.COMMITTED -> WriterSettlementOutcome.Committed(receiptRef)
                WriteAdmissionState.REFUSED -> WriterSettlementOutcome.Refused(receiptRef)
                else -> return SettledWriteExecutionOutcome.Quarantined(admission.decisionId, "unexpected_commit_state")
            }
        admissionStore.recordTerminalOutcome(admission.decisionId, admission.commandDigest, settlementOutcome)
        return discloseTerminal(admission.decisionId, state, receiptRef, replayed = false, authority = admission.authority)
    }

    private fun handleExistingWinner(
        admission: WriteAdmissionRecord,
        outcome: WriterSettlementOutcome,
    ): SettledWriteExecutionOutcome {
        admissionStore.recordTerminalOutcome(admission.decisionId, admission.commandDigest, outcome)
        return when (outcome) {
            is WriterSettlementOutcome.Committed -> {
                discloseTerminal(
                    admission.decisionId,
                    WriteAdmissionState.COMMITTED,
                    outcome.receiptRef,
                    replayed = true,
                    authority = admission.authority,
                )
            }

            is WriterSettlementOutcome.Refused -> {
                discloseTerminal(
                    admission.decisionId,
                    WriteAdmissionState.REFUSED,
                    outcome.receiptRef,
                    replayed = true,
                    authority = admission.authority,
                )
            }

            WriterSettlementOutcome.Cancelled -> {
                SettledWriteExecutionOutcome.Cancelled(admission.decisionId)
            }

            is WriterSettlementOutcome.Quarantined -> {
                SettledWriteExecutionOutcome.Quarantined(admission.decisionId, outcome.reason)
            }

            is WriterSettlementOutcome.WriterUnavailable -> {
                SettledWriteExecutionOutcome.Unavailable(admission.decisionId, reason = outcome.reason)
            }
        }
    }

    private fun checkDispatchAccess(admission: WriteAdmissionRecord): SettledWriteExecutionOutcome? =
        when (val verdict = liveAuthority.requireDisclosureAllowed(admission.authority, admission.decisionId)) {
            is LiveAuthorityVerdict.Current -> {
                null
            }

            is LiveAuthorityVerdict.Stale -> {
                SettledWriteExecutionOutcome.Denied(admission.decisionId, code = "application.context_changed", reason = verdict.reason)
            }

            is LiveAuthorityVerdict.Denied -> {
                SettledWriteExecutionOutcome.Denied(admission.decisionId, code = "application.not_allowed", reason = verdict.reason)
            }

            is LiveAuthorityVerdict.Unavailable -> {
                SettledWriteExecutionOutcome.Unavailable(admission.decisionId, reason = verdict.reason)
            }
        }

    private fun discloseTerminal(
        decisionId: UUID,
        state: WriteAdmissionState,
        receiptRef: UUID?,
        replayed: Boolean,
        authority: co.datapipelines.authorization.WriteAuthorityContext? = null,
    ): SettledWriteExecutionOutcome {
        if (state == WriteAdmissionState.CANCELLED) {
            return SettledWriteExecutionOutcome.Cancelled(decisionId)
        }
        val disclosureVerdict =
            if (authority != null) {
                liveAuthority.requireDisclosureAllowed(authority, decisionId)
            } else {
                LiveAuthorityVerdict.Current(emptySet())
            }
        return when (disclosureVerdict) {
            is LiveAuthorityVerdict.Current -> {
                when (state) {
                    WriteAdmissionState.COMMITTED -> {
                        SettledWriteExecutionOutcome.Committed(decisionId, requireNotNull(receiptRef), replayed)
                    }

                    WriteAdmissionState.REFUSED -> {
                        SettledWriteExecutionOutcome.Refused(decisionId, requireNotNull(receiptRef), replayed)
                    }

                    else -> {
                        SettledWriteExecutionOutcome.Quarantined(decisionId, "unexpected_terminal_state")
                    }
                }
            }

            is LiveAuthorityVerdict.Denied, is LiveAuthorityVerdict.Stale -> {
                lateAuditor.recordLateCompletion(decisionId, state, disclosureSuppressed = true)
                val reason =
                    when (disclosureVerdict) {
                        is LiveAuthorityVerdict.Denied -> disclosureVerdict.reason
                        is LiveAuthorityVerdict.Stale -> disclosureVerdict.reason
                    }
                val code =
                    if (disclosureVerdict is LiveAuthorityVerdict.Stale) {
                        "application.context_changed"
                    } else {
                        "application.not_allowed"
                    }
                SettledWriteExecutionOutcome.Denied(
                    decisionId,
                    code = code,
                    reason = reason,
                    lateCompletionRecorded = true,
                )
            }

            is LiveAuthorityVerdict.Unavailable -> {
                lateAuditor.recordLateCompletion(decisionId, state, disclosureSuppressed = true)
                SettledWriteExecutionOutcome.Unavailable(decisionId, reason = disclosureVerdict.reason)
            }
        }
    }

    private fun mapExecutorException(
        decisionId: UUID,
        tx: LocalWriteTransaction,
        e: DatapipelinesException,
    ): SettledWriteExecutionOutcome =
        if (tx.commitAttempted && !tx.commitConfirmed) {
            SettledWriteExecutionOutcome.OutcomeUnknown(decisionId, e.details["reason"]?.toString() ?: e.code)
        } else if (e.code == PipelineErrorCodes.Execution.LOCAL_WRITE_COMMIT_FAILED) {
            SettledWriteExecutionOutcome.OutcomeUnknown(decisionId, e.details["reason"]?.toString() ?: e.code)
        } else {
            SettledWriteExecutionOutcome.Unavailable(decisionId, reason = e.details["reason"]?.toString() ?: e.code)
        }

    private fun callClaim(
        conn: Connection,
        admission: WriteAdmissionRecord,
    ): ClaimResult =
        conn.prepareStatement("SELECT status, outcome, receipt_ref FROM dp_settlement.claim(?, ?)").use { stmt ->
            stmt.setObject(1, admission.decisionId)
            stmt.setBytes(2, admission.commandDigest.bytes())
            stmt.executeQuery().use { rs ->
                check(rs.next()) { "dp_settlement.claim returned zero rows" }
                when (rs.getString("status")) {
                    "claimed" -> ClaimResult.Claimed
                    "digest_mismatch" -> ClaimResult.DigestMismatch
                    "existing" -> ClaimResult.Existing(mapTerminal(rs.getString("outcome"), rs.getObject("receipt_ref", UUID::class.java)))
                    else -> ClaimResult.DigestMismatch
                }
            }
        }

    private fun callFinish(
        conn: Connection,
        admission: WriteAdmissionRecord,
        outcomeWire: String,
        receiptRef: UUID,
    ) {
        conn.prepareStatement("SELECT outcome, receipt_ref FROM dp_settlement.finish(?, ?, ?, ?)").use { stmt ->
            stmt.setObject(FINISH_PARAM_DECISION_ID, admission.decisionId)
            stmt.setBytes(FINISH_PARAM_COMMAND_DIGEST, admission.commandDigest.bytes())
            stmt.setString(FINISH_PARAM_OUTCOME, outcomeWire)
            stmt.setObject(FINISH_PARAM_RECEIPT_REF, receiptRef)
            stmt.executeQuery().use { rs ->
                check(rs.next()) { "dp_settlement.finish returned zero rows" }
            }
        }
    }

    private fun mapTerminal(
        outcome: String?,
        receiptRef: UUID?,
    ): WriterSettlementOutcome =
        when (outcome) {
            "committed" -> {
                receiptRef?.let(WriterSettlementOutcome::Committed) ?: WriterSettlementOutcome.Quarantined("missing_receipt_ref")
            }

            "refused" -> {
                receiptRef?.let(WriterSettlementOutcome::Refused) ?: WriterSettlementOutcome.Quarantined("missing_receipt_ref")
            }

            "cancelled" -> {
                if (receiptRef == null) {
                    WriterSettlementOutcome.Cancelled
                } else {
                    WriterSettlementOutcome.Quarantined("unexpected_receipt_ref")
                }
            }

            else -> {
                WriterSettlementOutcome.Quarantined("unexpected_outcome")
            }
        }

    private fun applyLocalTimeouts(
        conn: Connection,
        remainingMs: Long,
    ) {
        val lockMs = minOf(PostgresWriterSettlement.MAX_LOCK_TIMEOUT_MS, remainingMs).coerceAtLeast(1L)
        val stmtMs = minOf(PostgresWriterSettlement.MAX_STATEMENT_TIMEOUT_MS, remainingMs).coerceAtLeast(1L)
        conn
            .prepareStatement("SELECT pg_catalog.set_config('lock_timeout', ?, true), pg_catalog.set_config('statement_timeout', ?, true)")
            .use { stmt ->
                stmt.setString(1, "${lockMs}ms")
                stmt.setString(2, "${stmtMs}ms")
                stmt.executeQuery().close()
            }
    }

    private sealed interface ClaimResult {
        data object Claimed : ClaimResult

        data object DigestMismatch : ClaimResult

        data class Existing(
            val outcome: WriterSettlementOutcome,
        ) : ClaimResult
    }

    private sealed interface SpanResult {
        data class ReadyToCommit(
            val state: WriteAdmissionState,
            val receiptRef: UUID,
        ) : SpanResult

        data class ExistingTerminal(
            val outcome: WriterSettlementOutcome,
        ) : SpanResult

        data class Quarantined(
            val reason: String,
        ) : SpanResult

        data class Unavailable(
            val reason: String,
        ) : SpanResult
    }

    companion object {
        private const val FINISH_PARAM_DECISION_ID = 1
        private const val FINISH_PARAM_COMMAND_DIGEST = 2
        private const val FINISH_PARAM_OUTCOME = 3
        private const val FINISH_PARAM_RECEIPT_REF = 4
    }
}
