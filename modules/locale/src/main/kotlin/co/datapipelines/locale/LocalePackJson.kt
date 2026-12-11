package co.datapipelines.locale

import com.fasterxml.jackson.core.JacksonException
import com.fasterxml.jackson.core.StreamReadFeature
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.json.JsonMapper
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException

/** Whether a message has one text or one text per plural category. [wire] is its name in the manifest. */
internal enum class MessageKind(
    val wire: String,
) {
    PLAIN("plain"),
    PLURAL("plural"),
}

/** One message a consumer declares in the manifest; every pack must carry it. [family] names the owning consumer. */
internal data class ManifestEntry(
    val key: String,
    val kind: MessageKind,
    val arguments: Set<String>,
    val family: String,
)

/** A message as a pack's JSON spells it, not yet compared with the manifest. */
internal sealed interface ParsedMessage {
    data class Text(
        val text: String,
    ) : ParsedMessage

    data class Branches(
        val byCategory: Map<String, String>,
    ) : ParsedMessage
}

/** One pack's messages beside the manifest they must satisfy. */
internal data class ParsedCatalog(
    val pack: PresentationPack,
    val manifest: List<ManifestEntry>,
    val messages: Map<String, ParsedMessage>,
)

/**
 * Reads the manifest and the packs: strict UTF-8, strict JSON, no duplicate members. Every reader adds what it
 * refuses to `problems`, each line naming the file, and returns null when the file cannot be used.
 */
internal object LocalePackJson {
    private const val KEY = "key"
    private const val KIND = "kind"
    private const val ARGUMENTS = "arguments"
    private const val FAMILY = "family"
    private val ENTRY_MEMBERS = setOf(KEY, KIND, ARGUMENTS, FAMILY)

    private val mapper: JsonMapper =
        JsonMapper
            .builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build()

    fun manifest(
        file: String,
        bytes: ByteArray,
        problems: MutableList<String>,
    ): List<ManifestEntry>? {
        val root = tree(file, bytes, problems) ?: return null
        if (!root.isArray) {
            problems += "$file: must be a JSON array of message entries"
            return null
        }
        val found = mutableListOf<String>()
        val entries = root.mapIndexedNotNull { index, node -> entry(node) { found += "$file: entry $index $it" } }
        val repeated = entries.groupingBy { it.key }.eachCount().filterValues { it > 1 }
        found += repeated.keys.map { "$file: key '$it' is declared more than once" }
        problems += found
        return entries.takeIf { found.isEmpty() }
    }

    fun messages(
        file: String,
        bytes: ByteArray,
        problems: MutableList<String>,
    ): Map<String, ParsedMessage>? {
        val root = tree(file, bytes, problems) ?: return null
        if (!root.isObject) {
            problems += "$file: must be a JSON object of messages"
            return null
        }
        val messages = linkedMapOf<String, ParsedMessage>()
        for ((key, node) in root.properties()) {
            val message = message(node)
            if (message == null) {
                problems += "$file: key '$key' must be a string, or an object of strings by plural category"
            } else {
                messages[key] = message
            }
        }
        return messages.takeIf { it.size == root.size() }
    }

    private fun entry(
        node: JsonNode,
        refuse: (String) -> Unit,
    ): ManifestEntry? {
        val members = node.fieldNames().asSequence().toSet()
        if (members != ENTRY_MEMBERS) {
            refuse("must be an object with exactly the members $ENTRY_MEMBERS")
            return null
        }
        val key = text(node[KEY])
        val family = text(node[FAMILY])
        val kind = MessageKind.entries.firstOrNull { it.wire == node[KIND].textValue() }
        val arguments = arguments(node[ARGUMENTS])
        val label = "('${node[KEY].asText()}')"
        if (key == null) refuse("needs a '$KEY' that is a non-blank string")
        if (family == null) refuse("$label needs a '$FAMILY' that is a non-blank string")
        if (kind == null) refuse("$label needs a '$KIND' that is one of ${MessageKind.entries.map { it.wire }}")
        if (arguments == null) {
            refuse("$label needs '$ARGUMENTS' that are distinct placeholder names other than '${MessageTemplate.COUNT}'")
        }
        val complete = key != null && family != null && kind != null && arguments != null
        return if (complete) ManifestEntry(key, kind, arguments, family) else null
    }

    private fun text(node: JsonNode): String? = node.textValue()?.takeIf { it.isNotBlank() }

    private fun arguments(node: JsonNode): Set<String>? {
        if (!node.isArray || node.any { !it.isTextual }) return null
        val names = node.map { it.textValue() }
        val valid = names.all { MessageTemplate.isName(it) && it != MessageTemplate.COUNT }
        return names.toSet().takeIf { valid && it.size == names.size }
    }

    private fun message(node: JsonNode): ParsedMessage? =
        when {
            node.isTextual -> {
                ParsedMessage.Text(node.textValue())
            }

            node.isObject && node.all { it.isTextual } -> {
                ParsedMessage.Branches(node.properties().associate { (category, text) -> category to text.textValue() })
            }

            else -> {
                null
            }
        }

    private fun tree(
        file: String,
        bytes: ByteArray,
        problems: MutableList<String>,
    ): JsonNode? =
        try {
            // The decoder refuses malformed input; Jackson, handed bytes, would guess between the UTF encodings.
            mapper.readTree(
                Charsets.UTF_8
                    .newDecoder()
                    .decode(ByteBuffer.wrap(bytes))
                    .toString(),
            )
        } catch (failure: CharacterCodingException) {
            problems += "$file: is not valid UTF-8 (${failure.message})"
            null
        } catch (failure: JacksonException) {
            problems += "$file: is not valid JSON (${failure.originalMessage})"
            null
        }
}
