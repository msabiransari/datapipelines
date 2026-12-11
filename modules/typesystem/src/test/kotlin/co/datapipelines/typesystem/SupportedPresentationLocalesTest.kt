package co.datapipelines.typesystem

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EmptySource
import org.junit.jupiter.params.provider.ValueSource

class SupportedPresentationLocalesTest {
    @Test
    fun `supported tags are in pack registration order`() {
        SupportedPresentationLocales.tags shouldBe listOf("en-US", "ar-AE")
    }

    @Test
    fun `consumers cannot register more supported tags`() {
        shouldThrow<UnsupportedOperationException> {
            (SupportedPresentationLocales.tags as MutableList<String>).add("en-GB")
        }
    }

    @ParameterizedTest
    @CsvSource("en-US,en-US", "EN-us,en-US", "ar-AE,ar-AE", "AR-ae,ar-AE")
    fun `supported tags canonicalize ASCII case`(
        raw: String,
        canonical: String,
    ) {
        SupportedPresentationLocales.canonicalOrNull(raw) shouldBe canonical
    }

    @ParameterizedTest
    @EmptySource
    @ValueSource(strings = [" ar-AE ", "en-US\n", "en-GB", "ar", "ar_AE", "ar-Arab-AE", "ar-Latn-AE", "ar-AE-u-nu-arab", "ɑr-AE"])
    fun `only the two supported language region tags are accepted`(raw: String) {
        SupportedPresentationLocales.canonicalOrNull(raw) shouldBe null
    }
}
