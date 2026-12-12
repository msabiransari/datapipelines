package co.datapipelines.locale

import co.datapipelines.typesystem.LogicalType
import co.datapipelines.typesystem.LogicalType.BIGDECIMAL
import co.datapipelines.typesystem.LogicalType.BIGINTEGER
import co.datapipelines.typesystem.LogicalType.BINARY
import co.datapipelines.typesystem.LogicalType.BOOLEAN
import co.datapipelines.typesystem.LogicalType.DATE
import co.datapipelines.typesystem.LogicalType.DECIMAL
import co.datapipelines.typesystem.LogicalType.INTEGER
import co.datapipelines.typesystem.LogicalType.STRING
import co.datapipelines.typesystem.LogicalType.TIME
import co.datapipelines.typesystem.LogicalType.TIMESTAMP
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import java.time.ZoneOffset
import java.util.Currency
import java.util.Locale

/** What `validateField` admits. There is not a row in sight: each of these holds for an empty result too. */
class FieldRulesTest {
    private val dubai = site(Currency.getInstance("AED"))
    private val unconfigured = site(domestic = null)

    @Test
    fun `every type but BINARY displays as it is, in either deployment`() {
        for (type in LogicalType.entries - BINARY) {
            val field = if (type == DECIMAL) field(type, precision = 15) else field(type)
            withClue(type) { listOf(dubai, unconfigured).forEach { it.validateField(field, emptyMap()) } }
        }
    }

    @Test
    fun `a BINARY field is refused, whether or not a value is required`() {
        refused(field(BINARY)).message shouldContain "BINARY"
        refused(field(BINARY).copy(nullable = false))
        refused(field(BINARY, display = MoneyDescriptor.Local))
    }

    @Test
    fun `a precision and a scale are what the schema allows`() {
        refused(field(DECIMAL))
        refused(field(DECIMAL, precision = 0, scale = 0))
        refused(field(DECIMAL, precision = 12, scale = -1))
        refused(field(BIGDECIMAL, precision = 20))
        admitted(field(BIGDECIMAL, precision = 20, scale = 0))
        admitted(field(BIGDECIMAL, scale = 4))
    }

    @Test
    fun `a preset fits its own type and no other`() {
        val types =
            mapOf(
                DisplayPreset.IDENTIFIER to setOf(INTEGER, BIGINTEGER),
                DisplayPreset.DATE_MEDIUM to setOf(DATE),
                DisplayPreset.TIME_MEDIUM to setOf(TIME),
                DisplayPreset.DATETIME_MEDIUM to setOf(TIMESTAMP),
            )
        types.keys shouldBe DisplayPreset.entries.toSet()
        for ((preset, admitted) in types) {
            for (type in LogicalType.entries) {
                val field = field(type, precision = 12, scale = 2, display = preset)
                withClue("$preset on $type") { if (type in admitted) admitted(field) else refused(field) }
            }
        }
    }

    @Test
    fun `a preset keeps the name a design stores`() {
        val names = listOf("identifier", "date-medium", "time-medium", "datetime-medium")
        DisplayPreset.entries.map { it.wire } shouldBe names
        names.map { DisplayPreset.fromWire(it) } shouldBe DisplayPreset.entries
        shouldThrow<InvalidPresentationField> { DisplayPreset.fromWire("DATE-MEDIUM") }
    }

    @Test
    fun `money is a whole number, an unsized exact number, or one with a scale`() {
        val admitted =
            listOf(
                field(INTEGER),
                field(BIGINTEGER),
                field(DECIMAL, precision = 12, scale = 2),
                field(BIGDECIMAL),
                field(BIGDECIMAL, precision = 20, scale = 4),
            )
        val refused =
            listOf(field(DECIMAL, precision = 15)) + (LogicalType.entries - admitted.map { it.type }.toSet()).map { field(it) }
        for (money in listOf(MoneyDescriptor.Local, MoneyDescriptor.Fixed("USD"), MoneyDescriptor.Row("currency"))) {
            for (field in admitted) withClue("$money on $field") { admitted(field.copy(display = money)) }
            for (field in refused) withClue("$money on $field") { refused(field.copy(display = money)) }
        }
    }

    @Test
    fun `a fixed currency is one the JDK knows, written exactly, with a minor unit`() {
        for (code in listOf("AED", "USD", "JPY", "KWD")) admitted(field(INTEGER, display = MoneyDescriptor.Fixed(code)))
        for (code in UNUSABLE_CODES) withClue("'$code'") { refused(field(INTEGER, display = MoneyDescriptor.Fixed(code))) }
    }

