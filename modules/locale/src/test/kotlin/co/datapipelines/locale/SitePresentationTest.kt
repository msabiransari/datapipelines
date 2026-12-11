package co.datapipelines.locale

import co.datapipelines.typesystem.ColumnSchema
import co.datapipelines.typesystem.JsonEncoder
import co.datapipelines.typesystem.LogicalType
import co.datapipelines.typesystem.LogicalType.BIGDECIMAL
import co.datapipelines.typesystem.LogicalType.BIGINTEGER
import co.datapipelines.typesystem.LogicalType.BOOLEAN
import co.datapipelines.typesystem.LogicalType.DATE
import co.datapipelines.typesystem.LogicalType.DECIMAL
import co.datapipelines.typesystem.LogicalType.INTEGER
import co.datapipelines.typesystem.LogicalType.STRING
import co.datapipelines.typesystem.LogicalType.TIME
import co.datapipelines.typesystem.LogicalType.TIMESTAMP
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.Currency
import java.util.Locale

/** The values `format` reads, and the ones it refuses. What each type looks like is the packaged suite's matter. */
class SitePresentationTest {
    private val settings = PresentationSettings(Locale.forLanguageTag("en-US"), ZoneId.of("Asia/Dubai"), Currency.getInstance("USD"))
    private val site = SitePresentations.create(settings)

    @Test
    fun `a presentation keeps its settings, and speaks for one pack`() {
        site.settings shouldBe settings
        site.direction shouldBe "ltr"
        site.message(MessageCatalogs.forLocale(settings.locale).key("value.true")) shouldBe "Yes"
        shouldThrow<PresentationCallError> { site.message(MessageKey("value.missing")) }
        shouldThrow<PresentationCallError> { site.message(MessageKey("value.true"), mapOf("name" to "x")) }
        shouldThrow<PresentationCallError> { site.message(MessageKey("value.true"), count = 1) }
        SitePresentations.create(settings.copy(locale = Locale.forLanguageTag("ar-AE"))).direction shouldBe "rtl"
    }

    @Test
    fun `a locale without a pack and a currency without a minor unit are call errors`() {
        for (tag in listOf("ar-EG", "en", "ar-AE-u-nu-arab", "fr-FR")) {
            withClue(tag) {
                shouldThrow<PresentationCallError> { SitePresentations.create(settings.copy(locale = Locale.forLanguageTag(tag))) }
            }
        }
        shouldThrow<PresentationCallError> { SitePresentations.create(settings.copy(domestic = Currency.getInstance("XAU"))) }
        SitePresentations
            .create(settings.copy(domestic = null))
            .settings.domestic
            .shouldBeNull()
    }

    @Test
    fun `the wire form of every type is the one that displays, and the display leaves it alone`() {
        fun column(
            type: LogicalType,
            precision: Int? = null,
            scale: Int? = null,
        ) = ColumnSchema("c", type, precision, scale)

        fun check(
            column: ColumnSchema,
            value: Any?,
            wire: Any?,
            expected: DisplayText,
        ) = withClue(column) {
            val encoded = JsonEncoder.encode(value, column)
            encoded shouldBe wire
            val field = DisplayField(column.type, nullable = true, precision = column.precision, scale = column.scale)
            site.format(field, CanonicalValue.ofWire(encoded)) shouldBe expected
            JsonEncoder.encode(value, column) shouldBe wire
        }

        check(column(LogicalType.NULL), null, null, DisplayText("No value"))
        check(column(BOOLEAN), false, false, DisplayText("No"))
        check(column(INTEGER), 1234, 1234L, DisplayText("1,234"))
        check(column(BIGINTEGER), BigInteger("9007199254740993"), "9007199254740993", DisplayText("9,007,199,254,740,993"))
        check(column(DECIMAL, 12, 2), BigDecimal("1234.5"), BigDecimal("1234.5"), DisplayText("1,234.50"))
        check(column(DECIMAL, 15), 1.0E22, 1.0E22, DisplayText("10,000,000,000,000,000,000,000"))
        check(column(BIGDECIMAL), BigDecimal("12345.60"), "12345.60", DisplayText("12,345.60"))
        check(column(BIGDECIMAL, 20, 4), BigDecimal("12345.6"), "12345.6000", DisplayText("12,345.6000"))
        check(column(STRING), "007", "007", DisplayText("007"))
        check(column(DATE), LocalDate.of(2026, 12, 31), "2026-12-31", DisplayText("Dec 31, 2026", "2026-12-31"))
        check(column(TIME), LocalTime.of(14, 30), "14:30:00.000000", DisplayText("2:30:00 PM", "14:30:00.000000"))
        check(
            column(TIMESTAMP),
            Instant.parse("2026-12-31T20:30:00.1234567Z"),
            "2026-12-31T20:30:00.123456Z",
            DisplayText("Jan 1, 2027, 12:30:00 AM", "2026-12-31T20:30:00.123456Z"),
        )
        check(column(DATE), LocalDate.of(10000, 1, 1), "+10000-01-01", DisplayText("Jan 1, 10000", "+10000-01-01"))
        check(column(DATE), LocalDate.of(-1, 12, 31), "-0001-12-31", DisplayText("Dec 31, 2", "-0001-12-31"))
        check(
            column(TIMESTAMP),
            Instant.parse("+10000-01-01T00:00:00Z"),
            "+10000-01-01T00:00:00.000000Z",
            DisplayText("Jan 1, 10000, 4:00:00\u202FAM", "+10000-01-01T00:00:00.000000Z"),
        )
        JsonEncoder.encode(byteArrayOf(0, 1, 2), column(LogicalType.BINARY)) shouldBe "AAEC"
    }

