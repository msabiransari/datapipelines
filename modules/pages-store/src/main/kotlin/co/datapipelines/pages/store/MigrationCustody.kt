package co.datapipelines.pages.store

import co.datapipelines.pages.witness.BindingTuple
import co.datapipelines.pages.witness.CustodyFile
import co.datapipelines.pages.witness.EnrollmentPhase
import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.RegistryCodec
import co.datapipelines.pages.witness.RegistryCustodian
import co.datapipelines.pages.witness.RegistryPin
import co.datapipelines.pages.witness.RegistryReader
import co.datapipelines.pages.witness.SettlementPackage
import java.nio.file.Path
import java.util.UUID

/**
 * What the authoritative registry holds now, and how its one permitted successor is derived and published.
 * [selections] maps every tuple to [SettlementPackage.HISTORICAL_UNKNOWN] while the registry is still in format 1.
 */
internal class MigrationAuthority(
    val pin: RegistryPin,
    val selections: Map<BindingTuple, SettlementPackage>,
    val legacy: Boolean,
    val successor: () -> EnrollmentRecord,
    val publish: (EnrollmentRecord) -> RegistryPin,
    val distribute: (RegistryPin) -> Unit,
)

/**
 * Custodian consent for a selection change or a format-1 conversion. The files live beside the authoritative registry:
 * `.migration-proposal.json`, `.migration-confirm.json`, `.migration-accepted.json` and `.migration-superseded.json`.
 * Every call runs under the exclusive host custody lock. Only `deploy/pages/confirm-migration` writes a confirmation.
 */
