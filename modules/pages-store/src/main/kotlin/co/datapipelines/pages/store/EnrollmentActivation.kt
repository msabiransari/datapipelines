package co.datapipelines.pages.store

import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.witness.EnrollmentPhase
import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.RegistryCustodian
import co.datapipelines.pages.witness.RegistryPin
import co.datapipelines.pages.witness.RegistryReader
import co.datapipelines.pages.witness.WitnessHead
import co.datapipelines.pages.witness.WitnessIdentity
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path

/** The fenced operator persists both expected images of the registry before changing the witness. */
internal class EnrollmentActivation(
    private val registry: Path,
    private val enrolling: EnrollmentRecord,
    private val identity: WitnessIdentity,
    private val epoch: Long,
    private val admission: Long,
) {
    private val before = RegistryReader.pin(enrolling)
    private val active =
        EnrollmentRecord(
            Math.incrementExact(enrolling.generation),
            enrolling.installation,
            EnrollmentPhase.ACTIVE,
            enrolling.mixedRouting,
            enrolling.witness,
            enrolling.bindings,
            enrolling.history,
        )
    private val after = RegistryReader.pin(active)
    private val attempt = EnrollmentAttempt(registry, identity, null, epoch, admission, before, after)

    init {
        require(enrolling.phase == EnrollmentPhase.ENROLLING && identity.installation == enrolling.installation)
    }

    /** The independent proof of first use, host lock and writer fence remain the caller's responsibility. */
    fun activate(
        current: RegistryPin,
        seed: EnrollmentSeed,
        fleet: () -> PagesCapabilities,
        derive: (ByteArray) -> InputStream,
        distribute: (RegistryPin) -> List<Path>,
    ): WitnessHead {
        requireHistory(current == before || current == after)
        RegistryReader.verified(registry, current)
        if (current == after) requireHistory(attempt.intent(attempt.resume()) != null)
        val receipt = seed.commit(identity, epoch, attempt, fleet, derive)
        if (current == before) {
            check(RegistryCustodian(registry).update(before) { active } == after)
        }
        RegistryReader.verified(registry, after)
        verifyPeers(distribute(after))
        RegistryReader.verified(registry, after)
        attempt.complete(attempt.resume(), receipt.payload)
        return receipt.head
    }

    private fun verifyPeers(peers: List<Path>) {
        check(peers.isNotEmpty() && peers.distinct().size == peers.size)
        peers.forEach { copy ->
            check(!Files.isSameFile(copy, registry))
            RegistryReader.verified(copy, after)
        }
    }
}
