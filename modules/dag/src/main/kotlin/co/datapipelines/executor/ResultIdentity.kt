package co.datapipelines.executor

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.math.BigDecimal
import java.math.BigInteger
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.util.UUID

/** A value that has no single unambiguous version 1 encoding. Callers treat it as "not shareable", never as a guess. */
class UnsupportedIdentityValueException(
    message: String,
    cause: Throwable? = null,
) : IllegalArgumentException(message, cause)

/**
 * One typed value of a version 1 result identity (#1288).
 *
 * Every value is framed as `u32 length + type name`, then `u32 length + payload`; lengths and counts are big-endian
 * unsigned 32-bit. Two values of different types, or an [Absent] and a [Null], therefore never share their bytes.
 */
sealed interface IdentityValue {
    /** The caller did not send it and it has no default: not the same decision as an explicit null. */
    data object Absent : IdentityValue

    data object Null : IdentityValue

    data class Text(
        val value: String,
    ) : IdentityValue

    data class Integer(
        val value: BigInteger,
    ) : IdentityValue

    /** [logicalType] is the validated declared type (`decimal(12,2)`); `1.0` and `1.00` of one type are one value. */
    data class Decimal(
        val value: BigDecimal,
        val logicalType: String,
    ) : IdentityValue

    data class Timestamp(
        val value: Instant,
    ) : IdentityValue

    /** A calendar value with no zone: [type] is `date`, `time` or `local-timestamp`, [iso] its ISO-8601 text. */
    data class Calendar(
        val type: String,
        val iso: String,
    ) : IdentityValue

    data class Bool(
        val value: Boolean,
    ) : IdentityValue

    /** Order is part of the value: an ordering or an IN-list is not a set. */
    data class Sequence(
        val items: List<IdentityValue>,
    ) : IdentityValue

    /** Keys are sorted by their unsigned UTF-8 bytes when encoded, so a map's build order never matters. */
    data class Entries(
        val entries: Map<String, IdentityValue>,
    ) : IdentityValue

    companion object {
        fun of(value: String?): IdentityValue = value?.let(::Text) ?: Null

        fun of(value: UUID?): IdentityValue = of(value?.toString())

        fun of(value: Long): IdentityValue = Integer(BigInteger.valueOf(value))

        fun texts(values: List<String>): IdentityValue = Sequence(values.map(::Text))

        /**
         * The encoding of a validated runtime value. [logicalTypeOf] names a decimal's declared type.
         *
         * @throws UnsupportedIdentityValueException for a binary floating point value, whose decimal text is not the
         *   value the query compares with, and for any type this version does not define.
         */
        @Suppress("CyclomaticComplexMethod") // one branch per type of the pinned encoding; a split would hide the table
        fun ofRuntime(
            value: Any?,
            decimalType: String = "decimal",
        ): IdentityValue =
            when (value) {
                null -> {
                    Null
                }

                is IdentityValue -> {
                    value
                }

                is String -> {
                    Text(value)
                }

                is Boolean -> {
                    Bool(value)
                }

                is Byte, is Short, is Int, is Long -> {
                    Integer(BigInteger.valueOf((value as Number).toLong()))
                }

                is BigInteger -> {
                    Integer(value)
                }

                is BigDecimal -> {
                    Decimal(value, decimalType)
                }

                is UUID -> {
                    Text(value.toString())
                }

                is Instant -> {
                    Timestamp(value)
                }

                is OffsetDateTime -> {
                    Timestamp(value.toInstant())
                }

                is ZonedDateTime -> {
                    Timestamp(value.toInstant())
                }

                is LocalDate -> {
                    Calendar("date", value.toString())
                }

                is LocalTime -> {
                    Calendar("time", value.toString())
                }

                is LocalDateTime -> {
                    Calendar("local-timestamp", value.toString())
                }

                is List<*> -> {
                    Sequence(value.map { ofRuntime(it, decimalType) })
                }

                is Map<*, *> -> {
                    Entries(
                        value.entries.associate { (key, item) ->
                            val name = key as? String ?: throw UnsupportedIdentityValueException("a map key is not text")
                            name to ofRuntime(item, decimalType)
                        },
                    )
                }

                else -> {
                    throw UnsupportedIdentityValueException("no version 1 encoding for ${value.javaClass.simpleName}")
                }
            }
    }
}

