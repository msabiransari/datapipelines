package co.datapipelines.config

import co.datapipelines.typesystem.SupportedPresentationLocales
import java.time.MonthDay
import java.time.ZoneId
import java.util.Currency

/** Organization configuration checks for the aggregated startup report (§3.21). */
internal object OrgSettingsRules {
    private val WEEK_STARTS = setOf("monday", "sunday")
    private val FISCAL_START_DATE = Regex("\\d{2}-\\d{2}")
    private val CURRENCY_CODE = Regex("[A-Z]{3}")

    /** Checks the raw settings before [ConfigValidator] permits the context projection. */
    fun checkOrgSettings(
        snapshot: ConfigSnapshot,
        violations: MutableList<String>,
    ) {
        val fiscal = snapshot.orgFiscalStartDate?.trim()
        if (fiscal.isNullOrEmpty() || !FISCAL_START_DATE.matches(fiscal) || !isCalendarDay(fiscal)) {
            violations +=
                "datapipelines.org.fiscal-start-date is '${fiscal.orEmpty()}' (§3.21); it must be MM-DD — " +
                "a two-digit month and a two-digit day that exist on the calendar, e.g. 01-01 or 09-15. " +
                "Month names are not accepted."
        }
        val weekStart = snapshot.orgWeekStart?.trim()?.lowercase()
        if (weekStart !in WEEK_STARTS) {
            violations +=
                "datapipelines.org.week-start is '${snapshot.orgWeekStart.orEmpty()}' (§3.21); " +
                "it must be one of ${WEEK_STARTS.joinToString(" | ")}."
        }
        val timezone = snapshot.orgTimezone?.trim()
        if (timezone.isNullOrEmpty() || !isIanaZone(timezone)) {
            violations +=
                "datapipelines.org.timezone is '${timezone.orEmpty()}' (§3.21); it must be an IANA zone id, " +
                "e.g. UTC or Europe/London."
        }
        if (snapshot.orgCurrencyName.isNullOrBlank()) {
            violations += "datapipelines.org.currency.name is blank (§3.21); it names the deployment's currency."
        }
        if (snapshot.orgCurrencySymbol.isNullOrBlank()) {
            violations += "datapipelines.org.currency.symbol is blank (§3.21); it is rendered beside amounts."
        }
        val locale = snapshot.orgLocale
        if (locale != null && SupportedPresentationLocales.canonicalOrNull(locale) == null) {
            violations += "datapipelines.org.locale (§3.21) must be one of ${SupportedPresentationLocales.tags.joinToString(" | ")}."
        }
        val currencyCode = snapshot.orgCurrencyCode
        if (!currencyCode.isNullOrEmpty() && !isCurrencyCode(currencyCode)) {
            violations +=
                "datapipelines.org.currency.code (§3.21) must be an uppercase ISO 4217 code with defined minor units, " +
                "e.g. AED, or empty."
        }
    }

    private fun isCurrencyCode(code: String): Boolean =
        CURRENCY_CODE.matches(code) && runCatching { Currency.getInstance(code).defaultFractionDigits >= 0 }.getOrDefault(false)

    /** True when `MM-DD` names a day the calendar has — `02-30` and `13-01` do not. */
    private fun isCalendarDay(value: String): Boolean = runCatching { MonthDay.parse("--$value") }.isSuccess

    /** True for a zone id this JVM's tz database knows; a fixed offset (`+02:00`) is not one. */
    private fun isIanaZone(value: String): Boolean = value in ZoneId.getAvailableZoneIds()
}
