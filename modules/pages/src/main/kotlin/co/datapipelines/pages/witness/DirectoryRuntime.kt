package co.datapipelines.pages.witness

import jdk.net.ExtendedSocketOptions
import java.io.EOFException
import java.net.StandardProtocolFamily.UNIX
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission.GROUP_WRITE
import java.nio.file.attribute.PosixFilePermission.OTHERS_WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** The application sees a nonwritable prefix and a deployment socket. The wire grants no path or role selection. */
class DirectoryRuntime(
    private val location: WitnessLocation.Directory,
    private val identity: WitnessIdentity,
) {
    fun replay(visit: (WitnessEntry) -> Unit): WitnessHead = DirectoryReadback.replay(location, identity, visit)

    fun advance(
        expected: WitnessHead,
        fence: Long,
        kind: WitnessKind,
        body: ByteArray,
    ): WitnessHead {
        require(kind in ORDINARY && fence == expected.fence)
        val frame = WitnessFrames.encode(identity, expected, fence, kind, body)
        val digest = WitnessFrames.decode(frame, identity).head
        SocketChannel.open(UNIX).use { channel ->
            bounded(channel) {
                channel.connect(address(location.path))
                channel.send(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(frame.size).flip())
                channel.send(ByteBuffer.wrap(frame))
                channel.shutdownOutput()
                val answer = channel.receive(DIGEST_LENGTH)
                require(channel.read(ByteBuffer.allocate(1)) == -1)
                check(answer.array().toString(Charsets.US_ASCII) == digest.digest)
            }
        }
        return digest
    }

    /** Create a runtime reconciliation port talking to the upgraded P4 host writer over ordinary.sock. */
    fun reconciliationPort(): WitnessReconciliationPort = DirectoryRuntimeCustodyPort(location, identity)

    /** Nonmutating probe verifying P4 writer protocol version and custody-v1 readiness. */
    fun probeWriterProtocol(): Int {
        val reply = exchangeExtRpc(location.path, mapOf("op" to "probe"))
        return (reply["version"] as? Long)?.toInt() ?: throw WitnessUnavailableException("Missing writer version")
    }
}

/** Only the host witness service runs this listener. Enrollment, fencing and retirement stay behind operator custody. */
class DirectoryTransitionWriter(
    private val location: WitnessLocation.Directory,
    private val identity: WitnessIdentity,
    private val servingUser: String,
) : AutoCloseable {
    private val store = DirectoryWitness(location.path, identity)
    private val custody = DirectoryCustodyExtension(location.path, identity)
    private val socket = address(location.path)
    private val server = listen()

    private fun listen(): ServerSocketChannel {
        require(servingUser.isNotBlank())
        store.verifyPrefix()
        val owner = Files.getOwner(location.path, NOFOLLOW_LINKS)
        val mode = Files.getPosixFilePermissions(location.path, NOFOLLOW_LINKS)
        require(GROUP_WRITE !in mode && OTHERS_WRITE !in mode)
        val channel = ServerSocketChannel.open(UNIX)
        var ready = false
        try {
            channel.bind(socket)
            val file = socket.path
            check(Files.getOwner(file, NOFOLLOW_LINKS) == owner)
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw--w----"))
            ready = true
            return channel
        } finally {
            if (!ready) channel.close()
        }
    }

    /** One bounded frame per kernel-authenticated connection. On a lost response, reconcile from the selected prefix. */
    fun serveOne(): Boolean =
        server.accept().use { client ->
            runCatching {
                bounded(client) {
                    val principal = client.getOption(ExtendedSocketOptions.SO_PEERCRED)
                    val firstInt = client.receive(Int.SIZE_BYTES).int
                    if (firstInt == EXT_MAGIC) {
                        serveExtRpc(client, principal.user().name)
                    } else {
                        require(principal.user().name == servingUser)
                        require(firstInt in 1..WitnessFrames.MAX_FRAME)
                        val frame = client.receive(firstInt).array()
                        require(client.read(ByteBuffer.allocate(1)) == -1)
                        val next = append(frame)
                        client.send(ByteBuffer.wrap(next.digest.toByteArray(Charsets.US_ASCII)))
                    }
                }
            }.onFailure { if (it is Error) throw it }.isSuccess
        }

    private fun append(frame: ByteArray): WitnessHead {
        val entry = WitnessFrames.decode(frame, identity)
        require(entry.format == WitnessFrames.FORMAT && entry.kind in ORDINARY)
        val scope = WorkspaceEvidence.decode(entry).scope
        val before = store.read()
        entry.requireEarlier(before)
        check(before.head.fence == entry.head.fence)
        // Replay the proposed successor before granting it any publication authority.
        val projected =
            WorkspacePrefix.reconstruct(scope) { visit ->
                visit(entry)
                check(store.replay(visit) == before.head)
                entry.head
            }
        check(projected.state != WorkspacePrefix.State.RETIRED)
        return store.advance(before.head, entry.head.fence, entry.kind, entry.payload).also { check(it == entry.head) }
    }

    private fun serveExtRpc(
        client: SocketChannel,
        caller: String,
    ) {
        val ownerName = Files.getOwner(location.path, NOFOLLOW_LINKS).name
        require(caller == servingUser || caller == ownerName)
        val len = client.receive(Int.SIZE_BYTES).int
        require(len in 1..WitnessFrames.MAX_FRAME)
        val body = client.receive(len).array()
        require(client.read(ByteBuffer.allocate(1)) == -1)
        val req = WitnessCoordinates.document(body)
        val op = requireNotNull(req["op"] as? String)
        val response =
            try {
                if (op != "probe") require(caller == servingUser)
                custody.verifyServingPermissions(servingUser)
                dispatchExtRpc(op, req)
            } catch (refused: WitnessRefusedException) {
                mapOf("status" to "refused", "message" to (refused.message ?: "refused"))
            } catch (unavail: WitnessUnavailableException) {
                mapOf("status" to "unavailable", "message" to (unavail.message ?: "unavailable"))
            } catch (_: Exception) {
                mapOf("status" to "unavailable", "message" to "error")
            }
        val replyBytes = WitnessCoordinates.encode(response)
        client.send(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(replyBytes.size).flip())
        client.send(ByteBuffer.wrap(replyBytes))
    }

    private fun dispatchExtRpc(
        op: String,
        req: Map<String, Any?>,
    ): Map<String, Any?> = DirectoryExtRpcDispatch.handle(custody, op, req)

    override fun close() {
        server.close()
        Files.deleteIfExists(socket.path)
    }
}

