package co.datapipelines.locale

import co.datapipelines.typesystem.SupportedPresentationLocales
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import java.util.Locale

class MessageCatalogsTest {
    @Test
    fun `English (US) ships the core values and reads left to right`() {
        val catalog = MessageCatalogs.forLocale(Locale.forLanguageTag("en-US"))
        catalog.locale shouldBe Locale.forLanguageTag("en-US")
        catalog.direction shouldBe TextDirection.LTR
        catalog.direction.value shouldBe "ltr"
        catalog.text("value.true") shouldBe "Yes"
        catalog.text("value.false") shouldBe "No"
        catalog.text("value.empty") shouldBe "No value"
    }

    @Test
    fun `Arabic (UAE) ships the core values and reads right to left`() {
        val catalog = MessageCatalogs.forLocale(Locale.forLanguageTag("ar-AE"))
        catalog.locale shouldBe Locale.forLanguageTag("ar-AE")
        catalog.direction shouldBe TextDirection.RTL
        catalog.direction.value shouldBe "rtl"
        catalog.text("value.true") shouldBe "\u0646\u0639\u0645"
        catalog.text("value.false") shouldBe "\u0644\u0627"
        catalog.text("value.empty") shouldBe "\u0644\u0627 \u062A\u0648\u062C\u062F \u0642\u064A\u0645\u0629"
    }

    @Test
    fun `every supported tag has a pack`() {
        for (tag in SupportedPresentationLocales.tags) {
            withClue(tag) { MessageCatalogs.forLocale(Locale.forLanguageTag(tag)).locale.toLanguageTag() shouldBe tag }
        }
    }

    @Test
    fun `any other locale is a call error, the JVM's own default among them`() {
        val unsupported =
            listOf("", "ar", "en", "ar-EG", "en-GB", "fr-FR", "ar-Arab-AE", "ar-AE-u-nu-arab", "en-US-x-private", "en-US-POSIX")
                .map { Locale.forLanguageTag(it) } + Locale.getDefault() + Locale.ROOT
        for (locale in unsupported) {
            withClue(locale.toLanguageTag()) {
                val error = shouldThrow<PresentationCallError> { MessageCatalogs.forLocale(locale) }
                error.message shouldContain "'${locale.toLanguageTag()}'"
            }
        }
    }

    private fun MessageCatalog.text(name: String): String = message(key(name))
}
