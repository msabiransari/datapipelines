package co.datapipelines.pages.store

import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.RegistryPin
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessIdentity
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

class EnrollmentSeedTest {
    @TempDir
    lateinit var directory: Path
    private val identity = WitnessIdentity(UUID.randomUUID(), UUID.randomUUID())
    private val fleet = PagesCapabilities.decode("""{"catalogIds":[],"schemas":{},"writers":{}}""".toByteArray())
    private val record get() = directory.resolve("registry")
    private val target get() = directory.resolve("witness")
    private val backend get() = DirectoryWitness(target, identity)
    private val operator get() = EnrollmentSeed(backend)
    private val attempt get() = EnrollmentAttempt(record, identity, null, 1L, 1L, null, RegistryPin(1L, "a".repeat(64)))

    @Test
    fun `a failed scan leaves no head and a lost append acknowledgment needs neither scan nor second append`() {
        Files.createFile(Files.createDirectory(target).resolve("writer.lock"))
        shouldThrow<IllegalArgumentException> { operator.commit(identity, 1L, attempt, fleet) { "bad frame".byteInputStream() } }
        backend.enrollmentHead() shouldBe null
        val id = attempt.resume()
        attempt.intent(id) shouldBe null
        val first = operator.commit(identity, 1L, attempt, fleet) { answer(it).inputStream() }
        first.head.sequence shouldBe 0L
        first.payload.contentEquals(attempt.intent(id)) shouldBe true
        val retry = operator.commit(identity, 1L, attempt, fleet) { error("repeat derivation") }
        retry.head shouldBe first.head
        backend.verifyPrefix() shouldBe first.head
        shouldThrow<IllegalStateException> { operator.commit(identity, 2L, attempt, fleet) { error("stale fence") } }
        attempt.complete(id, first.payload)
        shouldThrow<IllegalArgumentException> { operator.commit(identity, 1L, attempt, fleet) { error("lost sidecar") } }
        backend.read().head shouldBe first.head
        Files.notExists(record.resolveSibling("registry.attempt.json")) shouldBe true
    }

    private fun answer(request: ByteArray): ByteArray {
        val fields =
            WitnessCoordinates.document(request) +
                mapOf(
                    "required_ids" to emptyList<String>(),
                    "schema_floors" to emptyMap<String, Long>(),
                    "writer_floors" to emptyMap<String, Long>(),
                    "active_pins" to emptyList<String>(),
                    "rollback_pins" to emptyList<String>(),
                )
        val payload = WitnessCoordinates.encode(fields)
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload))
        return payload + "\n$digest\n".toByteArray()
    }
}
