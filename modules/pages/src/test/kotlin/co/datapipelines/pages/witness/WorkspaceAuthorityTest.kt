package co.datapipelines.pages.witness

import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.MetadataMarker
import co.datapipelines.pages.OperationOutcome
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.ParticipantMarkers
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.WorkspaceReceipt
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

class WorkspaceAuthorityTest {
    @TempDir
    lateinit var directory: Path
    private val identity = WitnessIdentity(UUID.randomUUID(), UUID.randomUUID())
    private val scope = ContinuityScope(identity.installation, UUID.randomUUID())
    private val store get() = DirectoryWitness(directory, identity)
    private val authority get() = WorkspaceAuthority(store)

    @BeforeEach
    fun enroll() {
        Files.createFile(directory.resolve("writer.lock"))
        store.provision(1L, "enrolled".toByteArray())
    }

    @Test
    fun `verified absence survives an ordinary read but never a hold or interrupted first use`() {
        var snapshot = emptyMap<UUID, MetadataMarker?>()
        val service = WorkspaceContinuity(scope.installationId, authority::observe, { snapshot })
        val original = store.read().head
        val absent = service.pin(scope.workspaceId)
        absent.ready shouldBe null
        service.revalidate(absent)
        store.read().head shouldBe original
        snapshot = mapOf(scope.workspaceId to null)
        shouldThrow<DatapipelinesException> { service.pin(scope.workspaceId) }.code shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        snapshot = emptyMap()
        val member = authority.join(authority.observe(scope))
        shouldThrow<DatapipelinesException> { service.pin(scope.workspaceId) }.code shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        snapshot = mapOf(scope.workspaceId to checkNotNull(member.markers).metadata)
        shouldThrow<DatapipelinesException> { service.revalidate(absent) }.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
        service.pin(scope.workspaceId).ready shouldBe authority.ready(scope)
        val unused = ContinuityScope(identity.installation, UUID.randomUUID())
        authority.close(authority.observe(unused))
        shouldThrow<DatapipelinesException> { service.pin(unused.workspaceId) }.code shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
    }

    @Test
    fun `a change on the second observation invalidates the projection before disclosure`() {
        val initial = authority.join(authority.observe(scope))
        val zero = checkNotNull(initial.markers).metadata
        var pending = false
        val service =
            WorkspaceContinuity(scope.installationId, authority::observe, {
                if (pending) {
                    val target = ParticipantMarkers(zero.copy(committedSequence = 1L), null)
                    authority.reserve(initial, UUID.randomUUID(), target)
                }
                mapOf(scope.workspaceId to zero)
            })
        val exact = service.pin(scope.workspaceId)
        service.revalidate(exact)
        pending = true
        shouldThrow<DatapipelinesException> { service.revalidate(exact) }.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
        pending = false
        val fenced = authority.observe(scope)
        val operation = checkNotNull(fenced.pending)
        val marker = operation.target.metadata
        authority.settle(fenced, WorkspaceReceipt(operation.operationId, marker, OperationOutcome.COMMITTED), operation.target)
        shouldThrow<DatapipelinesException> { service.revalidate(exact) }.code shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
    }

    @Test
    fun `a fresh operator resumes a durable restore without admitting an unjoined workspace or forgetting a pending effect`() {
        val member = authority.join(authority.observe(scope))
        val target = ParticipantMarkers(MetadataMarker(scope, 1L, 1L, null), null)
        val pending = authority.reserve(member, UUID.randomUUID(), target)
        val unused = ContinuityScope(identity.installation, UUID.randomUUID())
        val before = store.read().head
        shouldThrow<IllegalStateException> {
            WitnessReconstruction(store).rebuild(before, 2L, "deployment_owner") { error("interrupt") }
        }
        val fenced = store.read().head
        fenced.fence shouldBe 2L
        fenced.sequence shouldBe before.sequence + 1
        val held = authority.observe(scope)
        held.pending shouldBe pending
        held.state shouldBe WorkspacePrefix.State.HELD
        authority.observe(unused).holdGeneration shouldBe held.holdGeneration
        val verified = WitnessReconstruction(store).rebuild(fenced, 2L, "deployment_owner")
        verified.generation shouldBe held.holdGeneration
        verified.original shouldBe before
        verified.committed.sequence shouldBe before.sequence + 2L
        verified.held shouldBe setOf(scope.workspaceId)
        WitnessReconstruction(store).rebuild(verified.committed, 2L, "deployment_owner") shouldBe verified
        authority.observe(scope).pending shouldBe pending
        authority.observe(unused).joined shouldBe false
        shouldThrow<IllegalStateException> { authority.ready(scope) }
        shouldThrow<IllegalStateException> { authority.join(authority.observe(unused)) }
        Files.delete(directory.resolve(before.digest))
        shouldThrow<IllegalStateException> { authority.observe(scope) }
        shouldThrow<IllegalStateException> { WitnessReconstruction(store).rebuild(verified.committed, 2L, "deployment_owner") }
        store.read().head shouldBe verified.committed
    }

