package co.datapipelines.application.configuration

import co.datapipelines.application.configuration.CatalogProblem.Code
import com.fasterxml.jackson.databind.JsonNode
import java.math.BigDecimal

/**
 * Reads the fields of one mapping. A bad field is recorded in [problems] and read as a harmless stand-in, so one pass
 * reports every bad field. The loader discards everything read as soon as [problems] is not empty.
 */
internal class CatalogFields(
    val position: String,
    private val node: JsonNode,
    private val problems: MutableList<CatalogProblem>,
) {
    fun report(
        code: Code,
        detail: String,
    ) {
        problems += CatalogProblem(code, position, detail)
    }

    fun has(name: String): Boolean = node.has(name)

    /** Refuses every field outside [allowed]. An unknown name is input, so only their number is reported. */
    fun allowOnly(allowed: Set<String>) {
        if (!node.isObject) report(Code.INVALID_FIELD, "it is not a mapping")
        val unknown = node.fieldNames().asSequence().count { it !in allowed }
        if (unknown > 0) report(Code.UNKNOWN_FIELD, "$unknown field(s) are outside ${allowed.sorted().joinToString()}")
    }

    fun required(name: String): JsonNode? {
        val value = node.get(name)
        if (value == null || value.isNull) report(Code.MISSING_FIELD, "`$name` is required")
        return value?.takeUnless { it.isNull }
    }

    fun text(name: String): String = required(name)?.let { textOf(name, it) }.orEmpty()

    fun optionalText(name: String): String? = if (has(name)) text(name) else null

    /** Text that is not prose, such as a key, checked against [pattern]. */
    fun name(
        name: String,
        pattern: Regex,
    ): String {
        val value = required(name) ?: return ""
        if (!value.isTextual || !pattern.matches(value.textValue())) report(Code.INVALID_FIELD, "`$name` is not a valid name")
        return value.asText()
    }

    fun names(
        name: String,
        pattern: Regex,
    ): List<String> {
        val values = strings(name)
        if (values.any { !pattern.matches(it) }) report(Code.INVALID_FIELD, "`$name` holds an invalid name")
        return values
    }

    /** A list of distinct strings. */
    fun strings(name: String): List<String> {
        val value = required(name) ?: return emptyList()
        val items = value.toList()
        if (!value.isArray || items.any { !it.isTextual }) report(Code.INVALID_FIELD, "`$name` is not a list of strings")
        if (items.distinct().size != items.size) report(Code.INVALID_FIELD, "`$name` repeats a value")
        return items.map { it.asText() }
    }

    fun positiveInt(name: String): Int {
        val value = required(name) ?: return 1
        if (!value.isInt || value.intValue() < 1) report(Code.INVALID_FIELD, "`$name` is not a positive integer")
        return value.asInt()
    }

    fun decimal(name: String): BigDecimal? {
        val value = node.get(name) ?: return null
        if (!value.isNumber) report(Code.INVALID_FIELD, "`$name` is not a number")
        return value.takeIf { it.isNumber }?.decimalValue()
    }

    fun length(name: String): Int? {
        val value = node.get(name) ?: return null
        if (!value.isInt || value.intValue() < 0) report(Code.INVALID_FIELD, "`$name` is not a length")
        return value.asInt()
    }

    fun <T> token(
        name: String,
        vocabulary: List<T>,
    ): T where T : CatalogToken {
        val value = required(name)
        val match = vocabulary.firstOrNull { value?.isTextual == true && it.wire == value.textValue() }
        if (value != null && match == null) {
            report(Code.INVALID_FIELD, "`$name` is not one of ${vocabulary.joinToString { it.wire }}")
        }
        return match ?: vocabulary.first()
    }

    /** The reader of a nested mapping, reporting under the same position. */
    fun nested(name: String): CatalogFields? = required(name)?.let { CatalogFields(position, it, problems) }

    fun entries(): List<Pair<String, JsonNode>> = node.fields().asSequence().map { it.key to it.value }.toList()

    private fun textOf(
        name: String,
        value: JsonNode,
    ): String {
        if (!value.isTextual) report(Code.INVALID_FIELD, "`$name` is not text")
        CatalogText.problem(value.asText())?.let { report(Code.UNSAFE_TEXT, "`$name` cannot be published because $it") }
        return value.asText()
    }
}
