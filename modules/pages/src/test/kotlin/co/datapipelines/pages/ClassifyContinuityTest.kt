package co.datapipelines.pages

import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WitnessReconstruction
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.pages.witness.WorkspacePrefix
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/**
 * #1431: every row of the continuity state table over a real journal. Each refused case differs from its admitted twin in
 * exactly one predicate, so removing that predicate turns its own case and no other.
 */
class ClassifyContinuityTest {
    @TempDir
    lateinit var directory: Path
    private val identity = WitnessIdentity(UUID.randomUUID(), UUID.randomUUID())
    private val scope = ContinuityScope(identity.installation, UUID.randomUUID())
    private val operation = UUID.randomUUID()
    private val confirmed = MetadataMarker(scope, 0, 0, null)
    private val record = confirmed.copy(firstUse = FirstUseIntent(FENCE, operation, clean = true))
    private val binding = StoreParticipant(UUID.randomUUID(), 1)
    private val target = ParticipantMarkers(MetadataMarker(scope, 1, 1, null), null)
    private val history get() = DirectoryWitness(directory, identity)
    private val authority get() = WorkspaceAuthority(history)

    @BeforeEach
    fun enroll() {
        Files.createFile(directory.resolve("writer.lock"))
        history.provision(FENCE, "enrolled".toByteArray())
    }

    /** The records that differ from the valid one in one member, by the predicate each of them breaks. */
    private val damaged =
        mapOf(
            "another fence" to record.copy(firstUse = FirstUseIntent(FENCE + 1, operation, clean = true)),
            "a dirty workspace" to record.copy(firstUse = FirstUseIntent(FENCE, operation, clean = false)),
            "a sequence" to record.copy(committedSequence = 1),
            "an epoch" to record.copy(epoch = 1),
            "a store" to record.copy(store = binding),
            "another installation" to record.copy(scope = scope.copy(installationId = UUID.randomUUID())),
        )

    @Test
    fun `an unused workspace is a nonmember, an intended first use or unwitnessed metadata`() {
        val unused = authority.observe(scope)
        classifyContinuity(unused, emptyMap()) shouldBe ContinuityState.NONMEMBER
        // Another workspace's row is no evidence about this one.
        classifyContinuity(unused, mapOf(UUID.randomUUID() to record)) shouldBe ContinuityState.NONMEMBER
        classify(unused, record) shouldBe ContinuityState.INTENDED
        classify(unused, confirmed) shouldBe ContinuityState.UNWITNESSED
        classify(unused, null) shouldBe ContinuityState.UNWITNESSED
        for ((clue, marker) in damaged) withClue(clue) { classify(unused, marker) shouldBe ContinuityState.UNWITNESSED }
    }

    @Test
    fun `a member still at zero is joined over its record, a member over its confirmed marker and diverged otherwise`() {
        val member = authority.join(authority.observe(scope))
        classify(member, record) shouldBe ContinuityState.JOINED
        classify(member, confirmed) shouldBe ContinuityState.MEMBER
        classifyContinuity(member, emptyMap()) shouldBe ContinuityState.DIVERGED
        classify(member, null) shouldBe ContinuityState.DIVERGED
        classify(member, target.metadata) shouldBe ContinuityState.DIVERGED
        for ((clue, marker) in damaged) withClue(clue) { classify(member, marker) shouldBe ContinuityState.DIVERGED }
    }

    @Test
    fun `a record never stands for a member that has history, and content nobody witnessed diverges`() {
        val settled = settled(OperationOutcome.COMMITTED)
        classify(settled, target.metadata) shouldBe ContinuityState.MEMBER
        classify(settled, record) shouldBe ContinuityState.DIVERGED
        classify(settled, confirmed) shouldBe ContinuityState.DIVERGED
        val observed = ContentMarker(scope, binding, 1, 1)
        classifyContinuity(settled, mapOf(scope.workspaceId to target.metadata), observedContent = observed) shouldBe
            ContinuityState.DIVERGED
    }

