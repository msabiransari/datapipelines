package co.datapipelines.pages.store

import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.FirstUseIntent
import co.datapipelines.pages.MetadataMarker
import co.datapipelines.pages.ParticipantMarkers
import co.datapipelines.pages.StoreParticipant
import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.pages.witness.WorkspacePrefix
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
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

    /** #1431: a recorded first use is held as it stands, before and after the witness learned of its membership. */
    @Test
    fun `a clean recorded first use is acknowledged under its hold before and after its membership is witnessed`() {
        val current = WorkspaceObservation(true, true, record())
        val intended = authority.observe(workspace)
        val first = WorkspaceHold(authority) { current }.apply(workspace)
        val held = authority.observe(workspace)
        held.state shouldBe WorkspacePrefix.State.HELD
        held.joined shouldBe false
        held.deployment.sequence shouldBe intended.deployment.sequence + 1
        WorkspaceHold(authority) { current }.apply(workspace) shouldBe first

        val sibling = ContinuityScope(identity.installation, UUID.randomUUID())
        authority.join(authority.observe(sibling))
        val joined = WorkspaceObservation(true, true, record(sibling))
        val second = WorkspaceHold(authority) { joined }.apply(sibling)
        val member = authority.observe(sibling)
        WitnessCoordinates.document(second.toByteArray())["hold_generation"] shouldBe member.holdGeneration.toString()
        member.joined shouldBe true
        WorkspaceHold(authority) { joined }.apply(sibling) shouldBe second
    }

    @Test
    fun `a hold over anything but that record keeps its closure and is not acknowledged`() {
        val store = StoreParticipant(UUID.randomUUID(), 1)
        val cases: Map<String, (ContinuityScope) -> MetadataMarker?> =
            mapOf(
                "dirty" to { id -> record(id, clean = false) },
                "another fence" to { id -> record(id, fence = 2L) },
                "a sequence" to { id -> record(id).copy(committedSequence = 1L) },
                "an epoch" to { id -> record(id).copy(epoch = 1L) },
                "a store" to { id -> record(id).copy(store = store) },
                "no row at all" to { null },
            )
        for (joined in listOf(false, true)) {
            for ((clue, marker) in cases) {
                val id = ContinuityScope(identity.installation, UUID.randomUUID())
                if (joined) authority.join(authority.observe(id))
                withClue("$clue, joined=$joined") {
                    refused { WorkspaceHold(authority) { WorkspaceObservation(true, true, marker(id)) }.apply(id) }
                    authority.observe(id).state shouldBe WorkspacePrefix.State.HELD
                }
            }
        }
    }

    /**
     * B 400: the metadata was restored to an earlier copy, the record of the first use or its confirmed marker, while the
     * witness holds a reservation. The closure is durable and keeps the reservation; no operator run acknowledges it.
     */
    @Test
    fun `a pending first use stays held and unacknowledged over its record and over its committed marker`() {
        for (restored in listOf(true, false)) {
            val id = ContinuityScope(identity.installation, UUID.randomUUID())
            val operation = UUID.randomUUID()
            val planned = ParticipantMarkers(MetadataMarker(id, 1L, 1L, null), null)
            val reservation = authority.reserve(authority.join(authority.observe(id)), operation, planned)
            val marker = if (restored) record(id, operation = operation) else planned.metadata
            withClue("record=$restored") {
                refused { WorkspaceHold(authority) { WorkspaceObservation(true, true, marker) }.apply(id) }
                val held = authority.observe(id)
                held.state shouldBe WorkspacePrefix.State.HELD
                (held.holdGeneration != null) shouldBe true
                held.pending shouldBe reservation
                refused { WorkspaceHold(authority) { WorkspaceObservation(true, true, marker) }.apply(id) }
                authority.observe(id).stamp() shouldBe held.stamp()
            }
        }
    }

    private fun refused(apply: () -> String) {
        shouldThrow<StoreRefusal> { apply() }.envelope() shouldBe """{"code":"page.recovery_hold"}"""
    }

    private fun record(
        scope: ContinuityScope = workspace,
        fence: Long = 1L,
        clean: Boolean = true,
        operation: UUID = UUID.randomUUID(),
    ) = MetadataMarker(scope, 0L, 0L, null, FirstUseIntent(fence, operation, clean))
}
