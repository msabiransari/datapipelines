package co.datapipelines.pages.internal

import co.datapipelines.pages.PagesField
import co.datapipelines.pages.PagesType
import co.datapipelines.pages.PagesValue
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

/**
 * Reads DP wire values of a declared type (type-system.md §3.5): numbers for INTEGER and DECIMAL, canonical
 * strings for BIGINTEGER, BIGDECIMAL and the temporal types. Every refusal is a plain reason; the value is never
 * quoted back.
 */
internal object WireValues {
    private val INTEGER_TEXT = Regex("-?(0|[1-9][0-9]*)")
    private val DECIMAL_TEXT = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?")
    private val INT_RANGE = Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()
    private val DATE_TEXT = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")
    private val TIME_TEXT = Regex("[0-9]{2}:[0-9]{2}:[0-9]{2}(\\.[0-9]{1,6})?")
    private val INSTANT_TEXT = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(\\.[0-9]{1,6})?Z")

    /** Either the typed value or the reason it is not one. */
    sealed interface Read {
        data class Value(
            val value: PagesValue?,
        ) : Read

        data class Refused(
            val reason: String,
        ) : Read
    }

    /** Reads [raw] as a value of [field], applying nullability, bounds, choices and length. */
    fun read(
        field: PagesField,
        raw: Any?,
    ): Read {
        if (raw == null) return if (field.nullable) Read.Value(null) else Read.Refused("Must not be null")
        val value = scalar(field, raw) ?: return Read.Refused("Must be a ${field.type.wire} in its wire form")
        val refusal = constraints(field, value)
        return if (refusal == null) Read.Value(value) else Read.Refused(refusal)
    }

    /** Reads [raw] as a value of [type] alone, without constraints. */
    fun scalar(
        field: PagesField,
        raw: Any,
    ): PagesValue? =
        when (field.type) {
            PagesType.BOOLEAN -> (raw as? Boolean)?.let { PagesValue.Bool(it) }
            PagesType.INTEGER -> integral(raw)?.takeIf { it in INT_RANGE }?.let { PagesValue.Integral(it) }
            PagesType.DECIMAL -> decimal(field, raw)
            else -> (raw as? String)?.takeIf { textual(field.type, it) }?.let { PagesValue.Text(it) }
        }

    /** Whether [text] is the wire form of a string-carried [type]. */
    private fun textual(
        type: PagesType,
        text: String,
    ): Boolean =
        when (type) {
            PagesType.BIGINTEGER -> bigInteger(text)
            PagesType.BIGDECIMAL -> DECIMAL_TEXT.matches(text)
            PagesType.STRING -> true
            PagesType.DATE -> temporal(text, DATE_TEXT) { LocalDate.parse(it) }
            PagesType.TIME -> temporal(text, TIME_TEXT) { LocalTime.parse(it) }
            PagesType.TIMESTAMP -> temporal(text, INSTANT_TEXT) { instant(it) }
            PagesType.BOOLEAN, PagesType.INTEGER, PagesType.DECIMAL -> false
        }

    /** The value as an exact number, for bounds and precision; null for a non-numeric value. */
    fun number(value: PagesValue): BigDecimal? =
        when (value) {
            is PagesValue.Integral -> BigDecimal.valueOf(value.value)
            is PagesValue.Exact -> value.value
            is PagesValue.Approximate -> BigDecimal.valueOf(value.value)
            is PagesValue.Text -> if (DECIMAL_TEXT.matches(value.value)) BigDecimal(value.value) else null
            is PagesValue.Bool -> null
        }

    /** The value as the JSON-compatible wire object, for canonical byte counting. */
    fun wire(value: PagesValue?): Any? =
        when (value) {
            null -> null
            is PagesValue.Bool -> value.value
            is PagesValue.Integral -> value.value
            is PagesValue.Approximate -> BigDecimal.valueOf(value.value)
            is PagesValue.Exact -> value.value
            is PagesValue.Text -> value.value
        }

    private fun decimal(
        field: PagesField,
        raw: Any,
    ): PagesValue? {
        val number =
            when (raw) {
                is Long -> BigDecimal.valueOf(raw)
                is BigInteger -> BigDecimal(raw)
                is BigDecimal -> raw
                else -> return null
            }
        return if (field.scale == null) PagesValue.Approximate(number.toDouble()) else PagesValue.Exact(number)
    }

    private fun constraints(
        field: PagesField,
        value: PagesValue,
    ): String? {
        val text = (value as? PagesValue.Text)?.value
        if (field.type == PagesType.STRING && text != null) return textRefusal(field, text)
        val number = number(value).takeIf { field.type.numeric } ?: return null
        return numberRefusal(field, number)
    }

    private fun textRefusal(
        field: PagesField,
        text: String,
    ): String? =
        when {
            text.codePointLength() > (field.maxLength ?: DEFAULT_MAX_LENGTH) -> "Is longer than its maximum length"
            field.choices != null && text !in field.choices -> "Is not one of the choices"
            else -> null
        }

    private fun numberRefusal(
        field: PagesField,
        number: BigDecimal,
    ): String? =
        when {
            !digitsFit(field, number) -> {
                "Does not fit the declared precision and scale"
            }

            field.min?.let(::number)?.let { number < it } == true -> {
                "Is below the minimum"
            }

            field.max?.let(::number)?.let { number > it } == true -> {
                "Is above the maximum"
            }

            else -> {
                null
            }
        }

    private fun digitsFit(
        field: PagesField,
        number: BigDecimal,
    ): Boolean {
        val precision = field.precision ?: return true
        val scale = field.scale ?: 0
        val stripped = number.stripTrailingZeros()
        val fraction = stripped.scale().coerceAtLeast(0)
        val whole = (stripped.precision() - stripped.scale()).coerceAtLeast(0)
        return fraction <= scale && whole <= precision - scale
    }

    private fun bigInteger(text: String): Boolean = INTEGER_TEXT.matches(text) && BigInteger(text).bitLength() < Long.SIZE_BITS

    private fun temporal(
        text: String,
        grammar: Regex,
        parse: (String) -> Unit,
    ): Boolean =
        grammar.matches(text) &&
            try {
                parse(text)
                true
            } catch (_: DateTimeParseException) {
                false
            }

    private fun instant(text: String) {
        Instant.from(DateTimeFormatter.ISO_INSTANT.parse(text))
    }

    /** The default maximum length of a STRING field in code points. */
    const val DEFAULT_MAX_LENGTH: Int = 4_000

    /** The ceiling of a declared maximum length. */
    const val MAX_LENGTH_CEILING: Int = 16_384
}

internal val PagesType.numeric: Boolean
    get() = this in setOf(PagesType.INTEGER, PagesType.BIGINTEGER, PagesType.DECIMAL, PagesType.BIGDECIMAL)
