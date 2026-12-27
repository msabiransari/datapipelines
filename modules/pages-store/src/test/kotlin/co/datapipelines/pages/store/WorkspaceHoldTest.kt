package co.datapipelines.pages.store

import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.MetadataMarker
import co.datapipelines.pages.ParticipantMarkers
import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.pages.witness.WorkspacePrefix
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

class WorkspaceHoldTest {
    @TempDir
    lateinit var root: Path
    private val identity = WitnessIdentity(UUID.randomUUID(), UUID.randomUUID())
    private val workspace = ContinuityScope(identity.installation, UUID.randomUUID())
    private val authority get() = WorkspaceAuthority(DirectoryWitness(root, identity))

    @BeforeEach
    fun provision() {
        Files.createFile(root.resolve("writer.lock"))
        DirectoryWitness(root, identity).provision(1L, "metadata".toByteArray())
    }

    @Test
    fun `a scope that has never joined stays outside metadata and repeated closure returns its original generation`() {
        val unused = authority.observe(workspace)
        val proof = WorkspaceObservation(true, false, null)
        val first = WorkspaceHold(authority) { proof }.apply(workspace)
        val generation = authority.observe(workspace).holdGeneration
        checkNotNull(generation)
        WitnessCoordinates.document(first.toByteArray())["hold_generation"] shouldBe generation.toString()
        shouldThrow<IllegalStateException> { authority.join(unused) }
        WorkspaceHold(authority) { proof }.apply(workspace) shouldBe first
        val record = authority.observe(workspace)
        record.joined shouldBe false
        record.markers shouldBe null
        record.deployment.sequence shouldBe 1L
    }

    @Test
    fun `loss of previously committed metadata holds the reader while a different workspace stays ready`() {
        val member = authority.join(authority.observe(workspace))
        val sibling = ContinuityScope(identity.installation, UUID.randomUUID())
        authority.join(authority.observe(sibling))
        val other = authority.ready(sibling)
        val hold = WorkspaceHold(authority) { WorkspaceObservation(true, false, null) }
        shouldThrow<StoreRefusal> { hold.apply(workspace) }.envelope() shouldBe """{"code":"page.recovery_hold"}"""
        val closed = authority.observe(workspace)
        closed.state shouldBe WorkspacePrefix.State.HELD
        closed.markers shouldBe member.markers
        authority.ready(sibling) shouldBe other
    }

    @Test
    fun `an unresolved reservation remains visible to recovery after operator restart`() {
        val member = authority.join(authority.observe(workspace))
        val planned = ParticipantMarkers(MetadataMarker(workspace, 1L, 1L, null), null)
        val reservation = authority.reserve(member, UUID.randomUUID(), planned)
        val current = WorkspaceObservation(true, true, planned.metadata)
        shouldThrow<StoreRefusal> { WorkspaceHold(authority) { current }.apply(workspace) }
        val first = authority.observe(workspace)
        first.pending shouldBe reservation
        first.state shouldBe WorkspacePrefix.State.HELD
        shouldThrow<StoreRefusal> { WorkspaceHold(authority) { current }.apply(workspace) }
        authority.observe(workspace).deployment shouldBe first.deployment
    }
}
