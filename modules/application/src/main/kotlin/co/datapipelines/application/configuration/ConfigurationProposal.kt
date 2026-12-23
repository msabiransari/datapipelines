package co.datapipelines.application.configuration

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature
import com.fasterxml.jackson.databind.node.ObjectNode
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException

/**
 * Reads the one document that preview, save and the host reset accept: `{"changes":[{"key":…,"action":…}]}`. `set` adds only
 * `value`, `reset` adds nothing and `restore` adds only `from_revision`. It is all or nothing, and a refusal never says what
 * the document held.
 */
object ConfigurationProposal {
    /** The largest document in bytes, whitespace included. A caller reads one byte more to tell a longer one. */
    const val MAX_BYTES = 64 * 1024

    private const val CHANGES = "changes"
    private const val KEY = "key"
    private const val ACTION = "action"
    private const val SET = "set"
    private const val VALUE = "value"
    private const val FROM_REVISION = "from_revision"

    private val mapper =
        ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .configure(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES, false)

    /** The edits in document order, or null when [document] is not one well-formed proposal. */
    internal fun read(document: ByteArray): List<ConfigurationEdit>? {
        val root = parse(document) ?: return null
        val changes = root.path(CHANGES)
        if (fields(root) != setOf(CHANGES) || !changes.isArray || !SettingValues.texts(root).all(HostText::isPrintable)) return null
        return changes.map { edit(it) ?: return null }
    }

    /** The edits by key in the shape they arrived in. The stored command holds this form, and a retry is compared with it. */
    internal fun normalized(edits: List<ConfigurationEdit>): JsonNode {
        val array = mapper.createArrayNode()
        edits.sortedBy { it.key }.forEach { edit ->
            val change = array.addObject().put(KEY, edit.key).put(ACTION, edit.action)
            when (edit) {
                is ConfigurationEdit.Set -> change.replace(VALUE, edit.value ?: change.nullNode())
                is ConfigurationEdit.Restore -> change.put(FROM_REVISION, edit.fromRevision)
                is ConfigurationEdit.Reset -> Unit
            }
        }
        return array
    }

    /**
     * The stored [document] with the number kinds of the values the command [accepted], keyed by setting. JSONB respells a
     * number (`1e1` comes back as `10`), so the request as stored cannot say which kind was accepted; the revision the
     * command wrote holds each `set` value under its key, nested values included. A leaf is replaced only where the accepted
     * value is a number of the same magnitude. The action, key, base and every other field stay as stored.
     */
    internal fun withAcceptedKinds(
        document: JsonNode,
        accepted: Map<String, JsonNode?>,
    ): JsonNode {
        val changes = document.path(CHANGES)
        if (!changes.isArray) return document
        return (document as ObjectNode).deepCopy().also { restored ->
            val edited = restored.putArray(CHANGES)
            changes.forEach { change ->
                val stored = change.path(VALUE)
                val key = change.path(KEY).textValue()
                val value = if (change.path(ACTION).textValue() == SET && change.has(VALUE)) accepted[key] else null
                val kind = withKind(stored, value)
                edited.add(if (kind === stored) change else (change as ObjectNode).deepCopy().set<JsonNode>(VALUE, kind))
            }
        }
    }

    /** [stored] with the numbers of [accepted] wherever both hold numbers of one magnitude. */
    private fun withKind(
        stored: JsonNode,
        accepted: JsonNode?,
    ): JsonNode =
        when {
            accepted == null -> {
                stored
            }

            stored.isNumber && accepted.isNumber -> {
                accepted.takeIf { sameMagnitude(it, stored) } ?: stored
            }

            stored.isObject && accepted.isObject -> {
                (stored as ObjectNode).deepCopy().also { copy ->
                    stored.properties().forEach { (name, child) -> copy.set<JsonNode>(name, withKind(child, accepted[name])) }
                }
            }

            stored.isArray && accepted.isArray && stored.size() == accepted.size() -> {
                mapper.createArrayNode().also { copy ->
                    stored.forEachIndexed { index, child -> copy.add(withKind(child, accepted[index])) }
                }
            }

            else -> {
                stored
            }
        }

    private fun sameMagnitude(
        one: JsonNode,
        other: JsonNode,
    ): Boolean = one.decimalValue().compareTo(other.decimalValue()) == 0

    private fun parse(document: ByteArray): JsonNode? {
        if (document.size > MAX_BYTES) return null
        return try {
            mapper.readTree(
                Charsets.UTF_8
                    .newDecoder()
                    .decode(ByteBuffer.wrap(document))
                    .toString(),
            )
        } catch (
            @Suppress("SwallowedException") badText: CharacterCodingException, // The cause describes the input.
        ) {
            null
        } catch (
            @Suppress("SwallowedException") badJson: JsonProcessingException, // The cause quotes the input.
        ) {
            null
        }
    }

    private fun edit(change: JsonNode): ConfigurationEdit? {
        val key = change.path(KEY).textValue() ?: return null
        val added = fields(change) - setOf(KEY, ACTION)
        return when (change.path(ACTION).textValue()) {
            "set" -> ConfigurationEdit.Set(key, change[VALUE]).takeIf { added == setOf(VALUE) }
            "reset" -> ConfigurationEdit.Reset(key).takeIf { added.isEmpty() }
            "restore" -> restore(key, change.path(FROM_REVISION)).takeIf { added == setOf(FROM_REVISION) }
            else -> null
        }
    }

    private fun restore(
        key: String,
        revision: JsonNode,
    ): ConfigurationEdit? =
        ConfigurationEdit
            .Restore(key, revision.longValue())
            .takeIf { revision.isIntegralNumber && revision.canConvertToLong() && it.fromRevision > 0 }

    private fun fields(node: JsonNode): Set<String> = node.fieldNames().asSequence().toSet()
}

/** The action a proposal names, and the one its history row shows. */
internal val ConfigurationEdit.action: String
    get() =
        when (this) {
            is ConfigurationEdit.Set -> "set"
            is ConfigurationEdit.Reset -> "reset"
            is ConfigurationEdit.Restore -> "restore"
        }