private const val EXT_MAGIC = -0x44504532

@Suppress("TooGenericExceptionCaught") // Socket/channel/decode failures all surface as L5 UNAVAILABLE.
internal fun exchangeExtRpc(
    dir: Path,
    request: Map<String, Any?>,
): Map<String, Any?> {
    val payload = WitnessCoordinates.encode(request)
    val replyBytes =
        try {
            sendExtFrame(dir, payload)
        } catch (failure: Exception) {
            throw WitnessUnavailableException("Directory witness RPC failed", failure)
        }
    return decodeExtReply(replyBytes)
}

private fun sendExtFrame(
    dir: Path,
    payload: ByteArray,
): ByteArray {
    var result = ByteArray(0)
    SocketChannel.open(UNIX).use { channel ->
        bounded(channel) {
            channel.connect(address(dir))
            channel.send(
                ByteBuffer
                    .allocate(Int.SIZE_BYTES * 2)
                    .putInt(EXT_MAGIC)
                    .putInt(payload.size)
                    .flip(),
            )
            channel.send(ByteBuffer.wrap(payload))
            channel.shutdownOutput()
            val replyLen = channel.receive(Int.SIZE_BYTES).int
            require(replyLen in 1..WitnessFrames.MAX_FRAME)
            result = channel.receive(replyLen).array()
            require(channel.read(ByteBuffer.allocate(1)) == -1)
        }
    }
    return result
}

private fun decodeExtReply(replyBytes: ByteArray): Map<String, Any?> {
    val reply = WitnessCoordinates.document(replyBytes)
    return when (reply["status"]) {
        "ok" -> reply
        "refused" -> throw WitnessRefusedException(reply["message"] as? String ?: "refused")
        else -> throw WitnessUnavailableException(reply["message"] as? String ?: "unavailable")
    }
}

private fun address(directory: Path): UnixDomainSocketAddress = UnixDomainSocketAddress.of(directory.resolve("ordinary.sock"))

private fun bounded(
    channel: SocketChannel,
    operation: () -> Unit,
) {
    val deadline = Executors.newSingleThreadScheduledExecutor()
    try {
        deadline.schedule({ channel.close() }, RPC_SECONDS, TimeUnit.SECONDS)
        operation()
    } finally {
        deadline.shutdownNow()
    }
}

private fun SocketChannel.receive(length: Int): ByteBuffer {
    val data = ByteBuffer.allocate(length)
    while (data.hasRemaining()) {
        if (read(data) < 0) throw EOFException("Unconfirmed witness frame")
    }
    return data.flip()
}

private fun SocketChannel.send(data: ByteBuffer) {
    while (data.hasRemaining()) check(write(data) > 0)
}

private val ORDINARY = setOf(WitnessKind.MEMBERSHIP, WitnessKind.RESERVE, WitnessKind.SETTLE)
private const val DIGEST_LENGTH = 64
private const val RPC_SECONDS = 5L
