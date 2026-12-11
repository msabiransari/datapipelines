package co.datapipelines.locale

import java.time.ZoneId
import java.util.Currency
import java.util.Locale

/**
 * The deployment's presentation, read once from its validated startup configuration. [locale] is a supported
 * language and region, [zone] the one an instant is shown in, [domestic] the currency of a local amount, or null
 * when the deployment configures none.
 */
data class PresentationSettings(
    val locale: Locale,
    val zone: ZoneId,
    val domestic: Currency?,
)

/**
 * A value as a visitor reads it. [text] is plain: escape it once, for the place it is printed. [datetime] is the
 * canonical text of a date, time or instant, for an element's machine value; every other value has none.
 */
data class DisplayText(
    val text: String,
    val datetime: String? = null,
)

/**
 * Turns canonical values and message keys into text for one deployment. Immutable, and safe to share between
 * threads. It never changes a value, and reads nothing but what it is given: no request, no process default.
 *
 * A consumer calls [validateField] for each field it projects, before it reads a row; [format] for each value.
 */
interface SitePresentation {
    val settings: PresentationSettings

    /** The value of the HTML `dir` attribute. */
    val direction: String

    /**
     * Returns when [field] can be displayed here, whatever its rows hold. [shape] is every field of the consumer's
     * shape by name, where a row-coded amount names its currency field.
     *
     * Raises [InvalidPresentationField] for a descriptor the library does not admit, [LocalCurrencyUnconfigured]
     * for a local amount where [PresentationSettings.domestic] is null, and [PresentationLimitExceeded] for a
     * display scale no number fits.
     */
    fun validateField(
        field: DisplayField,
        shape: Map<String, DisplayField>,
    )

    /**
     * The text of [value], a value of [field], or of the empty value when it is null. [rowCurrency] is the
     * currency code beside a row-coded amount ([MoneyDescriptor.Row]); no other field reads it.
     *
     * Raises [PresentationValueMismatch] for a value that is not one of [field], or an amount without a usable
     * row code, and [PresentationLimitExceeded] for a number of more than [MAX_NUMERIC_DIGITS] digits. A
     * descriptor is refused as in [validateField], except that the shape is not at hand.
     */
    fun format(
        field: DisplayField,
        value: CanonicalValue?,
        rowCurrency: String? = null,
    ): DisplayText

    /** The text of [key]; see [MessageCatalog.message]. An invalid call raises [PresentationCallError]. */
    fun message(
        key: MessageKey,
        arguments: Map<String, String> = emptyMap(),
        count: Long? = null,
    ): String
}
