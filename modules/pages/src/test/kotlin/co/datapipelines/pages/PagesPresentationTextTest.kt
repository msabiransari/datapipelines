package co.datapipelines.pages

import co.datapipelines.pages.consumer.PagesApiConsumer
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigDecimal

/**
 * The presentation and text ports through the public consumer: the production en-US/UTC factory with the currency
 * setting set and unset, isolated presentations, and the closed English inventory.
 */
class PagesPresentationTextTest {
    private val amount =
        PagesField("amount", "Amount", PagesType.DECIMAL, nullable = false, precision = 10, scale = 2, display = PagesDisplay.LocalMoney)
    private val plain = PagesField("count", "Count", PagesType.INTEGER, nullable = false)

    @Test
    fun `the production factory reports the configured currency or its explicit absence`() {
        val usd = PagesPresentations.productionDefault("USD")
        val set = PagesApiConsumer.present(usd, amount, listOf(amount), PagesValue.Exact(BigDecimal("1234.50")))
        set shouldBe
            PagesApiConsumer.Presented("en-US", "ltr", "UTC", "USD", "valid", "$1,234.50", PagesTextKey.DEMO_READERS.english)

        for (unset in listOf(null, "", "  ")) {
            val none = PagesPresentations.productionDefault(unset)
            val absent = PagesApiConsumer.present(none, amount, listOf(amount), PagesValue.Exact(BigDecimal("1")))
            absent.currency shouldBe null
            absent.check shouldBe "local-currency-missing"
            absent.formatted shouldBe null
        }
    }

    @Test
    fun `isolated presentations carry their own tag, direction and formatting`() {
        val arabicPresentation = PagesPresentations.create("ar-AE", "Asia/Dubai", "AED")
        val arabic = PagesApiConsumer.present(arabicPresentation, plain, listOf(plain), PagesValue.Integral(1234))
        arabic.languageTag shouldBe "ar-AE"
        arabic.direction shouldBe "rtl"
        arabic.zoneId shouldBe "Asia/Dubai"
        arabic.currency shouldBe "AED"
        val englishPresentation = PagesPresentations.create("en-US", "UTC", null)
        val english = PagesApiConsumer.present(englishPresentation, plain, listOf(plain), PagesValue.Integral(1234))
        english.formatted shouldBe "1,234"
        // ar-AE prints Latin digits for a plain count, so the difference is read on a fixed-currency amount.
        val dirham =
            PagesField(
                "fee",
                "Fee",
                PagesType.DECIMAL,
                nullable = false,
                precision = 10,
                scale = 2,
                display = PagesDisplay.FixedMoney("AED"),
            )
        val fee = PagesValue.Exact(BigDecimal("1234.00"))
        val arabicFee = PagesApiConsumer.present(arabicPresentation, dirham, listOf(dirham), fee).formatted
        val englishFee = PagesApiConsumer.present(englishPresentation, dirham, listOf(dirham), fee).formatted
        (arabicFee != null && englishFee != null && arabicFee != englishFee) shouldBe true
    }

    @Test
    fun `an unsupported tag, zone or currency is refused`() {
        assertThrows<IllegalArgumentException> { PagesPresentations.create("fr-FR", "UTC", null) }
        assertThrows<IllegalArgumentException> { PagesPresentations.create("en-US", "Nowhere/City", null) }
        assertThrows<IllegalArgumentException> { PagesPresentations.create("en-US", "UTC", "usd") }
    }

    /** The required states, enumerated from A2 here, independently of the inventory. */
    private val required =
        listOf(
            "pages.demo.version",
            "pages.demo.sample_data",
            "pages.demo.no_samples",
            "pages.demo.readers",
            "pages.next",
            "pages.previous",
            "pages.empty",
            "pages.unavailable",
            "pages.input.utc",
            "pages.currency_unconfigured",
            "pages.position",
            "pages.filters.label",
            "pages.filters.submit",
            "pages.list.link",
            "pages.rail.link",
            "pages.frame.title",
            "pages.status.bad_request",
            "pages.status.unauthorized",
            "pages.status.forbidden",
            "pages.status.changed",
            "pages.status.not_found",
            "pages.status.unavailable",
            "pages.status.limit_exceeded",
            "pages.status.requirement_missing",
            "pages.lens.unavailable",
            "pages.navigation.error",
            "pages.preview.exchange_fallback",
            "pages.status.fault",
            "pages.invalid.slug",
            "pages.invalid.selector",
            "pages.refusal.temporary",
            "pages.site.conflict",
            "pages.invalid.required",
            "pages.invalid.type",
            "pages.invalid.range",
            "pages.invalid.choice",
            "pages.invalid.length",
        )

    @Test
    fun `every required state has English text, and the readers notice is the A2 sentence`() {
        for (name in required) {
            val key = requireNotNull(PagesText.key(name)) { "No inventory entry for $name" }
            key.english.isNotBlank() shouldBe true
        }
        PagesText.english(PagesTextKey.DEMO_READERS) shouldBe
            "Use synthetic values. Anyone entitled to this design, including a promotion receiver, can read the saved samples."
        PagesText.english(PagesTextKey.DEMO_SAMPLE_DATA) shouldBe "Sample data"
    }

    @Test
    fun `a position has no place for a total, so an unknown total cannot be printed`() {
        PagesText.english(PagesTextKey.POSITION, mapOf("page" to "2")) shouldBe "Page 2"
        assertThrows<IllegalArgumentException> { PagesText.english(PagesTextKey.POSITION, mapOf("page" to "2", "total" to "9")) }
        assertThrows<IllegalArgumentException> { PagesText.english(PagesTextKey.POSITION) }
    }

    @Test
    fun `the inventory names each key once`() {
        val names = PagesTextKey.entries.map { it.key }
        names.toSet().size shouldBe names.size
    }
}
