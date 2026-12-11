package co.datapipelines.locale

import co.datapipelines.locale.PluralCategory.FEW
import co.datapipelines.locale.PluralCategory.MANY
import co.datapipelines.locale.PluralCategory.ONE
import co.datapipelines.locale.PluralCategory.OTHER
import co.datapipelines.locale.PluralCategory.TWO
import co.datapipelines.locale.PluralCategory.ZERO
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class PluralRuleTest {
    @Test
    fun `English uses one for exactly 1 and other for every other count`() {
        COUNTS.associateWith { PluralRule.ENGLISH.select(it) } shouldBe COUNTS.associateWith { if (it == 1L) ONE else OTHER }
        PluralRule.ENGLISH.categories shouldContainExactlyInAnyOrder listOf(ONE, OTHER)
    }

    @Test
    fun `Arabic has a form for 0, 1 and 2, then reads the last two digits`() {
        COUNTS.associateWith { PluralRule.ARABIC.select(it) } shouldBe
            mapOf(
                0L to ZERO,
                1L to ONE,
                2L to TWO,
                3L to FEW,
                10L to FEW,
                11L to MANY,
                99L to MANY,
                100L to OTHER,
                101L to OTHER,
                102L to OTHER,
                103L to FEW,
                110L to FEW,
                111L to MANY,
                199L to MANY,
                200L to OTHER,
                Long.MAX_VALUE to FEW,
            )
        PluralRule.ARABIC.categories shouldContainExactlyInAnyOrder listOf(ZERO, ONE, TWO, FEW, MANY, OTHER)
    }

    private companion object {
        // Long.MAX_VALUE ends in 07.
        val COUNTS = listOf(0L, 1L, 2L, 3L, 10L, 11L, 99L, 100L, 101L, 102L, 103L, 110L, 111L, 199L, 200L, Long.MAX_VALUE)
    }
}
