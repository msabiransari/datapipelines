package co.datapipelines.pages.store

import co.datapipelines.pages.witness.RegistryPin
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessHead
import co.datapipelines.pages.witness.WitnessIdentity
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

class EnrollmentAttemptTest {
    @TempDir
    lateinit var directory: Path
    private val identity = WitnessIdentity(UUID.randomUUID(), UUID.randomUUID())
    private val registry get() = directory.resolve("authoritative")
    private val sidecar get() = directory.resolve("authoritative.attempt.json")
    private val predecessor = WitnessHead(identity, 3L, 9L, "b".repeat(64))
    private val next = RegistryPin(7L, "c".repeat(64))

    private fun reopen(
        epoch: Long = 2L,
        head: WitnessHead? = predecessor,
        replacement: RegistryPin = next,
    ) = EnrollmentAttempt(registry, identity, head, epoch, 10L, RegistryPin(6L, "a".repeat(64)), replacement)

    @Test
    fun `a restart before and after intent publication stays pinned to the original attempt`() {
        val id = reopen().begin()
        reopen().begin() shouldBe id
        reopen().intent(id) shouldBe null
        val request = EnrollmentExchange(identity.installation, id, predecessor.digest).request()
        val fields = WitnessCoordinates.document(request) + ("required_ids" to listOf("text@1"))
        val body = WitnessCoordinates.encode(fields)
        val entry = reopen().prepare(id, body)
        val persisted = Files.readAllBytes(sidecar)
        reopen().intent(id)?.contentEquals(entry) shouldBe true
        reopen().prepare(id, body).contentEquals(entry) shouldBe true
        val incompatible = WitnessCoordinates.encode(fields + ("required_ids" to listOf("text@2")))
        shouldThrow<StoreRefusal> { reopen().prepare(id, incompatible) }
        shouldThrow<IllegalStateException> { reopen().complete(id, incompatible) }
        shouldThrow<IllegalStateException> { reopen(epoch = 3L).begin() }
        val refusal = shouldThrow<StoreRefusal> { reopen(head = null).begin() }
        refusal.envelope() shouldBe """{"code":"page.recovery_hold"}"""
        shouldThrow<IllegalStateException> { reopen(replacement = RegistryPin(7L, "d".repeat(64))).begin() }
        Files.readAllBytes(sidecar).contentEquals(persisted) shouldBe true
        Files.notExists(registry) shouldBe true
        reopen().complete(id, entry)
        Files.notExists(sidecar) shouldBe true
    }

    @Test
    fun `an unreadable attempt never starts a fresh derivation`() {
        Files.writeString(sidecar, "{}")
        shouldThrow<IllegalStateException> { reopen().begin() }
        Files.readString(sidecar) shouldBe "{}"
    }
}
