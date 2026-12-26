package co.datapipelines.application.configuration

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import java.math.BigDecimal
import java.math.BigInteger

/** Checks a typed value against a setting's type and limits. Used for defaults, examples and release values alike. */
internal object SettingValues {
    private val json = JsonNodeFactory.instance

    /** Why [value] does not fit [shape], or null. The text never quotes the value. */
    fun problem(
        value: JsonNode,
        shape: SettingShape,
    ): String? {
        val limits = shape.constraints
        return when (shape.type) {
            SettingType.INTEGER, SettingType.DURATION -> if (value.isIntegralNumber) range(value, limits) else "it is not a whole number"
            SettingType.NUMBER -> if (value.isNumber) range(value, limits) else "it is not a number"
            SettingType.BOOLEAN -> "it is not true or false".takeUnless { value.isBoolean }
            SettingType.ENUM -> "it is not one of the choices".takeUnless { value.isTextual && value.textValue() in limits.choices }
            SettingType.STRING -> if (value.isTextual) length(value.textValue(), limits) else "it is not text"
            SettingType.LIST_PATTERN, SettingType.MAP_PATTERN -> "it is empty".takeIf { value.isNull }
        }
    }

    private fun range(
        value: JsonNode,
        limits: SettingConstraints,
    ): String? {
        val number: BigDecimal = value.decimalValue()
        val below = limits.min != null && number < limits.min
        val above = limits.max != null && number > limits.max
        return "it is outside the declared bounds".takeIf { below || above }
    }

    private fun length(
        text: String,
        limits: SettingConstraints,
    ): String? {
        val length = text.codePointCount(0, text.length)
        return "its length is outside the declared bounds"
            .takeUnless { length >= (limits.minLength ?: 0) && length <= (limits.maxLength ?: Int.MAX_VALUE) }
    }

    /** The JSON form of what a consumer holds. Any other type needs its adapter's own `encode`. */
    fun scalar(value: Any): JsonNode =
        when (value) {
            is JsonNode -> value.deepCopy()
            is Int -> json.numberNode(value)
            is Long -> json.numberNode(value)
            is BigInteger -> json.numberNode(value)
            is BigDecimal -> json.numberNode(value)
            is Boolean -> json.booleanNode(value)
            is String -> json.textNode(value)
            else -> throw IllegalArgumentException("unsupported_readback_type")
        }

    /** Whether two typed values are equal. A number has one value however many digits or bytes hold it. */
    fun same(
        one: JsonNode?,
        other: JsonNode?,
    ): Boolean =
        if (one?.isNumber == true && other?.isNumber == true) {
            one.decimalValue().compareTo(other.decimalValue()) == 0
        } else {
            one == other
        }

    /** Every text inside [value], for the checks that apply to whatever is shown. */
    fun texts(value: JsonNode): List<String> =
        when {
            value.isTextual -> listOf(value.textValue())
            value.isObject -> value.fieldNames().asSequence().toList() + value.flatMap(::texts)
            else -> value.flatMap(::texts)
        }
}
