package co.datapipelines.locale.packaged

import co.datapipelines.locale.CanonicalValue
import co.datapipelines.locale.DisplayField
import co.datapipelines.locale.DisplayPreset
import co.datapipelines.locale.DisplayRule
import co.datapipelines.locale.DisplayText
import co.datapipelines.locale.InvalidPresentationField
import co.datapipelines.locale.MoneyDescriptor
import co.datapipelines.locale.PresentationSettings
import co.datapipelines.locale.PresentationValueMismatch
import co.datapipelines.locale.SitePresentations
import co.datapipelines.typesystem.LogicalType
import co.datapipelines.typesystem.LogicalType.BIGDECIMAL
import co.datapipelines.typesystem.LogicalType.BIGINTEGER
import co.datapipelines.typesystem.LogicalType.BINARY
import co.datapipelines.typesystem.LogicalType.BOOLEAN
import co.datapipelines.typesystem.LogicalType.DATE
import co.datapipelines.typesystem.LogicalType.DECIMAL
import co.datapipelines.typesystem.LogicalType.INTEGER
import co.datapipelines.typesystem.LogicalType.NULL
import co.datapipelines.typesystem.LogicalType.STRING
import co.datapipelines.typesystem.LogicalType.TIME
import co.datapipelines.typesystem.LogicalType.TIMESTAMP
import java.math.BigDecimal
import java.time.ZoneId
import java.util.Currency
import java.util.Locale
import kotlin.reflect.KClass

/** One call of `format`, and what must come of it: a text, or the error of class [refusal]. */
internal data class Golden(
    val tag: String,
    val field: DisplayField,
    val wire: Any?,
    val rowCurrency: String? = null,
    val text: String? = null,
    val datetime: String? = null,
    val refusal: KClass<out RuntimeException>? = null,
) {
    /** What the call came to, with every character spelled as its code point: a lost direction mark shows. */
    fun actual(): String =
        try {
            PresentationGoldens.presentation(tag).format(field, CanonicalValue.ofWire(wire), rowCurrency).spelled()
        } catch (failure: RuntimeException) {
            failure.javaClass.name
        }

    fun expected(): String = refusal?.java?.name ?: DisplayText(text!!, datetime).spelled()

    private fun DisplayText.spelled(): String = "${codePoints(text)} datetime=$datetime"

    private fun codePoints(text: String): String =
        text.codePoints().toArray().joinToString(" ") { "U+" + Integer.toHexString(it).uppercase(Locale.ROOT).padStart(4, '0') }
}

/**
 * What every type displays in both languages. Each expected text is written out by hand from the output of the
 * pinned runtime, reviewed on Temurin 21.0.12.1+1 with the JDK's default locale data: no formatter makes its
 * own expectation. A change of runtime that changes one of them is a change of the product's display.
 *
 * The English site is in New York and its own currency is USD; the Arabic one is in Dubai and its own is AED.
 * Invisible characters are escaped: U+200E and U+200F are the direction marks, U+00A0 the no-break space, and
 * U+202F the narrow one.
 */
internal object PresentationGoldens {
    const val ENGLISH = "en-US"
    const val ARABIC = "ar-AE"

    private val sites =
        listOf(
            PresentationSettings(Locale.forLanguageTag(ENGLISH), ZoneId.of("America/New_York"), Currency.getInstance("USD")),
            PresentationSettings(Locale.forLanguageTag(ARABIC), ZoneId.of("Asia/Dubai"), Currency.getInstance("AED")),
        ).associate { it.locale.toLanguageTag() to SitePresentations.create(it) }

    fun presentation(tag: String) = sites.getValue(tag)

    private val local = MoneyDescriptor.Local
    private val row = MoneyDescriptor.Row("currency")

    private fun fixed(code: String) = MoneyDescriptor.Fixed(code)

    private fun field(
        type: LogicalType,
        display: DisplayRule? = null,
        displayScale: Int? = null,
    ) = DisplayField(type, nullable = true, display = display, displayScale = displayScale)

    private val required = DisplayField(STRING, nullable = false)
    private val approximate = DisplayField(DECIMAL, nullable = true, precision = 15)
    private val sized = DisplayField(DECIMAL, nullable = true, precision = 12, scale = 2)
    private val sizedBig = DisplayField(BIGDECIMAL, nullable = true, precision = 20, scale = 4)
    private val identifier = DisplayPreset.IDENTIFIER
    private val sizedMoney = sized.copy(display = local)
    private val mismatch = PresentationValueMismatch::class

    private fun dec(text: String) = BigDecimal(text)

