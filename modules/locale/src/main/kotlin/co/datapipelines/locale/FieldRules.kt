package co.datapipelines.locale

import co.datapipelines.typesystem.LogicalType

/** What a field's descriptor may ask for, in a deployment that has a currency of its own or has none. */
internal class FieldRules(
    private val hasDomestic: Boolean,
) {
    /** Everything about [field] that its shape and its rows do not decide. */
    fun check(field: DisplayField) {
        if (field.type == LogicalType.BINARY) refuse("A BINARY field has no text")
        checkNumeric(field)
        when (val display = field.display) {
            null -> Unit
            is DisplayPreset -> if (field.type !in display.types()) refuse("The preset '${display.wire}' does not fit a ${field.type}")
            is MoneyDescriptor -> checkMoney(field, display)
        }
        checkDisplayScale(field)
    }

    /** The field that a row-coded amount takes its currency from, in its [shape]. */
    fun checkSibling(
        field: DisplayField,
        shape: Map<String, DisplayField>,
    ) {
        val money = field.display as? MoneyDescriptor.Row ?: return
        val sibling = shape[money.field] ?: refuse("The currency field is not in the shape")
        if (sibling.type != LogicalType.STRING) refuse("The currency field must be a STRING, not a ${sibling.type}")
    }

    /** The schema's own conditions (type-system.md §7.1), which a field described by hand has not been through. */
    private fun checkNumeric(field: DisplayField) {
        val (precision, scale) = field.precision to field.scale
        if (precision != null && precision < 1) refuse("A precision is at least 1")
        if (scale != null && scale < 0) refuse("A scale is at least 0")
        if (field.type == LogicalType.DECIMAL && precision == null) refuse("A DECIMAL has a precision")
        if (field.type == LogicalType.BIGDECIMAL && precision != null && scale == null) {
            refuse("A BIGDECIMAL with a precision has a scale")
        }
    }

    private fun checkMoney(
        field: DisplayField,
        money: MoneyDescriptor,
    ) {
        val approximate = field.type == LogicalType.DECIMAL && field.scale == null
        if (field.type !in NUMBERS || approximate) {
            refuse("An amount of money is an INTEGER, a BIGINTEGER, a BIGDECIMAL or a DECIMAL with a scale")
        }
        when (money) {
            is MoneyDescriptor.Local -> if (!hasDomestic) throw LocalCurrencyUnconfigured()
            is MoneyDescriptor.Fixed -> if (CurrencyCodes.currencyOrNull(money.code) == null) refuse("A fixed currency $CODE")
            is MoneyDescriptor.Row -> Unit
        }
    }

    private fun checkDisplayScale(field: DisplayField) {
        val explicit = field.displayScale
        if (explicit != null && explicit < 0) refuse("A display scale is at least 0")
        if (explicit != null && field.type !in DECIMALS && field.display !is MoneyDescriptor) {
            refuse("Only a decimal or an amount has a display scale")
        }
        val shown = explicit ?: field.declaredScale.takeIf { field.display == null }
        if (shown != null) NumericLimit.requireScale(shown)
    }

    private fun DisplayPreset.types(): Set<LogicalType> =
        when (this) {
            DisplayPreset.IDENTIFIER -> INTEGERS
            DisplayPreset.DATE_MEDIUM -> setOf(LogicalType.DATE)
            DisplayPreset.TIME_MEDIUM -> setOf(LogicalType.TIME)
            DisplayPreset.DATETIME_MEDIUM -> setOf(LogicalType.TIMESTAMP)
        }

    private fun refuse(what: String): Nothing = throw InvalidPresentationField(what)

    private companion object {
        val INTEGERS = setOf(LogicalType.INTEGER, LogicalType.BIGINTEGER)
        val DECIMALS = setOf(LogicalType.DECIMAL, LogicalType.BIGDECIMAL)
        val NUMBERS = INTEGERS + DECIMALS
        const val CODE = "is three capital letters, of a currency with a defined minor unit"
    }
}
