package co.datapipelines.web.config

import co.datapipelines.pipeline.OrgContext
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.boot.context.properties.bind.Bindable
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource

class OrgPropertiesTest {
    @Test
    fun `omitted locale uses the binder default and only configured keys are available`() {
        val org = bind(mapOf("datapipelines.org.timezone" to "UTC")).toContext()

        org.values shouldBe OrgContext.DEFAULTS.values
        org.values["org_locale"] shouldBe "en-US"
        org.keys.toList() shouldBe REQUIRED_KEYS
        OrgContext.KEYS shouldBe REQUIRED_KEYS + "org_currency_code"
    }

    @Test
    fun `canonical locale and configured code are appended independently of legacy currency`() {
        val org =
            bind(
                mapOf(
                    "datapipelines.org.locale" to "AR-ae",
                    "datapipelines.org.timezone" to "Asia/Dubai",
                    "datapipelines.org.currency.code" to "AED",
                ),
            ).toContext()

        org.keys.toList() shouldBe REQUIRED_KEYS + "org_currency_code"
        org.values["org_locale"] shouldBe "ar-AE"
        org.values["org_currency_code"] shouldBe "AED"
        org.values["org_timezone"] shouldBe "Asia/Dubai"
        org.values["org_currency_name"] shouldBe "Dollar"
        org.values["org_currency_symbol"] shouldBe "$"
    }

    @Test
    fun `an explicitly empty currency code is omitted from the context`() {
        val org = bind(mapOf("datapipelines.org.currency.code" to "")).toContext()

        org.values.containsKey("org_currency_code") shouldBe false
        org.keys.toList() shouldBe REQUIRED_KEYS
    }

    @Test
    fun `projection refuses an explicitly empty or unsupported locale`() {
        val empty = bind(mapOf("datapipelines.org.locale" to ""))
        empty.locale shouldBe ""
        shouldThrow<IllegalStateException> { empty.toContext() }

        val unsupported = bind(mapOf("datapipelines.org.locale" to "en-GB"))
        shouldThrow<IllegalStateException> { unsupported.toContext() }
    }

    @Test
    fun `a padded timezone reaches OrgContext trimmed`() {
        val org = bind(mapOf("datapipelines.org.timezone" to "  Asia/Dubai  ")).toContext()

        org.values["org_timezone"] shouldBe "Asia/Dubai"
    }

    private fun bind(source: Map<String, String>): OrgProperties =
        Binder(MapConfigurationPropertySource(source))
            .bind("datapipelines.org", Bindable.of(OrgProperties::class.java))
            .get()

    private companion object {
        val REQUIRED_KEYS =
            listOf("org_currency_name", "org_currency_symbol", "org_fiscal_start_date", "org_week_start", "org_timezone", "org_locale")
    }
}
