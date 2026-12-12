package co.datapipelines.locale

import co.datapipelines.typesystem.LogicalType
import java.util.Currency

/** The presentation of one deployment, over the message pack of its locale. */
internal class LocalizedPresentation(
    override val settings: PresentationSettings,
    private val catalog: MessageCatalog,
) : SitePresentation {
    private val rules = FieldRules(hasDomestic = settings.domestic != null)
    private val numbers = NumberText(catalog.locale)
    private val temporals = TemporalText(catalog.locale, settings.zone)

    override val direction: String get() = catalog.direction.value

    override fun validateField(
        field: DisplayField,
        shape: Map<String, DisplayField>,
    ) {
        rules.check(field)
        rules.checkSibling(field, shape)
    }

    override fun format(
        field: DisplayField,
        value: CanonicalValue?,
        rowCurrency: String?,
    ): DisplayText {
        rules.check(field)
        return when {
            value != null -> display(field, value, rowCurrency)
            field.nullable -> DisplayText(text(EMPTY))
            else -> throw PresentationValueMismatch("A required field has no value")
        }
    }

    override fun message(
        key: MessageKey,
        arguments: Map<String, String>,
        count: Long?,
    ): String = catalog.message(key, arguments, count)

    private fun display(
        field: DisplayField,
        value: CanonicalValue,
        rowCurrency: String?,
    ): DisplayText =
        when (field.type) {
            LogicalType.BOOLEAN -> {
                DisplayText(text(if (boolean(value)) TRUE else FALSE))
            }

            LogicalType.STRING -> {
                DisplayText(string(value))
            }

            LogicalType.INTEGER, LogicalType.BIGINTEGER, LogicalType.DECIMAL, LogicalType.BIGDECIMAL -> {
                DisplayText(number(field, value, rowCurrency))
            }

            LogicalType.DATE -> {
                temporals.date(string(value))
            }

            LogicalType.TIME -> {
                temporals.time(string(value))
            }

            LogicalType.TIMESTAMP -> {
                temporals.instant(string(value))
            }

            // NULL holds no value, and the rules have refused BINARY.
            LogicalType.NULL, LogicalType.BINARY -> {
                throw mismatch()
            }
        }

    private fun number(
        field: DisplayField,
        value: CanonicalValue,
        rowCurrency: String?,
    ): String {
        val number = WireNumbers.read(field, value)
        return when (val display = field.display) {
            DisplayPreset.IDENTIFIER -> {
                NumericLimit.rounded(number, 0).toPlainString()
            }

            is MoneyDescriptor -> {
                val currency = currency(display, rowCurrency)
                val amount = NumericLimit.rounded(number, field.displayScale ?: currency.defaultFractionDigits)
                numbers.money(amount, currency, designator(currency))
            }

            else -> {
                val scale = field.displayScale ?: field.declaredScale ?: number.scale().coerceAtLeast(0)
                numbers.grouped(NumericLimit.rounded(number, scale))
            }
        }
    }

    private fun currency(
        money: MoneyDescriptor,
        rowCurrency: String?,
    ): Currency =
        when (money) {
            is MoneyDescriptor.Local -> settings.domestic
            is MoneyDescriptor.Fixed -> CurrencyCodes.currencyOrNull(money.code)
            is MoneyDescriptor.Row -> rowCurrency?.let { CurrencyCodes.currencyOrNull(it) }
        } ?: throw PresentationValueMismatch("The amount has no usable currency code")

    /** The symbol a reader knows their own currency by; any other is named by its code. */
    private fun designator(currency: Currency): String =
        if (currency == settings.domestic) currency.getSymbol(catalog.locale) else currency.currencyCode

    private fun boolean(value: CanonicalValue): Boolean = (value as? CanonicalValue.Bool)?.value ?: throw mismatch()

    private fun string(value: CanonicalValue): String = (value as? CanonicalValue.Text)?.value ?: throw mismatch()

    private fun mismatch() = PresentationValueMismatch("The value is not one of its field's type")

    private fun text(name: String): String = catalog.message(catalog.key(name))

    private companion object {
        const val TRUE = "value.true"
        const val FALSE = "value.false"
        const val EMPTY = "value.empty"
    }
}
