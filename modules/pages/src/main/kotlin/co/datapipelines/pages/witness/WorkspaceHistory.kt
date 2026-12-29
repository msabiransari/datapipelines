package co.datapipelines.pages.witness

import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.OperationOutcome
import co.datapipelines.pages.ParticipantMarkers
import java.util.UUID

/** One committed transition of a workspace and the participant markers it left behind. */
class WorkspaceStep internal constructor(
    val head: WitnessHead,
    val kind: WitnessKind,
    val position: UUID,
    val operation: UUID?,
    val outcome: OperationOutcome?,
    val markers: ParticipantMarkers,
) {
    /** The one identity a signed manifest names for this step: its operation, or its own position where it has none. */
    val witnessed: UUID get() = operation ?: position
}

/**
 * The verified journal of one workspace, oldest first, with every deployment head it was read under. A recovery fence
 * holds every workspace and changes no marker. [WorkspacePrefix] stays the one place that validates the transitions.
 */
class WorkspaceHistory private constructor(
    val scope: ContinuityScope,
    val latest: WitnessHead,
    val steps: List<WorkspaceStep>,
    private val heads: Map<Long, WitnessHead>,
) {
    fun headAt(sequence: Long): WitnessHead? = heads[sequence]

    /** What the witness had recorded for this workspace when the deployment stood at [sequence]. */
    fun at(sequence: Long): WorkspaceStep? = steps.lastOrNull { it.head.sequence <= sequence }

    companion object {
        /** Both backends replay newest first. */
        fun read(
            scope: ContinuityScope,
            replay: ((WitnessEntry) -> Unit) -> WitnessHead,
        ): WorkspaceHistory {
            val entries = ArrayDeque<WitnessEntry>()
            val latest = replay { entries.addFirst(it) }
            val steps = mutableListOf<WorkspaceStep>()
            entries.forEach { entry ->
                check(entry.head.identity.installation == scope.installationId)
                step(entry, scope, steps.lastOrNull()?.markers ?: zeroMarkers(scope))?.let(steps::add)
            }
            return WorkspaceHistory(scope, latest, steps, entries.associate { it.head.sequence to it.head })
        }

        private fun step(
            entry: WitnessEntry,
            scope: ContinuityScope,
            before: ParticipantMarkers,
        ): WorkspaceStep? {
            if (entry.kind == WitnessKind.ENROLL || entry.kind == WitnessKind.RETIRE) return null
            RecoveryFence.decode(entry)?.let { fence ->
                return WorkspaceStep(entry.head, WitnessKind.HOLD, fence.generation, null, null, before)
            }
            if (RegisteredMigrationPin.decode(entry) != null) return null
            return WorkspaceEvidence.decode(entry).takeIf { it.scope == scope }?.let { event ->
                WorkspaceStep(entry.head, entry.kind, event.position, event.operation, event.outcome, event.markers)
            }
        }
    }
}
