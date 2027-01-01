package co.datapipelines.pages.store

import co.datapipelines.pages.witness.DirectoryReadback
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessEntry
import co.datapipelines.pages.witness.WitnessHead
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WitnessKind
import co.datapipelines.pages.witness.WitnessLocation
import co.datapipelines.pages.witness.WorkspaceAuthority
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.StandardProtocolFamily.UNIX
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

/**
 * The socket client of an application released before the custody extension. It writes the bytes of that release itself,
 * so a change to the shared codec or to the service cannot change both sides of the conversation together.
 */
internal class BaseDirectoryPeer(
    private val location: WitnessLocation.Directory,
    private val identity: WitnessIdentity,
) {
    val authority = WorkspaceAuthority(::replay, ::append)

    fun replay(visit: (WitnessEntry) -> Unit): WitnessHead = DirectoryReadback.replay(location, identity, visit)

    fun append(
        expected: WitnessHead,
        fence: Long,
        kind: WitnessKind,
        body: ByteArray,
    ): WitnessHead {
        val frame = frame(expected, fence, kind, body)
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(frame))
        val answer =
            SocketChannel.open(UNIX).use { channel ->
                channel.connect(UnixDomainSocketAddress.of(location.path.resolve("ordinary.sock")))
                channel.write(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(frame.size).flip())
                channel.write(ByteBuffer.wrap(frame))
                channel.shutdownOutput()
                Channels.newInputStream(channel).readAllBytes().toString(Charsets.US_ASCII)
            }
        check(answer == digest) { "The witness service did not acknowledge the frame" }
        return WitnessHead(identity, expected.sequence + 1, fence, digest)
    }

    private fun frame(
        previous: WitnessHead,
        fence: Long,
        kind: WitnessKind,
        body: ByteArray,
    ): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            fun id(value: UUID) {
                out.writeLong(value.mostSignificantBits)
                out.writeLong(value.leastSignificantBits)
            }
            out.writeByte(1)
            id(identity.installation)
            id(identity.witness)
            out.writeLong(previous.sequence + 1)
            out.writeLong(fence)
            out.write(HexFormat.of().parseHex(previous.digest))
            out.writeByte(TAGS.getValue(kind))
            out.writeInt(body.size)
            out.write(body)
        }
        return bytes.toByteArray()
    }

    private companion object {
        val TAGS =
            mapOf(
                WitnessKind.ENROLL to 1,
                WitnessKind.MEMBERSHIP to 2,
                WitnessKind.RESERVE to 3,
                WitnessKind.SETTLE to 4,
                WitnessKind.HOLD to 5,
                WitnessKind.RETIRE to 6,
                WitnessKind.RELEASE to 7,
            )
    }
}

/** The position that a workspace event of the journal records for itself. */
internal fun positionOf(entry: WitnessEntry): UUID = UUID.fromString(WitnessCoordinates.document(entry.payload)["position"] as String)
