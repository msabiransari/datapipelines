package co.datapipelines.locale

import co.datapipelines.typesystem.LogicalType
import java.math.BigDecimal

/** Reads the exact number in a numeric field's canonical value; any other value raises [PresentationValueMismatch]. */
internal object WireNumbers {
    /** The characters of the longest 64-bit integer: 19 digits and a minus. */
    private const val INT64_LENGTH = 20
    private val DECIMAL_TEXT = Regex("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?")

    fun read(
        field: DisplayField,
        value: CanonicalValue,
    ): BigDecimal =
        when (field.type) {
            LogicalType.INTEGER -> int32(value)
            LogicalType.BIGINTEGER -> int64(value)
            LogicalType.DECIMAL -> if (field.scale == null) approximate(value) else exact(value)
            LogicalType.BIGDECIMAL -> decimal(value)
            else -> error("${field.type} is not a number")
        } ?: throw PresentationValueMismatch("The value is not a canonical ${field.type}")

    private fun int32(value: CanonicalValue): BigDecimal? =
        (value as? CanonicalValue.Integral)
            ?.value
            ?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }
            ?.toBigDecimal()

    /** Reads the text of a 64-bit integer. Its length is held first, so that no longer text is parsed. */
    private fun int64(value: CanonicalValue): BigDecimal? =
        text(value)?.takeIf { it.length <= INT64_LENGTH }?.let { text ->
            text.toLongOrNull()?.takeIf { it.toString() == text }?.toBigDecimal()
        }

    private fun exact(value: CanonicalValue): BigDecimal? = (value as? CanonicalValue.Exact)?.value

    /** Reads the shortest decimal that names the double, which is the number the wire carries. */
    private fun approximate(value: CanonicalValue): BigDecimal? =
        (value as? CanonicalValue.Approximate)?.value?.takeIf { it.isFinite() }?.let { BigDecimal.valueOf(it) }

    /** Reads a plain decimal text: one the wire writes for the number it names, which has no minus on a zero. */
    private fun decimal(value: CanonicalValue): BigDecimal? =
        text(value)?.takeIf { DECIMAL_TEXT.matches(it) }?.let { text ->
            NumericLimit.requireText(text)
            BigDecimal(text).takeIf { it.toPlainString() == text }
        }

    private fun text(value: CanonicalValue): String? = (value as? CanonicalValue.Text)?.value
}
