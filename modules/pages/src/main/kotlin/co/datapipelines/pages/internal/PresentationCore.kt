package co.datapipelines.pages.internal

import co.datapipelines.locale.CanonicalValue
import co.datapipelines.locale.DisplayField
import co.datapipelines.locale.DisplayPreset
import co.datapipelines.locale.DisplayRule
import co.datapipelines.locale.InvalidPresentationField
import co.datapipelines.locale.LocalCurrencyUnconfigured
import co.datapipelines.locale.MoneyDescriptor
import co.datapipelines.locale.PresentationCallError
import co.datapipelines.locale.PresentationLimitExceeded
import co.datapipelines.locale.PresentationSettings
import co.datapipelines.locale.PresentationValueMismatch
import co.datapipelines.locale.SitePresentation
import co.datapipelines.locale.SitePresentations
import co.datapipelines.pages.FieldCheck
import co.datapipelines.pages.FormatResult
import co.datapipelines.pages.FormattedValue
import co.datapipelines.pages.PagesDirection
import co.datapipelines.pages.PagesDisplay
import co.datapipelines.pages.PagesField
import co.datapipelines.pages.PagesSettings
import co.datapipelines.pages.PagesType
import co.datapipelines.pages.PagesValue
import co.datapipelines.typesystem.LogicalType
import java.time.DateTimeException
import java.time.ZoneId
import java.util.Currency
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * The one Locale presentation behind a [co.datapipelines.pages.PagesPresentation]. Every Pages value and descriptor
 * crosses into Locale here and nowhere else, so Locale types stay out of the public Pages API (I line 69).
 */
internal class PresentationCore(
    val site: SitePresentation,
) {
    /** Format calls made through this instance; the projected-byte gate proves it stays zero on overflow. */
    val formatCalls = AtomicLong()

    val settings: PagesSettings =
        PagesSettings(
            languageTag = site.settings.locale.toLanguageTag(),
            direction = if (site.direction == PagesDirection.RTL.attribute) PagesDirection.RTL else PagesDirection.LTR,
            zoneId = site.settings.zone.id,
            domesticCurrency = site.settings.domestic?.currencyCode,
        )

    /**
     * Validates [field] against [shape] as Locale does. When Locale reports the missing domestic currency, the
     * same checks run again on a validation-only copy whose local money is fixed JPY (zero minor digits), so a
     * display scale or sibling fault is still found; only a copy that passes reports the missing currency.
     */
    fun validateField(
        field: PagesField,
        shape: List<PagesField>,
    ): FieldCheck {
        val first = check(field, shape)
        if (first != FieldCheck.LocalCurrencyMissing) return first
        val substituted = check(field.validationCopy(), shape.map { it.validationCopy() })
        return if (substituted == FieldCheck.Valid) FieldCheck.LocalCurrencyMissing else substituted
    }

    /**
     * Formats [value] under [field]. A local amount without a domestic currency is formatted, for its digit and
     * scale checks only, on the JPY validation copy when [validationOnly] is set; the text is then discarded.
     */
    fun format(
        field: PagesField,
        value: PagesValue?,
        rowCurrency: String?,
        validationOnly: Boolean = false,
    ): FormatResult {
        formatCalls.incrementAndGet()
        val target = if (validationOnly && field.display == PagesDisplay.LocalMoney) field.validationCopy() else field
        return try {
            val text = site.format(target.toDisplayField(), value?.toCanonical(), rowCurrency)
            FormatResult.Formatted(FormattedValue(text.text, text.datetime))
        } catch (refused: InvalidPresentationField) {
            FormatResult.Refused(FieldCheck.InvalidDescriptor(refused.message.orEmpty()))
        } catch (_: LocalCurrencyUnconfigured) {
            FormatResult.Refused(FieldCheck.LocalCurrencyMissing)
        } catch (mismatch: PresentationValueMismatch) {
            FormatResult.Mismatch(mismatch.message.orEmpty())
        } catch (_: PresentationLimitExceeded) {
            FormatResult.LimitExceeded
        }
    }

    private fun check(
        field: PagesField,
        shape: List<PagesField>,
    ): FieldCheck =
        try {
            site.validateField(field.toDisplayField(), shape.associate { it.id to it.toDisplayField() })
            FieldCheck.Valid
        } catch (refused: InvalidPresentationField) {
            FieldCheck.InvalidDescriptor(refused.message.orEmpty())
        } catch (_: LocalCurrencyUnconfigured) {
            FieldCheck.LocalCurrencyMissing
        } catch (_: PresentationLimitExceeded) {
            FieldCheck.LimitExceeded
        }

    companion object {
        /** The currency a validation-only copy of a local amount uses: zero minor digits. */
        const val VALIDATION_CURRENCY: String = "JPY"

        private val SUPPORTED = setOf("en-US", "ar-AE")

        private val CURRENCY_CODE = Regex("[A-Z]{3}")

        fun create(
            languageTag: String,
            zoneId: String,
            domesticCurrency: String?,
        ): PresentationCore {
            require(languageTag in SUPPORTED) { "The language tag '$languageTag' is not one of $SUPPORTED" }
            val zone = zone(zoneId)
            val currency = domesticCurrency?.let(::currency)
            val site =
                try {
                    SitePresentations.create(PresentationSettings(Locale.forLanguageTag(languageTag), zone, currency))
                } catch (refused: PresentationCallError) {
                    throw IllegalArgumentException(refused.message, refused)
                }
            return PresentationCore(site)
        }

        private fun zone(zoneId: String): ZoneId =
            try {
                ZoneId.of(zoneId)
            } catch (refused: DateTimeException) {
                throw IllegalArgumentException("The zone '$zoneId' is not known", refused)
            }

        private fun currency(code: String): Currency {
            require(code.matches(CURRENCY_CODE)) { "The currency code must be three capital letters" }
            return try {
                Currency.getInstance(code)
            } catch (refused: IllegalArgumentException) {
                throw IllegalArgumentException("The currency '$code' is not an ISO 4217 code", refused)
            }
        }
    }
}

/** The copy whose local money is fixed [PresentationCore.VALIDATION_CURRENCY]; every other field is itself. */
internal fun PagesField.validationCopy(): PagesField =
    if (display == PagesDisplay.LocalMoney) copy(display = PagesDisplay.FixedMoney(PresentationCore.VALIDATION_CURRENCY)) else this

internal fun PagesField.toDisplayField(): DisplayField =
    DisplayField(
        type = type.logical(),
        nullable = nullable,
        precision = precision,
        scale = scale,
        display = display?.rule(),
        displayScale = displayScale,
    )

private fun PagesType.logical(): LogicalType = LogicalType.valueOf(name)

private fun PagesDisplay.rule(): DisplayRule =
    when (this) {
        is PagesDisplay.Preset -> DisplayPreset.fromWire(wire)
        PagesDisplay.LocalMoney -> MoneyDescriptor.Local
        is PagesDisplay.FixedMoney -> MoneyDescriptor.Fixed(code)
        is PagesDisplay.RowMoney -> MoneyDescriptor.Row(field)
    }

internal fun PagesValue.toCanonical(): CanonicalValue =
    when (this) {
        is PagesValue.Bool -> CanonicalValue.Bool(value)
        is PagesValue.Integral -> CanonicalValue.Integral(value)
        is PagesValue.Approximate -> CanonicalValue.Approximate(value)
        is PagesValue.Exact -> CanonicalValue.Exact(value)
        is PagesValue.Text -> CanonicalValue.Text(value)
    }
