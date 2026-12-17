package co.datapipelines.application.promotion

import co.datapipelines.application.promotion.CanonicalLimitException.Bound
import co.datapipelines.dependencies.CodecLimits
import co.datapipelines.dependencies.PortableDigests
import co.datapipelines.pipeline.release.Utf8Bytes
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import java.io.ByteArrayOutputStream
import java.math.BigDecimal
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.HexFormat

/**
 * Bounded canonical JSON encoder and SHA-256 digest engine for promotion transport v1 (#1291 A1, consumed by #1297).
 *
 * Rules:
 * - Object keys sorted in unsigned UTF-8 byte order ([Utf8Bytes]), zero whitespace.
 * - Exact strings with minimal JSON escaping (`\"`, `\\`, `\b`, `\f`, `\n`, `\r`, `\t`, `\u00xx` for other controls
 *   `0x00..0x1F`, raw UTF-8 for valid non-ASCII code points; lone surrogates rejected).
 * - Finite base-ten numbers in plain form without redundant zeros (`3.10` -> `3.1`, `1e3` -> `1000`), negative zero
 *   normalized to `0`. Enforces [Limits.maxNumericDigits] BEFORE expanding via [BigDecimal.toPlainString].
 * - Enforces [Limits.maxDepth] and [Limits.maxBytes] during serialization before allocating unbounded buffers.
 * - Every refusal is a [CanonicalLimitException] naming the bound.
 */
object PromotionCanonicalJson {
    data class Limits(
        val maxBytes: Int = CodecLimits.DEFAULT_MAX_BYTES,
        val maxDepth: Int = CodecLimits.DEFAULT_MAX_DEPTH,
        val maxNumericDigits: Int = DEFAULT_MAX_NUMERIC_DIGITS,
    ) {
        init {
            require(maxBytes > 0) { "maxBytes must be positive, got $maxBytes" }
            require(maxDepth > 0) { "maxDepth must be positive, got $maxDepth" }
            require(maxNumericDigits > 0) { "maxNumericDigits must be positive, got $maxNumericDigits" }
        }

        companion object {
            const val DEFAULT_MAX_NUMERIC_DIGITS = 1024
            val DEFAULT = Limits()
        }
    }

    /** Encodes [node] into bounded canonical UTF-8 JSON bytes. */
    fun encode(
        node: JsonNode,
        limits: Limits = Limits.DEFAULT,
    ): ByteArray {
        val out = BoundedWriter(limits.maxBytes)
        writeNode(node, depth = 0, limits = limits, out = out)
        return out.toByteArray()
    }

    /** Computes lowercase 64-hex SHA-256 of canonicalized [node]. */
    fun sha256Hex(
        node: JsonNode,
        limits: Limits = Limits.DEFAULT,
    ): String = PortableDigests.sha256Hex(encode(node, limits))

    /**
     * Computes `payload_sha256` for one envelope v1 data push: canonical SHA-256 over the complete push object
     * excluding `payload_sha256` itself.
     */
    fun payloadSha256(
        push: ObjectNode,
        limits: Limits = Limits.DEFAULT,
    ): String {
        val stripped = push.deepCopy()
        stripped.remove(FIELD_PAYLOAD_SHA256)
        return sha256Hex(stripped, limits)
    }

    /**
     * Computes `plan_sha256` over the ordered array of data push objects excluding both `plan_sha256` and
     * `payload_sha256` from each step object. [limits] bound ONE step, never the plan: the steps' canonical bytes are fed
     * into one digest as the canonical array, so the digest is that of the whole array and no buffer holds it.
     */
    fun planSha256(
        pushes: List<ObjectNode>,
        limits: Limits = Limits.DEFAULT,
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update('['.code.toByte())
        pushes.forEachIndexed { idx, push ->
            if (idx > 0) digest.update(','.code.toByte())
            val stripped = push.deepCopy()
            stripped.remove(FIELD_PLAN_SHA256)
            stripped.remove(FIELD_PAYLOAD_SHA256)
            digest.update(encode(stripped, limits))
        }
        digest.update(']'.code.toByte())
        return HexFormat.of().formatHex(digest.digest())
    }

    private fun writeNode(
        node: JsonNode,
        depth: Int,
        limits: Limits,
        out: BoundedWriter,
    ) {
        when {
            node.isNull || node.isMissingNode -> out.writeAscii("null")
            node.isBoolean -> out.writeAscii(if (node.booleanValue()) "true" else "false")
            node.isNumber -> writeNumber(node, limits, out)
            node.isTextual -> writeString(node.textValue(), out)
            node.isArray -> writeArray(node, depth + 1, limits, out)
            node.isObject -> writeObject(node, depth + 1, limits, out)
            else -> throw unsupported("unsupported JSON node type: ${node.nodeType}")
        }
    }

    private fun writeObject(
        node: JsonNode,
        nextDepth: Int,
        limits: Limits,
        out: BoundedWriter,
    ) {
        requireDepth(nextDepth, limits)
        val entries = ArrayList<Map.Entry<String, JsonNode>>(node.size())
        node.properties().forEach { entries += it }
        entries.sortWith { a, b -> Utf8Bytes.compare(a.key, b.key) }
        out.writeByte('{'.code)
        entries.forEachIndexed { idx, (key, value) ->
            if (idx > 0) out.writeByte(','.code)
            writeString(key, out)
            out.writeByte(':'.code)
            writeNode(value, nextDepth, limits, out)
        }
        out.writeByte('}'.code)
    }

