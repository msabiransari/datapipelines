package co.datapipelines.pages

import co.datapipelines.pages.internal.PresentationCore

/** The reading direction of the deployment's pack: the value of the HTML `dir` attribute. */
enum class PagesDirection(
    val attribute: String,
) {
    LTR("ltr"),
    RTL("rtl"),
}

/**
 * The renderer's effective settings, read from the same immutable presentation that formats every value: the
 * canonical language tag, the pack direction, the zone an instant is shown in and the domestic currency code, or
 * null when the deployment configures none. P7 derives the fragment fingerprint from this view.
 */
data class PagesSettings(
    val languageTag: String,
    val direction: PagesDirection,
    val zoneId: String,
    val domesticCurrency: String?,
)

/** What [PagesPresentation.validateField] found for a field and its declared shape. */
sealed interface FieldCheck {
    /** The field can be displayed here, whatever its rows hold. */
    data object Valid : FieldCheck

    /** The field shows local money and the deployment has no domestic currency (`datapipelines.org.currency.code`). */
    data object LocalCurrencyMissing : FieldCheck

    /** The descriptor is not admitted: an incompatible type, scale, currency code or sibling. */
    data class InvalidDescriptor(
        val message: String,
    ) : FieldCheck

    /** The display scale exceeds the 1,024-digit presentation bound. */
    data object LimitExceeded : FieldCheck
}

/** The text of one value, plain, with the canonical machine value of a date, time or instant. */
data class FormattedValue(
    val text: String,
    val datetime: String?,
)

/** What [PagesPresentation.format] produced. */
sealed interface FormatResult {
    data class Formatted(
        val value: FormattedValue,
    ) : FormatResult

    /** The value is not one of the field, or an amount lacks a usable row currency. */
    data class Mismatch(
        val message: String,
    ) : FormatResult

    /** The number has more than 1,024 digits. */
    data object LimitExceeded : FormatResult

    /** The field's descriptor is refused as by [PagesPresentation.validateField]. */
    data class Refused(
        val check: FieldCheck,
    ) : FormatResult
}

/**
 * The deployment presentation seen through Pages-owned types (#1347, behavior record S6). One immutable instance
 * formats every value of a render and supplies the root `lang` and `dir`. Only [PagesPresentations] makes one, so
 * every instance wraps exactly one Locale presentation.
 */
class PagesPresentation internal constructor(
    internal val core: PresentationCore,
) {
    /** The effective settings: tag, direction, zone and domestic currency or its explicit absence. */
    val settings: PagesSettings get() = core.settings

    /**
     * Checks [field] against [shape], the complete declared shape of its consumer (the field itself included), the
     * way the renderer will display it. A missing local currency is reported apart from an invalid descriptor and
     * from an exceeded presentation bound.
     */
    fun validateField(
        field: PagesField,
        shape: List<PagesField>,
    ): FieldCheck = core.validateField(field, shape)

    /** The text of [value] (null shows the empty value). [rowCurrency] is read only by a row-coded amount. */
    fun format(
        field: PagesField,
        value: PagesValue?,
        rowCurrency: String? = null,
    ): FormatResult = core.format(field, value, rowCurrency)

    /** The English text of [key] with [arguments] (P12 owns the other packs). */
    fun text(
        key: PagesTextKey,
        arguments: Map<String, String> = emptyMap(),
    ): String = PagesText.english(key, arguments)

    /**
     * The field requirements of [plan] that this presentation leaves unmet, in plan order. A satisfied plan
     * returns an empty list. The plan itself never changes.
     */
    fun unmetRequirements(plan: RenderPlan): List<FieldRequirement> =
        plan.requirements.filter { it.kind == RequirementKind.DOMESTIC_CURRENCY && settings.domesticCurrency == null }
}

/**
 * Makes [PagesPresentation]s. [productionDefault] is the private en-US/UTC formatter of P1–P8, replaced at P9 by
 * the single deployment bean of #1242. [create] builds an isolated instance for tests and previews of other packs.
 */
object PagesPresentations {
    /** The language tag of the private production formatter. */
    const val PRODUCTION_LANGUAGE_TAG: String = "en-US"

    /** The zone of the private production formatter. */
    const val PRODUCTION_ZONE: String = "UTC"

    /**
     * The production en-US/UTC presentation. [currencySetting] is the value of `datapipelines.org.currency.code`
     * as configured: null or blank means explicit absence, anything else must be an ISO 4217 code with a minor
     * unit.
     */
    fun productionDefault(currencySetting: String?): PagesPresentation =
        create(PRODUCTION_LANGUAGE_TAG, PRODUCTION_ZONE, currencySetting?.trim()?.takeIf { it.isNotEmpty() })

    /**
     * An isolated presentation for [languageTag] (`en-US` or `ar-AE`), [zoneId] and [domesticCurrency] (null for
     * none). Raises [IllegalArgumentException] for an unsupported tag, an unknown zone or an unusable currency.
     */
    fun create(
        languageTag: String,
        zoneId: String,
        domesticCurrency: String?,
    ): PagesPresentation = PagesPresentation(PresentationCore.create(languageTag, zoneId, domesticCurrency))
}
