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
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

class BindingCustodyTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `target identity and package are durable before registration and mixed routing is idempotent`() {
        val file = directory.resolve("authority")
        val sample = requireNotNull(javaClass.getResourceAsStream("/profiles/reservations.json")).bufferedReader().use { it.readText() }
        val profile = StoreProfile.decode(sample.replace("/srv/fixture/enrollment.json", file.toString()).toByteArray())
        val registry = RegistryCustodian(file)

        fun initial(phase: EnrollmentPhase) =
            EnrollmentRecord(1L, profile.installation, phase, false, profile.witness.location, emptyMap(), emptyList())
        val virgin = registry.first(initial(EnrollmentPhase.ENROLLING))
        val active =
            registry.update(virgin) {
                EnrollmentRecord(2L, profile.installation, EnrollmentPhase.ACTIVE, false, profile.witness.location, emptyMap(), emptyList())
            }
        val custody = BindingCustody(profile)
        val expected = RegistryCodec.decode(golden())
        val ordinary = expected.bindings.keys.single { expected.selection(it) == SettlementPackage.ORDINARY }
        val designated = expected.bindings.keys.single { expected.selection(it) == SettlementPackage.V1 }
        shouldThrow<IllegalArgumentException> { custody.reserve(active, ordinary, "store_1") }
        val reserved = custody.reserve(active, ordinary, "store_0")
        val winner = Files.readAllBytes(file)
        shouldThrow<IllegalStateException> { custody.reserve(active, designated, "store_1") }
        Files.readAllBytes(file).contentEquals(winner) shouldBe true
        val published = custody.reserve(reserved, designated, "store_1")
        val peer = Files.copy(file, directory.resolve("reader"))
        val verified = RegistryReader.verified(peer, published)
        verified.bindings shouldBe expected.bindings
        custody.reserve(published, ordinary, "store_0") shouldBe published
        shouldThrow<IllegalArgumentException> { custody.reserve(published, ordinary.copy(bindingId = UUID.randomUUID()), "store_0") }
        val mixed = custody.enableMixedRouting(published)
        RegistryReader.verified(file, mixed).mixedRouting shouldBe true
        RegistryReader.verified(file, mixed).bindings shouldBe verified.bindings
        custody.enableMixedRouting(mixed) shouldBe mixed
        shouldThrow<IllegalStateException> { RegistryReader.verified(peer, mixed) }
    }

    @Test
    fun `missing evidence preserves legacy bytes and a proved successor keeps the retirement receipt`() {
        val installation = UUID.fromString("da88edb0-0dd2-412c-b574-0460f1381b78")
        val address = WitnessLocation.Postgres("db1.invalid", 5432, "content", "protected")
        val tuple =
            BindingTuple(
                installation,
                UUID.fromString("259da974-b524-41a1-9202-65903d42edec"),
                UUID.fromString("8a207267-bf88-4c87-8912-256a65d3dcc1"),
                PhysicalTarget(address, "5011"),
            )
        mapOf("current" to 12L, "detached" to 13L, "successor" to 17L).forEach { (name, number) ->
            val input = golden("registry-v1/$name.json")
            val file = Files.write(directory.resolve(name), input)
            val custodian = RegistryCustodian(file)
            val old = RegistryPin(number, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input)))
            shouldThrow<IllegalArgumentException> { RegistryCodec.decode(input) }
            shouldThrow<IllegalStateException> { custodian.upgrade(old, emptyMap()) }
            Files.readAllBytes(file).contentEquals(input) shouldBe true
            val pin = custodian.upgrade(old, mapOf(tuple to SettlementPackage.ORDINARY))
            val upgraded = RegistryReader.verified(file, pin)
            upgraded.generation shouldBe number + 1
            upgraded.mixedRouting shouldBe true
            upgraded.selection(tuple) shouldBe SettlementPackage.ORDINARY
            if (name == "successor") {
                val historical = upgraded.bindings.keys.single { it.installationId != installation }
                upgraded.history
                    .single()
                    .receipt
                    .toString() shouldBe "1607df47-21e4-45a1-86ca-f3cf9d4032f0"
                upgraded.bindings[historical] shouldBe SettlementPackage.HISTORICAL_UNKNOWN
                shouldThrow<IllegalStateException> { upgraded.selection(historical) }
            }
        }
    }

    @Test
    fun `legacy enrollment and retired installations stay fenced through conversion`() {
        listOf("interrupted" to 1L, "retired" to 12L).forEach { (name, generation) ->
            val bytes = golden("registry-v1/$name.json")
            val file = Files.write(directory.resolve(name), bytes)
            val old = RegistryPin(generation, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)))
            shouldThrow<IllegalArgumentException> { RegistryCodec.decode(bytes) }
            val updated = RegistryCustodian(file).upgrade(old, emptyMap())
            val record = RegistryReader.verified(file, updated)
            record.generation shouldBe generation + 1
            if (name == "retired") {
                record.phase shouldBe EnrollmentPhase.RETIRED
                shouldThrow<IllegalStateException> { record.selection(record.bindings.keys.single()) }
                record.history.single().installation shouldBe record.installation
            } else {
                record.phase shouldBe EnrollmentPhase.ENROLLING
                record.bindings.isEmpty() shouldBe true
            }
        }
    }

    private fun golden(name: String = "registry-v2/both.json"): ByteArray {
        val root =
            generateSequence(Path.of("").toAbsolutePath()) { it.parent }
                .first { Files.exists(it.resolve("settings.gradle.kts")) }
        return Files.readAllBytes(root.resolve("tests/integration-tests/src/test/resources/pages/$name"))
    }
}
