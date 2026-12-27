package co.datapipelines.pages.store

import co.datapipelines.pages.witness.BindingTuple
import co.datapipelines.pages.witness.EnrollmentPhase
import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.PhysicalTarget
import co.datapipelines.pages.witness.RegistryCodec
import co.datapipelines.pages.witness.RegistryCustodian
import co.datapipelines.pages.witness.RegistryPin
import co.datapipelines.pages.witness.RegistryReader
import co.datapipelines.pages.witness.SettlementPackage
import co.datapipelines.pages.witness.WitnessLocation
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.time.Instant
import java.util.UUID

class RetirementCustodyTest {
    @TempDir
    lateinit var directory: Path

    private val installation = UUID.randomUUID()
    private val witness = WitnessLocation.Directory(Path.of("/protected/history"))
    private val database = WitnessLocation.Postgres("isolated.invalid", 5432, "content", "isolated")
    private val tuple = BindingTuple(installation, UUID.randomUUID(), UUID.randomUUID(), PhysicalTarget(database, "178"))
    private val assignment = mapOf(tuple to SettlementPackage.V1)
    private val receipt = UUID.randomUUID()
    private val registry get() = directory.resolve("registry")
    private val peer get() = directory.resolve("peer")

    @Test
    fun `interruption incomplete isolation and lost acknowledgement preserve one permanent receipt`() {
        val before = operational()
        val custody = RetirementCustody(registry, { evidence(it, emptySet()) }, ::publish)
        shouldThrow<IllegalStateException> { custody.retire(before, installation) { error("interruption after closing admission") } }
        val closing = RegistryReader.verified(peer, RegistryReader.pin(image(4L, EnrollmentPhase.RETIRING)))
        closing.phase shouldBe EnrollmentPhase.RETIRING
        val original = Files.readAllBytes(registry)
        shouldThrow<IllegalStateException> { custody.retire(before, installation) }
        Files.readAllBytes(registry).contentEquals(original) shouldBe true
        Files.readAllBytes(peer).contentEquals(original) shouldBe true
        val resumed = RetirementCustody(registry, { evidence(it, setOf(tuple.bindingId)) }, ::publish)
        val result = resumed.retire(before, installation)
        val final = Files.readAllBytes(registry)
        val retry = RetirementCustody(registry, { error("repeat audit") }, ::publish)
        retry.retire(before, installation).envelope() shouldBe result.envelope()
        result.receipt shouldBe receipt
        val record = RegistryReader.verified(peer, RegistryReader.pin(RegistryCodec.decode(final)))
        record.history.single() shouldBe result
        record.generation shouldBe 5L
        record.mixedRouting shouldBe true
        record.bindings shouldBe assignment
        Files.readAllBytes(registry).contentEquals(final) shouldBe true
        shouldThrow<IllegalStateException> { record.selection(tuple) }
        shouldThrow<IllegalStateException> { retry.retire(before, UUID.randomUUID()) }
        Files.readAllBytes(registry).contentEquals(final) shouldBe true
    }

    private fun operational(): RegistryPin {
        val owner = RegistryCustodian(registry)
        val initial = EnrollmentRecord(1L, installation, EnrollmentPhase.ENROLLING, false, witness, emptyMap(), emptyList())
        val virgin = owner.first(initial)
        val active =
            owner.update(virgin) {
                EnrollmentRecord(2L, installation, EnrollmentPhase.ACTIVE, false, witness, emptyMap(), emptyList())
            }
        return owner.update(active) { image(3L, EnrollmentPhase.ACTIVE) }
    }

    private fun image(
        generation: Long,
        phase: EnrollmentPhase,
    ) = EnrollmentRecord(generation, installation, phase, true, witness, assignment, emptyList())

    private fun publish(pin: RegistryPin): List<Path> {
        RegistryReader.verified(registry, pin)
        return listOf(Files.copy(registry, peer, REPLACE_EXISTING))
    }

    private fun evidence(
        record: EnrollmentRecord,
        isolated: Set<UUID>,
    ) = IsolationVerification(
        installation,
        "deployment_owner",
        "participant history cannot be proved",
        "immutable-check-001",
        Instant.parse("2026-10-23T10:10:00Z"),
        receipt,
        RegistryReader.pin(record),
        isolated,
    )
}
