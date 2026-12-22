package co.datapipelines.web.configuration

import co.datapipelines.application.configuration.SettingType
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class IsolatedConfigurationBinderTest {
    private val mapper = ObjectMapper()

    @Test
    fun `typed false zero and empty values bind without a fallback`() {
        IsolatedConfigurationBinder.bind(KEY, SettingType.INTEGER, mapper.readTree("0"), Int::class.javaObjectType) shouldBe 0
        IsolatedConfigurationBinder.bind(KEY, SettingType.BOOLEAN, mapper.readTree("false"), Boolean::class.javaObjectType) shouldBe false
        IsolatedConfigurationBinder.bind(KEY, SettingType.STRING, mapper.readTree("\"\""), String::class.java) shouldBe ""
    }

    @Test
    fun `refuses missing and mistyped inputs before Spring conversion`() {
        for (source in listOf("null", "\"21\"", "21.0")) {
            shouldThrow<IllegalArgumentException> {
                IsolatedConfigurationBinder.bind(KEY, SettingType.INTEGER, mapper.readTree(source), Int::class.javaObjectType)
            }.message shouldBe "missing_or_invalid_managed_input"
        }
    }

    @Test
    fun `leaves literal placeholders as approved text`() {
        val text = "\${unrelated.setting:default}"
        IsolatedConfigurationBinder.bind(KEY, SettingType.STRING, mapper.valueToTree(text), String::class.java) shouldBe text
    }

    private companion object {
        const val KEY = "datapipelines.fixture.window"
    }
}
