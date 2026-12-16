package co.datapipelines.executor

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime

/**
 * #1288 A.3 — the version 1 bytes. Every expected value was computed by a separate program written from the rules
 * (length-framed typed values, big-endian `u32`, keys by unsigned UTF-8 bytes), never by this encoder, so an edit that
 * changes the bytes of an existing version is red here.
 */
class ResultIdentityEncoderTest {
    private data class Vector(
        val name: String,
        val fields: Map<String, IdentityValue>,
        val bytesAfterHeader: String,
        val digest: String,
    )

    private val vectors =
        listOf(
            Vector(
                "empty",
                emptyMap(),
                "000000036d61700000000400000000",
                "6dcb7deb0dc326d54e74c3a4af72f13c8cb7bfc147f8ab136f3d6731ffc686a6",
            ),
            Vector(
                "absent",
                mapOf("a" to IdentityValue.Absent),
                "000000036d61700000001700000001000000016100000006616273656e7400000000",
                "342a7ee58768840c3698ca743f97aedde63d69ba38f8e6cd3a917bc6c28a890f",
            ),
            Vector(
                "null",
                mapOf("a" to IdentityValue.Null),
                "000000036d617000000015000000010000000161000000046e756c6c00000000",
                "0c219553b72d8b29b8123d9a3b89e53bdd950614151442ac76dddf7716be0e63",
            ),
            Vector(
                "text",
                mapOf("a" to IdentityValue.Text("é1")),
                "000000036d617000000018000000010000000161000000047465787400000003c3a931",
                "b40e0244c56b420737df31db3c5330b6377f23eb092dc50d83b27056cd314220",
            ),
            Vector(
                "integer",
                mapOf("a" to IdentityValue.of(-42)),
                "000000036d61700000001b00000001000000016100000007696e7465676572000000032d3432",
                "961048015f16e83425a661f66ee3a25e1b3fba5022fb4fbd556e6113aa28ca9a",
            ),
            Vector(
                "decimal",
                mapOf("a" to IdentityValue.Decimal(BigDecimal("1.500"), "bigdecimal:18:2")),
                "000000036d61700000003200000001000000016100000007646563696d616c0000001a0000000f626967646563696d616c3a" +
                    "31383a3200000003312e35",
                "bb003041097a5e3a2b5868b60a613f34d51f4b15b95c0263ee255420d08647b1",
            ),
            Vector(
                "instant",
                mapOf("a" to IdentityValue.Timestamp(Instant.parse("2026-12-15T10:00:00Z"))),
                "000000036d61700000002c00000001000000016100000007696e7374616e7400000014323032362d31322d31355431303a30" +
                    "303a30305a",
                "5e26adff1f1fc3952994520b013ca076512875c15c56a18cb5961f902fa34891",
            ),
            Vector(
                "boolean",
                mapOf("a" to IdentityValue.Bool(true)),
                "000000036d61700000001900000001000000016100000007626f6f6c65616e0000000101",
                "c45cb842192ecc0042415e931137113a2b571483e5cfb59d3e0b4a98b436a5ea",
            ),
            Vector(
                "list",
                mapOf("a" to IdentityValue.texts(listOf("b", "a"))),
                "000000036d617000000033000000010000000161000000046c6973740000001e000000020000000474657874000000016200" +
                    "000004746578740000000161",
                "36106ff8d67dbd860aa2a36d2093acf4e8c79e697a3d304bd458ee6a3b15b10b",
            ),
            Vector(
                "keys",
                mapOf("\uD800\uDC00" to IdentityValue.of(1), "\uFFFF" to IdentityValue.of(2)),
                "000000036d6170000000330000000200000003efbfbf00000007696e7465676572000000013200000004f090808000000007" +
                    "696e74656765720000000131",
                "936c73879f4555e163d70abea88ae070c66d5eb6aebe92a634ad586d46de9d9f",
            ),
        )

