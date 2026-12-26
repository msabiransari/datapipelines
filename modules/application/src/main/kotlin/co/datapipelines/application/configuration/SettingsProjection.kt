package co.datapipelines.application.configuration

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode

/**
 * The public view of the catalog: every descriptor by category and then key, with the documented fields and no others. It
 * holds release definitions only, so no installation's value, status or credential can appear in it.
 */
object SettingsProjection {
    fun of(catalog: SettingsCatalog): List<Map<String, Any>> = catalog.settings.map(::descriptor)

    /**
     * PostgreSQL JSONB preserves values and array order, but sorts object members. Use the packaged public definitions
     * for member order where they know the exact setting and field. Every displayed value still comes from [installed].
     */
    fun forInstalledHelp(
        installed: SettingsCatalog,
        release: SettingsCatalog,
    ): List<Map<String, Any>> {
        val ordered = of(release).associateBy { it.getValue("key") }
        return of(installed).map { descriptor ->
            val order = ordered[descriptor.getValue("key")].orEmpty()
            descriptor.mapValues { (field, value) -> alignOrder(value, order[field]) ?: value }
        }
    }

    private fun alignOrder(
        value: Any?,
        order: Any?,
    ): Any? =
        when {
            value is ObjectNode && order is ObjectNode -> {
                orderObject(value, order)
            }

            value is ArrayNode && order is ArrayNode -> {
                value.arrayNode().apply { value.forEachIndexed { index, item -> add(alignOrder(item, order.get(index)) as JsonNode) } }
            }

            value is Map<*, *> && order is Map<*, *> -> {
                keysInOrder(value.keys, order.keys).associateWith { alignOrder(value[it], order[it]) }
            }

            else -> {
                value
            }
        }

    private fun orderObject(
        value: ObjectNode,
        order: ObjectNode,
    ): ObjectNode {
        val keys = value.properties().mapTo(linkedSetOf()) { it.key }
        val positions = order.properties().mapTo(linkedSetOf()) { it.key }
        val result = value.objectNode()
        keysInOrder(keys, positions).forEach { key -> result.set<JsonNode>(key, alignOrder(value.get(key), order.get(key)) as JsonNode) }
        return result
    }

    private fun <T> keysInOrder(
        keys: Set<T>,
        positions: Set<T>,
    ): List<T> = positions.filter { it in keys } + keys.filterNot { it in positions }

    private fun descriptor(setting: InstalledSetting): Map<String, Any> =
        buildMap {
            val definition = setting.definition
            put("key", definition.key)
            put("version", setting.latest.version)
            put("policy", setting.latest.policy.wire)
            put("minimum_reader_version", setting.latest.minimumReaderVersion)
            putAll(help(definition.help))
            put("aliases", definition.aliases)
            put("type", definition.shape.type.wire)
            definition.shape.unit?.let { put("unit", it) }
            put("constraints", constraints(definition.shape.constraints))
            put("default", default(definition.shape.default))
            put("scope", definition.change.scope.wire)
            put("owner", definition.change.owner.wire)
            put("change_via", definition.change.via.wire)
            put("ui_editable", definition.uiEditable)
            put("apply_mode", definition.change.applyMode.wire)
            definition.change.instructions?.let { put("instructions", it) }
        }

    private fun help(help: SettingHelp): Map<String, Any> =
        buildMap {
            put("category", help.category)
            put("label", help.label)
            put("description", help.description)
            put("example", help.example)
            put("example_help", help.exampleHelp)
            put("help_anchor", help.anchor)
            if (help.dependencies.isNotEmpty()) put("dependencies", help.dependencies)
            help.risk?.let { put("risk", it) }
        }

    private fun constraints(limits: SettingConstraints): Map<String, Any> =
        buildMap {
            limits.min?.let { put("min", it) }
            limits.max?.let { put("max", it) }
            limits.minLength?.let { put("min_length", it) }
            limits.maxLength?.let { put("max_length", it) }
            if (limits.choices.isNotEmpty()) put("choices", limits.choices)
        }

    private fun default(default: SettingDefault): Map<String, Any> =
        when (default) {
            SettingDefault.Required -> mapOf("kind" to "required")
            SettingDefault.Absent -> mapOf("kind" to "absent")
            is SettingDefault.Literal -> mapOf<String, Any>("kind" to "literal", "value" to default.value)
            is SettingDefault.Derived -> mapOf("kind" to "derived", "rule" to default.rule)
            is SettingDefault.Profile -> mapOf("kind" to "profile", "profiles" to default.profiles.mapValues { default(it.value) })
        }
}
