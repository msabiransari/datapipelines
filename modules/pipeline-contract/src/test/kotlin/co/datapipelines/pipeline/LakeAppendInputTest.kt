package co.datapipelines.pipeline

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test

/**
 * The scan order text every lake writer appends to its query (#968 D1, round 2 correction C1, #971 design record
 * 2026-12-11 R1): each key's exact rendering, the bounds that hold before any text is built, and the one key shape a
 * [LakeOrderKey] refuses. Pure: no engine. The engine behaviour of the rendered text is proven where it runs
 * (`ParquetAppendWriterOrderedIntegrationTest`, `CompactionRewriteIntegrationTest` in the lake module).
 */
class LakeAppendInputTest {
    @Test
    fun `no key is arrival order and renders nothing`() {
        LakeAppendInput.orderByClause(emptyList(), 3) shouldBe ""
    }

    @Test
    fun `each key kind renders its exact text, most significant first, a floating key as two terms`() {
        val keys =
            listOf(
                LakeOrderKey(2),
                LakeOrderKey(5, binaryText = true),
                LakeOrderKey(1, signedZeroTieBreak = true),
                LakeOrderKey(7),
            )
        LakeAppendInput.orderByClause(keys, 7) shouldBe
            " ORDER BY 2 ASC NULLS FIRST, #5 COLLATE \"binary\" ASC NULLS FIRST, " +
            "#1 ASC NULLS FIRST, (#1 = 0.0 AND NOT signbit(#1)) ASC, 7 ASC NULLS FIRST"
    }

    @Test
    fun `four floating keys fit the four-key bound, the tie-breaker takes no key slot`() {
        val keys = (1..LakeAppendInput.MAX_ORDER_POSITIONS).map { LakeOrderKey(it, signedZeroTieBreak = true) }
        LakeAppendInput.orderByClause(keys, LakeAppendInput.MAX_ORDER_POSITIONS) shouldBe
            " ORDER BY #1 ASC NULLS FIRST, (#1 = 0.0 AND NOT signbit(#1)) ASC, #2 ASC NULLS FIRST, (#2 = 0.0 AND NOT signbit(#2)) ASC, " +
            "#3 ASC NULLS FIRST, (#3 = 0.0 AND NOT signbit(#3)) ASC, #4 ASC NULLS FIRST, (#4 = 0.0 AND NOT signbit(#4)) ASC"
    }

    @Test
    fun `a position outside the relation is refused, for every key kind`() {
        listOf(0, 4).forEach { position ->
            listOf(
                LakeOrderKey(position),
                LakeOrderKey(position, binaryText = true),
                LakeOrderKey(position, signedZeroTieBreak = true),
            ).forEach { key ->
                withClue("$key against 3 columns") {
                    shouldThrow<IllegalArgumentException> { LakeAppendInput.orderByClause(listOf(key), 3) }
                        .message shouldContain "outside the relation's 3 columns"
                }
            }
        }
    }

    @Test
    fun `a repeated position is refused, also across key kinds`() {
        shouldThrow<IllegalArgumentException> {
            LakeAppendInput.orderByClause(listOf(LakeOrderKey(2), LakeOrderKey(2, signedZeroTieBreak = true)), 3)
        }.message shouldContain "repeat a position"
    }

    @Test
    fun `five keys are refused`() {
        val keys = (1..LakeAppendInput.MAX_ORDER_POSITIONS + 1).map { LakeOrderKey(it, signedZeroTieBreak = it % 2 == 0) }
        shouldThrow<IllegalArgumentException> { LakeAppendInput.orderByClause(keys, keys.size) }
            .message shouldContain "at most ${LakeAppendInput.MAX_ORDER_POSITIONS} columns, not ${keys.size}"
    }

    @Test
    fun `a key cannot be both binary text and floating-point`() {
        shouldThrow<IllegalArgumentException> { LakeOrderKey(1, binaryText = true, signedZeroTieBreak = true) }
            .message shouldBe "A sort key cannot be both binary text and floating-point."
    }
}
