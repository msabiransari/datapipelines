package co.datapipelines.dependencies

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Arrays

/** Unsigned UTF-8 byte comparator used for deterministic cross-platform ordering of logical keys and names. */
object UnsignedUtf8Bytes : Comparator<String> {
    override fun compare(
        a: String,
        b: String,
    ): Int = Arrays.compareUnsigned(a.toByteArray(StandardCharsets.UTF_8), b.toByteArray(StandardCharsets.UTF_8))
}

/**
 * Ordered non-empty logical identity components for a promotable object.
 *
 * Uses a reversible length-delimited encoding (`<byteLen>:<utf8>` per component) so multi-component keys are
 * unambiguous even when individual components contain separators, colons, digits or multi-byte UTF-8 sequences.
 * Ordering compares component by component using unsigned UTF-8 byte order, never locale collation or joined text.
 */
data class LogicalObjectKey(
    val components: List<String>,
) : Comparable<LogicalObjectKey> {
    init {
        require(components.isNotEmpty()) { "logical object key requires at least one component" }
        require(components.all { it.isNotEmpty() }) { "logical object key components must be non-empty" }
    }

    /** Reversible length-delimited canonical text encoding of [components]. */
    fun encode(): String =
        buildString {
            for (component in components) {
                val utf8Length = component.toByteArray(StandardCharsets.UTF_8).size
                append(utf8Length)
                append(':')
                append(component)
            }
        }

    /** Convenience single-component view for single-key families; throws when [components] has more than one element. */
    fun singleComponent(): String {
        require(components.size == 1) { "expected single-component key, got ${components.size} components" }
        return components.first()
    }

    override fun compareTo(other: LogicalObjectKey): Int {
        val shared = minOf(components.size, other.components.size)
        for (i in 0 until shared) {
            val cmp = UnsignedUtf8Bytes.compare(components[i], other.components[i])
            if (cmp != 0) return cmp
        }
        return components.size.compareTo(other.components.size)
    }

    override fun toString(): String = encode()

    companion object {
        private const val MAX_ENCODED_COMPONENTS = 64

        fun of(vararg components: String): LogicalObjectKey = LogicalObjectKey(components.toList())

        /** Decodes a canonical length-delimited [encoded] string back to its exact [LogicalObjectKey]. */
        fun decode(
            encoded: String,
            maxComponents: Int = MAX_ENCODED_COMPONENTS,
        ): LogicalObjectKey {
            require(encoded.isNotEmpty()) { "encoded logical object key must not be empty" }
            val bytes = encoded.toByteArray(StandardCharsets.UTF_8)
            val result = ArrayList<String>()
            var pos = 0
            while (pos < bytes.size) {
                require(result.size < maxComponents) { "logical object key exceeds max components ($maxComponents)" }
                val (length, nextPos) = readComponentLength(bytes, pos)
                val end = nextPos + length
                require(end <= bytes.size) { "truncated logical object key component at byte $nextPos" }
                result += decodeStrictUtf8(bytes, nextPos, length)
                pos = end
            }
            return LogicalObjectKey(result)
        }

        fun decodeOrNull(
            encoded: String,
            maxComponents: Int = MAX_ENCODED_COMPONENTS,
        ): LogicalObjectKey? = runCatching { decode(encoded, maxComponents) }.getOrNull()

        private fun readComponentLength(
            bytes: ByteArray,
            start: Int,
        ): Pair<Int, Int> {
            var idx = start
            while (idx < bytes.size && bytes[idx] != COLON) {
                val b = bytes[idx].toInt()
                require(b in DIGIT_ZERO..DIGIT_NINE) { "invalid length digit at byte $idx" }
                idx++
            }
            require(idx > start && idx < bytes.size) { "missing ':' length delimiter at byte $start" }
            val lengthText = String(bytes, start, idx - start, StandardCharsets.US_ASCII)
            require(lengthText[0] != '0') { "component length must be positive without leading zeros" }
            val length =
                lengthText.toIntOrNull()
                    ?: throw IllegalArgumentException("component length overflows Int: $lengthText")
            require(length > 0) { "component length must be positive" }
            return length to (idx + 1)
        }

        private fun decodeStrictUtf8(
            bytes: ByteArray,
            offset: Int,
            length: Int,
        ): String =
            try {
                StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes, offset, length))
                    .toString()
            } catch (e: CharacterCodingException) {
                throw IllegalArgumentException("malformed UTF-8 in logical object key component", e)
            }

        private const val COLON: Byte = ':'.code.toByte()
        private const val DIGIT_ZERO = '0'.code
        private const val DIGIT_NINE = '9'.code
    }
}

/** A logical object key paired with its owning [OwnerScope] (workspace or deployment). */
data class ScopedObjectKey(
    val scope: OwnerScope,
    val key: LogicalObjectKey,
) : Comparable<ScopedObjectKey> {
    override fun compareTo(other: ScopedObjectKey): Int {
        val scopeCmp = compareScope(scope, other.scope)
        return if (scopeCmp != 0) scopeCmp else key.compareTo(other.key)
    }

    companion object {
        private fun compareScope(
            a: OwnerScope,
            b: OwnerScope,
        ): Int =
            when {
                a == b -> {
                    0
                }

                a is OwnerScope.Deployment -> {
                    -1
                }

                b is OwnerScope.Deployment -> {
                    1
                }

                a is OwnerScope.Workspace && b is OwnerScope.Workspace -> {
                    UnsignedUtf8Bytes.compare(a.workspaceId.toString(), b.workspaceId.toString())
                }

                else -> {
                    0
                }
            }
    }
}

/**
 * Total deterministic ordering key for a versioned promotable release:
 * family [rank], then [key] (unsigned UTF-8 components in declared order), then [version] numerically.
 */
data class VersionedObjectKey(
    val family: FamilyKey,
    val rank: Int,
    val key: ScopedObjectKey,
    val version: Int,
) : Comparable<VersionedObjectKey> {
    init {
        require(rank >= 1) { "family rank must be positive, got $rank" }
        require(version >= 1) { "object version must be positive, got $version" }
    }

    override fun compareTo(other: VersionedObjectKey): Int = ORDER.compare(this, other)

    companion object {
        val ORDER: Comparator<VersionedObjectKey> =
            compareBy<VersionedObjectKey> { it.rank }
                .thenComparing { a, b -> a.key.compareTo(b.key) }
                .thenBy { it.version }
    }
}

/** Lowercase 64-character SHA-256 hex digest helper for canonical portable payloads. */
object PortableDigests {
    private val HEX = "0123456789abcdef".toCharArray()
    private val SHA256_REGEX = Regex("[0-9a-f]{64}")

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val out = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val v = digest[i].toInt() and BYTE_MASK
            out[i * 2] = HEX[v ushr HIGH_NIBBLE_SHIFT]
            out[i * 2 + 1] = HEX[v and LOW_NIBBLE_MASK]
        }
        return String(out)
    }

    fun isSha256Hex(value: String): Boolean = SHA256_REGEX.matches(value)

    private const val BYTE_MASK = 0xFF
    private const val HIGH_NIBBLE_SHIFT = 4
    private const val LOW_NIBBLE_MASK = 0x0F
}
