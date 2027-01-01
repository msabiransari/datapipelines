package co.datapipelines.application.admission

import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.LiveAuthorityVerdict
import co.datapipelines.authorization.LiveWriteAuthority
import co.datapipelines.authorization.WriteAdmissionCommand
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteAdmissionRecord
import co.datapipelines.authorization.WriteAdmissionState
import co.datapipelines.authorization.WriteCloseOutcome
import co.datapipelines.authorization.WriteFence
import co.datapipelines.authorization.WriterSettlementOutcome
import org.springframework.dao.DataAccessException
import org.springframework.transaction.TransactionTimedOutException
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.interceptor.TransactionAspectSupport
import java.sql.SQLException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Optional in-transaction hook invoked right after a fresh admission and its fence links are inserted,
 * before the metadata transaction commits (supports #1286 recovery-work enqueue and deterministic test barriers).
 */
fun interface WriteAdmissionHook {
    fun onAdmitted(record: WriteAdmissionRecord)

    /** This hook and then [next], both inside the admission's transaction; when either fails nothing is admitted. */
    fun then(next: WriteAdmissionHook): WriteAdmissionHook =
        WriteAdmissionHook {
            onAdmitted(it)
            next.onAdmitted(it)
        }

    companion object {
        val NOOP = WriteAdmissionHook { }
    }
}

/** Result of applying a proven durable terminal outcome to `write_admissions`. */
sealed interface TerminalRecordOutcome {
    data class Settled(
        val record: WriteAdmissionRecord,
    ) : TerminalRecordOutcome

    data class AlreadySettled(
        val record: WriteAdmissionRecord,
    ) : TerminalRecordOutcome

    data class StillPending(
        val reason: String,
    ) : TerminalRecordOutcome

    data class Quarantined(
        val reason: String,
    ) : TerminalRecordOutcome
}

/** Result of reactivating previously closed authority fences after settlement (#1325, #1293 §A.3). */
sealed interface FenceReactivationOutcome {
    data class Reactivated(
        val epochs: Map<Digest32, Long>,
    ) : FenceReactivationOutcome

    data class PendingSettlement(
        val reason: String,
    ) : FenceReactivationOutcome

    data class Unavailable(
        val reason: String,
    ) : FenceReactivationOutcome
}

/**
 * Transactional metadata write-admission and fence-closure store (#1285 §A.2).
 *
 * Non-suspending [admit], [close], [closeJoining], and [recordTerminalOutcome] run through an explicit
 * Spring proxy on `metadataTransactionManager` at READ COMMITTED on the primary. No metadata transaction
 * ever spans writer I/O.
 */
open class WriteAdmissionStore(
    private val repository: WriteAdmissionRepository,
    private val digests: WriteAdmissionDigests,
    private val liveAuthority: LiveWriteAuthority,
    private val clock: Clock = Clock.systemUTC(),
    private val admissionHook: WriteAdmissionHook = WriteAdmissionHook.NOOP,
) {
    /** Verifies key pin continuity across retries and restores; refuses activation on mismatch. */
    open fun verifyKeyPin(expectedPin: Digest32): Boolean = digests.matchesKeyPin(expectedPin)

    /** Provisions initial fences in unsigned byte order inside one trusted provisioning transaction. */
    @Transactional("metadataTransactionManager", isolation = Isolation.READ_COMMITTED)
    open fun provisionFences(fenceKeys: Collection<Digest32>) {
        for (key in fenceKeys.distinct().sorted()) {
            repository.insertFence(key)
        }
    }

    /**
     * Admits one authorized write or replays an identical authorized command under the same `command_id`.
     * Acquires shared fence locks in unsigned byte order, validates live authority and fence-set stability
     * under lock, and commits the admission and links atomically before any writer lease.
     */
    @Transactional("metadataTransactionManager", isolation = Isolation.READ_COMMITTED)
    open fun admit(command: WriteAdmissionCommand): WriteAdmissionOutcome {
        val budget = OperationBudget.until(clock, command.deadline)
        return runMetadataOperation(budget, { WriteAdmissionOutcome.Unavailable(reason = it) }) {
            applyBudget(budget)
            admitUnderTransaction(command, budget).also { requireOpenDeadline(command, budget) }
        }
    }

    /**
     * Closes a set of authority fences exclusively in unsigned byte order, advancing each epoch once
     * and returning all linked unsettled decision IDs under lock.
     */
    @Transactional("metadataTransactionManager", isolation = Isolation.READ_COMMITTED)
    open fun close(
        transitionId: UUID,
        expectedEpochs: Map<Digest32, Long>,
        timeout: Duration = MAX_LOCK_TIMEOUT,
    ): WriteCloseOutcome = closeUnderTransaction(transitionId, CloseTargets(expectedEpochs), timeout) { }

    /**
     * Joining close operation for #1286: executes [onClosed] inside the same metadata transaction
     * before commit so the transition record and exact unsettled set persist atomically with closure.
     *
     * [takeoverFailedFences] names fences a failed transition left closed, each with the epoch and the failed
     * transition it is held at; they advance to [transitionId] together with the open ones and stay closed.
     * [onClosed] stays the last parameter: callers pass it as a trailing lambda.
     */
    @Transactional("metadataTransactionManager", isolation = Isolation.READ_COMMITTED)
    open fun closeJoining(
        transitionId: UUID,
        expectedEpochs: Map<Digest32, Long>,
        timeout: Duration = MAX_LOCK_TIMEOUT,
        takeoverFailedFences: Map<Digest32, Pair<Long, UUID>> = emptyMap(),
        onClosed: (WriteCloseOutcome.Closed) -> Unit,
    ): WriteCloseOutcome = closeUnderTransaction(transitionId, CloseTargets(expectedEpochs, takeoverFailedFences), timeout, onClosed)

    /**
     * Reactivates closed authority fences ONLY after their closing transition settled (`completed`)
     * with zero unsettled admissions, advancing each closed fence to a fresh epoch (`epoch + 1`) so
     * new writes admit while older admissions remain closed (#1325, #1293 §A.3).
     */
    @Transactional("metadataTransactionManager", isolation = Isolation.READ_COMMITTED)
    open fun reactivateSettledFences(
        fenceKeys: Collection<Digest32>,
        timeout: Duration = MAX_LOCK_TIMEOUT,
    ): FenceReactivationOutcome {
        val sortedKeys = fenceKeys.distinct().sorted()
        if (sortedKeys.isEmpty()) return FenceReactivationOutcome.Reactivated(emptyMap())
        val budget = OperationBudget.ofDuration(clock, timeout)
        return runMetadataOperation(budget, { FenceReactivationOutcome.Unavailable(it) }) {
            applyBudget(budget)
            reactivateSettledFencesInCurrentTransaction(sortedKeys)
        }
    }

    /**
     * Locks existing authority fences `FOR UPDATE` in unsigned byte order inside the caller's metadata
     * transaction, establishing the global lock order (`write_fences` before registry/Business rows).
     */
    open fun lockFencesForUpdateInCurrentTransaction(fenceKeys: Collection<Digest32>) {
        val sortedKeys = fenceKeys.distinct().sorted()
        if (sortedKeys.isNotEmpty()) {
            repository.lockFencesForUpdate(sortedKeys)
        }
    }

    /**
     * In-transaction variant of [reactivateSettledFences] so restoring a disabled authority row and
     * reopening its settled fence commit atomically inside the caller's metadata transaction.
     */
    open fun reactivateSettledFencesInCurrentTransaction(fenceKeys: Collection<Digest32>): FenceReactivationOutcome {
        val sortedKeys = fenceKeys.distinct().sorted()
        if (sortedKeys.isEmpty()) return FenceReactivationOutcome.Reactivated(emptyMap())
        val locked = repository.lockFencesForUpdate(sortedKeys).associateBy { it.fenceKey }
        val resultingEpochs = linkedMapOf<Digest32, Long>()
        for (key in sortedKeys) {
            val fence = locked[key]
            val closedTransitionId = fence?.transitionId
            when {
                fence == null -> {
                    repository.insertFence(key)
                    resultingEpochs[key] = 1L
                }

                !fence.closed -> {
                    resultingEpochs[key] = fence.epoch
                }

                closedTransitionId == null -> {
                    markRollbackOnly()
                    return FenceReactivationOutcome.PendingSettlement("fence_transition_missing")
                }

                else -> {
                    val updated = repository.reactivateSettledFenceAtEpoch(key, fence.epoch, closedTransitionId)
                    if (updated != 1) {
                        markRollbackOnly()
                        return FenceReactivationOutcome.PendingSettlement("fence_settlement_pending")
                    }
                    resultingEpochs[key] = fence.epoch + 1L
                }
            }
        }
        return FenceReactivationOutcome.Reactivated(resultingEpochs)
    }

    /**
     * Settles an `admitted` row using only a proven matching durable terminal writer outcome.
     * Unavailable or quarantined outcomes leave the metadata row untouched (`admitted`).
     */
    @Transactional("metadataTransactionManager", isolation = Isolation.READ_COMMITTED)
    open fun recordTerminalOutcome(
        decisionId: UUID,
        commandDigest: Digest32,
        outcome: WriterSettlementOutcome,
    ): TerminalRecordOutcome {
        val budget = OperationBudget.ofDuration(clock, TERMINAL_RECORD_TIMEOUT)
        return runMetadataOperation(budget, { TerminalRecordOutcome.StillPending(it) }) {
            applyBudget(budget)
            applyTerminalOutcome(decisionId, commandDigest, outcome)
        }
    }

    private fun applyTerminalOutcome(
        decisionId: UUID,
        commandDigest: Digest32,
        outcome: WriterSettlementOutcome,
    ): TerminalRecordOutcome =
        when (outcome) {
            is WriterSettlementOutcome.Committed -> {
                applyTerminalTransition(decisionId, commandDigest, WriteAdmissionState.COMMITTED, outcome.receiptRef)
            }

            is WriterSettlementOutcome.Refused -> {
                applyTerminalTransition(decisionId, commandDigest, WriteAdmissionState.REFUSED, outcome.receiptRef)
            }

            WriterSettlementOutcome.Cancelled -> {
                applyTerminalTransition(decisionId, commandDigest, WriteAdmissionState.CANCELLED, null)
            }

            is WriterSettlementOutcome.WriterUnavailable -> {
                TerminalRecordOutcome.StillPending(outcome.reason)
            }

            is WriterSettlementOutcome.Quarantined -> {
                TerminalRecordOutcome.Quarantined(outcome.reason)
            }
        }

    private fun applyTerminalTransition(
        decisionId: UUID,
        commandDigest: Digest32,
        targetState: WriteAdmissionState,
        receiptRef: UUID?,
    ): TerminalRecordOutcome {
        val updated = repository.settleAdmission(decisionId, commandDigest, targetState, receiptRef)
        val current = repository.findByDecisionId(decisionId)
        return when {
            current == null -> {
                TerminalRecordOutcome.Quarantined("admission_missing")
            }

            updated == 1 -> {
                TerminalRecordOutcome.Settled(current)
            }

            current.commandDigest == commandDigest && current.state == targetState && current.receiptRef == receiptRef -> {
                TerminalRecordOutcome.AlreadySettled(current)
            }

            else -> {
                TerminalRecordOutcome.Quarantined("terminal_outcome_conflict")
            }
        }
    }

    /** Reads an admission record on the primary. */
    @Transactional("metadataTransactionManager", readOnly = true)
    open fun findAdmission(decisionId: UUID): WriteAdmissionRecord? = repository.findByDecisionId(decisionId)

    /**
     * Reads how far [decisionId] got, waiting no longer than [deadline]. Null when there is no such admission;
     * throws when metadata does not answer in time.
     */
    @Transactional("metadataTransactionManager", readOnly = true)
    open fun readProgress(
        decisionId: UUID,
        deadline: Instant,
    ): AdmissionProgress? {
        val budget = OperationBudget.until(clock, deadline)
        applyBudget(budget)
        val record = repository.findByDecisionId(decisionId) ?: return null
        applyBudget(budget)
        return AdmissionProgress(record, repository.hasAnyClosedFence(decisionId))
    }

    private fun admitUnderTransaction(
        command: WriteAdmissionCommand,
        budget: OperationBudget,
    ): WriteAdmissionOutcome {
        val sortedKeys =
            command.fenceTargets
                .map(digests::fenceKey)
                .distinct()
                .sorted()
        val locked = repository.lockFencesForShare(sortedKeys)
        applyBudget(budget)
        val fenceProblem = checkAdmitFences(sortedKeys, locked)
        if (fenceProblem != null) return fenceProblem

        val lockedEpochs =
            linkedMapOf<Digest32, Long>().apply {
                for (fence in locked) put(fence.fenceKey, fence.epoch)
            }
        val authorityProblem = verifyLiveAuthorityForAdmit(command, sortedKeys.toSet(), lockedEpochs)
        if (authorityProblem != null) return authorityProblem

        requireOpenDeadline(command, budget)
        val commandId = digests.commandId(command)
        val commandDigest = digests.commandDigest(commandId, command)
        val decisionId = UUID.randomUUID()
        val admittedAt = repository.insertAdmission(decisionId, commandId, commandDigest, command.deadline, command.authority)
        return if (admittedAt != null) {
            repository.insertAdmissionFences(decisionId, lockedEpochs)
            val record =
                WriteAdmissionRecord(
                    decisionId = decisionId,
                    commandId = commandId,
                    commandDigest = commandDigest,
                    admittedAt = admittedAt,
                    deadlineAt = command.deadline,
                    state = WriteAdmissionState.ADMITTED,
                    receiptRef = null,
                    settledAt = null,
                    authority = command.authority,
                    fenceEpochs = lockedEpochs,
                )
            admissionHook.onAdmitted(record)
            WriteAdmissionOutcome.Admitted(record, replayed = false)
        } else {
            resolveReplay(command, commandId, commandDigest)
        }
    }

    private fun checkAdmitFences(
        sortedKeys: List<Digest32>,
        locked: List<WriteFence>,
    ): WriteAdmissionOutcome? =
        when {
            locked.size != sortedKeys.size -> WriteAdmissionOutcome.Denied(reason = "fence_missing")
            locked.any { it.closed } -> WriteAdmissionOutcome.Denied(reason = "fence_closed")
            else -> null
        }

    private fun verifyLiveAuthorityForAdmit(
        command: WriteAdmissionCommand,
        lockedKeySet: Set<Digest32>,
        lockedEpochs: Map<Digest32, Long>,
    ): WriteAdmissionOutcome? =
        when (val verdict = liveAuthority.requireCurrent(command, lockedEpochs)) {
            is LiveAuthorityVerdict.Current -> {
                val derivedKeys = verdict.derivedFenceTargets.map(digests::fenceKey).toSet()
                if (derivedKeys != lockedKeySet) {
                    WriteAdmissionOutcome.Conflict(code = "application.context_changed", reason = "fence_set_drift")
                } else {
                    null
                }
            }

            is LiveAuthorityVerdict.Stale -> {
                WriteAdmissionOutcome.Conflict(code = "application.context_changed", reason = verdict.reason)
            }

            is LiveAuthorityVerdict.Denied -> {
                WriteAdmissionOutcome.Denied(reason = verdict.reason)
            }

            is LiveAuthorityVerdict.Unavailable -> {
                WriteAdmissionOutcome.Unavailable(reason = verdict.reason)
            }
        }

    private fun resolveReplay(
        command: WriteAdmissionCommand,
        commandId: Digest32,
        commandDigest: Digest32,
    ): WriteAdmissionOutcome {
        val winner =
            repository.findByCommandId(commandId)
                ?: return WriteAdmissionOutcome.Unavailable(reason = "admission_winner_unreadable")
        if (winner.commandDigest != commandDigest) {
            return WriteAdmissionOutcome.Conflict(code = "application.conflict", reason = "command_digest_mismatch")
        }
        return when (val disclosure = liveAuthority.requireDisclosureAllowed(command.authority, winner.decisionId)) {
            is LiveAuthorityVerdict.Current -> {
                WriteAdmissionOutcome.Admitted(winner, replayed = true)
            }

            is LiveAuthorityVerdict.Stale -> {
                WriteAdmissionOutcome.Conflict(
                    code = "application.context_changed",
                    reason = disclosure.reason,
                )
            }

            is LiveAuthorityVerdict.Denied -> {
                WriteAdmissionOutcome.Denied(reason = disclosure.reason)
            }

            is LiveAuthorityVerdict.Unavailable -> {
                WriteAdmissionOutcome.Unavailable(reason = disclosure.reason)
            }
        }
    }

    private fun closeUnderTransaction(
        transitionId: UUID,
        targets: CloseTargets,
        timeout: Duration,
        onClosed: (WriteCloseOutcome.Closed) -> Unit,
    ): WriteCloseOutcome {
        if (targets.sortedKeys.isEmpty()) {
            return WriteCloseOutcome.Conflict(reason = "empty_fence_set")
        }
        val budget = OperationBudget.ofDuration(clock, timeout)
        return runMetadataOperation(budget, { WriteCloseOutcome.Unavailable(reason = it) }) {
            applyBudget(budget)
            val locked = repository.lockFencesForUpdate(targets.sortedKeys)
            if (locked.size != targets.sortedKeys.size) {
                return@runMetadataOperation WriteCloseOutcome.Denied(reason = "fence_missing")
            }
            applyBudget(budget)
            classifyAndApplyClose(transitionId, targets, locked, onClosed).also { requireBudget(budget) }
        }
    }

    private fun classifyAndApplyClose(
        transitionId: UUID,
        targets: CloseTargets,
        locked: List<WriteFence>,
        onClosed: (WriteCloseOutcome.Closed) -> Unit,
    ): WriteCloseOutcome {
        val isIdempotentReplay =
            locked.all { fence ->
                fence.closed && fence.transitionId == transitionId && fence.epoch == targets.epochOf(fence.fenceKey) + 1L
            }
        if (isIdempotentReplay) {
            val advanced = locked.associate { it.fenceKey to it.epoch }
            val unsettled = repository.findAdmittedDecisionIdsForFences(targets.sortedKeys)
            return WriteCloseOutcome.Closed(transitionId, advanced, unsettled)
        }
        if (locked.any { !targets.matches(it) }) {
            return WriteCloseOutcome.Conflict(reason = "fence_epoch_or_transition_conflict")
        }
        val advancedEpochs = linkedMapOf<Digest32, Long>()
        for (key in targets.sortedKeys) {
            if (advanceFence(key, targets, transitionId) != 1) {
                markRollbackOnly()
                return WriteCloseOutcome.Conflict(reason = "fence_update_conflict")
            }
            advancedEpochs[key] = targets.epochOf(key) + 1L
        }
        liveAuthority.invalidateOnClose(transitionId, advancedEpochs)
        val unsettled = repository.findAdmittedDecisionIdsForFences(targets.sortedKeys)
        val closed = WriteCloseOutcome.Closed(transitionId, advancedEpochs, unsettled)
        onClosed(closed)
        return closed
    }

    private fun advanceFence(
        key: Digest32,
        targets: CloseTargets,
        transitionId: UUID,
    ): Int {
        val failedHolder = targets.takeover[key]?.second
        return if (failedHolder == null) {
            repository.closeFenceAtEpoch(key, targets.epochOf(key), transitionId)
        } else {
            repository.takeoverFailedFenceAtEpoch(key, targets.epochOf(key), failedHolder, transitionId)
        }
    }

    /** Re-bounds the transaction by what is left now: the wait for fence locks has already spent some of it. */
    private fun applyBudget(budget: OperationBudget) {
        requireBudget(budget)
        repository.applyLocalBudget(budget.remainingMs())
    }

    private fun requireBudget(budget: OperationBudget) {
        if (budget.expired) throw MetadataDeadlineExceededException()
    }

    /** The deadline must be ahead by this process's clock and by the primary's own wall clock. */
    private fun requireOpenDeadline(
        command: WriteAdmissionCommand,
        budget: OperationBudget,
    ) {
        requireBudget(budget)
        if (!command.deadline.isAfter(repository.currentDatabaseTime())) throw MetadataDeadlineExceededException()
    }

    /** Maps every metadata failure to an unavailable outcome with its reason, and rolls the transaction back. */
    private fun <T> runMetadataOperation(
        budget: OperationBudget,
        unavailable: (String) -> T,
        block: () -> T,
    ): T =
        try {
            block()
        } catch (_: MetadataDeadlineExceededException) {
            markRollbackOnly()
            unavailable(REASON_DEADLINE)
        } catch (_: TransactionTimedOutException) {
            markRollbackOnly()
            unavailable(REASON_DEADLINE)
        } catch (e: DataAccessException) {
            markRollbackOnly()
            unavailable(
                when {
                    budget.expired -> REASON_DEADLINE
                    isLockTimeout(e) -> "lock_timeout"
                    else -> "metadata_unavailable"
                },
            )
        }

    private fun isLockTimeout(failure: Throwable): Boolean {
        var current: Throwable? = failure
        var depth = 0
        while (current != null && depth < MAX_CAUSE_DEPTH) {
            if (current is SQLException && current.sqlState == PG_LOCK_NOT_AVAILABLE) return true
            current = current.cause
            depth++
        }
        return false
    }

    private fun markRollbackOnly() {
        runCatching { TransactionAspectSupport.currentTransactionStatus().setRollbackOnly() }
    }

    /** The fences one close advances: the open ones at their epochs, and those taken over from a failed transition. */
    private class CloseTargets(
        private val open: Map<Digest32, Long>,
        val takeover: Map<Digest32, Pair<Long, UUID>> = emptyMap(),
    ) {
        init {
            require(open.keys.none { it in takeover }) { "A fence is either open or taken over" }
        }

        val sortedKeys: List<Digest32> = (open.keys + takeover.keys).sorted()

        fun epochOf(key: Digest32): Long = takeover[key]?.first ?: open.getValue(key)

        /** The locked fence is exactly as the caller saw it: open, or still held by the named failed transition. */
        fun matches(fence: WriteFence): Boolean {
            val failedHolder = takeover[fence.fenceKey]?.second
            return fence.epoch == epochOf(fence.fenceKey) && fence.closed == (failedHolder != null) && fence.transitionId == failedHolder
        }
    }

    /** Unwinds an operation whose budget ran out; never leaves the store. */
    private class MetadataDeadlineExceededException : RuntimeException()

    companion object {
        const val MAX_LOCK_TIMEOUT_MS = OperationBudget.MAX_LOCK_TIMEOUT_MS
        val MAX_LOCK_TIMEOUT: Duration = Duration.ofMillis(MAX_LOCK_TIMEOUT_MS)
        private val TERMINAL_RECORD_TIMEOUT: Duration = Duration.ofMillis(OperationBudget.MAX_STATEMENT_TIMEOUT_MS)
        private const val REASON_DEADLINE = "deadline_exceeded"
        private const val PG_LOCK_NOT_AVAILABLE = "55P03"
        private const val MAX_CAUSE_DEPTH = 16
    }
}
