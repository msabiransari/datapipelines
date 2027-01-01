package co.datapipelines.components

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.Writer

/** Raised by [BoundedUtf8Writer] at the first byte past its limit. An [IOException], so a template engine passes it up. */
internal class ResponseOverflow : IOException("The rendered response exceeds its byte limit")

/**
 * Counts the UTF-8 bytes of what a template writes, as it writes them, and refuses the first byte past [limit]. With
 * [keep] false it counts only (a canonical measurement); otherwise it also holds the encoded bytes, which the caller
 * discards on failure. A lone surrogate is encoded as `?`, the encoder's replacement.
 */
internal class BoundedUtf8Writer(
    private val limit: Long,
    private val keep: Boolean,
) : Writer() {
    private val buffer = ByteArrayOutputStream()
    private var high: Char? = null

    /** The UTF-8 bytes counted so far. */
    var count: Long = 0
        private set

    /** The bytes held; empty when [keep] is false. */
    fun bytes(): ByteArray = buffer.toByteArray()

    override fun write(
        cbuf: CharArray,
        off: Int,
        len: Int,
    ) {
        for (i in off until off + len) put(cbuf[i])
    }

    override fun write(str: String) {
        for (ch in str) put(ch)
    }

    override fun flush() = Unit

    override fun close() {
        high?.let { emit(byteArrayOf('?'.code.toByte())) }
        high = null
    }

    private fun put(ch: Char) {
        val pending = high
        if (pending != null) {
            high = null
            if (Character.isLowSurrogate(ch)) {
                emit(String(charArrayOf(pending, ch)).toByteArray(Charsets.UTF_8))
                return
            }
            emit(byteArrayOf('?'.code.toByte()))
        }
        when {
            Character.isHighSurrogate(ch) -> high = ch
            Character.isLowSurrogate(ch) -> emit(byteArrayOf('?'.code.toByte()))
            ch.code < ASCII -> emit(ch.code)
            else -> emit(ch.toString().toByteArray(Charsets.UTF_8))
        }
    }

    private fun emit(single: Int) {
        if (count + 1 > limit) throw ResponseOverflow()
        count += 1
        if (keep) buffer.write(single)
    }

    private fun emit(encoded: ByteArray) {
        if (count + encoded.size > limit) throw ResponseOverflow()
        count += encoded.size
        if (keep) buffer.write(encoded)
    }

    private companion object {
        const val ASCII = 0x80
    }
}
