package co.datapipelines.pages.witness

import java.time.Instant
import java.util.UUID

/** The deployment owner seals the tuple independently of any future configuration changes. */
data class BindingTuple(
    val installationId: UUID,
    val workspaceId: UUID,
    val bindingId: UUID,
    val target: PhysicalTarget,
)

/** A participant primary identified by the PostgreSQL control metadata as well as protected coordinates. */
data class PhysicalTarget(
    val server: WitnessLocation.Postgres,
    val systemIdentifier: String,
) {
    init {
        require(systemIdentifier.toULongOrNull()?.toString() == systemIdentifier && systemIdentifier != "0")
    }
}

/** A designation and an affirmative ordinary-only selection are both sticky across detach. */
enum class SettlementPackage { ORDINARY, V1, HISTORICAL_UNKNOWN }

/** Preserve a permanent retirement even after the deployment moves to another witness. */
data class Retirement(
    val installation: UUID,
    val target: WitnessLocation,
    val operator: String,
    val reason: String,
    val time: Instant,
    val isolationEvidence: String,
    val receipt: UUID,
)

enum class EnrollmentPhase { ENROLLING, ACTIVE, RETIRING, RETIRED }

/** An installed read-only copy. Equality of every field, not the deployment generation alone, gates entry. */
class EnrollmentRecord(
    val generation: Long,
    val installation: UUID,
    val phase: EnrollmentPhase,
    val mixedRouting: Boolean,
    val witness: WitnessLocation,
    reservations: Map<BindingTuple, SettlementPackage>,
    retirements: List<Retirement>,
) {
    val bindings: Map<BindingTuple, SettlementPackage> = java.util.Map.copyOf(reservations)
    val history: List<Retirement> = java.util.List.copyOf(retirements)
    private val retired = history.map { it.installation }.toSet()

    init {
        require(generation > 0)
        require(history.map { it.target }.distinct().size == history.size)
        require(retired.size == history.size && history.map { it.receipt }.distinct().size == history.size)
        require((installation in retired) == (phase == EnrollmentPhase.RETIRED))
        require(history.none { it.installation != installation && it.target == witness })
        require(history.all { it.installation != installation || it.target == witness })
        require(
            bindings.keys
                .map { it.bindingId }
                .distinct()
                .size == bindings.size,
        )
        validateTargets()
        bindings.forEach { (tuple, selected) ->
            require(tuple.installationId == installation || tuple.installationId in retired)
            require(selected != SettlementPackage.HISTORICAL_UNKNOWN || tuple.installationId in retired)
        }
    }

    private fun validateTargets() {
        val coordinates = mutableSetOf<List<String>>()
        val stores = mutableSetOf<Triple<String, String, String>>()
        bindings.keys.forEach { tuple ->
            val target = tuple.target
            val server = target.server
            require(coordinates.add(listOf(server.host.lowercase(), server.port.toString(), server.database, server.schema)))
            require(stores.add(Triple(target.systemIdentifier, server.database, server.schema)))
        }
    }

    /** Runtime lookup never falls back to a configured target, a partial tuple, or an implicit ordinary installation. */
    fun selection(tuple: BindingTuple): SettlementPackage {
        check(phase == EnrollmentPhase.ACTIVE && tuple.installationId == installation)
        return checkNotNull(bindings[tuple])
    }

    /** No in-place mutation of predecessor identities, removal of tombstones, or rollback of first mixed use. */
    internal fun requireSuccessor(next: EnrollmentRecord) {
        check(next.generation == Math.incrementExact(generation))
        check(next.history.drop(history.size).all { it.installation == installation && it.target == witness })
        check(!mixedRouting || next.mixedRouting)
        check(next.history.take(history.size) == history)
        check(next.history.size == history.size + if (next.phase == EnrollmentPhase.RETIRED) 1 else 0)
        check((next.bindings.keys - bindings.keys).all { it.installationId == installation && phase == EnrollmentPhase.ACTIVE })
        if (next.installation != installation) {
            check(phase == EnrollmentPhase.RETIRED && next.phase == EnrollmentPhase.ENROLLING)
            check(next.installation !in retired && next.witness != witness)
        } else {
            check(next.witness == witness)
            check(validStep(next.phase))
        }
        bindings.forEach { (identity, selection) ->
            check(next.bindings[identity] == selection)
        }
    }

    private fun validStep(next: EnrollmentPhase): Boolean =
        when (phase) {
            EnrollmentPhase.ENROLLING -> next == phase || next == EnrollmentPhase.ACTIVE || next == EnrollmentPhase.RETIRING
            EnrollmentPhase.ACTIVE -> next == phase || next == EnrollmentPhase.RETIRING
            EnrollmentPhase.RETIRING -> next == phase || next == EnrollmentPhase.RETIRED
            EnrollmentPhase.RETIRED -> false
        }
}
