package co.datapipelines.pages.store

import co.datapipelines.pages.ParticipantMarkers
import co.datapipelines.pages.StoreParticipant
import co.datapipelines.pages.witness.WitnessKind
import co.datapipelines.pages.witness.WorkspaceHistory
import co.datapipelines.pages.witness.WorkspaceStep
import java.util.UUID

/** One participant over one manifest's interval, with every settled operation that must have left a receipt in it. */
internal class ParticipantSpan(
    val store: StoreParticipant?,
    val markers: ParticipantMarkers,
    val settled: List<WorkspaceStep>,
) {
    val role: String get() = if (store == null) "metadata" else "content"
    val binding: UUID? get() = store?.bindingId
    val generation: Long get() = store?.generation ?: 0L

    /** Where a manifest keeps the digests of this participant's served rows. */
    val stateObject: String get() = "/state/$role-${binding ?: "store"}.json"
    val receipts: Pair<Long, Long>? get() = settled.takeIf { it.isNotEmpty() }?.let { sequence(it.first()) to sequence(it.last()) }

    private fun sequence(step: WorkspaceStep) = step.markers.metadata.committedSequence
}

/** What the witness journal alone says a manifest has to cover. Neither participant is asked. */
internal class JournalLedger(
    private val history: WorkspaceHistory,
) {
    /** The last step that could have changed a participant. A hold, a release or a fence changes none. */
    val lastEffect: Long get() =
        history.steps
            .lastOrNull { it.kind in EFFECTS }
            ?.head
            ?.sequence ?: 0L

    /** A base covers the whole receipt history of each participant that is attached at its head. */
    fun base(sequence: Long): List<ParticipantSpan> = spans(listOf(step(sequence)), after = null)

    /** A continuation covers every participant that was attached at any point since its predecessor's head. */
    fun continuation(
        after: Long,
        sequence: Long,
    ): List<ParticipantSpan> {
        step(sequence)
        return spans(listOf(step(after)) + history.steps.filter { it.head.sequence in (after + 1)..sequence }, after)
    }

    /** The verified witness state behind a manifest that names [sequence], or a hold when the journal has none. */
    fun step(sequence: Long): WorkspaceStep = history.at(sequence) ?: throw StoreRefusal(StoreFailure.HOLD)

    /** The participant sequence that was committed when the deployment stood at [sequence]. */
    fun committed(sequence: Long): Long = step(sequence).markers.metadata.committedSequence

    /** A signed manifest counts only for the exact deployment head and workspace operation that the journal still holds. */
    fun matches(payload: BackupManifestPayload): Boolean {
        val head = history.headAt(payload.sequence) ?: return false
        val step = history.at(payload.sequence) ?: return false
        val exact = head.digest == payload.headDigest && head.fence == payload.headEpoch
        return exact && step.witnessed == payload.operationId && step.kind != WitnessKind.RESERVE
    }

    /** [states] are what the interval started from and every later step in it, oldest first. */
    private fun spans(
        states: List<WorkspaceStep>,
        after: Long?,
    ): List<ParticipantSpan> {
        val last = states.last()
        val settled =
            history.steps.filter {
                it.kind == WitnessKind.SETTLE && it.head.sequence <= last.head.sequence && (after == null || it.head.sequence > after)
            }
        val attached =
            states.filter { it.markers.metadata.store != null }.associateBy {
                it.markers.metadata.store
                    ?.bindingId
            }
        val content =
            attached.toList().sortedBy { it.first.toString() }.map { (binding, state) ->
                ParticipantSpan(
                    state.markers.metadata.store,
                    state.markers,
                    settled.filter {
                        it.markers.metadata.store
                            ?.bindingId == binding
                    },
                )
            }
        return content + ParticipantSpan(null, last.markers, settled)
    }

    private companion object {
        val EFFECTS = setOf(WitnessKind.MEMBERSHIP, WitnessKind.RESERVE, WitnessKind.SETTLE)
    }
}