    @Test
    fun `a reservation with a free slot is interrupted over its predecessor or the record that names it`() {
        val pending = reserved(authority.join(authority.observe(scope)))
        classify(pending, confirmed) shouldBe ContinuityState.INTERRUPTED
        classify(pending, record) shouldBe ContinuityState.INTERRUPTED
        val foreign = record.copy(firstUse = FirstUseIntent(FENCE, UUID.randomUUID(), clean = true))
        classify(pending, foreign) shouldBe ContinuityState.CONTRADICTED
        classifyContinuity(pending, emptyMap()) shouldBe ContinuityState.CONTRADICTED
        classify(pending, null) shouldBe ContinuityState.CONTRADICTED
        classify(pending, target.metadata) shouldBe ContinuityState.CONTRADICTED
        for ((clue, marker) in damaged) withClue(clue) { classify(pending, marker) shouldBe ContinuityState.CONTRADICTED }
    }

    @Test
    fun `a record explains only the reservation of sequence one`() {
        val later = ParticipantMarkers(target.metadata.copy(committedSequence = 2, epoch = 2), null)
        val pending = reserved(settled(OperationOutcome.COMMITTED), later)
        classify(pending, target.metadata) shouldBe ContinuityState.INTERRUPTED
        classify(pending, record) shouldBe ContinuityState.CONTRADICTED
    }

    @Test
    fun `an occupied slot is interrupted only by exactly this reservation's receipt over its own marker`() {
        val pending = reserved(authority.join(authority.observe(scope)))
        val cancelled = checkNotNull(pending.pending).cancelledMarker()
        val committed = receipt()
        val cancellation = receipt(status = "CANCELLED", epoch = "0")
        classify(pending, target.metadata, committed) shouldBe ContinuityState.INTERRUPTED
        classify(pending, target.metadata, receipt(siteRevision = 7)) shouldBe ContinuityState.INTERRUPTED
        classify(pending, target.metadata, receipt(status = "REFUSED")) shouldBe ContinuityState.INTERRUPTED
        classify(pending, cancelled, cancellation) shouldBe ContinuityState.INTERRUPTED
        val refused =
            mapOf(
                "another operation" to receipt(operationId = UUID.randomUUID()),
                "another sequence" to receipt(sequence = 2),
                "an unknown status" to receipt(status = "DONE"),
                "a swapped status" to receipt(status = "CANCELLED"),
                "no epoch" to receipt(epoch = null),
                "another epoch" to receipt(epoch = "2"),
                "another installation" to receipt(installation = UUID.randomUUID().toString()),
                "no installation" to receipt(installation = null),
                "another writer" to receipt(writer = "2"),
                "a store" to receipt(binding = binding.bindingId.toString(), generation = "1"),
                "half a store" to receipt(binding = binding.bindingId.toString()),
                "a refusal with a revision" to receipt(status = "REFUSED", siteRevision = 7),
            )
        for ((clue, row) in refused) {
            withClue(clue) { classify(pending, target.metadata, row) shouldBe ContinuityState.CONTRADICTED }
        }
        // An absent epoch is not zero, not even where zero is the epoch that is due.
        classify(pending, cancelled, receipt(status = "CANCELLED", epoch = null)) shouldBe ContinuityState.CONTRADICTED
        classify(pending, target.metadata, committed, receipt(operationId = UUID.randomUUID())) shouldBe ContinuityState.CONTRADICTED
        // A receipt over a marker it did not write: the row, the predecessor and the record are each contradicted by it.
        classify(pending, cancelled, committed) shouldBe ContinuityState.CONTRADICTED
        classify(pending, target.metadata, cancellation) shouldBe ContinuityState.CONTRADICTED
        classify(pending, confirmed, committed) shouldBe ContinuityState.CONTRADICTED
        classify(pending, record, committed) shouldBe ContinuityState.CONTRADICTED
        classifyContinuity(pending, emptyMap(), listOf(committed)) shouldBe ContinuityState.CONTRADICTED
    }

    @Test
    fun `a reservation that attaches a store is not recoverable from metadata alone`() {
        val attached = ParticipantMarkers(MetadataMarker(scope, 1, 1, binding), ContentMarker(scope, binding, 1, 1))
        val pending = reserved(authority.join(authority.observe(scope)), attached)
        classify(pending, confirmed) shouldBe ContinuityState.CONTRADICTED
        classify(pending, attached.metadata, receipt(binding = binding.bindingId.toString(), generation = "1")) shouldBe
            ContinuityState.CONTRADICTED
    }

