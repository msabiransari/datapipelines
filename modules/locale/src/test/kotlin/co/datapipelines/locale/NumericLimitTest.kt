package co.datapipelines.locale

import co.datapipelines.typesystem.LogicalType.BIGDECIMAL
import co.datapipelines.typesystem.LogicalType.BIGINTEGER
import co.datapipelines.typesystem.LogicalType.DECIMAL
import co.datapipelines.typesystem.LogicalType.INTEGER
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.math.BigInteger
import java.time.ZoneOffset
import java.util.Currency
import java.util.Locale

/** The limit is 1024 digits, counted as they would be written out: here at the limit, and one beyond it. */
class NumericLimitTest {
    private val site =
        SitePresentations.create(PresentationSettings(Locale.forLanguageTag("en-US"), ZoneOffset.UTC, Currency.getInstance("USD")))
    private val whole = DisplayField(BIGINTEGER, nullable = true)
    private val unsized = DisplayField(BIGDECIMAL, nullable = true)
    private val exact = DisplayField(DECIMAL, nullable = true, precision = 12, scale = 0)

    @Test
    fun `a whole number has 1024 digits, its sign and separators not among them`() {
        val digits = "1".repeat(1024)
        shows(whole, text(digits), grouped(digits))
        shows(whole, text("-$digits"), "-" + grouped(digits))
        shows(whole.copy(display = DisplayPreset.IDENTIFIER), text(digits), digits)
        refuses(whole, text(digits + "1"))
        refuses(whole.copy(display = DisplayPreset.IDENTIFIER), text(digits + "1"))
    }

    @Test
    fun `the zero before the point and the zeros after it count`() {
        val zeros = "0".repeat(1022)
        shows(unsized, text("0.${zeros}0"), "0.${zeros}0")
        shows(unsized, text("-0.${zeros}1"), "-0.${zeros}1")
        refuses(unsized, text("0.${zeros}00"))
        refuses(unsized, text("0.${zeros}01"))
    }

    @Test
    fun `padded zeros count`() {
        shows(unsized.copy(displayScale = 1021), text("123"), "123." + "0".repeat(1021))
        refuses(unsized.copy(displayScale = 1022), text("123"))
        val amount = unsized.copy(display = MoneyDescriptor.Local)
        val nines = "9".repeat(1022)
        shows(amount, text(nines), "$" + grouped(nines) + ".00")
        refuses(amount, text(nines + "9"))
    }

    @Test
    fun `the digit that rounding carries into has room`() {
        val nines = "9".repeat(1023)
        val rounded = unsized.copy(displayScale = 0)
        shows(rounded, text("$nines.4"), grouped(nines))
        shows(rounded, text("$nines.5"), grouped("1" + "0".repeat(1023)))
        // What is rounded away still has to be read.
        refuses(rounded, text("$nines.05"))
    }

    @Test
    fun `an exponent is measured, and never written out`() {
        shows(exact, CanonicalValue.Exact(BigDecimal("1E+1023")), grouped("1" + "0".repeat(1023)))
        for (number in listOf("1E+1024", "1E-1024", "1E+2147483647", "1E-2147483647", "0E-2147483647", "9.9E+2147483647")) {
            withClue(number) { refuses(exact, CanonicalValue.Exact(BigDecimal(number))) }
        }
        refuses(exact, CanonicalValue.Exact(BigDecimal(BigInteger.TEN.pow(50), Int.MIN_VALUE)))
        shows(exact, CanonicalValue.Exact(BigDecimal("0E+2147483647")), "0")
        shows(
            DisplayField(DECIMAL, nullable = true, precision = 15),
            CanonicalValue.Approximate(Double.MIN_VALUE),
            "0." + "0".repeat(323) + "49",
        )
    }

    @Test
    fun `a limit is not a mismatch, and a mismatch comes first`() {
        shouldThrow<PresentationValueMismatch> { site.format(whole, text("x".repeat(5000))) }
        shows(DisplayField(INTEGER, nullable = true, scale = 5000), CanonicalValue.Integral(5), "5")
    }

    /** [digits] with a comma before each group of three, with no formatter. */
    private fun grouped(digits: String): String =
        digits
            .reversed()
            .chunked(3)
            .joinToString(",")
            .reversed()

    private fun text(value: String) = CanonicalValue.Text(value)

    private fun shows(
        field: DisplayField,
        value: CanonicalValue,
        expected: String,
    ) = site.format(field, value).text shouldBe expected

    private fun refuses(
        field: DisplayField,
        value: CanonicalValue,
    ) = shouldThrow<PresentationLimitExceeded> { site.format(field, value) }
}
