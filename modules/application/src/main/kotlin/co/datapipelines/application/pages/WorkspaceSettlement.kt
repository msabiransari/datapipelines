package co.datapipelines.application.pages

import co.datapipelines.pages.OperationOutcome
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.ParticipantMarkers
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.WorkspaceJournal
import co.datapipelines.pages.WorkspaceReadPin
import co.datapipelines.pages.WorkspaceReceipt
import co.datapipelines.pages.WorkspaceReservation
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.typesystem.DatapipelinesException
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import org.springframework.transaction.support.TransactionOperations
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.sql.Connection
import java.util.UUID

/** Metadata-only participant. The caller owns the ingress fence and has completed ordinary admission. */
class WorkspaceSettlement(
    private val continuity: WorkspaceContinuity,
    private val authority: WorkspaceAuthority,
    private val transaction: TransactionOperations,
    private val jdbc: JdbcOperations,
) {
    /** The independent membership entry is durable before sequence zero is written. Never initialize a joined scope. */
    fun reserve(
        expected: WorkspaceReadPin,
        operation: UUID,
        prepare: (Connection) -> Unit,
    ): WorkspaceReservation {
        outside()
        continuity.revalidate(expected)
        val before = continuity.observe(expected.scope)
        requireCurrent(expected, before)
        val member = if (expected.ready == null) initialize(before, prepare) else before
        val marker = checkNotNull(member.markers).metadata
        check(marker.store == null)
        val next =
            marker.copy(
                committedSequence = Math.incrementExact(marker.committedSequence),
                epoch = Math.incrementExact(marker.epoch),
            )
        val reservation = authority.reserve(member, operation, ParticipantMarkers(next, null))
        pending(reservation)
        return reservation
    }

    /** Acquire the ordinary workspace guard before the marker. The effect must use the supplied connection. */
    fun write(
        reservation: WorkspaceReservation,
        guard: (Connection) -> Unit,
        effect: (Connection) -> Long?,
    ): WorkspaceReceipt {
        outside()
        pending(reservation)
        val receipt =
            local { db ->
                guard(db)
                WorkspaceJournal(db).write(reservation) { effect(db) }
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
        reservations.forEach { pending(it) }
        val receipts =
            local { db ->
                guard(db)
                val written = nested(WorkspaceJournal(db), reservations, 0) { effect(db) }
                if (written.size != reservations.size || written.any { it.outcome != OperationOutcome.COMMITTED }) {
                    throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "Reservation superseded")
                }
                written
            }
        return reservations.zip(receipts).map { (reservation, receipt) -> finish(reservation, receipt) }
    }

    private fun nested(
        journal: WorkspaceJournal,
        reservations: List<WorkspaceReservation>,
        index: Int,
        effect: () -> Unit,
    ): List<WorkspaceReceipt> {
        if (index == reservations.size) {
            effect()
            return emptyList()
        }
        var inner = emptyList<WorkspaceReceipt>()
        val receipt =
            journal.write(reservations[index]) {
                inner = nested(journal, reservations, index + 1, effect)
                null
            }
        return listOf(receipt) + inner
    }

    /** Only an explicit recovery of this reservation may consume an absent outcome. Never run the effect here. */
    fun recover(reservation: WorkspaceReservation): WorkspaceReceipt {
        outside()
        pending(reservation)
        val observed = local { db -> WorkspaceJournal(db).recover(reservation) }
        return finish(reservation, observed)
    }

    private fun initialize(
        before: WorkspacePrefix,
        prepare: (Connection) -> Unit,
    ): WorkspacePrefix {
        val member = authority.join(before)
        local { db ->
            prepare(db)
            WorkspaceJournal(db).initialize(member.scope)
        }
        val verified = continuity.pin(member.scope.workspaceId)
        requireCurrent(verified, member)
        return member
    }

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
        check(markers.content == null && reservation.predecessor.markers.content == null)
        val current = continuity.observe(markers.metadata.scope)
        if (current.state == WorkspacePrefix.State.HELD) throw DatapipelinesException(PagesErrorCodes.PAGE_RECOVERY_HOLD, "Admission held")
        if (current.pending != reservation || current.state != WorkspacePrefix.State.PENDING) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "Reservation superseded")
        }
        return current
    }

    private fun finish(
        reservation: WorkspaceReservation,
        receipt: WorkspaceReceipt,
    ): WorkspaceReceipt {
        outside()
        val control = pending(reservation)
        val actual =
            local { db ->
                val journal = WorkspaceJournal(db)
                check(journal.observe(control.scope) == receipt.metadata)
                checkNotNull(journal.readback(control.scope, reservation.operationId))
            }
        check(actual == receipt)
        val complete = authority.settle(control, actual, ParticipantMarkers(actual.metadata, null))
        check(complete.state == WorkspacePrefix.State.READY && complete.markers?.metadata == actual.metadata)
        return actual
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
}
