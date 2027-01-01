package co.datapipelines.pages

import co.datapipelines.pages.witness.EnrollmentPhase
import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.RegistryCodec
import co.datapipelines.pages.witness.WitnessLocation
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/** The offline probe a proposed serving image runs (#1349 A1): only a registry its own decoder reads whole succeeds. */
class RegistryAdmissionMainTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `only a whole registry of the reader's own format is admitted`() {
        val location = WitnessLocation.Directory(Path.of("/operator/mount/witness"))
        val record = EnrollmentRecord(2, UUID.randomUUID(), EnrollmentPhase.ACTIVE, false, location, emptyMap(), emptyList())
        val current = RegistryCodec.encode(record)
        val text = current.decodeToString()
        text.contains("\"format\":2") shouldBe true
        inspect(current) shouldBe 0
        inspect(text.replace("\"format\":2", "\"format\":1").toByteArray()) shouldBe 1
        inspect(current.copyOf(current.size / 2)) shouldBe 1
        inspect(ByteArray(0)) shouldBe 1
    }

    @Test
    fun `a missing file, a link and any other argument count are refused`() {
        val file = Files.write(directory.toRealPath().resolve("registry.json"), "{}".toByteArray())
        val link = Files.createSymbolicLink(file.resolveSibling("link.json"), file)
        listOf(emptyArray(), arrayOf("$file", "$file"), arrayOf("$directory/absent.json"), arrayOf("$link"), arrayOf("relative.json"))
            .forEach { RegistryAdmissionMain.inspect(it) shouldBe 1 }
    }

    private fun inspect(bytes: ByteArray): Int {
        val file = Files.write(directory.toRealPath().resolve("${UUID.randomUUID()}.json"), bytes)
        return RegistryAdmissionMain.inspect(arrayOf("$file"))
    }
}
