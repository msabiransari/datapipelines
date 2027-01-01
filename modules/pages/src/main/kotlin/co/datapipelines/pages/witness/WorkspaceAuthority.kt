package co.datapipelines.pages.witness

import co.datapipelines.pages.ContinuityPin
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.OperationOutcome
import co.datapipelines.pages.ParticipantMarkers
import co.datapipelines.pages.WorkspaceReceipt
import co.datapipelines.pages.WorkspaceReservation
import java.util.UUID

/**
 * No participant connection crosses one of these independently committed witness calls.
 *
 * Production code uses only the three typed constructors ([DirectoryWitness], [DirectoryRuntime], [PostgresWitness]);
 * the primary `(replay, append)` constructor is public for test witness fault injection.
 */
class WorkspaceAuthority(
    private val replay: ((WitnessEntry) -> Unit) -> WitnessHead,
    private val append: (WitnessHead, Long, WitnessKind, ByteArray) -> WitnessHead,
) {
    constructor(directory: DirectoryWitness) : this(directory::replay, directory::advance)
    constructor(runtime: DirectoryRuntime) : this(runtime::replay, runtime::advance)
    constructor(database: PostgresWitness) : this(database::replay, database::advance)

    fun observe(scope: ContinuityScope): WorkspacePrefix = WorkspacePrefix.reconstruct(scope, replay)

    /** Only after the live workspace, absence of operational rows and retained design inventory have been checked. */
    fun join(before: WorkspacePrefix): WorkspacePrefix {
        check(before.state == WorkspacePrefix.State.UNUSED)
        val markers = zeroMarkers(before.scope)
        val event = WorkspaceEvidence(UUID.randomUUID(), before.position, markers)
        return publish(before, WitnessKind.MEMBERSHIP, event)
    }

    /** The caller revalidates the same participant snapshot under its participant lock before effect. */
    fun reserve(
        before: WorkspacePrefix,
        id: UUID,
        next: ParticipantMarkers,
    ): WorkspaceReservation {
        check(before.state == WorkspacePrefix.State.READY)
        val prior = checkNotNull(before.selected)
        val event = WorkspaceEvidence(UUID.randomUUID(), prior.position, next, id)
        val pending = event.reservation(prior)
        val written = publish(before, WitnessKind.RESERVE, event)
        check(written.pending == pending)
        return pending
    }

    fun settle(
        before: WorkspacePrefix,
        receipt: WorkspaceReceipt,
        participants: ParticipantMarkers,
    ): WorkspacePrefix {
        val pending = checkNotNull(before.pending)
        val markers =
            if (receipt.outcome == OperationOutcome.CANCELLED) {
                val sequence = pending.target.metadata.committedSequence
                val prior = pending.predecessor.markers
                ParticipantMarkers(prior.metadata.copy(committedSequence = sequence), prior.content?.copy(committedSequence = sequence))
            } else {
                pending.target
            }
        check(markers == participants && receipt.operationId == pending.operationId && receipt.metadata == participants.metadata)
        val event = WorkspaceEvidence(UUID.randomUUID(), before.position, markers, receipt.operationId, receipt.outcome)
        return publish(before, WitnessKind.SETTLE, event)
    }

    /** A confirmed hold survives a delayed writer. Acknowledgement also requires external drain and resolution of pending work. */
    fun close(before: WorkspacePrefix): WorkspacePrefix {
        check(before.state != WorkspacePrefix.State.RETIRED)
        if (before.state == WorkspacePrefix.State.HELD) return observe(before.scope).also { check(it.position == before.position) }
        val event = WorkspaceEvidence(UUID.randomUUID(), before.position, before.markers ?: zeroMarkers(before.scope))
        return publish(before, WitnessKind.HOLD, event)
    }

    /**
     * Release a confirmed hold, last, after authorized reconciliation (B 402–404): the format-1 RELEASE transition keeps
     * the markers the hold recorded and requires no pending reservation; a joined workspace returns to READY.
     */
    fun release(before: WorkspacePrefix): WorkspacePrefix {
        check(before.state == WorkspacePrefix.State.HELD && before.pending == null)
        val event = WorkspaceEvidence(UUID.randomUUID(), before.position, checkNotNull(before.selected).markers)
        return publish(before, WitnessKind.RELEASE, event)
    }

    fun ready(scope: ContinuityScope): ContinuityPin {
        val verified = observe(scope)
        check(verified.state == WorkspacePrefix.State.READY)
        return checkNotNull(verified.selected).pin()
    }

    private fun publish(
        before: WorkspacePrefix,
        transition: WitnessKind,
        event: WorkspaceEvidence,
    ): WorkspacePrefix {
        check(event.scope == before.scope)
        val latest = before.deployment
        append(latest, latest.fence, transition, event.encode())
        val observed = observe(before.scope)
        check(observed.position == event.position)
        return observed
    }
}