    @Test
    fun `a source that does not say whether it is nullable leaves that to the shape`() {
        val column = ColumnSchema("c", STRING)
        column.nullable.shouldBeNull()
        val missing = CanonicalValue.ofWire(JsonEncoder.encode(null, column))
        missing.shouldBeNull()
        site.format(DisplayField(column.type, nullable = true), missing).text shouldBe "No value"
        shouldThrow<PresentationValueMismatch> { site.format(DisplayField(column.type, nullable = false), missing) }
    }

    @Test
    fun `a value of another type than its field's is a mismatch`() {
        val values: List<CanonicalValue> =
            listOf(
                CanonicalValue.Bool(true),
                CanonicalValue.Integral(5),
                CanonicalValue.Approximate(5.0),
                CanonicalValue.Exact(BigDecimal("5.0")),
                CanonicalValue.Text("x"),
            )
        val admitted: Map<DisplayField, Set<CanonicalValue>> =
            mapOf(
                DisplayField(LogicalType.NULL, nullable = true) to emptySet(),
                DisplayField(BOOLEAN, nullable = true) to setOf(values[0]),
                DisplayField(INTEGER, nullable = true) to setOf(values[1]),
                DisplayField(BIGINTEGER, nullable = true) to emptySet(),
                DisplayField(DECIMAL, nullable = true, precision = 15) to setOf(values[2]),
                DisplayField(DECIMAL, nullable = true, precision = 12, scale = 2) to setOf(values[3]),
                // The column was sized when the design was made, and the pipeline now returns an approximation.
                DisplayField(DECIMAL, nullable = true, precision = 12, scale = 2, display = MoneyDescriptor.Local) to setOf(values[3]),
                DisplayField(BIGDECIMAL, nullable = true) to emptySet(),
                DisplayField(STRING, nullable = true) to setOf(values[4]),
                DisplayField(DATE, nullable = true) to emptySet(),
                DisplayField(TIME, nullable = true) to emptySet(),
                DisplayField(TIMESTAMP, nullable = true) to emptySet(),
            )
        for ((field, own) in admitted) {
            for (value in values) {
                withClue("$value in $field") {
                    if (value in own) site.format(field, value) else shouldThrow<PresentationValueMismatch> { site.format(field, value) }
                }
            }
        }
    }

    @Test
    fun `a number that is not written canonically is a mismatch`() {
        val noNumber = listOf("", "-", "+1", " 1", "1 ", "1E3", "1e3", "01", "007", "1,000", "0x1", "١", "1.", ".5", "NaN")
        for (text in noNumber + "1.0") mismatch(DisplayField(BIGINTEGER, nullable = true), CanonicalValue.Text(text))
        for (text in noNumber) mismatch(DisplayField(BIGDECIMAL, nullable = true), CanonicalValue.Text(text))
        for (beyond in listOf(Int.MAX_VALUE + 1L, Int.MIN_VALUE - 1L)) {
            mismatch(DisplayField(INTEGER, nullable = true), CanonicalValue.Integral(beyond))
        }
        for (number in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            mismatch(DisplayField(DECIMAL, nullable = true, precision = 15), CanonicalValue.Approximate(number))
        }
        site.format(DisplayField(INTEGER, nullable = true), CanonicalValue.Integral(Int.MAX_VALUE.toLong())).text shouldBe "2,147,483,647"
    }

