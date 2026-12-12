package co.datapipelines.locale

import co.datapipelines.locale.PluralCategory.FEW
import co.datapipelines.locale.PluralCategory.MANY
import co.datapipelines.locale.PluralCategory.ONE
import co.datapipelines.locale.PluralCategory.OTHER
import co.datapipelines.locale.PluralCategory.TWO
import co.datapipelines.locale.PluralCategory.ZERO

/** A grammatical number. [wire] is its member name in a pack's plural message. */
internal enum class PluralCategory(
    val wire: String,
) {
    ZERO("zero"),
    ONE("one"),
    TWO("two"),
    FEW("few"),
    MANY("many"),
    OTHER("other"),
}

/** The cardinal rule of a language, for nonnegative integral counts. [categories] are all the ones it can select. */
internal enum class PluralRule(
    val categories: Set<PluralCategory>,
) {
    ENGLISH(setOf(ONE, OTHER)) {
        override fun select(count: Long): PluralCategory = if (count == 1L) ONE else OTHER
    },
    ARABIC(PluralCategory.entries.toSet()) {
        override fun select(count: Long): PluralCategory =
            when {
                count == 0L -> ZERO
                count == 1L -> ONE
                count == 2L -> TWO
                count % HUNDRED in FEW_REMAINDERS -> FEW
                count % HUNDRED in MANY_REMAINDERS -> MANY
                else -> OTHER
            }
    },
    ;

    abstract fun select(count: Long): PluralCategory

    private companion object {
        const val HUNDRED = 100L
        val FEW_REMAINDERS = 3L..10L
        val MANY_REMAINDERS = 11L..99L
    }
}
