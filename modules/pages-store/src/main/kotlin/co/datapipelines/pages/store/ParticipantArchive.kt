package co.datapipelines.pages.store

import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.witness.BindingTuple
import co.datapipelines.pages.witness.EnrollmentPhase
import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.RegistryPin
import co.datapipelines.pages.witness.RegistryReader
import co.datapipelines.pages.witness.SettlementPackage
import co.datapipelines.pages.witness.WitnessHead
import co.datapipelines.pages.witness.WorkspacePrefix
import java.nio.file.Path
import java.util.UUID

/** P4 proves the physical participant set under the admission fence, independently of restored metadata. */
class ArchiveMembership(
    val scope: ContinuityScope,
    val head: WitnessHead,
    val registry: RegistryPin,
    roster: Map<BindingTuple, SettlementPackage>,
) {
    val members: Map<BindingTuple, SettlementPackage> = java.util.Map.copyOf(roster)

    init {
        require(head.identity.installation == scope.installationId)
        require(members.keys.all { it.installationId == scope.installationId && it.workspaceId == scope.workspaceId })
        require(members.values.none { it == SettlementPackage.HISTORICAL_UNKNOWN })
    }

    fun verify(
        installation: EnrollmentRecord,
        prefix: WorkspacePrefix,
    ) {
        check(installation.installation == scope.installationId && installation.phase == EnrollmentPhase.ACTIVE)
        check(RegistryReader.pin(installation) == registry && prefix.scope == scope && prefix.deployment == head)
        check(prefix.pending == null && prefix.joined)
        members.forEach { (identity, selection) -> check(installation.selection(identity) == selection) }
        val attached =
            prefix.markers
                ?.metadata
                ?.store
                ?.bindingId
        check(members.keys.map { it.bindingId }.toSet() == setOfNotNull(attached))
    }
}

/** No signed manifest is issued until every participant has a recoverable point captured under one ready fence. */
interface BackupExclusion {
    fun <T> withReady(
        scope: ContinuityScope,
        capture: (ArchiveMembership) -> T,
    ): T
}

/** Archive implementations own physical acquisition, immutable publication, signature checking and replay validation. */
interface ParticipantArchive {
    fun capture(
        membership: ArchiveMembership,
        manifest: Path,
    )

    fun extend(
        previous: Path,
        manifest: Path,
        membership: ArchiveMembership,
    )

    fun verifyHeld(
        membership: ArchiveMembership,
        generation: UUID,
        manifest: Path,
    ): UUID
}

/** The verification result is useful only for this exact held generation. It grants no release authority. */
class HeldArchive(
    private val chain: ParticipantArchive,
) {
    fun inspect(
        selected: List<UUID>,
        inventory: ArchiveMembership,
        record: EnrollmentRecord,
        current: WorkspacePrefix,
        manifest: Path,
    ): UUID {
        inventory.verify(record, current)
        check(current.state == WorkspacePrefix.State.HELD)
        check(
            selected.size == selected.distinct().size && selected.toSet() ==
                inventory.members.keys
                    .map { it.bindingId }
                    .toSet(),
        )
        return chain.verifyHeld(inventory, checkNotNull(current.holdGeneration), manifest)
    }
}