    @Test
    fun `the input bytes and the digest of each type are the pinned ones`() {
        vectors.forEach { vector ->
            withClue(vector.name) {
                ResultIdentityEncoder.encode(vector.fields).hex() shouldBe HEADER + vector.bytesAfterHeader
                ResultIdentityEncoder.digest(vector.fields).hex shouldBe vector.digest
            }
        }
    }

    @Test
    fun `no two vectors share a digest, absent and null included`() {
        vectors.map { it.digest }.toSet().size shouldBe vectors.size
    }

    @Test
    fun `a map's build order never matters and a list's order always does`() {
        digestOf(IdentityValue.Entries(linkedMapOf("a" to ONE, "b" to TWO))) shouldBe
            digestOf(IdentityValue.Entries(linkedMapOf("b" to TWO, "a" to ONE)))
        digestOf(IdentityValue.texts(listOf("a", "b"))) shouldNotBe digestOf(IdentityValue.texts(listOf("b", "a")))
    }

    @Test
    fun `framing keeps neighbouring texts apart`() {
        digestOf(IdentityValue.texts(listOf("ab", "c"))) shouldNotBe digestOf(IdentityValue.texts(listOf("a", "bc")))
        digestOf(IdentityValue.Text("1")) shouldNotBe digestOf(ONE)
    }

    @Test
    fun `one decimal value of one declared type has one encoding, and the declared type is part of it`() {
        val plain = digestOf(IdentityValue.Decimal(BigDecimal("100"), MONEY))

        listOf("1E+2", "100.00", "1.0E2").forEach { digestOf(IdentityValue.Decimal(BigDecimal(it), MONEY)) shouldBe plain }
        digestOf(IdentityValue.Decimal(BigDecimal("0.00"), MONEY)) shouldBe digestOf(IdentityValue.Decimal(BigDecimal.ZERO, MONEY))
        digestOf(IdentityValue.Decimal(BigDecimal("100"), "bigdecimal:19:2")) shouldNotBe plain
    }

    @Test
    fun `runtime values encode by type, and an offset is only a way to write an instant`() {
        val instant = Instant.parse("2026-12-15T10:00:00Z")

        IdentityValue.ofRuntime(7) shouldBe IdentityValue.Integer(BigInteger.valueOf(7))
        IdentityValue.ofRuntime(7L) shouldBe IdentityValue.ofRuntime(BigInteger.valueOf(7))
        IdentityValue.ofRuntime(OffsetDateTime.parse("2026-12-15T12:00:00+02:00")) shouldBe IdentityValue.Timestamp(instant)
        IdentityValue.ofRuntime(LocalDate.parse("2026-12-15")) shouldBe IdentityValue.Calendar("date", "2026-12-15")
        IdentityValue.ofRuntime(LocalDateTime.parse("2026-12-15T10:00:00")) shouldNotBe IdentityValue.Timestamp(instant)
        IdentityValue.ofRuntime(listOf(null, true)) shouldBe IdentityValue.Sequence(listOf(IdentityValue.Null, IdentityValue.Bool(true)))
    }

    @Test
    fun `a value with no single encoding is refused, never approximated`() {
        listOf<Any>(1.5, 1.5f, byteArrayOf(1), Any(), mapOf(1 to "a")).forEach { value ->
            withClue(value.javaClass.simpleName) {
                shouldThrow<UnsupportedIdentityValueException> { IdentityValue.ofRuntime(value) }
            }
        }
        shouldThrow<UnsupportedIdentityValueException> { digestOf(IdentityValue.Text("\uD800")) }
    }

    private fun digestOf(value: IdentityValue) = ResultIdentityEncoder.digest(mapOf("v" to value))

    private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }

    private companion object {
        /** `u32` 18, `dp.result.identity`, `u32` version 1. */
        const val HEADER = "0000001264702e726573756c742e6964656e7469747900000001"
        const val MONEY = "bigdecimal:18:2"
        val ONE = IdentityValue.of(1)
        val TWO = IdentityValue.of(2)
    }
}
