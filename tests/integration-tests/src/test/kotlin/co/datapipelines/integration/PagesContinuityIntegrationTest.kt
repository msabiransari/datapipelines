package co.datapipelines.integration

import co.datapipelines.pages.witness.EnrollmentPhase
import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.RegistryCodec
import co.datapipelines.pages.witness.RegistryCustodian
import co.datapipelines.pages.witness.RegistryPin
import co.datapipelines.pages.witness.RegistryReader
import co.datapipelines.pages.witness.SettlementPackage
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

/**
 * #1349 A1: the format-2 custody registry through the production codec, the custodian (the operator updater beneath the
 * P4 binding writer) and the read-only registry reader that admission uses, on two peers: a running peer that holds the
 * earlier verified pin and a newly started peer that reads its own copy of the mount. The golden v2 file and the fixed
 * registry-v1 bytes are the committed fixtures under `pages/registry-v2` and `pages/registry-v1`.
 */
class PagesContinuityIntegrationTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun custodyRegistryFormat2() {
        val golden = fixture("registry-v2/both.json")
        val expected = RegistryCodec.decode(golden)
        RegistryCodec.encode(expected).contentEquals(golden) shouldBe true
        val choices = expected.bindings.values.toSet()
        choices shouldBe setOf(SettlementPackage.ORDINARY, SettlementPackage.V1)

        val mount = Files.createDirectory(directory.resolve("custody")).toRealPath()
        val file = mount.resolve("registry.json")
        val custodian = RegistryCustodian(file)
        val virgin =
            custodian.first(
                EnrollmentRecord(1L, expected.installation, EnrollmentPhase.ENROLLING, false, expected.witness, emptyMap(), emptyList()),
            )
        var pin = custodian.update(virgin) { next(it, EnrollmentPhase.ACTIVE, emptyMap()) }
        val running = pin
        for ((tuple, choice) in expected.bindings.entries.sortedBy { it.key.bindingId }) {
            pin = custodian.update(pin) { next(it, it.phase, it.bindings + (tuple to choice)) }
        }
        val published = Files.readAllBytes(file)
        reservations(published) shouldBe reservations(golden)

        shouldThrow<IllegalStateException> { RegistryReader.verified(file, running) }
        RegistryReader.verified(file, pin).bindings shouldBe expected.bindings
        val fresh = Files.createDirectory(directory.resolve("peer")).toRealPath()
        val started = Files.copy(file, fresh.resolve("registry.json"))
        val read = RegistryReader.verified(started, pin)
        read.bindings shouldBe expected.bindings
        read.bindings.keys.associateWith(read::selection) shouldBe expected.bindings
        val partial = Files.write(fresh.resolve("partial.json"), published.copyOf(published.size / 2))
        shouldThrow<IllegalArgumentException> { RegistryReader.verified(partial, pin) }

        val winner = custodian.update(pin) { next(it, it.phase, it.bindings, mixed = true) }
        val bytes = Files.readAllBytes(file)
        shouldThrow<IllegalStateException> { custodian.update(pin) { next(it, it.phase, it.bindings) } }
        Files.readAllBytes(file).contentEquals(bytes) shouldBe true
        RegistryReader.verified(file, winner).mixedRouting shouldBe true
        Files.list(mount).use { it.count() } shouldBe 1L

        val raw = golden.decodeToString()
        val member = "\"settlement_version\":1"
        raw.contains(member) shouldBe true
        val refused =
            listOf(
                raw.replace("\"format\":2", "\"format\":3"),
                raw.replace("\"format\":2", "\"format\":\"2\""),
                raw.replace("$member,", ""),
                raw.replace(member, "$member,\"extra\":1"),
                raw.replace(member, "$member,$member"),
            ) + listOf("\"1\"", "false", "1.0", "1e0", "0", "2").map { raw.replace(member, "\"settlement_version\":$it") }
        refused.forEach { body ->
            (body == raw) shouldBe false
            shouldThrow<IllegalArgumentException> { RegistryCodec.decode(body.toByteArray()) }
        }
        listOf("current", "detached", "interrupted", "retired", "successor").forEach { name ->
            shouldThrow<IllegalArgumentException> { RegistryCodec.decode(fixture("registry-v1/$name.json")) }
        }
    }

    @Test
    fun `a v1 registry converts only under custody proof and keeps its receipts and retired history`() {
        val successor = fixture("registry-v1/successor.json")
        val file = Files.write(Files.createDirectory(directory.resolve("legacy")).toRealPath().resolve("registry.json"), successor)
        val custodian = RegistryCustodian(file)
        val legacy = RegistryPin(SUCCESSOR_GENERATION, digest(successor))
        shouldThrow<IllegalStateException> { custodian.upgrade(legacy, emptyMap()) }
        Files.readAllBytes(file).contentEquals(successor) shouldBe true
        val current =
            RegistryCodec
                .decode(fixture("registry-v2/both.json"))
                .bindings.keys
                .minBy { it.bindingId }
        val converted = RegistryReader.verified(file, custodian.upgrade(legacy, mapOf(current to SettlementPackage.ORDINARY)))
        converted.generation shouldBe SUCCESSOR_GENERATION + 1
        converted.mixedRouting shouldBe true
        converted.selection(current) shouldBe SettlementPackage.ORDINARY
        converted.history
            .single()
            .receipt
            .toString() shouldBe SUCCESSOR_RECEIPT
        val retired = converted.bindings.keys.single { it.installationId != converted.installation }
        converted.bindings[retired] shouldBe SettlementPackage.HISTORICAL_UNKNOWN
        shouldThrow<IllegalStateException> { converted.selection(retired) }
        shouldThrow<IllegalArgumentException> {
            next(converted, converted.phase, converted.bindings + (retired.copy(bindingId = current.bindingId) to SettlementPackage.V1))
        }
    }

    private fun next(
        record: EnrollmentRecord,
        phase: EnrollmentPhase,
        bindings: Map<co.datapipelines.pages.witness.BindingTuple, SettlementPackage>,
        mixed: Boolean = record.mixedRouting,
    ) = EnrollmentRecord(
        Math.incrementExact(record.generation),
        record.installation,
        phase,
        mixed,
        record.witness,
        bindings,
        record.history,
    )

    /** The serialized reservation members exactly, independent of generation and state. */
    private fun reservations(bytes: ByteArray): String {
        val text = bytes.decodeToString()
        return text.substring(text.indexOf("\"reservations\":"), text.indexOf(",\"retirements\":"))
    }

    private fun digest(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun fixture(name: String): ByteArray =
        requireNotNull(javaClass.getResourceAsStream("/pages/$name")) { "missing fixture $name" }.use { it.readBytes() }

    private companion object {
        const val SUCCESSOR_GENERATION = 17L
        const val SUCCESSOR_RECEIPT = "1607df47-21e4-45a1-86ca-f3cf9d4032f0"
    }
}
