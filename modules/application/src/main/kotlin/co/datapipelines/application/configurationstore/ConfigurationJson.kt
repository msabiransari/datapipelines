package co.datapipelines.application.configurationstore

import co.datapipelines.application.configuration.ConfigurationInputKind
import co.datapipelines.application.configuration.ConfigurationOrigin
import co.datapipelines.application.configuration.SettingType
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonPointer
import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import java.math.BigInteger

/** JSON representation shared by the first-run input adapter and durable target reader. */
object ConfigurationJson {
    private val mapper =
        ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .configure(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES, false)

    /** Convert deployment text into the same node type a subsequent store read produces. */
    fun deploymentValue(
        type: SettingType,
        text: String,
    ): JsonNode =
        read(
            when (type) {
                SettingType.INTEGER, SettingType.DURATION -> write(parseNumeric { BigInteger(text.trim()) })
                SettingType.NUMBER -> write(parseNumeric { BigDecimal(text.trim()) })
                SettingType.BOOLEAN -> write(parseBoolean(text))
                SettingType.ENUM, SettingType.STRING -> write(text)
                SettingType.LIST_PATTERN, SettingType.MAP_PATTERN -> throw IllegalArgumentException("unsupported_input_type")
            },
        )

    private fun parseBoolean(text: String): Boolean =
        when (text.trim().lowercase()) {
            "true", "on", "yes", "1" -> true
            "false", "off", "no", "0" -> false
            else -> throw IllegalArgumentException("invalid_deployment_input")
        }

    private inline fun <T> parseNumeric(parse: () -> T): T =
        try {
            parse()
        } catch (
            @Suppress("SwallowedException") badNumber: NumberFormatException, // The cause includes the original input.
        ) {
            throw IllegalArgumentException("invalid_deployment_input")
        }

    internal fun objectNode(): ObjectNode = mapper.createObjectNode()

    internal fun read(text: String): JsonNode =
        try {
            requireNotNull(mapper.readTree(text))
        } catch (
            @Suppress("SwallowedException") badJson: JsonProcessingException, // The cause can include a stored setting.
        ) {
            throw IllegalArgumentException("invalid_configuration_json")
        }

    internal fun write(value: Any): String =
        try {
            mapper.writeValueAsString(value)
        } catch (
            @Suppress("SwallowedException") badJson: JsonProcessingException, // The cause can include a stored setting.
        ) {
            throw IllegalArgumentException("invalid_configuration_json")
        }

    /**
     * PostgreSQL JSONB expands positive exponents and Jackson then sees an integer token. The canonical release form drops
     * trailing zeros. Retain those decimal spellings by JSON Pointer so they can be reconstructed through the same typed reader.
     */
    internal fun exactNumbers(vararg documents: Pair<String, JsonNode>): ObjectNode {
        val result = objectNode()
        documents.forEach { (name, document) ->
            val formats = objectNode()
            collectExactNumbers(document, "", formats)
            if (!formats.isEmpty) result.set<ObjectNode>(name, formats)
        }
        return result
    }

    private fun collectExactNumbers(
        node: JsonNode,
        path: String,
        formats: ObjectNode,
    ) {
        when {
            node.isBigDecimal && node.decimalValue().losesSpelling() -> {
                val number = node.decimalValue()
                val spelling = if (number.scale() == 0) "${number.toPlainString()}e0" else number.toString()
                formats.put(path, spelling)
            }

            node.isObject -> {
                node.properties().forEach { (name, child) ->
                    val escaped = name.replace("~", "~0").replace("/", "~1")
                    collectExactNumbers(child, "$path/$escaped", formats)
                }
            }

            node.isArray -> {
                node.forEachIndexed { index, child -> collectExactNumbers(child, "$path/$index", formats) }
            }
        }
    }

    private fun BigDecimal.losesSpelling(): Boolean = scale() <= 0 || stripTrailingZeros().scale() != scale()

    internal fun readDocument(
        text: String,
        exactNumbers: JsonNode,
    ): JsonNode {
        require(exactNumbers.isMissingNode || exactNumbers.isObject)
        val document = read(text)
        for ((path, spelling) in exactNumbers.properties()) {
            val pointer = JsonPointer.compile(path)
            val previous = document.at(pointer)
            val exact = read(requireNotNull(spelling.textValue()))
            require(previous.isNumber && exact.isBigDecimal && previous.decimalValue().compareTo(exact.decimalValue()) == 0)
            val parent = document.at(pointer.head())
            when (parent) {
                is ObjectNode -> parent.set<JsonNode>(pointer.last().matchingProperty, exact)
                is ArrayNode -> parent.set(pointer.last().matchingIndex, exact)
                else -> error("invalid_configuration_number_path")
            }
        }
        return document
    }

    internal fun values(node: JsonNode): Map<String, JsonNode?> =
        fields(node).mapValues { (_, value) -> value.takeUnless(JsonNode::isNull) }

    internal fun origins(origins: Map<String, ConfigurationOrigin>): JsonNode =
        mapper.valueToTree(
            origins.mapValues { (_, origin) ->
                mapOf(
                    "value" to origin.value,
                    "input_kind" to origin.inputKind.wire,
                    "alias" to origin.alias,
                    "initial_absent" to origin.initialAbsent,
                )
            },
        )

    internal fun origins(document: JsonNode): Map<String, ConfigurationOrigin> =
        fields(document).mapValues { (_, node) ->
            require(node.properties().map { it.key }.toSet() == ORIGIN_FIELDS)
            val kind = ConfigurationInputKind.entries.single { it.wire == node.path("input_kind").textValue() }
            val alias = node.path("alias")
            val initialAbsent = node.path("initial_absent")
            require((alias.isNull || alias.isTextual) && initialAbsent.isBoolean)
            // Taken from the row and never worked out from the value: the engine compares the two.
            ConfigurationOrigin(node.path("value").takeUnless(JsonNode::isNull), kind, initialAbsent.booleanValue(), alias.textValue())
        }

    internal fun versions(text: String): Map<String, Int> =
        fields(read(text)).mapValues { (_, node) ->
            require(node.isInt && node.intValue() > 0)
            node.intValue()
        }

    internal fun valueDocument(values: Map<String, JsonNode?>): JsonNode = mapper.valueToTree(values)

    private fun fields(node: JsonNode): Map<String, JsonNode> {
        require(node.isObject)
        return node.properties().associate { it.key to it.value }
    }

    private val ORIGIN_FIELDS = setOf("value", "input_kind", "alias", "initial_absent")
}
