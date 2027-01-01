package co.datapipelines.pages.witness

import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.InventoryRequirements
import co.datapipelines.pages.PagesCapabilities
import java.nio.file.Path
import java.util.UUID

/**
 * A verified history moved between two reads that had to see the same head. Nothing else is wrong, so this is the only witness
 * failure a caller may answer by reading again.
 */
class WitnessHeadChangedException(
    cause: Throwable? = null,
) : IllegalStateException("Witness head changed", cause)

/** The read-only peer copy never carries operator authority. Its independent pin comes from deployment custody. */
class ServingAdmission(
    private val registry: Path,
    private val expected: RegistryPin,
    private val identity: WitnessIdentity,
    private val location: WitnessLocation,
    private val epoch: Long,
    private val admission: Long,
    private val replay: ((WitnessEntry) -> Unit) -> WitnessHead,
) {
    init {
        require(epoch >= 0 && admission > 0)
    }

    fun verify(
        fleet: PagesCapabilities,
        participants: (EnrollmentRecord, WitnessHead) -> Unit,
    ): WitnessHead {
        val record = RegistryReader.verified(registry, expected)
        check(record.phase == EnrollmentPhase.ACTIVE && record.installation == identity.installation)
        check(record.witness == location)
        requireProtocols(fleet)
        val released = inspect(fleet)
        participants(record, released)
        RegistryReader.verified(registry, expected)
        if (inspect(fleet) != released) throw WitnessHeadChangedException()
        return released
    }

    /** Compare all historical participants, even if every operational participant row was restored away. */
    fun members(expected: WitnessHead): Set<ContinuityScope> {
        val result = mutableSetOf<ContinuityScope>()
        val cursor =
            replay { entry ->
                check(entry.head.identity == identity && entry.kind != WitnessKind.RETIRE)
                if (entry.kind != WitnessKind.ENROLL &&
                    RecoveryFence.decode(entry) == null &&
                    RegisteredMigrationPin.decode(entry) == null
                ) {
                    result.add(WorkspaceEvidence.decode(entry).scope)
                }
            }
        check(cursor == expected)
        return result
    }

    fun prefix(
        scope: ContinuityScope,
        expected: WitnessHead,
    ): WorkspacePrefix =
        WorkspacePrefix.reconstruct(scope, replay).also {
            val active = it.state != WorkspacePrefix.State.RETIRED
            check(active && it.deployment.fence == expected.fence && it.deployment.identity == expected.identity)
            if (it.deployment != expected) throw WitnessHeadChangedException()
        }

    private fun inspect(fleet: PagesCapabilities): WitnessHead {
        val journalRange = checkNotNull(fleet.schemas["witness-journal"])
        var genesis = false
        val tip =
            replay { item ->
                check(item.head.identity == identity)
                check(item.kind != WitnessKind.RETIRE)
                check(item.format in journalRange)
                if (item.kind == WitnessKind.ENROLL) {
                    check(!genesis)
                    verifySeed(item, fleet)
                    genesis = true
                }
            }
        check(genesis && tip.fence == epoch && tip.identity == identity)
        return tip
    }

    private fun verifySeed(
        entry: WitnessEntry,
        fleet: PagesCapabilities,
    ) {
        val seed = WitnessCoordinates.document(entry.payload)
        require(entry.head.sequence == 0L && entry.predecessor == null)
        require(seed.keys == FIELDS && seed["format"] == 1L)
        require(seed["installation_id"] == identity.installation.toString() && seed["witness_id"] == identity.witness.toString())
        require(seed["epoch"] == entry.head.fence && seed["admission_generation"] == admission)
        require(seed["predecessor_sequence"] == null && seed["predecessor_fence"] == null && seed["predecessor_digest"] == null)
        val generation = requireNotNull(seed["after_generation"] as? Long)
        check(generation in 1..expected.generation && seed["before_generation"] == generation - 1)
        if (generation == expected.generation) check(seed["after_digest"] == expected.digest)
        val raw = requireNotNull(seed["seed"] as? Map<*, *>)
        val requirements = raw.entries.associate { requireNotNull(it.key as? String) to it.value }
        require(requirements.keys == RESULT && IDENTITY.all { requirements[it] == seed[it] })
        val attempt = requireNotNull(seed["attempt_id"] as? String)
        require(UUID.fromString(attempt).toString() == attempt)
        check(InventoryRequirements.supported(requirements, fleet))
    }

    private fun requireProtocols(fleet: PagesCapabilities) {
        check(WitnessFrames.FORMAT in checkNotNull(fleet.schemas["witness-journal"]))
        check(co.datapipelines.pages.OperationalInventory.SCHEMA in checkNotNull(fleet.schemas["site-metadata"]))
        check(co.datapipelines.pages.WorkspaceJournal.WRITER in checkNotNull(fleet.writers["workspace-continuity"]))
    }

    private companion object {
        val IDENTITY = setOf("format", "installation_id", "attempt_id", "predecessor_digest")
        val RESULT = IDENTITY + setOf("required_ids", "schema_floors", "writer_floors", "active_pins", "rollback_pins")
        val FIELDS =
            IDENTITY +
                setOf(
                    "witness_id",
                    "predecessor_sequence",
                    "predecessor_fence",
                    "epoch",
                    "admission_generation",
                    "before_generation",
                    "before_digest",
                    "after_generation",
                    "after_digest",
                    "seed",
                )
    }
}
