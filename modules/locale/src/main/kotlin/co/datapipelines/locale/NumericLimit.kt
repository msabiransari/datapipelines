package co.datapipelines.locale

import java.math.BigDecimal
import java.math.RoundingMode

/**
 * The most digits a number may have, written out plainly: the zero before a decimal point and padded zeros
 * count; a sign, a separator and a currency do not.
 */
const val MAX_NUMERIC_DIGITS = 1024

/**
 * Holds a number to [MAX_NUMERIC_DIGITS] before its digits are written out, so that neither a huge exponent nor
 * a huge scale allocates anything. What it refuses raises [PresentationLimitExceeded].
 */
internal object NumericLimit {
    /** [value] with [scale] fraction digits, rounded to the even neighbour on a tie. */
    fun rounded(
        value: BigDecimal,
        scale: Int,
    ): BigDecimal {
        hold(integerDigits(value) + value.scale().coerceAtLeast(0))
        hold(integerDigits(value) + scale)
        // Rounding can carry into one digit more (9.99 to 10.0), but only where it has dropped at least one.
        return value.setScale(scale, RoundingMode.HALF_EVEN)
    }

    /** Holds the digits of [text], the plain decimal text of a number, before they are parsed. */
    fun requireText(text: String) = hold(text.count { it in '0'..'9' }.toLong())

    /** Holds a number of fraction digits that no number could be shown with. */
    fun requireScale(scale: Int) = hold(scale + 1L)

    // Long throughout: a precision less a negative scale passes Int.MAX_VALUE.
    private fun integerDigits(value: BigDecimal): Long =
        if (value.signum() == 0) 1 else (value.precision().toLong() - value.scale()).coerceAtLeast(1)

    private fun hold(digits: Long) {
        if (digits > MAX_NUMERIC_DIGITS) throw PresentationLimitExceeded()
    }
}
