package co.datapipelines.application.configuration

import com.fasterxml.jackson.databind.JsonNode

/** Formats one public descriptor returned by [SettingsProjection]. Private state is outside that contract. */
class SettingsHelpEntry(
    private val fields: Map<String, Any>,
) {
    val key: String get() = prose("key")
    val category: String get() = prose("category")
    val heading: String get() = code(key)
    val fieldNames: Set<String> get() = fields.keys

    /** Trusted cell wording still applies when the full installed field agrees with the release field for this key. */
    internal fun cell(
        name: String,
        wording: String?,
        release: Map<String, Any>,
    ): String = if (wording != null && fields.getValue(name) == release[name]) wording else display(name)

    /** The value in its Markdown context. The catalog loader validates authored prose separately from literal data. */
    fun display(name: String): String =
        when (name) {
            "category", "label", "description", "example_help", "unit", "risk", "instructions" -> prose(name)
            "default" -> default(fields.getValue(name) as Map<*, *>)
            "aliases" -> (fields.getValue(name) as List<*>).joinToString(" or ") { literal(it) }
            else -> literal(fields.getValue(name))
        }

    /** The manual's example and instructions beneath a placement table. */
    internal fun exampleItem(): String {
        val unit = optionalProse("unit")?.let { " $it" }.orEmpty()
        val risk = optionalProse("risk")?.let { " Risk: $it" }.orEmpty()
        val instructions = optionalProse("instructions") ?: "Edit it under Configuration."
        return "- $heading: for example ${display("example")}$unit. ${prose("example_help")}$risk To change it: $instructions"
    }

    private fun prose(name: String): String = fields.getValue(name) as String

    private fun optionalProse(name: String): String? = fields[name] as String?

    private fun default(descriptor: Map<*, *>): String =
        when (descriptor["kind"]) {
            "required" -> {
                "(required)"
            }

            "absent" -> {
                "(none)"
            }

            "literal" -> {
                plain(descriptor["value"] as JsonNode).let { if (it.isEmpty()) "(empty)" else code(it) }
            }

            "derived" -> {
                descriptor["rule"] as String
            }

            "profile" -> {
                (descriptor["profiles"] as Map<*, *>).entries.joinToString("; ") { (name, nested) ->
                    default(nested as Map<*, *>) + " (" + code(name.toString()) + ")"
                }
            }

            else -> {
                error("Unknown public default kind")
            }
        }

    private fun literal(value: Any?): String =
        when (value) {
            is JsonNode -> {
                code(plain(value))
            }

            is List<*> -> {
                value.joinToString(", ", prefix = "[", postfix = "]") { literal(it) }
            }

            is Map<*, *> -> {
                value.entries.joinToString(", ", prefix = "{", postfix = "}") { (name, item) ->
                    "${code(name.toString())}: ${literal(item)}"
                }
            }

            else -> {
                code(value.toString())
            }
        }

    private fun plain(value: JsonNode): String =
        when {
            value.isObject -> value.properties().joinToString(", ", "{", "}") { (key, item) -> "$key: ${plain(item)}" }
            value.isArray -> value.joinToString(", ", "[", "]") { plain(it) }
            value.isBigDecimal -> value.decimalValue().toPlainString()
            else -> value.asText()
        }

    companion object {
        private val BACKTICKS = Regex("`+")

        /** GFM needs table separators escaped even within an inline code span. */
        internal fun tableCell(text: String): String = text.replace("|", "\\|")

        private fun code(value: String): String {
            val text = value.replace("\r", "\\r").replace("\n", "\\n")
            if (text.isEmpty()) return "`\"\"`"
            val longest = BACKTICKS.findAll(text).maxOfOrNull { it.value.length } ?: 0
            val delimiter = "`".repeat(longest + 1)
            val padding = if (longest > 0 || (text.startsWith(" ") && text.endsWith(" "))) " " else ""
            return "$delimiter$padding$text$padding$delimiter"
        }
    }
}
