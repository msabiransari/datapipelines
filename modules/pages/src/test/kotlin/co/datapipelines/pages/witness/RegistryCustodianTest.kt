package co.datapipelines.pages.witness

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.UUID

class RegistryCustodianTest {
    @TempDir
    lateinit var directory: Path
    private val installation = UUID.randomUUID()
    private val location = WitnessLocation.Directory(Path.of("/operator/mount/witness"))
    private val address = WitnessLocation.Postgres("primary.invalid", 5432, "content", "isolated")
    private val tuple = BindingTuple(installation, UUID.randomUUID(), UUID.randomUUID(), PhysicalTarget(address, "18446744073709551615"))
    private val file get() = directory.resolve("enrollment.json")

    @Test
    fun `the same protected generation and byte pin are required on every replica`() {
        val registry = RegistryCustodian(file)
        val pending = registry.first(record(1, EnrollmentPhase.ENROLLING))
        val replica = Files.copy(file, directory.resolve("peer.json"))
        val active = registry.update(pending) { record(2) }
        shouldThrow<IllegalStateException> { registry.update(pending) { record(2) } }
        shouldThrow<IllegalStateException> { RegistryReader.verified(replica, active) }
        shouldThrow<IllegalStateException> { registry.first(record(1, EnrollmentPhase.ENROLLING)) }
        RegistryReader.verified(file, active).generation shouldBe 2L
        val designation = mapOf(tuple to SettlementPackage.V1)
        val bound = registry.update(active) { record(3, bindings = designation) }
        val live = RegistryReader.verified(file, bound)
        live.selection(tuple) shouldBe SettlementPackage.V1
        shouldThrow<IllegalStateException> { live.selection(tuple.copy(bindingId = UUID.randomUUID())) }
        shouldThrow<IllegalStateException> { registry.update(bound) { record(4) } }
        shouldThrow<IllegalStateException> { registry.update(bound) { record(4, bindings = mapOf(tuple to SettlementPackage.ORDINARY)) } }
        RegistryReader.verified(file, bound).selection(tuple) shouldBe SettlementPackage.V1
        Files.writeString(file, Files.readString(file) + " ")
        shouldThrow<IllegalStateException> { RegistryReader.verified(file, bound) }
    }

    @Test
    fun `a stale outer publisher cannot replace a different predecessor after preparing its intent`() {
        val custody = RegistryCustodian(file)
        val before = custody.first(record(1, EnrollmentPhase.ENROLLING))
        val newer = record(2)
        val changed = RegistryCodec.encode(newer)
        shouldThrow<IllegalStateException> {
            custody.update(before) {
                Files.write(file, changed)
                record(2, EnrollmentPhase.RETIRING)
            }
        }
        Files.readAllBytes(file).contentEquals(changed) shouldBe true
        Files.list(directory).use { it.count() } shouldBe 1L
    }

    /** Original line 337: the operator lost the answer of a publication that happened, and retries it. */
    @Test
    fun `a lost success reply is resolved by the proposal's own pin and a retry publishes nothing`() {
        val custody = RegistryCustodian(file)
        val before = custody.first(record(1, EnrollmentPhase.ENROLLING))
        val proposal = record(2)
        val expected = RegistryReader.pin(proposal)
        shouldThrow<IllegalStateException> { RegistryReader.verified(file, expected) }
        custody.update(before) { proposal } // The reply is dropped here: only [expected] was recorded beforehand.
        val published = Files.readAllBytes(file)

        shouldThrow<IllegalStateException> { custody.update(before) { proposal } }
        Files.readAllBytes(file).contentEquals(published) shouldBe true
        RegistryReader.verified(file, expected).generation shouldBe 2L
        custody.update(expected) { record(3) }.generation shouldBe 3L
        Files.list(directory).use { it.count() } shouldBe 1L
    }

