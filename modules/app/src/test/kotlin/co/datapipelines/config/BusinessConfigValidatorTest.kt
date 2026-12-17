package co.datapipelines.config

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.mock.env.MockEnvironment

/** §3.37 / §7 (#1292) — strict boolean validation for `datapipelines.business.enabled`. */
class BusinessConfigValidatorTest {
    @Test
    fun `unset, true, and false values pass validation`() {
        listOf(null, "false", "true", " FALSE ", "True").forEach { raw ->
            ConfigValidator.validate(ConfigSnapshots.valid().copy(businessEnabledRaw = raw)).violations.shouldBeEmpty()
        }
        BusinessRules.isBusinessEnabled(null) shouldBe false
        BusinessRules.isBusinessEnabled("false") shouldBe false
        BusinessRules.isBusinessEnabled(" true ") shouldBe true
    }

    @ParameterizedTest
    @ValueSource(strings = ["", " ", "yes", "no", "1", "0", "on", "off", "enabled"])
    fun `non-boolean values refuse startup with named key and env var`(raw: String) {
        val report = ConfigValidator.validate(ConfigSnapshots.valid().copy(businessEnabledRaw = raw))
        report.violations.shouldHaveSize(1)
        val message = report.violations.single()
        message shouldContain "datapipelines.business.enabled"
        message shouldContain "DATAPIPELINES_BUSINESS_ENABLED"
    }

    @Test
    fun `snapshot reads datapipelines business enabled raw value from environment`() {
        val env = MockEnvironment().withProperty("datapipelines.business.enabled", "maybe")
        val snapshot = ConfigValidator.snapshotFrom(env)
        snapshot.businessEnabledRaw shouldBe "maybe"
    }
}
