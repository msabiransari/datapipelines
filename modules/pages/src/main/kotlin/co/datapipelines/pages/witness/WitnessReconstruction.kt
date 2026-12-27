package co.datapipelines.pages.witness

import co.datapipelines.pages.ContinuityScope
import java.util.UUID

/** Custody has isolated writers and ingress. The receipt belongs to the journal, never to a restored participant. */
class WitnessReconstruction private constructor(
    private val current: () -> WitnessEntry,
    private val replay: ((WitnessEntry) -> Unit) -> WitnessHead,
    private val advance: (WitnessHead, Long, WitnessKind, ByteArray) -> WitnessHead,
) {
    constructor(directory: DirectoryWitness) : this(directory::read, directory::replay, directory::advance)
    constructor(database: PostgresWitness) : this(database::read, database::replay, database::advance)

    fun rebuild(
        expected: WitnessHead,
        nextEpoch: Long,
        operator: String,
        afterFence: () -> Unit = {},
    ): ReconstructionReceipt {
        val observed = current()
        check(observed.head == expected && observed.kind != WitnessKind.RETIRE)
        val last = RecoveryFence.decode(observed)
        val intent =
            if (last != null && last.epoch == nextEpoch) {
                check(last.operator == operator)
                last
            } else {
                check(expected.fence < nextEpoch && last?.complete != false)
                val begin = RecoveryFence(UUID.randomUUID(), operator, expected, nextEpoch, false)
                advance(expected, nextEpoch, WitnessKind.HOLD, begin.encode())
                begin
            }
        val frozen = current()
        check(RecoveryFence.decode(frozen) == intent)
        if (!intent.complete) afterFence()
        val held = verifyHeld(frozen.head, intent.generation)
        val final =
            if (intent.complete) {
                frozen.head
            } else {
                advance(frozen.head, nextEpoch, WitnessKind.HOLD, intent.copy(complete = true).encode())
            }
        check(replay {} == final)
        return ReconstructionReceipt(intent.generation, intent.original, final, held)
    }

    private fun verifyHeld(
        expected: WitnessHead,
        generation: UUID,
    ): Set<UUID> {
        val affected = mutableSetOf<UUID>()
        val head =
            replay { entry ->
                if (entry.kind == WitnessKind.RETIRE) error("Retired witness")
                if (entry.kind != WitnessKind.ENROLL && RecoveryFence.decode(entry) == null) {
                    affected += WorkspaceEvidence.decode(entry).scope.workspaceId
                }
            }
        check(head == expected)
        // The empty deployment also has to prove the barrier's predecessor and exact old head.
        val participants = affected.ifEmpty { setOf(UUID.randomUUID()) }
        participants.forEach { workspace ->
            val scope = ContinuityScope(head.identity.installation, workspace)
            val prefix = WorkspacePrefix.reconstruct(scope, replay)
            check(prefix.deployment == expected && prefix.state == WorkspacePrefix.State.HELD)
            check(prefix.holdGeneration == generation)
        }
        return java.util.Set.copyOf(affected)
    }
}

data class ReconstructionReceipt(
    val generation: UUID,
    val original: WitnessHead,
    val committed: WitnessHead,
    val held: Set<UUID>,
)