    @Test
    fun `a row's currency comes from a STRING field of the shape`() {
        val amount = field(INTEGER, display = MoneyDescriptor.Row("currency"))
        dubai.validateField(amount, SHAPE)
        dubai.validateField(amount, mapOf("currency" to field(STRING), "amount" to amount))
        val others = listOf(field(INTEGER), amount).map { mapOf("currency" to it) }
        for (shape in others + mapOf("Currency" to field(STRING)) + emptyMap<String, DisplayField>()) {
            withClue(shape) { shouldThrow<InvalidPresentationField> { dubai.validateField(amount, shape) } }
        }
    }

    @Test
    fun `a local amount needs a configured currency, and no other amount does`() {
        val local = field(INTEGER, display = MoneyDescriptor.Local)
        shouldThrow<LocalCurrencyUnconfigured> { unconfigured.validateField(local, SHAPE) }
            .message shouldContain "datapipelines.org.currency.code"
        shouldThrow<LocalCurrencyUnconfigured> { unconfigured.format(local, null) }
        unconfigured.validateField(field(INTEGER, display = MoneyDescriptor.Fixed("AED")), SHAPE)
        unconfigured.validateField(field(INTEGER, display = MoneyDescriptor.Row("currency")), SHAPE)
        // The descriptor comes first: money in an approximate field is wrong in every deployment.
        shouldThrow<InvalidPresentationField> { unconfigured.validateField(field(DECIMAL, 15, display = MoneyDescriptor.Local), SHAPE) }
    }

    @Test
    fun `only a decimal or an amount has a display scale`() {
        admitted(field(DECIMAL, precision = 15).copy(displayScale = 0))
        admitted(field(BIGDECIMAL).copy(displayScale = 3))
        admitted(field(INTEGER, display = MoneyDescriptor.Local).copy(displayScale = 0))
        refused(field(BIGDECIMAL).copy(displayScale = -1))
        refused(field(INTEGER, display = DisplayPreset.IDENTIFIER).copy(displayScale = 0))
        for (type in listOf(INTEGER, BIGINTEGER, STRING, BOOLEAN, DATE, TIME, TIMESTAMP)) {
            withClue(type) { refused(field(type).copy(displayScale = 2)) }
        }
    }

    @Test
    fun `a scale no number fits is refused before any row is read`() {
        val last = MAX_NUMERIC_DIGITS - 1
        admitted(field(BIGDECIMAL).copy(displayScale = last))
        admitted(field(BIGDECIMAL, precision = 2000, scale = last))
        for (scale in listOf(MAX_NUMERIC_DIGITS, Int.MAX_VALUE)) {
            for (field in listOf(
                field(BIGDECIMAL).copy(displayScale = scale),
                field(INTEGER, display = MoneyDescriptor.Local).copy(displayScale = scale),
                field(BIGDECIMAL, precision = Int.MAX_VALUE, scale = scale),
            )) {
                withClue(field) { shouldThrow<PresentationLimitExceeded> { dubai.validateField(field, SHAPE) } }
            }
        }
        // The scale that is shown is the one that counts.
        admitted(field(BIGDECIMAL, precision = 2000, scale = 2000).copy(displayScale = 2))
        admitted(field(BIGDECIMAL, precision = 2000, scale = 2000, display = MoneyDescriptor.Local))
    }

    @Test
    fun `format refuses the descriptors that validateField refuses`() {
        shouldThrow<InvalidPresentationField> { dubai.format(field(BINARY), CanonicalValue.Text("AAEC")) }
        shouldThrow<InvalidPresentationField> { dubai.format(field(BINARY), null) }
        shouldThrow<InvalidPresentationField> { dubai.format(field(INTEGER, display = MoneyDescriptor.Fixed("usd")), null) }
    }

    private fun site(domestic: Currency?) =
        SitePresentations.create(PresentationSettings(Locale.forLanguageTag("ar-AE"), ZoneOffset.UTC, domestic))

    private fun field(
        type: LogicalType,
        precision: Int? = null,
        scale: Int? = null,
        display: DisplayRule? = null,
    ) = DisplayField(type, nullable = true, precision = precision, scale = scale, display = display)

    private fun admitted(field: DisplayField) = dubai.validateField(field, SHAPE)

    private fun refused(field: DisplayField): InvalidPresentationField =
        shouldThrow<InvalidPresentationField> { dubai.validateField(field, SHAPE) }

    companion object {
        private val SHAPE = mapOf("currency" to DisplayField(STRING, nullable = true))

        /** No currency is meant by any of these: lower case, unknown, no minor unit, empty, padded, or not ASCII. */
        internal val UNUSABLE_CODES = listOf("usd", "ZZZ", "XXX", "XAU", "", " USD", "USD ", "US", "USDD", "ＵＳＤ", "null")
    }
}