    private val english =
        with(Site(ENGLISH)) {
            shows(field(NULL), null, "No value")
            refuses(field(NULL), "x", mismatch)
            refuses(required, null, mismatch)
            shows(field(BOOLEAN), true, "Yes")
            shows(field(BOOLEAN), false, "No")
            shows(field(STRING), "00042", "00042")
            shows(field(STRING), " <b>{count}</b> ‮", " <b>{count}</b> ‮")
            refuses(field(BINARY), "AAEC", InvalidPresentationField::class)
            refuses(field(BINARY), null, InvalidPresentationField::class)

            shows(field(INTEGER), null, "No value")
            shows(field(INTEGER), -1_234_567L, "-1,234,567")
            shows(field(INTEGER, identifier), -1_234_567, "-1234567")
            shows(field(BIGINTEGER), "9007199254740993", "9,007,199,254,740,993")
            shows(field(BIGINTEGER), "-9223372036854775808", "-9,223,372,036,854,775,808")
            shows(field(BIGINTEGER), "9223372036854775807", "9,223,372,036,854,775,807")
            shows(field(BIGINTEGER, identifier), "9007199254740993", "9007199254740993")
            shows(field(BIGINTEGER, identifier), "9223372036854775807", "9223372036854775807")
            shows(field(BIGINTEGER, identifier), "-9223372036854775808", "-9223372036854775808")
            notBigIntegers()
            refuses(field(BIGINTEGER), "1E3", mismatch)
            shows(sized, dec("1234.565"), "1,234.56")
            shows(sized, dec("1234.575"), "1,234.58")
            shows(sized, dec("-5"), "-5.00")
            shows(sized, dec("12E3"), "12,000.00")
            refuses(sized, 5.0, mismatch)
            shows(approximate, 0.1, "0.1")
            shows(approximate, 1.5E-7, "0.00000015")
            shows(approximate, 1.0E22, "10,000,000,000,000,000,000,000")
            shows(approximate.copy(displayScale = 0), 1.0E22, "10,000,000,000,000,000,000,000")
            refuses(approximate, dec("0.1"), mismatch)
            shows(field(BIGDECIMAL), "9007199254740993.10", "9,007,199,254,740,993.10")
            shows(field(BIGDECIMAL, displayScale = 0), "2.5", "2")
            shows(sizedBig, "-9007199254740993.1", "-9,007,199,254,740,993.1000")
            shows(sizedBig.copy(displayScale = 1), "0.35", "0.4")

            shows(sizedMoney, null, "No value")
            shows(sizedMoney, dec("1234.565"), "$1,234.56")
            shows(sizedMoney, dec("-1234.575"), "-$1,234.58")
            shows(sizedMoney, dec("-0.001"), "$0.00")
            shows(sized.copy(display = fixed("USD"), displayScale = 3), dec("1.5"), "$1.500")
            shows(sized.copy(display = fixed("AED")), dec("1234.57"), "AED1,234.57")
            shows(sized.copy(display = fixed("JPY")), dec("1234.5"), "JPY1,234")
            shows(sized.copy(display = fixed("KWD")), dec("1234.57"), "KWD1,234.570")
            shows(field(INTEGER, local), 100L, "$100.00")
            shows(field(BIGINTEGER, fixed("JPY")), "9007199254740993", "JPY9,007,199,254,740,993")
            shows(field(BIGINTEGER, fixed("JPY")), "9223372036854775807", "JPY9,223,372,036,854,775,807")
            shows(field(BIGINTEGER, fixed("JPY")), "-9223372036854775808", "-JPY9,223,372,036,854,775,808")
            shows(field(BIGDECIMAL, row), "1234.5", "JPY1,234", rowCurrency = "JPY")
            shows(field(BIGDECIMAL, row), null, "No value")
            refuses(field(BIGDECIMAL, row), "1234.5", mismatch, rowCurrency = "usd")

            dated(field(DATE), "2026-12-31", "Dec 31, 2026")
            dated(field(DATE, DisplayPreset.DATE_MEDIUM), "2026-01-05", "Jan 5, 2026")
            dated(field(DATE), "+10000-01-01", "Jan 1, 10000")
            refuses(field(DATE), "+02026-01-05", mismatch)
            refuses(field(DATE), "2026-02-29", mismatch)
            dated(field(TIME), "23:59:59.123456", "11:59:59 PM")
            dated(field(TIME, DisplayPreset.TIME_MEDIUM), "00:00:00.000000", "12:00:00 AM")
            dated(field(TIMESTAMP), "2026-12-31T20:30:00.123456Z", "Dec 31, 2026, 3:30:00 PM")
            dated(field(TIMESTAMP, DisplayPreset.DATETIME_MEDIUM), "2026-07-01T03:59:59.000000Z", "Jun 30, 2026, 11:59:59 PM")
            dated(field(TIMESTAMP), "+10000-01-01T00:00:00.000000Z", "Dec 31, 9999, 7:00:00\u202FPM")
            refuses(field(TIMESTAMP), "+02026-01-05T12:30:00.123456Z", mismatch)
            goldens
        }