    @Test
    fun `only an explicit null selects ordinary settlement and all identities must match`() {
        val plain = record(2, bindings = mapOf(tuple to SettlementPackage.ORDINARY))
        val raw = RegistryCodec.encode(plain).decodeToString()
        val member = "\"settlement_version\":null"
        raw.contains(member) shouldBe true
        val loaded = RegistryCodec.decode(raw.toByteArray())
        loaded.selection(tuple) shouldBe SettlementPackage.ORDINARY
        shouldThrow<IllegalStateException> { loaded.selection(tuple.copy(target = tuple.target.copy(systemIdentifier = "2"))) }
        val missing = raw.replace("$member,", "").replace(",$member", "")
        shouldThrow<IllegalArgumentException> { RegistryCodec.decode(missing.toByteArray()) }
        listOf("0", "1.0", "true", "\"1\"", "1e0", "2", "1,$member").forEach { value ->
            val bad = raw.replace(member, "\"settlement_version\":$value")
            shouldThrow<IllegalArgumentException> { RegistryCodec.decode(bad.toByteArray()) }
        }
    }

    @Test
    fun `retired identities and mixed use survive successor enrollment`() {
        val pinned = mapOf(tuple to SettlementPackage.V1)
        val original = record(2, bindings = pinned)
        val closing = record(3, EnrollmentPhase.RETIRING, pinned)
        val receipt = Retirement(installation, location, "operator", "loss", Instant.EPOCH, "proof-1", UUID.randomUUID())
        val retired = EnrollmentRecord(4, installation, EnrollmentPhase.RETIRED, true, location, pinned, listOf(receipt))
        original.requireSuccessor(closing)
        closing.requireSuccessor(retired)
        shouldThrow<IllegalStateException> { retired.selection(tuple) }
        val next = UUID.randomUUID()
        val fresh = WitnessLocation.Directory(Path.of("/operator/mount/successor"))
        val successor = EnrollmentRecord(5, next, EnrollmentPhase.ENROLLING, true, fresh, pinned, retired.history)
        retired.requireSuccessor(successor)
        val decoded = RegistryCodec.decode(RegistryCodec.encode(successor))
        decoded.history shouldBe listOf(receipt)
        decoded.bindings shouldBe pinned
        shouldThrow<IllegalStateException> { decoded.selection(tuple) }
        shouldThrow<IllegalStateException> {
            retired.requireSuccessor(EnrollmentRecord(5, next, EnrollmentPhase.ENROLLING, false, fresh, pinned, retired.history))
        }
        shouldThrow<IllegalArgumentException> { EnrollmentRecord(5, next, EnrollmentPhase.ACTIVE, true, location, pinned, retired.history) }
    }

    @Test
    fun `database aliases and recycled host coordinates cannot allocate the same content schema twice`() {
        val alias = tuple.target.copy(server = address.copy(host = "alias.invalid"))
        val recycled = tuple.target.copy(systemIdentifier = "33")
        listOf(alias, recycled).forEach { target ->
            val other = tuple.copy(bindingId = UUID.randomUUID(), target = target)
            val bindings = mapOf(tuple to SettlementPackage.V1, other to SettlementPackage.ORDINARY)
            shouldThrow<IllegalArgumentException> { record(2, bindings = bindings) }
        }
        val newSchema = tuple.target.copy(server = address.copy(schema = "independent"))
        val separate = tuple.copy(bindingId = UUID.randomUUID(), target = newSchema)
        val installed = record(2, bindings = mapOf(tuple to SettlementPackage.V1, separate to SettlementPackage.ORDINARY))
        RegistryCodec.decode(RegistryCodec.encode(installed)).selection(separate) shouldBe SettlementPackage.ORDINARY
    }

    private fun record(
        generation: Long,
        phase: EnrollmentPhase = EnrollmentPhase.ACTIVE,
        bindings: Map<BindingTuple, SettlementPackage> = emptyMap(),
    ) = EnrollmentRecord(generation, installation, phase, generation > 1, location, bindings, emptyList())
}
