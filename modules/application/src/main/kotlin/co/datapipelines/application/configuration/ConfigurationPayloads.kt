package co.datapipelines.application.configuration

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import java.time.Instant

/**
 * The payloads of the configuration operations. Each names every field it gives out, so a property the store keeps for itself
 * can never appear in one. The value of a secret is left out wherever its key is shown.
 */
internal object ConfigurationPayloads {
    private val nodes = JsonNodeFactory.instance

    fun catalog(head: ConfigurationRevision): ObjectNode =
        identified(head.id).also { it.replace("descriptors", tree(SettingsProjection.of(head.installedCatalog))) }

    /** Also the document of `config-export`. */
    fun values(head: ConfigurationRevision): ObjectNode = identified(head.id).also { targets(it, head) }

    fun preview(
        base: ConfigurationHead,
        changes: List<ConfigurationChange>,
        catalog: SettingsCatalog,
    ): ObjectNode {
        val payload = identified(base)
        payload.replace("changes", changes(changes))
        payload.put("scope", SettingScope.INSTALLATION.wire)
        val effects = payload.putArray("effects")
        changes.forEach { change ->
            val mode = requireNotNull(catalog.find(change.key)) { "unknown_changed_key" }.definition.change.applyMode
            effects.addObject().put("key", change.key).put("apply_mode", mode.wire)
        }
        return payload
    }

    fun history(
        pinned: ConfigurationHead,
        entries: List<StoredHistoryEntry>,
        secrets: Set<String>,
        nextCursor: String?,
    ): ObjectNode {
        val payload = identified(pinned)
        val items = payload.putArray("items")
        entries.forEach { items.add(item(it, secrets)) }
        payload.put("next_cursor", nextCursor)
        return payload
    }

    fun historyDetail(
        revision: ConfigurationRevision,
        entry: StoredHistoryEntry,
    ): ObjectNode {
        val payload = item(entry, revision.installedCatalog.secretKeys())
        targets(payload, revision)
        val versions = payload.putObject("versions")
        revision.installedCatalog.settings
            .sortedBy { it.definition.key }
            .forEach { versions.put(it.definition.key, it.latest.version) }
        return payload
    }

    fun changes(changes: List<ConfigurationChange>): ArrayNode =
        nodes.arrayNode().also { array ->
            changes.forEach { change ->
                val row = array.addObject().put("key", change.key).put("action", change.action)
                row.replace("before", change.before.node())
                row.replace("after", change.after.node())
            }
        }

    private fun ConfigurationChange.Side?.node(): JsonNode {
        if (this == null) return nodes.nullNode()
        val side = nodes.objectNode().put("version", version)
        if (hasValue) side.replace("value", value ?: side.nullNode())
        return side
    }

    private fun item(
        entry: StoredHistoryEntry,
        secrets: Set<String>,
    ): ObjectNode {
        val row = identified(entry.id).put("saved_at", time(entry.savedAt)).put("actor", entry.actor).put("action", entry.action)
        row.replace("changes", changes(requireNotNull(entry.changes).map { ConfigurationChange.stored(it, secrets) }))
        return row
    }

    private fun targets(
        payload: ObjectNode,
        revision: ConfigurationRevision,
    ) {
        val secrets = revision.installedCatalog.secretKeys()
        val shown = revision.values.filterKeys { it !in secrets }.toSortedMap()
        val origins = revision.origins
        val values = payload.putObject("values")
        shown.forEach { (key, value) -> values.replace(key, value ?: values.nullNode()) }
        val baselines = payload.putObject("origins")
        shown.keys.forEach { key ->
            val origin = origins.getValue(key)
            val row = baselines.putObject(key)
            row.replace("value", origin.value ?: row.nullNode())
            row.put("input_kind", origin.inputKind.wire).put("alias", origin.alias)
        }
    }

    fun identified(id: ConfigurationHead): ObjectNode =
        nodes.objectNode().put("generation", id.generation.toString()).put("revision", id.revision)

    fun time(instant: Instant): String = instant.toString()

    private fun tree(value: Any?): JsonNode =
        when (value) {
            is JsonNode -> value.deepCopy()
            is String -> nodes.textNode(value)
            is Boolean -> nodes.booleanNode(value)
            is Int -> nodes.numberNode(value)
            is BigDecimal -> nodes.numberNode(value)
            is List<*> -> nodes.arrayNode().also { array -> value.forEach { array.add(tree(it)) } }
            is Map<*, *> -> nodes.objectNode().also { row -> value.forEach { (name, field) -> row.replace(name as String, tree(field)) } }
            else -> error("unsupported_projection_type")
        }
}

private fun SettingsCatalog.secretKeys(): Set<String> =
    settings.map { it.definition }.filter { it.secret }.mapTo(mutableSetOf()) { it.key }

internal fun ConfigurationRevision.secretKeys(): Set<String> = installedCatalog.secretKeys()