    private val arabic =
        with(Site(ARABIC)) {
            shows(field(NULL), null, "لا توجد قيمة")
            refuses(field(NULL), "x", mismatch)
            refuses(required, null, mismatch)
            shows(field(BOOLEAN), true, "نعم")
            shows(field(BOOLEAN), false, "لا")
            shows(field(STRING), "00042", "00042")
            refuses(field(BINARY), "AAEC", InvalidPresentationField::class)

            shows(field(INTEGER), -1_234_567L, "‎-1,234,567")
            shows(field(INTEGER, identifier), 1_234_567L, "1234567")
            shows(field(BIGINTEGER), "9007199254740993", "9,007,199,254,740,993")
            shows(field(BIGINTEGER), "9223372036854775807", "9,223,372,036,854,775,807")
            shows(field(BIGINTEGER), "-9223372036854775808", "\u200E-9,223,372,036,854,775,808")
            shows(field(BIGINTEGER, identifier), "-9007199254740993", "-9007199254740993")
            shows(field(BIGINTEGER, identifier), "9223372036854775807", "9223372036854775807")
            shows(field(BIGINTEGER, identifier), "-9223372036854775808", "-9223372036854775808")
            notBigIntegers()
            shows(sized, dec("1234.565"), "1,234.56")
            shows(sized, dec("-1234.575"), "‎-1,234.58")
            shows(approximate.copy(displayScale = 0), 1.0E22, "10,000,000,000,000,000,000,000")
            shows(field(BIGDECIMAL), "-9007199254740993.10", "‎-9,007,199,254,740,993.10")
            shows(sizedBig, "0.5", "0.5000")

            shows(sizedMoney, dec("1234.565"), "‏1,234.56 د.إ.‏")
            shows(sizedMoney, dec("-1234.575"), "‏‎-1,234.58 د.إ.‏")
            shows(sizedMoney, dec("0"), "‏0.00 د.إ.‏")
            shows(sized.copy(display = fixed("AED")), dec("1"), "‏1.00 د.إ.‏")
            shows(sized.copy(display = fixed("USD")), dec("1234.57"), "‏1,234.57 USD")
            shows(sized.copy(display = fixed("JPY")), dec("-1234.5"), "‏‎-1,234 JPY")
            shows(sized.copy(display = fixed("KWD")), dec("1234.57"), "‏1,234.570 KWD")
            shows(field(INTEGER, local), 100L, "‏100.00 د.إ.‏")
            shows(field(BIGINTEGER, local, 0), "9007199254740993", "‏9,007,199,254,740,993 د.إ.‏")
            shows(field(BIGINTEGER, local, 0), "9223372036854775807", "\u200F9,223,372,036,854,775,807\u00A0د.إ.\u200F")
            shows(field(BIGINTEGER, local, 0), "-9223372036854775808", "\u200F\u200E-9,223,372,036,854,775,808\u00A0د.إ.\u200F")
            shows(field(BIGDECIMAL, row), "1234.5", "‏1,234.50 USD", rowCurrency = "USD")
            shows(field(BIGDECIMAL, row), "1234.5", "‏1,234.50 د.إ.‏", rowCurrency = "AED")
            refuses(field(BIGDECIMAL, row), "1234.5", mismatch)

            dated(field(DATE), "2026-12-31", "31‏/12‏/2026")
            dated(field(DATE), "+10000-01-01", "01\u200F/01\u200F/10000")
            refuses(field(DATE), "+02026-01-05", mismatch)
            dated(field(TIME), "23:59:59.123456", "11:59:59 م")
            dated(field(TIME), "00:00:00.000000", "12:00:00 ص")
            // Half past midnight in Dubai, on the next day and in the next year.
            dated(field(TIMESTAMP), "2026-12-31T20:30:00.123456Z", "01‏/01‏/2027، 12:30:00 ص")
            dated(field(TIMESTAMP), "2026-12-31T19:59:59.999999Z", "31‏/12‏/2026، 11:59:59 م")
            dated(field(TIMESTAMP), "+10000-01-01T00:00:00.000000Z", "01\u200F/01\u200F/10000\u060C 4:00:00 \u0635")
            refuses(field(TIMESTAMP), "+02026-01-05T12:30:00.123456Z", mismatch)
            goldens
        }

    /** At least one for every type in each language. */
    val all: List<Golden> = english + arabic

    private class Site(
        private val tag: String,
    ) {
        val goldens = mutableListOf<Golden>()

        fun shows(
            field: DisplayField,
            wire: Any?,
            text: String,
            rowCurrency: String? = null,
        ) {
            goldens += Golden(tag, field, wire, rowCurrency, text)
        }

        /** A value with a machine form, which is its canonical text. */
        fun dated(
            field: DisplayField,
            wire: String,
            text: String,
        ) {
            goldens += Golden(tag, field, wire, text = text, datetime = wire)
        }

        fun refuses(
            field: DisplayField,
            wire: Any?,
            refusal: KClass<out RuntimeException>,
            rowCurrency: String? = null,
        ) {
            goldens += Golden(tag, field, wire, rowCurrency, refusal = refusal)
        }

        /** Whole numbers that no BIGINTEGER is, on each of its displays. */
        fun notBigIntegers() {
            for (text in listOf("9223372036854775808", "-9223372036854775809", "9".repeat(20), "-0")) {
                for (display in listOf(null, identifier, local, fixed("JPY"))) refuses(field(BIGINTEGER, display), text, mismatch)
            }
        }
    }
}