    @Test
    fun `the workspace fence wins against a delayed initial join without enrolling the empty participant`() {
        val before = authority.observe(scope)
        val held = authority.close(before)
        held.state shouldBe WorkspacePrefix.State.HELD
        val fence = checkNotNull(held.holdGeneration)
        shouldThrow<IllegalStateException> { authority.join(before) }
        val repeated = authority.close(authority.observe(scope))
        repeated.holdGeneration shouldBe fence
        repeated.joined shouldBe false
        repeated.markers shouldBe null
        repeated.pending shouldBe null
        repeated.deployment.sequence shouldBe 1L
    }

    @Test
    fun `a second process sees a closed reservation before cancel and the hold survives its settlement`() {
        val unused = authority.observe(scope)
        unused.state shouldBe WorkspacePrefix.State.UNUSED
        val joined = authority.join(unused)
        val zero = authority.ready(scope)
        zero.markers.metadata.committedSequence shouldBe 0L
        val after = ParticipantMarkers(MetadataMarker(scope, 1L, 1L, null), null)
        val operation = UUID.randomUUID()
        val pending = authority.reserve(joined, operation, after)
        authority.observe(scope).pending shouldBe pending
        shouldThrow<IllegalStateException> { authority.ready(scope) }
        shouldThrow<IllegalStateException> { authority.reserve(joined, UUID.randomUUID(), after) }
        val held = authority.close(authority.observe(scope))
        held.pending shouldBe pending
        authority.close(held).deployment shouldBe held.deployment
        val cancelled = zero.markers.metadata.copy(committedSequence = 1L)
        val receipt = WorkspaceReceipt(operation, cancelled, OperationOutcome.CANCELLED)
        val result = authority.settle(held, receipt, ParticipantMarkers(cancelled, null))
        result.state shouldBe WorkspacePrefix.State.HELD
        result.holdGeneration shouldBe held.holdGeneration
        authority.observe(scope).pending shouldBe null
        authority.observe(scope).markers?.metadata shouldBe cancelled
        shouldThrow<IllegalStateException> { authority.ready(scope) }
    }

    @Test
    fun `a settled operation is scoped and an unrelated pending peer cannot invalidate its read position`() {
        val first = authority.join(authority.observe(scope))
        val next = ParticipantMarkers(MetadataMarker(scope, 1L, 1L, null), null)
        val pending = authority.reserve(first, UUID.randomUUID(), next)
        val operation = WorkspaceReceipt(pending.operationId, next.metadata, OperationOutcome.COMMITTED)
        val head = store.read().head
        shouldThrow<IllegalStateException> {
            authority.settle(authority.observe(scope), operation.copy(operationId = UUID.randomUUID()), next)
        }
        store.read().head shouldBe head
        authority.settle(authority.observe(scope), operation, next)
        val token = authority.ready(scope)
        val sibling = ContinuityScope(identity.installation, UUID.randomUUID())
        val other = authority.join(authority.observe(sibling))
        authority.reserve(other, UUID.randomUUID(), ParticipantMarkers(MetadataMarker(sibling, 1L, 1L, null), null))
        authority.ready(scope) shouldBe token
        token.accepts(next.metadata, null, authority.ready(scope)) shouldBe true
        token.accepts(first.markers?.metadata, null, authority.ready(scope)) shouldBe false
    }

    @Test
    fun `an invalid workspace predecessor cannot prove absence or authorize a rejoin`() {
        val first = authority.join(authority.observe(scope))
        val marker = checkNotNull(first.markers)
        val forged = WorkspaceEvidence(UUID.randomUUID(), null, marker)
        store.advance(first.deployment, 1L, WitnessKind.MEMBERSHIP, forged.encode())
        shouldThrow<IllegalStateException> { authority.observe(scope) }
    }
}