    @Test
    fun `a hold of the workspace or of the whole installation decides alone`() {
        val head = history.read().head
        val held = authority.close(authority.observe(scope))
        val markers = listOf(record, confirmed, null) + damaged.values
        for (marker in markers) classify(held, marker) shouldBe ContinuityState.HELD
        classifyContinuity(held, emptyMap()) shouldBe ContinuityState.HELD
        history.read().head.sequence shouldBe head.sequence + 1

        val sibling = ContinuityScope(identity.installation, UUID.randomUUID())
        WitnessReconstruction(history).rebuild(history.read().head, FENCE + 1, "deployment_owner")
        val fenced = authority.observe(sibling)
        fenced.state shouldBe WorkspacePrefix.State.HELD
        fenced.joined shouldBe false
        for (marker in markers) classifyContinuity(fenced, mapOf(sibling.workspaceId to marker)) shouldBe ContinuityState.HELD
    }

    @Test
    fun `a head retry takes its next step only over the whole clean zero record of its own operation, fence and scope`() {
        val unused = authority.observe(scope)
        val joined = authority.join(unused)
        for (prefix in listOf(unused, joined)) {
            withClue(prefix.state) {
                interruptedFirstUse(prefix, record, operation) shouldBe record.firstUse
                // The sweep's visit asks for any operation; the record names the one it resumes.
                interruptedFirstUse(prefix, record) shouldBe record.firstUse
                val refused =
                    damaged +
                        mapOf(
                            "no marker" to null,
                            "a confirmed marker" to confirmed,
                            "another operation" to record.copy(firstUse = FirstUseIntent(FENCE, UUID.randomUUID(), clean = true)),
                            "another workspace" to record.copy(scope = scope.copy(workspaceId = UUID.randomUUID())),
                        )
                for ((clue, marker) in refused) withClue(clue) { interruptedFirstUse(prefix, marker, operation) shouldBe null }
            }
        }
        // Settled, pending or held history is never asked for a first use, whatever the record says.
        val pending = reserved(joined)
        val settled = authority.settle(pending, WorkspaceReceipt(operation, target.metadata, OperationOutcome.COMMITTED), target)
        val held = authority.close(settled)
        for (prefix in listOf(pending, settled, held)) {
            withClue(prefix.state) { interruptedFirstUse(prefix, record, operation) shouldBe null }
        }
    }

    @Test
    fun `only the states a peer may start over are admitted`() {
        ContinuityState.entries.filterNot { it.starts } shouldBe
            listOf(ContinuityState.UNWITNESSED, ContinuityState.DIVERGED, ContinuityState.CONTRADICTED)
    }

    private fun classify(
        prefix: WorkspacePrefix,
        local: MetadataMarker?,
        vararg rows: ReceiptRow,
    ): ContinuityState = classifyContinuity(prefix, mapOf(scope.workspaceId to local), rows.toList())

    private fun reserved(
        member: WorkspacePrefix,
        next: ParticipantMarkers = target,
    ): WorkspacePrefix = authority.reserve(member, operation, next).let { authority.observe(scope) }

    private fun settled(outcome: OperationOutcome): WorkspacePrefix {
        val pending = reserved(authority.join(authority.observe(scope)))
        return authority.settle(pending, WorkspaceReceipt(operation, target.metadata, outcome), target)
    }

    @Suppress("LongParameterList") // One default per stored member; a case names the one it changes.
    private fun receipt(
        operationId: UUID = operation,
        sequence: Long = 1,
        status: String = "COMMITTED",
        siteRevision: Long? = null,
        writer: String? = "1",
        installation: String? = scope.installationId.toString(),
        epoch: String? = "1",
        binding: String? = null,
        generation: String? = null,
    ) = ReceiptRow(operationId, sequence, status, siteRevision, writer, installation, epoch, binding, generation)

    private companion object {
        const val FENCE = 1L
    }
}
