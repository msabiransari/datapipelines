package co.datapipelines.pages

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.util.UUID

class WorkspaceContinuityTest {
    private val scope = ContinuityScope(UUID.randomUUID(), UUID.randomUUID())
    private val binding = StoreParticipant(UUID.randomUUID(), 1)
    private val first = MetadataMarker(scope, 0, 0, null)
    private val virgin = ContinuityPin(UUID.randomUUID(), ParticipantMarkers(first, null))
    private val attached = MetadataMarker(scope, 1, 1, binding)
    private val content = ContentMarker(scope, binding, 1, 1)
    private val markers = ParticipantMarkers(attached, content)
    private val attach = WorkspaceReservation(UUID.randomUUID(), virgin, UUID.randomUUID(), markers)

    @Test
    fun `a static read still requires every member and the exact ready head after rendering`() {
        val pin = ContinuityPin(UUID.randomUUID(), markers)
        virgin.accepts(first, null, virgin) shouldBe true
        pin.accepts(attached, content, pin) shouldBe true
        pin.accepts(attached, null, pin) shouldBe false
        pin.accepts(null, content, pin) shouldBe false
        pin.accepts(attached, content.copy(epoch = 0), pin) shouldBe false
        pin.accepts(attached.copy(committedSequence = 0), content.copy(committedSequence = 0), pin) shouldBe false
        pin.accepts(attached, content, pin.copy(head = UUID.randomUUID())) shouldBe false
        pin.accepts(attached, content, null) shouldBe false
    }

    @Test
    fun `joining a binding requires matching identity generation and sequence across participants`() {
        shouldThrow<IllegalArgumentException> { ParticipantMarkers(attached, null) }
        shouldThrow<IllegalArgumentException> { ParticipantMarkers(first, content) }
        shouldThrow<IllegalArgumentException> { ParticipantMarkers(attached, content.copy(store = binding.copy(generation = 2))) }
        shouldThrow<IllegalArgumentException> { ParticipantMarkers(attached, content.copy(committedSequence = 0)) }
        shouldThrow<IllegalArgumentException> {
            ParticipantMarkers(
                attached,
                content.copy(scope = scope.copy(workspaceId = UUID.randomUUID())),
            )
        }
    }

    @Test
    fun `no installation can spend another installation's reservation or skip a sequence`() {
        val foreign = scope.copy(installationId = UUID.randomUUID())
        val successor = ParticipantMarkers(first.copy(scope = foreign, committedSequence = 1), null)
        shouldThrow<IllegalArgumentException> { attach.copy(target = successor) }
        shouldThrow<IllegalArgumentException> { attach.copy(target = ParticipantMarkers(first.copy(committedSequence = 2), null)) }
        shouldThrow<IllegalArgumentException> { attach.copy(pendingHead = virgin.head) }
        attach.decide(first.copy(scope = foreign), null, recovering = false) shouldBe MarkerDecision.HOLD
        attach.decide(null, null, recovering = true) shouldBe MarkerDecision.HOLD
    }

    @Test
    fun `recovery consumes the reservation without attaching and the delayed writer sees the cancellation`() {
        attach.decide(first, null, recovering = false) shouldBe MarkerDecision.WRITE
        attach.decide(first, null, recovering = true) shouldBe MarkerDecision.CANCEL
        val cancelled = attach.cancelledMarker()
        cancelled shouldBe first.copy(committedSequence = 1)
        val receipt = WorkspaceReceipt(attach.operationId, cancelled, OperationOutcome.CANCELLED)
        attach.decide(cancelled, receipt, recovering = false) shouldBe MarkerDecision.REPLAY
        attach.decide(cancelled, null, recovering = true) shouldBe MarkerDecision.HOLD
        shouldThrow<IllegalArgumentException> { receipt.copy(resultingSiteRevision = 1) }
    }

    @Test
    fun `a lost reply preserves the winning revision and rejects a receipt for another operation`() {
        val committed = WorkspaceReceipt(attach.operationId, attached, OperationOutcome.COMMITTED, 2)
        attach.decide(attached, committed, recovering = true) shouldBe MarkerDecision.REPLAY
        attach.decide(first, committed, recovering = true) shouldBe MarkerDecision.HOLD
        attach.decide(attached, committed.copy(operationId = UUID.randomUUID()), recovering = true) shouldBe MarkerDecision.HOLD
        attach.decide(attached, committed.copy(metadata = first), recovering = true) shouldBe MarkerDecision.HOLD
        shouldThrow<IllegalArgumentException> { committed.copy(outcome = OperationOutcome.REFUSED) }
    }
}