    @Test
    fun `a BIGINTEGER is a 64-bit integer, however it is displayed`() {
        val ordinary = DisplayField(BIGINTEGER, nullable = true)
        val identifier = ordinary.copy(display = DisplayPreset.IDENTIFIER)
        val yen = ordinary.copy(display = MoneyDescriptor.Fixed("JPY"))
        val dollars = ordinary.copy(display = MoneyDescriptor.Local, displayScale = 0)

        fun shown(text: String) = listOf(ordinary, identifier, yen, dollars).map { site.format(it, CanonicalValue.Text(text)).text }

        shown("9223372036854775807") shouldBe
            listOf(
                "9,223,372,036,854,775,807",
                "9223372036854775807",
                "JPY9,223,372,036,854,775,807",
                "$9,223,372,036,854,775,807",
            )
        shown("-9223372036854775808") shouldBe
            listOf(
                "-9,223,372,036,854,775,808",
                "-9223372036854775808",
                "-JPY9,223,372,036,854,775,808",
                "-$9,223,372,036,854,775,808",
            )
        // Beyond it is a mismatch at any length, past the digit limit too.
        val beyond = listOf("9223372036854775808", "-9223372036854775809", "9".repeat(20), "1".repeat(1024), "1".repeat(1025))
        for (text in beyond) {
            for (field in listOf(ordinary, identifier, yen, dollars)) mismatch(field, CanonicalValue.Text(text))
        }
    }

    @Test
    fun `a zero has no minus, and a number that rounds to zero loses its own`() {
        val whole = DisplayField(BIGINTEGER, nullable = true)
        for (field in listOf(whole, whole.copy(display = DisplayPreset.IDENTIFIER), whole.copy(display = MoneyDescriptor.Local))) {
            mismatch(field, CanonicalValue.Text("-0"))
        }
        val unsized = DisplayField(BIGDECIMAL, nullable = true)
        val rounded = unsized.copy(displayScale = 2)
        val amount = money(MoneyDescriptor.Local)
        for (zero in listOf("-0", "-0.0", "-0.00")) {
            for (field in listOf(unsized, rounded, amount)) mismatch(field, CanonicalValue.Text(zero))
        }

        fun DisplayField.shows(text: String) = site.format(this, CanonicalValue.Text(text)).text
        whole.shows("0") shouldBe "0"
        unsized.shows("0") shouldBe "0"
        unsized.shows("0.00") shouldBe "0.00"
        unsized.shows("-0.50") shouldBe "-0.50"
        amount.shows("-0.50") shouldBe "-$0.50"
        unsized.shows("-0.001") shouldBe "-0.001"
        rounded.shows("-0.001") shouldBe "0.00"
        amount.shows("-0.001") shouldBe "$0.00"
        // A double has a negative zero of its own, which the wire carries.
        val approximate = DisplayField(DECIMAL, nullable = true, precision = 15)
        site.format(approximate, CanonicalValue.Approximate(-0.0)).text shouldBe "0.0"
    }

    @Test
    fun `a date or a time that is not written canonically is a mismatch`() {
        val others =
            mapOf(
                DATE to
                    listOf("", "2026-02-29", "2026-1-5", "20260105", "2026-01-05T00:00:00", "٢026-01-05") +
                    listOf("+2026-01-05", "10000-01-01", "-0000-01-05", "+0000-01-05"),
                TIME to
                    listOf("24:00:00.000000", "14:30", "14:30:00", "14:30:00.123", "14:30:00.123456Z", "14:30:00.1234567") +
                    listOf("+14:30:00.123456", "014:30:00.123456"),
                TIMESTAMP to
                    listOf(
                        "2026-12-31T20:30:00Z",
                        "2026-12-31T20:30:00.123456",
                        "2026-12-31 20:30:00.123456Z",
                        "2026-12-31T20:30:00.123456+04:00",
                        "2026-02-30T20:30:00.123456Z",
                        // Canonical, but no clock in Dubai reaches it.
                        "+999999999-12-31T23:59:59.999999Z",
                        "10000-01-01T00:00:00.000000Z",
                        "-0000-01-05T12:30:00.123456Z",
                    ),
            )
        for ((type, texts) in others) {
            for (text in texts) mismatch(DisplayField(type, nullable = true), CanonicalValue.Text(text))
        }
    }

    @Test
    fun `a year spelled with more digits than the wire writes is a mismatch`() {
        val others =
            mapOf(
                DATE to listOf("+02026-01-05", "-02026-01-05", "+010000-01-01", "-00001-12-31"),
                TIMESTAMP to listOf("+02026-01-05T12:30:00.123456Z", "-02026-01-05T12:30:00.123456Z"),
            )
        for ((type, texts) in others) {
            for (text in texts) mismatch(DisplayField(type, nullable = true), CanonicalValue.Text(text))
        }
    }

