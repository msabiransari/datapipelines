package co.datapipelines.application.configuration

import com.fasterxml.jackson.databind.JsonNode

/** One entry of a diff. A null side is an absence, and a side without a value belongs to a key the database does not own. */
internal class ConfigurationChange(
    val key: String,
    val action: String,
    val before: Side?,
    val after: Side?,
) {
    class Side(
        val version: Int,
        val hasValue: Boolean,
        val value: JsonNode?,
    )

    companion object {
        /**
         * What [edits] changed from [head] to [target], by key. A former target that [isRepresentable] refuses is an absence: what
         * it held was never approved, so no diff or audit row repeats it. An edit that changed nothing has no entry.
         */
        fun between(
            head: ConfigurationRevision,
            target: ConfigurationRevision,
            edits: List<ConfigurationEdit>,
            isRepresentable: (SettingDefinition) -> Boolean,
        ): List<ConfigurationChange> {
            val before = head.values
            val after = target.values
            val secrets = head.secretKeys()
            return edits
                .filter { it.key !in before || before[it.key] != after[it.key] }
                .sortedBy { it.key }
                .map { edit ->
                    val setting = requireNotNull(target.installedCatalog.find(edit.key)) { "unknown_changed_key" }
                    val shown = edit.key !in secrets
                    val former = Side(setting.latest.version, shown, before[edit.key].takeIf { shown })
                    ConfigurationChange(
                        edit.key,
                        edit.action,
                        former.takeIf { isRepresentable(setting.definition) },
                        Side(setting.latest.version, shown, after[edit.key].takeIf { shown }),
                    )
                }
        }

        /** Reads the documented names of one stored element. An upgrade keeps others beside them for its own audit. */
        fun stored(
            element: JsonNode,
            secrets: Set<String>,
        ): ConfigurationChange {
            val key = requireNotNull(element.path("key").textValue()) { "invalid_stored_change" }
            val action = requireNotNull(element.path("action").textValue()) { "invalid_stored_change" }
            return ConfigurationChange(
                key,
                action,
                side(element.path("before"), key in secrets),
                side(element.path("after"), key in secrets),
            )
        }

        private fun side(
            node: JsonNode,
            secret: Boolean,
        ): Side? {
            if (!node.isObject) return null
            val version = node.path("version")
            require(version.isInt) { "invalid_stored_change" }
            return Side(version.intValue(), node.has("value") && !secret, node.get("value").copyValue().takeUnless { secret })
        }
    }
}
