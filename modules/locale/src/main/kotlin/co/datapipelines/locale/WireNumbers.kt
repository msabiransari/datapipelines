package co.datapipelines.locale

import co.datapipelines.typesystem.LogicalType
import java.math.BigDecimal

/** Reads the exact number in a numeric field's canonical value; any other value raises [PresentationValueMismatch]. */
internal object WireNumbers {
    private val INTEGER_TEXT = Regex("-?(?:0|[1-9][0-9]*)")
    private val DECIMAL_TEXT = Regex("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?")

    fun read(
        field: DisplayField,
        value: CanonicalValue,
    ): BigDecimal =
        when (field.type) {
            LogicalType.INTEGER -> int32(value)
            LogicalType.BIGINTEGER -> text(value, INTEGER_TEXT)
            LogicalType.DECIMAL -> if (field.scale == null) approximate(value) else exact(value)
            LogicalType.BIGDECIMAL -> text(value, DECIMAL_TEXT)
            else -> error("${field.type} is not a number")
        } ?: throw PresentationValueMismatch("The value is not a canonical ${field.type}")

    private fun int32(value: CanonicalValue): BigDecimal? =
        (value as? CanonicalValue.Integral)
            ?.value
            ?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }
            ?.toBigDecimal()

    private fun exact(value: CanonicalValue): BigDecimal? = (value as? CanonicalValue.Exact)?.value

    /** Reads the shortest decimal that names the double, which is the number the wire carries. */
    private fun approximate(value: CanonicalValue): BigDecimal? =
        (value as? CanonicalValue.Approximate)?.value?.takeIf { it.isFinite() }?.let { BigDecimal.valueOf(it) }

    private fun text(
        value: CanonicalValue,
        shape: Regex,
    ): BigDecimal? =
        (value as? CanonicalValue.Text)?.value?.takeIf { shape.matches(it) }?.let {
            NumericLimit.requireText(it)
            BigDecimal(it)
        }
}