/**
 * The version 1 identity of a reusable result: SHA-256 over length-framed typed bytes (#1288 A.3).
 *
 * The bytes are `u32 length + "dp.result.identity"`, the version as `u32`, then the fields as one [IdentityValue.Entries].
 * `ResultIdentityEncoderTest` pins the input bytes and the digests; changing either is a new version, never an edit.
 */
object ResultIdentityEncoder {
    const val FORMAT = "dp.result.identity"
    const val VERSION = 1

    fun digest(fields: Map<String, IdentityValue>): ResultDigest {
        val hash = MessageDigest.getInstance("SHA-256").digest(encode(fields))
        return ResultDigest(hash.joinToString("") { "%02x".format(it) })
    }

    /** The exact bytes [digest] hashes. */
    fun encode(fields: Map<String, IdentityValue>): ByteArray {
        val bytes = ByteArrayOutputStream()
        val out = DataOutputStream(bytes)
        out.framed(utf8(FORMAT))
        out.writeInt(VERSION)
        out.value(IdentityValue.Entries(fields))
        return bytes.toByteArray()
    }

    private fun DataOutputStream.framed(bytes: ByteArray) {
        writeInt(bytes.size)
        write(bytes)
    }

    private fun DataOutputStream.value(value: IdentityValue) {
        val (type, payload) =
            when (value) {
                IdentityValue.Absent -> "absent" to ByteArray(0)
                IdentityValue.Null -> "null" to ByteArray(0)
                is IdentityValue.Text -> "text" to utf8(value.value)
                is IdentityValue.Integer -> "integer" to utf8(value.value.toString())
                is IdentityValue.Decimal -> "decimal" to decimalPayload(value)
                is IdentityValue.Timestamp -> "instant" to utf8(value.value.toString())
                is IdentityValue.Calendar -> value.type to utf8(value.iso)
                is IdentityValue.Bool -> "boolean" to byteArrayOf(if (value.value) 1 else 0)
                is IdentityValue.Sequence -> "list" to sequencePayload(value)
                is IdentityValue.Entries -> "map" to entriesPayload(value)
            }
        framed(utf8(type))
        framed(payload)
    }

    private fun decimalPayload(value: IdentityValue.Decimal): ByteArray =
        payload {
            framed(utf8(value.logicalType))
            framed(utf8(plain(value.value)))
        }

    private fun plain(value: BigDecimal): String = if (value.signum() == 0) "0" else value.stripTrailingZeros().toPlainString()

    private fun sequencePayload(value: IdentityValue.Sequence): ByteArray =
        payload {
            writeInt(value.items.size)
            value.items.forEach { value(it) }
        }

    private fun entriesPayload(value: IdentityValue.Entries): ByteArray =
        payload {
            writeInt(value.entries.size)
            value.entries
                .map { (key, item) -> utf8(key) to item }
                .sortedWith { a, b -> java.util.Arrays.compareUnsigned(a.first, b.first) }
                .forEach { (key, item) ->
                    framed(key)
                    value(item)
                }
        }

    private fun payload(write: DataOutputStream.() -> Unit): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).write()
        return bytes.toByteArray()
    }

    /** Strict: an unpaired surrogate has no UTF-8 form, and replacing it would let two different texts collide. */
    private fun utf8(text: String): ByteArray {
        val encoder =
            StandardCharsets.UTF_8
                .newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            val buffer = encoder.encode(CharBuffer.wrap(text))
            ByteArray(buffer.remaining()).also(buffer::get)
        } catch (e: CharacterCodingException) {
            throw UnsupportedIdentityValueException("a text value is not valid Unicode (${e.javaClass.simpleName})", e)
        }
    }
}