    @Test
    fun `the machine value of a date or a time is the text it came as`() {
        val canonical =
            mapOf(
                DATE to listOf("2026-01-05", "0000-01-05", "-0001-12-31", "9999-12-31", "+10000-01-01"),
                TIME to listOf("14:30:00.123456", "14:30:00.000000"),
                TIMESTAMP to
                    listOf("2026-01-05T12:30:00.123456Z", "9999-12-31T23:59:59.999999Z", "+10000-01-01T00:00:00.000000Z"),
            )
        for ((type, texts) in canonical) {
            for (text in texts) {
                withClue("$type $text") {
                    site.format(DisplayField(type, nullable = true), CanonicalValue.Text(text)).datetime shouldBe text
                }
            }
        }
    }

    @Test
    fun `a row's amount needs a usable code beside it, and only an amount does`() {
        val amount = DisplayField(BIGDECIMAL, nullable = true, display = MoneyDescriptor.Row("currency"))
        for (code in FieldRulesTest.UNUSABLE_CODES + null) {
            withClue("'$code'") {
                shouldThrow<PresentationValueMismatch> { site.format(amount, CanonicalValue.Text("5"), code) }
                site.format(amount, null, code).text shouldBe "No value"
            }
        }
        site.format(amount, CanonicalValue.Text("5"), "USD").text shouldBe "$5.00"
        site.format(DisplayField(STRING, nullable = true), CanonicalValue.Text("5"), "usd").text shouldBe "5"
    }

    @Test
    fun `with no currency of its own a site names every currency by its code`() {
        val unconfigured = SitePresentations.create(settings.copy(domestic = null))
        val five = CanonicalValue.Text("5")
        unconfigured.format(money(MoneyDescriptor.Fixed("USD")), five).text shouldBe "USD5.00"
        unconfigured.format(money(MoneyDescriptor.Row("currency")), five, "USD").text shouldBe "USD5.00"
    }

    @Test
    fun `a wire value has one of six forms`() {
        CanonicalValue.ofWire(null).shouldBeNull()
        CanonicalValue.ofWire(true) shouldBe CanonicalValue.Bool(true)
        CanonicalValue.ofWire(5) shouldBe CanonicalValue.Integral(5)
        CanonicalValue.ofWire(5L) shouldBe CanonicalValue.Integral(5)
        CanonicalValue.ofWire(5.5) shouldBe CanonicalValue.Approximate(5.5)
        CanonicalValue.ofWire(BigDecimal("5.50")) shouldBe CanonicalValue.Exact(BigDecimal("5.50"))
        CanonicalValue.ofWire("5") shouldBe CanonicalValue.Text("5")
        for (other in listOf(LocalDate.of(2026, 12, 31), BigInteger.ONE, 5.5f, listOf("5"))) {
            shouldThrow<PresentationCallError> { CanonicalValue.ofWire(other) }.message shouldContain other.javaClass.name
        }
    }

    @Test
    fun `an error never quotes the row's value`() {
        val errors =
            listOf(
                shouldThrow<PresentationValueMismatch> { site.format(money(MoneyDescriptor.Local), CanonicalValue.Text("s3cret")) },
                shouldThrow<PresentationValueMismatch> { site.format(DisplayField(DATE, true), CanonicalValue.Text("s3cret")) },
                shouldThrow<PresentationValueMismatch> { site.format(DisplayField(BOOLEAN, true), CanonicalValue.Text("s3cret")) },
                shouldThrow<PresentationValueMismatch> {
                    site.format(money(MoneyDescriptor.Row("currency")), CanonicalValue.Text("5"), "s3cret")
                },
            )
        for (error in errors) error.stackTraceToString() shouldNotContain "s3cret"

        // These two are read before they are refused, and cannot carry the word.
        for ((type, text) in listOf(BIGINTEGER to "9223372036854775808", DATE to "+02026-01-05")) {
            val error = shouldThrow<PresentationValueMismatch> { site.format(DisplayField(type, true), CanonicalValue.Text(text)) }
            error.stackTraceToString() shouldNotContain text
        }
    }

    private fun money(currency: MoneyDescriptor) = DisplayField(BIGDECIMAL, nullable = true, display = currency)

    private fun mismatch(
        field: DisplayField,
        value: CanonicalValue,
    ) = withClue("$value in $field") { shouldThrow<PresentationValueMismatch> { site.format(field, value) } }
}