    private fun writeArray(
        node: JsonNode,
        nextDepth: Int,
        limits: Limits,
        out: BoundedWriter,
    ) {
        requireDepth(nextDepth, limits)
        out.writeByte('['.code)
        for (i in 0 until node.size()) {
            if (i > 0) out.writeByte(','.code)
            writeNode(node.get(i), nextDepth, limits, out)
        }
        out.writeByte(']'.code)
    }

    private fun requireDepth(
        nextDepth: Int,
        limits: Limits,
    ) {
        if (nextDepth > limits.maxDepth) {
            throw CanonicalLimitException(Bound.DEPTH, limits.maxDepth, "canonical JSON depth exceeds limit (${limits.maxDepth})")
        }
    }

    private fun unsupported(message: String) = CanonicalLimitException(Bound.NODE, null, message)

    private fun unpairedSurrogate() = CanonicalLimitException(Bound.SURROGATE, null, "unpaired surrogate in JSON string")

    private fun writeNumber(
        node: JsonNode,
        limits: Limits,
        out: BoundedWriter,
    ) {
        if (node.isDouble || node.isFloat) {
            val d = node.doubleValue()
            if (!d.isFinite()) throw unsupported("non-finite JSON number rejected")
        }
        val decimal =
            if (node.isBigDecimal) {
                node.decimalValue()
            } else if (node.isIntegralNumber) {
                BigDecimal(node.bigIntegerValue())
            } else {
                BigDecimal(node.asText())
            }
        if (decimal.compareTo(BigDecimal.ZERO) == 0) {
            out.writeByte('0'.code)
            return
        }
        val stripped = decimal.stripTrailingZeros()
        val scale = stripped.scale()
        val precision = stripped.precision()
        val expandedDigits =
            when {
                scale <= 0 -> precision.toLong() - scale.toLong()
                scale >= precision -> scale.toLong() + 2L
                else -> precision.toLong() + 1L
            }
        if (expandedDigits > limits.maxNumericDigits.toLong()) {
            throw CanonicalLimitException(
                Bound.DIGITS,
                limits.maxNumericDigits,
                "numeric expansion ($expandedDigits digits) exceeds limit (${limits.maxNumericDigits})",
            )
        }
        out.writeAscii(stripped.toPlainString())
    }

    private fun writeString(
        value: String,
        out: BoundedWriter,
    ) {
        out.writeByte('"'.code)
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            when {
                ch == '"' -> {
                    out.writeAscii("\\\"")
                    i++
                }

                ch == '\\' -> {
                    out.writeAscii("\\\\")
                    i++
                }

                ch == '\b' -> {
                    out.writeAscii("\\b")
                    i++
                }

                ch == '\u000C' -> {
                    out.writeAscii("\\f")
                    i++
                }

                ch == '\n' -> {
                    out.writeAscii("\\n")
                    i++
                }

                ch == '\r' -> {
                    out.writeAscii("\\r")
                    i++
                }

                ch == '\t' -> {
                    out.writeAscii("\\t")
                    i++
                }

                ch.code < CONTROL_LIMIT -> {
                    out.writeAscii(String.format(java.util.Locale.ROOT, "\\u%04x", ch.code))
                    i++
                }

                Character.isHighSurrogate(ch) -> {
                    if (i + 1 >= value.length || !Character.isLowSurrogate(value[i + 1])) throw unpairedSurrogate()
                    out.writeUtf8(value.substring(i, i + 2))
                    i += 2
                }

                Character.isLowSurrogate(ch) -> {
                    throw unpairedSurrogate()
                }

                else -> {
                    out.writeUtf8(ch.toString())
                    i++
                }
            }
        }
        out.writeByte('"'.code)
    }

    private class BoundedWriter(
        private val maxBytes: Int,
    ) {
        private val buffer = ByteArrayOutputStream()

        fun writeByte(b: Int) {
            requireRoom(1)
            buffer.write(b)
        }

        fun writeAscii(text: String) {
            val bytes = text.toByteArray(StandardCharsets.US_ASCII)
            requireRoom(bytes.size)
            buffer.write(bytes)
        }

        fun writeUtf8(text: String) {
            val bytes = text.toByteArray(StandardCharsets.UTF_8)
            requireRoom(bytes.size)
            buffer.write(bytes)
        }

        fun toByteArray(): ByteArray = buffer.toByteArray()

        private fun requireRoom(added: Int) {
            if (buffer.size().toLong() + added > maxBytes) {
                throw CanonicalLimitException(Bound.BYTES, maxBytes, "canonical JSON exceeds byte limit ($maxBytes)")
            }
        }
    }

    private const val CONTROL_LIMIT = 0x20
    private const val FIELD_PLAN_SHA256 = "plan_sha256"
    private const val FIELD_PAYLOAD_SHA256 = "payload_sha256"
}
