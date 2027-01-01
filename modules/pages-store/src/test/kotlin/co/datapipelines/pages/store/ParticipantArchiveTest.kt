package co.datapipelines.pages.store

import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.witness.BindingTuple
import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.EnrollmentPhase
import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.RegistryReader
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WitnessLocation
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.pages.witness.WorkspacePrefix
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

class ParticipantArchiveTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `a verifier sees only the exact held metadata inventory and cannot reopen it`() {
        val installation = UUID.randomUUID()
        val scope = ContinuityScope(installation, UUID.randomUUID())
        val witness = WitnessIdentity(installation, UUID.randomUUID())
        val folder = Files.createDirectory(root.resolve("history"))
        Files.createFile(folder.resolve("writer.lock"))
        val journal = DirectoryWitness(folder, witness)
        journal.provision(1L, byteArrayOf(1))
        val service = WorkspaceAuthority(journal)
        val initial = service.join(service.observe(scope))
        val held = service.close(initial)
        val view =
            EnrollmentRecord(2L, installation, EnrollmentPhase.ACTIVE, false, WitnessLocation.Directory(folder), emptyMap(), emptyList())
        val pin = RegistryReader.pin(view)
        val onHold = ArchiveMembership(scope, held.deployment, pin, emptyMap())
        val manifest = root.resolve("base")
        val verifier = ReceiptVerifier()
        val port = HeldArchive(verifier)
        val unknown = UUID.randomUUID()
        val stale = ArchiveMembership(scope, initial.deployment, pin, emptyMap())
        shouldThrow<IllegalStateException> { port.inspect(emptyList(), stale, view, held, manifest) }
        shouldThrow<IllegalStateException> { port.inspect(listOf(unknown), onHold, view, held, manifest) }
        shouldThrow<IllegalStateException> { port.inspect(listOf(unknown, unknown), onHold, view, held, manifest) }
        verifier.calls shouldBe 0
        port.inspect(emptyList(), onHold, view, held, manifest) shouldBe verifier.evidence
        verifier.calls shouldBe 1
        verifier.generation shouldBe held.holdGeneration
        service.observe(scope).state shouldBe WorkspacePrefix.State.HELD
        journal.read().head shouldBe held.deployment
        Files.notExists(manifest) shouldBe true
    }

    private class ReceiptVerifier : ParticipantArchive {
        var calls = 0
        val evidence: UUID = UUID.randomUUID()
        var generation: UUID? = null

        override fun capture(
            membership: ArchiveMembership,
            manifest: Path,
        ): Unit = error("no capture during verification")

        override fun extend(
            previous: Path,
            manifest: Path,
            membership: ArchiveMembership,
        ): Unit = error("no extension during verification")

        override fun verifyHeld(
            membership: ArchiveMembership,
            generation: UUID,
            manifest: Path,
        ): UUID {
            calls++
            this.generation = generation
            membership.members.isEmpty() shouldBe true
            return evidence
        }
    }
}
