package co.datapipelines.pages.witness

import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.OperationOutcome
import co.datapipelines.pages.ParticipantMarkers
import co.datapipelines.pages.WorkspaceReservation
import co.datapipelines.pages.cancelledMarker
import java.util.UUID

/** Everything a prefix says about its workspace, comparable between two replays; another workspace's entries do not change it. */
data class WorkspaceStamp(
    val scope: ContinuityScope,
    val identity: WitnessIdentity,
    val fence: Long,
    val position: UUID?,
    val state: WorkspacePrefix.State,
    val markers: ParticipantMarkers?,
    val pending: WorkspaceReservation?,
    val holdGeneration: UUID?,
    val joined: Boolean,
)

/** Null head for a workspace means the entire verified enrollment prefix proved nonmembership. */
class WorkspacePrefix private constructor(
    val deployment: WitnessHead,
    val scope: ContinuityScope,
    internal val selected: WorkspaceEvidence?,
    val state: State,
    val pending: WorkspaceReservation?,
    val holdGeneration: UUID?,
    val joined: Boolean,
    private val settled: Map<WorkspaceReservation, OperationOutcome>,
    private val releases: List<WorkspaceEvidence> = emptyList(),
) {
    enum class State { UNUSED, READY, PENDING, HELD, RETIRED }

    val position: UUID? get() = selected?.position
    val markers: ParticipantMarkers? get() = selected?.markers?.takeIf { joined }
    val selectedMarkers: ParticipantMarkers? get() = selected?.markers

    /** Canonical format-1 RELEASE payload for this held prefix with position = evidenceId (E-7 / F-4 c2). */
    fun proposedReleasePayload(evidenceId: UUID): ByteArray = releasePayload(evidenceId, position, checkNotNull(selected).markers)

    /** True iff this prefix's committed journal contained a RELEASE entry matching (evidenceId, parent, markers). */
    fun hasRelease(
        evidenceId: UUID,
        parent: UUID?,
        expectedMarkers: ParticipantMarkers,
    ): Boolean = releases.any { it.position == evidenceId && it.parent == parent && it.markers == expectedMarkers }

    fun stamp() = WorkspaceStamp(scope, deployment.identity, deployment.fence, position, state, markers, pending, holdGeneration, joined)

    /** The witnessed outcome of exactly this reservation, however far the workspace has moved since; null while unsettled. */
    fun settledOutcome(reservation: WorkspaceReservation): OperationOutcome? = settled[reservation]

    companion object {
        internal fun reconstruct(
            scope: ContinuityScope,
            replay: ((WitnessEntry) -> Unit) -> WitnessHead,
        ): WorkspacePrefix {
            val history = ArrayDeque<(Fold) -> Unit>()
            var retired = false
            var waiting: Pair<WitnessEntry, RecoveryFence>? = null
            val latest =
                replay { entry ->
                    check(entry.head.identity.installation == scope.installationId)
                    waiting?.let { (later, hold) -> hold.validate(later, entry) }
                    val barrier = RecoveryFence.decode(entry)
                    waiting = barrier?.let { entry to it }
                    when {
                        entry.kind == WitnessKind.RETIRE -> {
                            retired = true
                        }

                        barrier != null -> {
                            history.addFirst { it.fence(scope, barrier) }
                        }

                        entry.kind != WitnessKind.ENROLL && RegisteredMigrationPin.decode(entry) == null -> {
                            val item = WorkspaceEvidence.decode(entry)
                            if (item.scope == scope) history.addFirst { it.apply(entry.kind, item) }
                        }
                    }
                }
            check(waiting == null)
            val scan = Fold()
            history.forEach { it(scan) }
            val state = if (retired) State.RETIRED else scan.phase
            return WorkspacePrefix(
                latest,
                scope,
                scan.current,
                state,
                scan.pending,
                scan.holdGeneration,
                scan.joined,
                scan.settled,
                scan.releases,
            )
        }

        /** Shared format-1 RELEASE payload encoding matching [WorkspaceAuthority.release] with position = evidenceId. */
        fun releasePayload(
            evidenceId: UUID,
            parent: UUID?,
            markers: ParticipantMarkers,
        ): ByteArray = WorkspaceEvidence(evidenceId, parent, markers).encode()

        /**
         * Adjacent-barrier check over the entire committed prefix (newest-first or oldest-first sorted by sequence):
         * every RecoveryFence barrier with complete == false at sequence s must be immediately followed by its matching
         * complete == true barrier at s + 1.
         */
        fun reconstructionsComplete(entriesOldestFirst: List<WitnessEntry>): Boolean {
            var waiting: Pair<Long, RecoveryFence>? = null
            for (entry in entriesOldestFirst) {
                val barrier = RecoveryFence.decode(entry)
                if (waiting != null) {
                    val (seq, start) = waiting
                    if (entry.head.sequence != seq + 1 || barrier != start.copy(complete = true)) return false
                    waiting = null
                } else if (barrier != null) {
                    if (barrier.complete) return false
                    waiting = entry.head.sequence to barrier
                }
            }
            return waiting == null
        }
    }

    private class Fold {
        var current: WorkspaceEvidence? = null
        var phase = State.UNUSED
        var holdGeneration: UUID? = null
        var joined = false
        var pending: WorkspaceReservation? = null
        val settled = mutableMapOf<WorkspaceReservation, OperationOutcome>()
        val releases = mutableListOf<WorkspaceEvidence>()

        fun fence(
            scope: ContinuityScope,
            barrier: RecoveryFence,
        ) {
            val marker = current?.markers ?: zeroMarkers(scope)
            current = WorkspaceEvidence(barrier.generation, current?.position, marker)
            holdGeneration = barrier.generation
            phase = State.HELD
        }

        fun apply(
            kind: WitnessKind,
            event: WorkspaceEvidence,
        ) {
            val before = current
            check(before?.position == event.parent && event.position != event.parent)
            when (kind) {
                WitnessKind.MEMBERSHIP -> join(event)
                WitnessKind.RESERVE -> reserve(event)
                WitnessKind.SETTLE -> settle(event)
                WitnessKind.HOLD -> hold(event)
                WitnessKind.RELEASE -> release(event)
                else -> error("Invalid workspace transition")
            }
            current = event
        }

        private fun join(event: WorkspaceEvidence) {
            check(phase == State.UNUSED && event.operation == null && event.outcome == null)
            val marker = event.markers.metadata
            check(marker.committedSequence == 0L && marker.epoch == 0L && marker.store == null)
            joined = true
            phase = State.READY
        }

        private fun reserve(event: WorkspaceEvidence) {
            check(phase == State.READY && event.outcome == null)
            pending = event.reservation(checkNotNull(current))
            phase = State.PENDING
        }

        private fun settle(event: WorkspaceEvidence) {
            val reservation = checkNotNull(pending)
            check(event.operation == reservation.operationId)
            val actual = event.markers
            val outcome = checkNotNull(event.outcome)
            when (outcome) {
                OperationOutcome.CANCELLED -> {
                    check(actual.metadata == reservation.cancelledMarker())
                    check(
                        actual.content ==
                            reservation.predecessor.markers.content
                                ?.copy(committedSequence = actual.metadata.committedSequence),
                    )
                }

                OperationOutcome.COMMITTED, OperationOutcome.REFUSED -> {
                    check(actual == reservation.target)
                }
            }
            if (phase != State.HELD) phase = State.READY
            settled[reservation] = outcome
            pending = null
        }

        private fun hold(event: WorkspaceEvidence) {
            check(phase != State.HELD && event.operation == null && event.outcome == null)
            val previous = current?.markers ?: zeroMarkers(event.scope)
            check(event.markers == previous)
            holdGeneration = event.position
            phase = State.HELD
        }

        private fun release(event: WorkspaceEvidence) {
            check(phase == State.HELD && pending == null && event.operation == null && event.outcome == null)
            check(event.markers == current?.markers)
            holdGeneration = null
            phase = if (joined) State.READY else State.UNUSED
            releases += event
        }
    }
}
