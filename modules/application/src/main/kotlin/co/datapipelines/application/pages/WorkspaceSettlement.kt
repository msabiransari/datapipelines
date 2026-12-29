package co.datapipelines.application.pages

import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.EditorialSqlDeadlines
import co.datapipelines.pages.OperationOutcome
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.ParticipantMarkers
import co.datapipelines.pages.ServingParticipants
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.WorkspaceJournal
import co.datapipelines.pages.WorkspaceReadPin
import co.datapipelines.pages.WorkspaceReceipt
import co.datapipelines.pages.WorkspaceReservation
import co.datapipelines.pages.interruptedFirstUse
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.typesystem.DatapipelinesException
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import org.springframework.transaction.support.TransactionOperations
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.sql.Connection
import java.util.UUID

/** Metadata-owned participant settlement, coordinating the peer content marker when the workspace is bound. */
class WorkspaceSettlement(
    private val continuity: WorkspaceContinuity,
    private val authority: WorkspaceAuthority,
    private val transaction: TransactionOperations,
    private val jdbc: JdbcOperations,
    private val boundPeer: BoundPeerSettlement? = null,
    private val defaultRecoveryDeadlineMs: Long = DEFAULT_RECOVERY_DEADLINE_MS,
) {
    private val local =
        object : LocalTransactions {
            override fun <T : Any> run(work: (Connection) -> T): T = local(work)
        }
    private val confirmation = WriterConfirmation(continuity, authority, local, jdbc, boundPeer)

    /**
     * A member reserves its next sequence. A nonmember's first use is recorded in the metadata under the workspace lock of
     * [prepare] before the witness learns of it (#1431), so whatever stops afterwards is an interruption that the sweep
     * finishes, never a membership without a marker.
     */
    fun reserve(
        expected: WorkspaceReadPin,
        operation: UUID,
        prepare: (Connection) -> Unit,
    ): WorkspaceReservation {
        outside()
        continuity.revalidate(expected)
        val before = continuity.observe(expected.scope)
        requireCurrent(expected, before)
        if (expected.ready == null) return firstUse(expected, before, operation, prepare)
        val reservation = authority.reserve(before, operation, next(before))
        pending(reservation)
        return reservation
    }

    /** The next sequence of a metadata-owned write (unbound or bound with unchanged content epoch). */
    private fun next(member: WorkspacePrefix): ParticipantMarkers {
        val before = checkNotNull(member.markers)
        val marker = before.metadata
        if (marker.store != null) check(boundPeer != null)
        val sequence = Math.incrementExact(marker.committedSequence)
        val nextContent = before.content?.copy(committedSequence = sequence)
        return ParticipantMarkers(marker.copy(committedSequence = sequence, epoch = Math.incrementExact(marker.epoch)), nextContent)
    }

    /** Acquire the ordinary workspace guard before the marker. The effect must use the supplied connection. */
    fun write(
        reservation: WorkspaceReservation,
        guard: (Connection) -> Unit,
        effect: (Connection) -> Long?,
    ): WorkspaceReceipt {
        outside()
        val fence = pending(reservation).deployment.fence
        val receipt =
            local { db ->
                guard(db)
                WorkspaceJournal(db).write(reservation, fence) { effect(db) }
            }
        return finish(reservation, receipt)
    }

    /**
     * One platform change over several workspaces (A2 platform roots): every reservation's owning marker row is locked in
     * the given (sorted) order inside ONE metadata transaction after [guard], the effect runs once inside the innermost,
     * and each workspace gets its own COMMITTED receipt in that same transaction. A reservation the journal does not
     * admit (already cancelled by recovery) rolls the whole change back; each workspace then settles after release.
     */
    fun writeAll(
        reservations: List<WorkspaceReservation>,
        guard: (Connection) -> Unit,
        effect: (Connection) -> Unit,
    ): List<WorkspaceReceipt> {
        outside()
        val admitted = reservations.map { it to pending(it).deployment.fence }
        val receipts =
            local { db ->
                guard(db)
                val written = nested(WorkspaceJournal(db), admitted, 0) { effect(db) }
                if (written.size != reservations.size || written.any { it.outcome != OperationOutcome.COMMITTED }) {
                    throw superseded()
                }
                written
            }
        return reservations.zip(receipts).map { (reservation, receipt) -> finish(reservation, receipt) }
    }

    private fun nested(
        journal: WorkspaceJournal,
        reservations: List<Pair<WorkspaceReservation, Long>>,
        index: Int,
        effect: () -> Unit,
    ): List<WorkspaceReceipt> {
        if (index == reservations.size) {
            effect()
            return emptyList()
        }
        var inner = emptyList<WorkspaceReceipt>()
        val (reservation, fence) = reservations[index]
        val receipt =
            journal.write(reservation, fence) {
                inner = nested(journal, reservations, index + 1, effect)
                null
            }
        return listOf(receipt) + inner
    }

    /** Only an explicit recovery of this reservation may consume an absent outcome. Never run the effect here. */
    fun recover(
        reservation: WorkspaceReservation,
        deadlineNanos: Long =
            System.nanoTime() +
                java.util.concurrent.TimeUnit.MILLISECONDS
                    .toNanos(defaultRecoveryDeadlineMs),
        requestedBudgetMs: Long = defaultRecoveryDeadlineMs,
    ): WorkspaceReceipt {
        outside()
        val fence = pending(reservation).deployment.fence
        val observed =
            localBounded(deadlineNanos, requestedBudgetMs) { db -> WorkspaceJournal(db).recover(reservation, fence) }
        return finish(reservation, observed, deadlineNanos)
    }

    /**
     * The writer's own answer after its write threw: whether this reservation's effect is committed in both stores. The sweep
     * never asks; it calls [recover]. A failure that proves nothing leaves as thrown ([WriterConfirmation]).
     */
    fun proveOrRecover(
        reservation: WorkspaceReservation,
        effectRan: Boolean,
        expectedRevision: Long?,
    ): Confirmation {
        outside()
        return confirmation.prove(WriterConfirmation.Claim(reservation, effectRan, expectedRevision))
    }

    /**
     * The sweep's completion of an interrupted first use: membership if it is missing, the reservation of sequence 1 under
     * the recorded [operation], and its recovery. The effect never ran, so this always ends in a cancellation.
     */
    fun resume(
        interrupted: WorkspacePrefix,
        operation: UUID,
    ): WorkspaceReceipt {
        outside()
        return recover(advance(interrupted, operation) {})
    }

    /**
     * Records the intent (S1) and carries it to a reservation (S2, S3a). A failure of the recording transaction, a lost
     * commit reply included, propagates as it is.
     */
    private fun firstUse(
        expected: WorkspaceReadPin,
        before: WorkspacePrefix,
        operation: UUID,
        prepare: (Connection) -> Unit,
    ): WorkspaceReservation {
        val scope = expected.scope
        val recorded =
            local { db ->
                prepare(db)
                val vacant = ServingParticipants.captured(db, scope.installationId, scope.workspaceId).isEmpty()
                if (vacant) WorkspaceJournal(db).initializeFirstUse(scope, before.deployment.fence, operation)
                vacant
            }
        if (!recorded) {
            continuity.revalidate(expected)
            throw unavailable()
        }
        return carried(before, operation, prepare)
    }

    /** S2 and S3a of the recorded [operation]; a witness failure answers what the workspace now shows. */
    @Suppress("TooGenericExceptionCaught") // The witness backends throw IOException and SQLException unwrapped.
    private fun carried(
        before: WorkspacePrefix,
        operation: UUID,
        prepare: (Connection) -> Unit,
    ): WorkspaceReservation =
        try {
            advance(before, operation, prepare).also { pending(it) }
        } catch (refusal: DatapipelinesException) {
            throw refusal
        } catch (_: Exception) {
            throw interruption(before.scope, operation)
        }

    private fun advance(
        start: WorkspacePrefix,
        operation: UUID,
        prepare: (Connection) -> Unit,
    ): WorkspaceReservation {
        val unused = start.state == WorkspacePrefix.State.UNUSED
        val member = if (unused) overHeads(start, operation, prepare, authority::join) else start
        return overHeads(member, operation, prepare) { authority.reserve(it, operation, next(it)) }
    }

    /**
     * One witness append of a first use over a head that other workspaces may move. It is tried again only while nothing of
     * this workspace changed in either store, after [prepare] admitted the writer again within its budget.
     */
    @Suppress("TooGenericExceptionCaught") // Each witness backend reports a stale head with its own type.
    private fun <T : Any> overHeads(
        start: WorkspacePrefix,
        operation: UUID,
        prepare: (Connection) -> Unit,
        append: (WorkspacePrefix) -> T,
    ): T {
        var current = start
        var attempt = 1
        while (true) {
            val failure =
                try {
                    return append(current)
                } catch (failure: Exception) {
                    failure
                }
            val after = continuity.observe(start.scope)
            if (after.stamp() != current.stamp() || after.deployment == current.deployment) throw failure
            if (attempt++ == MAX_HEAD_ATTEMPTS) throw unavailable()
            readmitted(after, operation, prepare)
            current = after
        }
    }

    /**
     * The writer is admitted again, over the whole current record of its own [operation] at the re-observed [after]: the
     * decision of the sweep's visit ([interruptedFirstUse]), so a changed fence, a dirty workspace or any other change of the
     * record stops the first use before another append.
     */
    private fun readmitted(
        after: WorkspacePrefix,
        operation: UUID,
        prepare: (Connection) -> Unit,
    ) {
        local { db ->
            prepare(db)
            if (interruptedFirstUse(after, WorkspaceJournal(db).observe(after.scope), operation) == null) throw unavailable()
        }
    }

    /**
     * The answer to a first use whose witness step failed: held, cancelled by a recovery, or unavailable. A reservation that
     * landed without its reply is resolved once here, because nobody else will use it.
     */
    @Suppress("TooGenericExceptionCaught") // An unreadable store leaves the record or the reservation to the sweep.
    private fun interruption(
        scope: ContinuityScope,
        operation: UUID,
    ): DatapipelinesException {
        try {
            val after = continuity.observe(scope)
            val landed = after.pending?.takeIf { it.operationId == operation }
            when {
                after.state == WorkspacePrefix.State.HELD -> return held()
                landed != null -> recover(landed)
                local { db -> listOfNotNull(WorkspaceJournal(db).readback(scope, operation)) }.any { it.cancelled } -> return superseded()
            }
        } catch (unreadable: Exception) {
            return unavailable().apply { addSuppressed(unreadable) }
        }
        return unavailable()
    }

    private val WorkspaceReceipt.cancelled get() = outcome == OperationOutcome.CANCELLED

    private fun requireCurrent(
        expected: WorkspaceReadPin,
        prefix: WorkspacePrefix,
    ) {
        val valid =
            prefix.scope == expected.scope && prefix.deployment.identity == expected.identity && prefix.deployment.fence == expected.epoch
        check(valid && prefix.position == expected.position && prefix.markers == expected.ready?.markers)
        check(prefix.state == if (expected.ready == null) WorkspacePrefix.State.UNUSED else WorkspacePrefix.State.READY)
    }

    private fun pending(reservation: WorkspaceReservation): WorkspacePrefix {
        val markers = reservation.target
        if (boundPeer == null) {
            check(markers.content == null && reservation.predecessor.markers.content == null)
        }
        val current = continuity.observe(markers.metadata.scope)
        if (current.state == WorkspacePrefix.State.HELD) throw held()
        if (current.pending != reservation || current.state != WorkspacePrefix.State.PENDING) {
            throw superseded()
        }
        return current
    }

    private fun finish(
        reservation: WorkspaceReservation,
        receipt: WorkspaceReceipt,
        deadlineNanos: Long = Long.MAX_VALUE,
    ): WorkspaceReceipt {
        outside()
        val control = pending(reservation)
        local { db -> WorkspaceJournal(db).requireCommitted(reservation, receipt) }
        val settledContent = settledContentMarker(reservation, receipt.outcome)
        if (settledContent != null) {
            checkNotNull(boundPeer).settlePeer(reservation, receipt.outcome, deadlineNanos)
        }
        val complete = authority.settle(control, receipt, ParticipantMarkers(receipt.metadata, settledContent))
        check(complete.state == WorkspacePrefix.State.READY && complete.markers?.metadata == receipt.metadata)
        return receipt
    }

    @Suppress("TooGenericExceptionCaught")
    private fun <T : Any> localBounded(
        deadlineNanos: Long,
        requestedBudgetMs: Long,
        work: (Connection) -> T,
    ): T =
        try {
            local { db ->
                val left =
                    java.util.concurrent.TimeUnit.NANOSECONDS
                        .toMillis(deadlineNanos - System.nanoTime())
                if (left <= 0L) throw unavailable()
                val outerMs =
                    (jdbc as? org.springframework.jdbc.core.JdbcTemplate)
                        ?.queryTimeout
                        ?.takeIf {
                            it > 0
                        }?.let {
                            java.util.concurrent.TimeUnit.SECONDS
                                .toMillis(it.toLong())
                        }
                val shortened = outerMs == null || requestedBudgetMs < outerMs
                val spent = outerMs != null && requestedBudgetMs > outerMs && left < outerMs
                if (shortened || spent) {
                    EditorialSqlDeadlines.applyTransactionDeadlines(db, left)
                }
                work(db).also { if (System.nanoTime() >= deadlineNanos) throw unavailable() }
            }
        } catch (failure: Exception) {
            if (EditorialSqlDeadlines.isPgTimeout(failure)) throw unavailable()
            throw failure
        }

    private fun settledContentMarker(
        reservation: WorkspaceReservation,
        outcome: OperationOutcome,
    ) = if (outcome == OperationOutcome.CANCELLED) {
        reservation.predecessor.markers.content
            ?.copy(committedSequence = reservation.target.metadata.committedSequence)
    } else {
        reservation.target.content
    }

    private fun <T : Any> local(work: (Connection) -> T): T =
        checkNotNull(
            transaction.execute {
                checkNotNull(jdbc.execute(ConnectionCallback(work)))
            },
        )

    private fun outside() {
        check(!TransactionSynchronizationManager.isActualTransactionActive())
        check(!TransactionSynchronizationManager.isSynchronizationActive())
    }

    private fun held() = DatapipelinesException(PagesErrorCodes.PAGE_RECOVERY_HOLD, "Admission held")

    private fun superseded() = DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "Reservation superseded")

    private fun unavailable() = DatapipelinesException(PagesErrorCodes.PAGE_UNAVAILABLE, "Workspace admission unavailable")

    companion object {
        /** How often one step reads a head that keeps moving under it: a first-use append and a writer's confirmation. */
        const val MAX_HEAD_ATTEMPTS = 3
        const val DEFAULT_RECOVERY_DEADLINE_MS = 3_000L
    }
}
