package co.datapipelines.application.configurationstore

import co.datapipelines.application.configuration.CatalogProblem
import co.datapipelines.application.configuration.CatalogReader
import co.datapipelines.application.configuration.SettingConstraints
import co.datapipelines.application.configuration.SettingDefault
import co.datapipelines.application.configuration.SettingDefinition
import co.datapipelines.application.configuration.SettingRelease
import co.datapipelines.application.configuration.SettingsCatalog
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode

/** Stored release entries use catalog field names and resolved optional fields. */
internal object ConfigurationReleaseJson {
    fun encode(release: SettingRelease): ObjectNode {
        val node = release.definition?.let(::definition) ?: ConfigurationJson.objectNode().put("key", release.key)
        node.put("version", release.version)
        node.put("policy", release.policy.wire)
        node.put("minimum_reader_version", release.minimumReaderVersion)
        release.value?.let { node.set<JsonNode>("value", it) }
        return node
    }

    fun definition(value: SettingDefinition): ObjectNode =
        ConfigurationJson.objectNode().apply {
            val help = value.help
            val shape = value.shape
            val change = value.change
            put("key", value.key)
            putArray("aliases").also { array -> value.aliases.forEach(array::add) }
            put("category", help.category)
            put("label", help.label)
            put("description", help.description)
            set<JsonNode>("example", help.example)
            put("example_help", help.exampleHelp)
            if (help.anchor != value.key) put("help_anchor", help.anchor)
            putArray("dependencies").also { array -> help.dependencies.forEach(array::add) }
            help.risk?.let { put("risk", it) }
            put("type", shape.type.wire)
            shape.unit?.let { put("unit", it) }
            set<JsonNode>("constraints", constraints(shape.constraints))
            set<JsonNode>("default", default(shape.default))
            put("scope", change.scope.wire)
            put("owner", change.owner.wire)
            put("change_via", change.via.wire)
            put("apply_mode", change.applyMode.wire)
            change.instructions?.let { put("instructions", it) }
        }

    fun decode(
        rows: List<StoredSettingRelease>,
        versions: Map<String, Int>,
    ): SettingsCatalog {
        val root = ConfigurationJson.objectNode()
        val releases = root.putArray("settings")
        rows.forEach {
            releases.add(ConfigurationJson.readDocument(it.releaseJson, it.exactNumbers.path("release")))
        }
        val problems = mutableListOf<CatalogProblem>()
        val steps = CatalogReader(problems).releases(root)
        require(problems.isEmpty() || rows.isEmpty()) { "invalid_installed_release" }
        require(steps.zip(rows).all { (step, row) -> step.key == row.key && step.version == row.version && step.policy.wire == row.policy })
        checkResolvedDefinitions(steps.zip(rows))
        val catalog = SettingsCatalog(steps, emptyList())
        require(catalog.settings.associate { it.definition.key to it.latest.version } == versions) { "missing_installed_release" }
        return catalog
    }

    private fun checkResolvedDefinitions(rows: List<Pair<SettingRelease, StoredSettingRelease>>) {
        val definitions = mutableMapOf<String, SettingDefinition>()
        val lastVersions = mutableMapOf<String, Int>()
        for ((step, row) in rows) {
            require(step.version == (lastVersions.put(step.key, step.version) ?: 0) + 1)
            step.definition?.let { definitions[step.key] = it }
            val effective = definitions.getValue(step.key)
            val stored = ConfigurationJson.readDocument(row.descriptorJson, row.exactNumbers.path("descriptor"))
            require(definition(effective) == stored) { "invalid_installed_descriptor" }
        }
    }

    private fun constraints(value: SettingConstraints): ObjectNode =
        ConfigurationJson.objectNode().apply {
            value.min?.let { put("min", it) }
            value.max?.let { put("max", it) }
            value.minLength?.let { put("min_length", it) }
            value.maxLength?.let { put("max_length", it) }
            if (value.choices.isNotEmpty()) putArray("choices").also { array -> value.choices.forEach(array::add) }
        }

    private fun default(value: SettingDefault): ObjectNode =
        ConfigurationJson.objectNode().apply {
            when (value) {
                SettingDefault.Required -> {
                    put("kind", "required")
                }

                SettingDefault.Absent -> {
                    put("kind", "absent")
                }

                is SettingDefault.Derived -> {
                    put("kind", "derived").put("rule", value.rule)
                }

                is SettingDefault.Literal -> {
                    put("kind", "literal").set<JsonNode>("value", value.value)
                }

                is SettingDefault.Profile -> {
                    put("kind", "profile")
                    val profiles = putObject("profiles")
                    value.profiles.forEach { (name, entry) -> profiles.set<JsonNode>(name, default(entry)) }
                }
            }
        }
}

internal data class StoredSettingRelease(
    val key: String,
    val version: Int,
    val policy: String,
    val releaseJson: String,
    val descriptorJson: String,
    val exactNumbers: JsonNode,
)
