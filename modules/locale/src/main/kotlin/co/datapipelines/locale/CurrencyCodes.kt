package co.datapipelines.locale

import java.util.Currency

/** The one rule for a currency code, whoever wrote it: three capital ASCII letters the JDK knows, with a minor unit. */
internal object CurrencyCodes {
    private val SHAPE = Regex("[A-Z]{3}")

    /** The currency of [code], read exactly as it is written, or null when it names none. */
    fun currencyOrNull(code: String): Currency? =
        try {
            if (SHAPE.matches(code)) Currency.getInstance(code).takeIf(::hasMinorUnit) else null
        } catch (ignored: IllegalArgumentException) {
            null
        }

    /** False for the codes ISO 4217 gives no minor unit, such as `XXX` and the precious metals. */
    fun hasMinorUnit(currency: Currency): Boolean = currency.defaultFractionDigits >= 0
}
