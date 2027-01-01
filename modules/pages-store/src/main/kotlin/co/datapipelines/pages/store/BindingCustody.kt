package co.datapipelines.pages.store

import co.datapipelines.pages.witness.BindingTuple
import co.datapipelines.pages.witness.EnrollmentPhase
import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.RegistryCustodian
import co.datapipelines.pages.witness.RegistryPin
import co.datapipelines.pages.witness.RegistryReader
import co.datapipelines.pages.witness.SettlementPackage

/** Protected publication under the operator lock after physical identity verification, before DDL. */
internal class BindingCustody(
    private val profile: StoreProfile,
) {
    private val file = profile.enrollment

    fun reserve(
        expected: RegistryPin,
        tuple: BindingTuple,
        target: String,
    ): RegistryPin {
        val configured = profile.targets.getValue(target)
        require(configured.database == tuple.target.server && tuple.installationId == profile.installation)
        val selection = if (configured.settlement == null) SettlementPackage.ORDINARY else SettlementPackage.V1
        val registry = active(expected)
        if (tuple in registry.bindings) {
            check(registry.selection(tuple) == selection)
            return expected
        }
        return RegistryCustodian(file).update(expected) {
            replacement(it, it.mixedRouting, it.bindings + (tuple to selection))
        }
    }

    /** A lost response after the mixed-routing update must not advance the generation a second time. */
    fun enableMixedRouting(expected: RegistryPin): RegistryPin {
        if (active(expected).mixedRouting) return expected
        return RegistryCustodian(file).update(expected) { replacement(it, true, it.bindings) }
    }

    private fun active(expected: RegistryPin): EnrollmentRecord {
        val current = RegistryReader.verified(file, expected)
        check(current.installation == profile.installation && current.witness == profile.witness.location)
        check(current.phase == EnrollmentPhase.ACTIVE)
        return current
    }

    private fun replacement(
        current: EnrollmentRecord,
        mixed: Boolean,
        reservations: Map<BindingTuple, SettlementPackage>,
    ) = EnrollmentRecord(
        Math.incrementExact(current.generation),
        current.installation,
        current.phase,
        mixed,
        current.witness,
        reservations,
        current.history,
    )
}
