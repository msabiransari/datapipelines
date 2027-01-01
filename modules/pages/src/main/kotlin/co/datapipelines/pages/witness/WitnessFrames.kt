package co.datapipelines.pages.witness

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

/** The installation and physical witness are separate pins. */
data class WitnessIdentity(
    val installation: UUID,
    val witness: UUID,
)

/** Only the immutable prefix selected by this digest has authority. */
data class WitnessHead(
    val identity: WitnessIdentity,
    val sequence: Long,
    val fence: Long,
    val digest: String,
) {
    init {
        require(sequence >= 0 && fence >= 0 && digest.matches(DIGEST))
    }
}

internal val DIGEST = Regex("[0-9a-f]{64}")

private const val ENROLL_TAG = 1
private const val MEMBERSHIP_TAG = 2
private const val RESERVE_TAG = 3
private const val SETTLE_TAG = 4
private const val HOLD_TAG = 5
private const val RETIRE_TAG = 6
private const val RELEASE_TAG = 7

/** Explicit wire tags keep later additions from renumbering existing effects. */
enum class WitnessKind(
    internal val tag: Int,
) {
    ENROLL(ENROLL_TAG),
    MEMBERSHIP(MEMBERSHIP_TAG),
    RESERVE(RESERVE_TAG),
    SETTLE(SETTLE_TAG),
    HOLD(HOLD_TAG),
    RETIRE(RETIRE_TAG),
    RELEASE(RELEASE_TAG),
}

/** Versioned participant evidence. Keep payloads out of diagnostics. */
class WitnessEntry internal constructor(
    val head: WitnessHead,
    val predecessor: String?,
    val kind: WitnessKind,
    body: ByteArray,
    val format: Int = WitnessFrames.FORMAT,
) {
    private val snapshot = body.copyOf()
    val payload: ByteArray get() = snapshot.copyOf()

    internal fun requireEarlier(earlier: WitnessEntry) {
        check(earlier.head.identity == head.identity && earlier.head.digest == predecessor)
        check(earlier.head.sequence == Math.decrementExact(head.sequence) && earlier.head.fence <= head.fence)
        check(earlier.kind != WitnessKind.RETIRE)
    }
}

/** The same framed bytes identify one immutable journal entry on either backend. */
internal object WitnessFrames {
    const val FORMAT = 1
    const val MAX_FORMAT = 2
    private const val HASH_LENGTH = 32
    private const val HEADER_LENGTH = 1 + 2 * 2 * Long.SIZE_BYTES + 2 * Long.SIZE_BYTES + HASH_LENGTH + 1 + Int.SIZE_BYTES
    const val MAX_FRAME = 1_048_576

    fun encode(
        identity: WitnessIdentity,
        previous: WitnessHead?,
        fence: Long,
        kind: WitnessKind,
        body: ByteArray,
        format: Int = FORMAT,
    ): ByteArray {
        require(format in FORMAT..MAX_FORMAT)
        if (format == MAX_FORMAT) require(kind == WitnessKind.MEMBERSHIP && previous != null)
        require(body.size in 1..(MAX_FRAME - HEADER_LENGTH))
        val sequence = previous?.let { Math.incrementExact(it.sequence) } ?: 0L
        validate(identity, sequence, previous, fence, kind)
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use {
            it.writeByte(format)
            it.uuid(identity.installation)
            it.uuid(identity.witness)
            it.writeLong(sequence)
            it.writeLong(fence)
            it.write(previous?.digest?.let(HexFormat.of()::parseHex) ?: ByteArray(HASH_LENGTH))
            it.writeByte(kind.tag)
            it.writeInt(body.size)
            it.write(body)
        }
        return buffer.toByteArray()
    }

    private fun validate(
        identity: WitnessIdentity,
        sequence: Long,
        previous: WitnessHead?,
        fence: Long,
        kind: WitnessKind,
    ) {
        require(fence >= 0)
        if (previous == null) {
            require(sequence == 0L && kind == WitnessKind.ENROLL)
        } else {
            require(previous.identity == identity && fence >= previous.fence)
            require(kind != WitnessKind.ENROLL && sequence == Math.incrementExact(previous.sequence))
        }
    }

    fun decode(
        frame: ByteArray,
        expected: WitnessIdentity,
    ): WitnessEntry {
        require(frame.size in (HEADER_LENGTH + 1)..MAX_FRAME)
        val input = DataInputStream(ByteArrayInputStream(frame))
        val format = input.readUnsignedByte()
        require(format in FORMAT..MAX_FORMAT)
        val identity = WitnessIdentity(input.uuid(), input.uuid())
        require(identity == expected)
        val head = WitnessHead(identity, input.readLong(), input.readLong(), digest(frame))
        val parent = input.readNBytes(HASH_LENGTH)
        val tag = input.readUnsignedByte()
        val kind = WitnessKind.entries.single { it.tag == tag }
        val size = input.readInt()
        require(size == frame.size - HEADER_LENGTH)
        require((head.sequence == 0L) == (kind == WitnessKind.ENROLL))
        val previous = if (head.sequence == 0L) null else HexFormat.of().formatHex(parent)
        require((previous == null) == parent.all { it == 0.toByte() })
        val payload = input.readNBytes(size)
        if (format == MAX_FORMAT) {
            require(kind == WitnessKind.MEMBERSHIP)
            val pin = RegisteredMigrationPin.decodePayload(payload)
            require(pin.installationId == identity.installation)
        }
        return WitnessEntry(head, previous, kind, payload, format)
    }

    private fun digest(frame: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(frame))

    private fun DataInputStream.uuid(): UUID = UUID(readLong(), readLong())

    private fun DataOutputStream.uuid(value: UUID) {
        writeLong(value.mostSignificantBits)
        writeLong(value.leastSignificantBits)
    }
}
