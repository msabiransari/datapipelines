package co.datapipelines.web.configuration

import co.datapipelines.application.configuration.SettingType
import com.fasterxml.jackson.databind.JsonNode
import org.springframework.boot.context.properties.bind.Bindable
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource

/** Binds a required managed value from the engine's typed candidate alone. */
object IsolatedConfigurationBinder {
    fun <T : Any> bind(
        key: String,
        type: SettingType,
        value: JsonNode,
        target: Class<T>,
    ): T {
        val approved =
            when (type) {
                SettingType.INTEGER, SettingType.DURATION -> value.takeIf(JsonNode::isIntegralNumber)?.numberValue()
                SettingType.NUMBER -> value.takeIf(JsonNode::isNumber)?.numberValue()
                SettingType.BOOLEAN -> value.takeIf(JsonNode::isBoolean)?.booleanValue()
                SettingType.ENUM, SettingType.STRING -> value.textValue()
                SettingType.LIST_PATTERN, SettingType.MAP_PATTERN -> null
            }
        requireNotNull(approved) { "missing_or_invalid_managed_input" }
        val inputs = MapConfigurationPropertySource(mapOf(key to approved))
        return Binder(inputs).bind(key, Bindable.of(target)).get()
    }
}
