package co.datapipelines.locale

import java.math.BigDecimal
import java.text.DecimalFormat
import java.text.NumberFormat
import java.util.Currency
import java.util.Locale

/**
 * Writes numbers the way [locale] does. A NumberFormat is mutable, so each call makes its own, for that locale
 * and never the JVM's default.
 */
internal class NumberText(
    private val locale: Locale,
) {
    /** [value], grouped, with all of its fraction digits. */
    fun grouped(value: BigDecimal): String = NumberFormat.getNumberInstance(locale).withScale(value.scale()).format(value)

    /**
     * An [amount] of [currency], with all of its fraction digits. The [designator] stands where the locale puts a
     * currency, inside the affixes, spacing, sign and direction marks the locale gives it.
     */
    fun money(
        amount: BigDecimal,
        currency: Currency,
        designator: String,
    ): String {
        val format = NumberFormat.getCurrencyInstance(locale) as DecimalFormat
        val symbols = format.decimalFormatSymbols
        symbols.currency = currency
        symbols.currencySymbol = designator
        format.decimalFormatSymbols = symbols
        return format.withScale(amount.scale()).format(amount)
    }

    private fun NumberFormat.withScale(scale: Int): NumberFormat =
        apply {
            minimumFractionDigits = scale
            maximumFractionDigits = scale
        }
}