internal class MigrationCustody(
    registry: Path,
) {
    private val proposal = MigrationSidecar(registry, ".migration-proposal.json")
    private val confirmation = MigrationSidecar(registry, ".migration-confirm.json")
    private val accepted = MigrationSidecar(registry, ".migration-accepted.json")
    private val superseded = MigrationSidecar(registry, ".migration-superseded.json")

    val proposalFile: Path get() = proposal.path
    val confirmFile: Path get() = confirmation.path
    val acceptedFile: Path get() = accepted.path
    val supersededFile: Path get() = superseded.path

    /** True while an accepted operation for this binding awaits recovery, so peers may still hold its predecessor. */
    fun recovers(binding: UUID): Boolean = accepted.exists() && readAccepted().tuple.bindingId == binding

    /**
     * Returns the registry pin under which [tuple] carries [desired]. Without consent it leaves a proposal and
     * refuses with `page.conflict`, before any registry replacement. A legacy registry always needs consent.
     */
    fun settle(
        authority: MigrationAuthority,
        tuple: BindingTuple,
        desired: SettlementPackage,
    ): RegistryPin {
        val changed = authority.legacy || authority.selections[tuple] != desired
        if (accepted.exists()) {
            val operation = readAccepted()
            if (operation.tuple != tuple || operation.proposed != desired) {
                requireStore(!changed, StoreFailure.CONFLICT)
                return authority.pin
            }
            recover(operation, authority)?.let { return it }
        }
        if (confirmation.exists()) return consume(authority, tuple, desired, changed)
        if (!changed) return authority.pin
        propose(authority, tuple, desired)
        throw StoreRefusal(StoreFailure.CONFLICT)
    }

    private fun readAccepted(): MigrationProposal =
        try {
            accepted.read()
        } catch (_: Exception) {
            throw StoreRefusal(StoreFailure.HOLD)
        }

    private fun candidate(
        authority: MigrationAuthority,
        operationId: UUID,
        tuple: BindingTuple,
        desired: SettlementPackage,
    ) = MigrationProposal(
        operationId,
        tuple,
        authority.pin.generation,
        if (authority.legacy) SettlementPackage.HISTORICAL_UNKNOWN else authority.selections.getValue(tuple),
        desired,
        authority.successor(),
    )

    /** An exact pending retry keeps its operation id. A different request supersedes the unaccepted proposal. */
    private fun propose(
        authority: MigrationAuthority,
        tuple: BindingTuple,
        desired: SettlementPackage,
    ) {
        val pending = conflictUnlessSafe { proposal.readOrNull() }
        if (pending != null) {
            val same = candidate(authority, pending.operationId, tuple, desired)
            if (same.encode().contentEquals(pending.encode())) return
        }
        val fresh = candidate(authority, UUID.randomUUID(), tuple, desired)
        conflictUnlessSafe { proposal.write(fresh) }
    }

    /** A presented confirmation is validated even when the profile already agrees with the registry. */
    private fun consume(
        authority: MigrationAuthority,
        tuple: BindingTuple,
        desired: SettlementPackage,
        changed: Boolean,
    ): RegistryPin {
        requireStore(changed && !accepted.exists(), StoreFailure.CONFLICT)
        val confirmed = conflictUnlessSafe { confirmation.read() }
        val pending = conflictUnlessSafe { proposal.read() }
        val derived = candidate(authority, confirmed.operationId, tuple, desired).encode()
        requireStore(
            confirmed.encode().contentEquals(derived) && pending.encode().contentEquals(derived),
            StoreFailure.CONFLICT,
        )
        confirmation.moveTo(accepted)
        return complete(authority, authority.publish(confirmed.replacement))
    }

    /** The authority alone decides whether an accepted replacement was published before an interruption. */
    private fun recover(
        operation: MigrationProposal,
        authority: MigrationAuthority,
    ): RegistryPin? {
        val generation = authority.pin.generation
        requireStore(generation >= operation.expectedGeneration, StoreFailure.HOLD)
        if (generation == operation.expectedGeneration) {
            val derived = candidate(authority, operation.operationId, operation.tuple, operation.proposed)
            requireStore(derived.encode().contentEquals(operation.encode()), StoreFailure.HOLD)
            return complete(authority, authority.publish(operation.replacement))
        }
        if (published(operation, authority)) {
            val immediate = generation == operation.replacement.generation
            requireStore(!immediate || authority.pin == RegistryReader.pin(operation.replacement), StoreFailure.HOLD)
            return complete(authority, authority.pin)
        }
        if (proposal.readOrNull()?.operationId == operation.operationId) proposal.remove()
        accepted.moveTo(superseded, replace = true)
        return null
    }

    private fun published(
        operation: MigrationProposal,
        authority: MigrationAuthority,
    ): Boolean {
        if (operation.conversion) {
            val identities = operation.replacement.bindings
            requireStore(authority.selections.keys.containsAll(identities.keys), StoreFailure.HOLD)
            if (authority.legacy) return false
            requireStore(identities.all { (tuple, selected) -> authority.selections[tuple] == selected }, StoreFailure.HOLD)
            return true
        }
        val selected = authority.selections[operation.tuple]
        requireStore(!authority.legacy && (selected == operation.proposed || selected == operation.prior), StoreFailure.HOLD)
        return selected == operation.proposed
    }

    /** Accepted progress is removed last: alone it is enough to verify the result after an interruption. */
    private fun complete(
        authority: MigrationAuthority,
        pin: RegistryPin,
    ): RegistryPin {
        authority.distribute(pin)
        proposal.remove()
        accepted.remove()
        return pin
    }

    private fun <T> conflictUnlessSafe(operation: () -> T): T =
        try {
            operation()
        } catch (_: Exception) {
            throw StoreRefusal(StoreFailure.CONFLICT)
        }

    private fun requireStore(
        condition: Boolean,
        failure: StoreFailure,
    ) {
        if (!condition) throw StoreRefusal(failure)
    }

    companion object {
        fun addReservation(
            current: EnrollmentRecord,
            tuple: BindingTuple,
            selection: SettlementPackage,
        ): EnrollmentRecord = withSelection(current, tuple, selection)

        fun updateSelection(
            current: EnrollmentRecord,
            tuple: BindingTuple,
            selection: SettlementPackage,
        ): EnrollmentRecord = withSelection(current, tuple, selection)

        private fun withSelection(
            current: EnrollmentRecord,
            tuple: BindingTuple,
            selection: SettlementPackage,
        ) = EnrollmentRecord(
            Math.incrementExact(current.generation),
            current.installation,
            current.phase,
            current.mixedRouting,
            current.witness,
            current.bindings + (tuple to selection),
            current.history,
        )

        fun publishDirect(
            registry: Path,
            expected: RegistryPin,
            replacement: EnrollmentRecord,
        ): RegistryPin = RegistryCustodian(registry).update(expected) { replacement }

        /** Publishes a custodian-confirmed selection change on an existing active binding without bypassing phase/identity checks. */
        fun publishConfirmedSelection(
            registry: Path,
            expected: RegistryPin,
            replacement: EnrollmentRecord,
        ): RegistryPin {
            val before = RegistryReader.verified(registry, expected)
            check(replacement.generation == Math.incrementExact(before.generation))
            check(before.phase == EnrollmentPhase.ACTIVE && replacement.phase == before.phase)
            check(replacement.installation == before.installation && replacement.witness == before.witness)
            check(replacement.mixedRouting == before.mixedRouting)
            check(replacement.history == before.history && replacement.bindings.keys == before.bindings.keys)
            val bytes = RegistryCodec.encode(replacement)
            check(RegistryCodec.encode(RegistryCodec.decode(bytes)).contentEquals(bytes))
            val next = RegistryReader.pin(replacement)
            CustodyFile.publish(registry, bytes) { RegistryReader.verified(registry, expected) }
            RegistryReader.verified(registry, next)
            return next
        }
    }
}
