package co.datapipelines.pages.witness

import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.MetadataMarker
import co.datapipelines.pages.OperationOutcome
import co.datapipelines.pages.ParticipantMarkers
import co.datapipelines.pages.WorkspaceReceipt
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.IOException
import java.net.StandardProtocolFamily.UNIX
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class DirectoryRuntimeTest {
    private val identity = WitnessIdentity(UUID.randomUUID(), UUID.randomUUID())
    private val scope = ContinuityScope(identity.installation, UUID.randomUUID())
    private val root = Files.createTempDirectory(Path.of("/tmp"), "p3-")
    private val location = WitnessLocation.Directory(root)
    private val service get() = DirectoryWitness(root, identity)
    private val peer get() = WorkspaceAuthority(DirectoryRuntime(location, identity))
    private val login get() = Files.getOwner(root).name

    @BeforeEach
    fun install() {
        Files.createFile(root.resolve("writer.lock"))
        service.provision(1L, "enrolled".toByteArray())
    }

    @AfterEach
    fun cleanup() {
        Files.list(root).use { files -> files.forEach { Files.delete(it) } }
        Files.delete(root)
    }

    @Test
    fun `the runtime publishes an ordinary sequence through a credential-checked socket and the custodian alone can hold`() {
        val empty = peer.observe(scope)
        serve(login, true) { peer.join(empty) }
        val joined = peer.observe(scope)
        val target = ParticipantMarkers(MetadataMarker(scope, 1L, 1L, null), null)
        val operation = UUID.randomUUID()
        serve(login, true) { peer.reserve(joined, operation, target) }
        val pending = peer.observe(scope)
        val receipt = WorkspaceReceipt(operation, target.metadata, OperationOutcome.COMMITTED)
        serve(login, true) { peer.settle(pending, receipt, target) }
        peer.ready(scope).markers shouldBe target
        val stable = service.verifyPrefix()
        stable.sequence shouldBe 3L
        shouldThrow<IllegalArgumentException> { peer.close(peer.observe(scope)) }
        service.verifyPrefix() shouldBe stable
        WorkspaceAuthority(service).close(peer.observe(scope))
        peer.observe(scope).state shouldBe WorkspacePrefix.State.HELD
    }

    @Test
    fun `wrong Unix identity malformed evidence and an old predecessor cannot publish or corrupt the selected prefix`() {
        val before = peer.observe(scope)
        serve(login + "-denied", false) {
            shouldThrow<IOException> { peer.join(before) }
        }
        service.verifyPrefix() shouldBe before.deployment
        serve(login, true) { peer.join(before) }
        val active = service.verifyPrefix()
        serve(login, false) { shouldThrow<IOException> { peer.join(before) } }
        val runtime = DirectoryRuntime(location, identity)
        serve(login, false) {
            shouldThrow<IOException> { runtime.advance(active, active.fence, WitnessKind.RESERVE, byteArrayOf(0)) }
        }
        service.verifyPrefix() shouldBe active
        peer.observe(scope).state shouldBe WorkspacePrefix.State.READY
    }

    @Test
    fun `a raw client cannot select an operator command even with the right head and writer credentials`() {
        val head = service.verifyPrefix()
        for (kind in listOf(WitnessKind.RETIRE, WitnessKind.HOLD, WitnessKind.RELEASE)) {
            val frame = WitnessFrames.encode(identity, head, head.fence, kind, byteArrayOf(1))
            serve(login, false) { transmit(frame) }
            service.verifyPrefix() shouldBe head
        }
    }

    private fun transmit(frame: ByteArray) {
        SocketChannel.open(UNIX).use { client ->
            client.connect(UnixDomainSocketAddress.of(root.resolve("ordinary.sock")))
            val request = ByteBuffer.allocate(frame.size + Int.SIZE_BYTES)
            request.putInt(frame.size).put(frame).flip()
            while (request.hasRemaining()) check(client.write(request) > 0)
            client.shutdownOutput()
            client.read(ByteBuffer.allocate(1)) shouldBe -1
        }
    }

    private fun serve(
        name: String,
        accepted: Boolean,
        operation: () -> Unit,
    ) {
        DirectoryTransitionWriter(location, identity, name).use { writer ->
            val result = CompletableFuture.supplyAsync(writer::serveOne)
            operation()
            result.get(10, TimeUnit.SECONDS) shouldBe accepted
        }
    }
}
