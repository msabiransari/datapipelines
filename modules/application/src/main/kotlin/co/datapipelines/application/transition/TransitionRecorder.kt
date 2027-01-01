package co.datapipelines.application.transition

import co.datapipelines.application.admission.WriteAdmissionRepository
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.WriteFence
import java.util.UUID

/** A transition just recorded and the exact decisions it waits for. */
internal data class RecordedTransition(
    val row: TransitionRow,
    val unsettled: Set<UUID>,
)

/**
 * Stores a transition, its fences and its exact unsettled set, and expedites their recovery work, inside the transaction
 * that closed the fences. The public coordinator and the private OAuth closure (#1239) both record through it.
 */
internal class TransitionRecorder(
    private val repository: TransitionRepository,
    private val admissions: WriteAdmissionRepository,
    private val work: RecoveryWorkRepository,
) {
    fun record(
        transition: NewTransition,
        advanced: Map<Digest32, Long>,
        joined: List<WriteFence>,
        closedUnsettled: Set<UUID>,
    ): RecordedTransition {
        val id = transition.view.transitionId
        repository.insertTransition(transition)
        val fences =
            advanced.map { (key, epoch) -> TransitionFence(key, epoch) } + joined.map { TransitionFence(it.fenceKey, it.epoch) }
        fences.sortedBy { it.fenceKey }.forEach { repository.insertFence(id, it) }
        val joinedUnsettled = admissions.findAdmittedDecisionIdsForFences(joined.map { it.fenceKey })
        val unsettled = (closedUnsettled + joinedUnsettled).sorted()
        repository.lockAdmissionStates(unsettled)
        unsettled.forEach { repository.insertDecision(id, it) }
        work.expedite(unsettled)
        return RecordedTransition(requireNotNull(repository.findById(id)), unsettled.toSet())
    }
}
