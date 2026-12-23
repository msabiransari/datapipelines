package co.datapipelines.application.configurationstore

import co.datapipelines.application.configuration.ConfigurationInputKind
import co.datapipelines.application.configuration.SettingReading
import co.datapipelines.application.configuration.StartupInput
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode

/**
 * The `observations_json` document: for each managed key its startup input, its last good reading once there is one, and what
 * the attempt after that read when a consumer disagreed with the target.
 */
internal object ConfigurationObservationJson {
    fun registered(startup: Map<String, StartupInput>): String {
        val document = ConfigurationJson.objectNode()
        startup.toSortedMap().forEach { (key, input) -> document.putObject(key).set<JsonNode>(STARTUP, document(input)) }
        return ConfigurationJson.write(document)
    }

    /** The startup inputs belong to the boot and stay as they were registered. Everything else is replaced by [readings]. */
    fun sampled(
        stored: String,
        readings: Map<String, SettingReading>,
    ): String = rewritten(stored, readings.keys, setOf(STARTUP)) { key, entry -> readings[key]?.let { put(entry, it) } }

    /** Keeps the last good readings, and beside them only what this attempt [read], which is nothing when it read nothing. */
    fun attempted(
        stored: String,
        read: Map<String, SettingReading> = emptyMap(),
    ): String =
        rewritten(stored, read.keys, setOf(STARTUP, RESULT, ACTUAL)) { key, entry ->
            read[key]?.let { put(entry.putObject(ATTEMPT), it) }
        }

    private fun rewritten(
        stored: String,
        keys: Set<String>,
        kept: Set<String>,
        add: (String, ObjectNode) -> Unit,
    ): String {
        val before = ConfigurationJson.read(stored)
        val document = ConfigurationJson.objectNode()
        (before.fieldNames().asSequence() + keys).toSortedSet().forEach { key ->
            val entry = document.putObject(key)
            before
                .path(key)
                .properties()
                .filter { it.key in kept }
                .forEach { (name, value) -> entry.set<JsonNode>(name, value) }
            add(key, entry)
        }
        return ConfigurationJson.write(document)
    }

    private fun put(
        entry: ObjectNode,
        reading: SettingReading,
    ) {
        entry.put(RESULT, reading.result.wire)
        entry.set<JsonNode>(ACTUAL, reading.actual)
    }

    fun startup(entry: JsonNode): StartupInput {
        val stored = entry.path(STARTUP)
        val state = StartupInput.State.entries.singleOrNull { it.wire == stored.path("state").textValue() }
        val kind = ConfigurationInputKind.entries.singleOrNull { it.wire == stored.path("input_kind").textValue() }
        if (state == null || kind == null) return StartupInput(StartupInput.State.UNKNOWN)
        val value = stored.get("value").takeIf { state == StartupInput.State.OBSERVED }
        return StartupInput(state, kind, stored.path("alias").textValue(), value)
    }

    fun reading(entry: JsonNode): SettingReading? =
        SettingReading.Result.entries
            .singleOrNull { it.wire == entry.path(RESULT).textValue() }
            ?.let { SettingReading(it, entry.get(ACTUAL)) }

    /** What the failed attempt read for this key. A row from before this detail, or an attempt that read nothing, has none. */
    fun attempt(entry: JsonNode): SettingReading? = reading(entry.path(ATTEMPT))

    private fun document(input: StartupInput): ObjectNode =
        ConfigurationJson.objectNode().apply {
            put("state", input.state.wire)
            put("input_kind", input.inputKind.wire)
            put("alias", input.alias)
            set<JsonNode>("value", input.value)
        }

    private const val STARTUP = "startup_input"
    private const val RESULT = "result"
    private const val ACTUAL = "actual"
    private const val ATTEMPT = "attempt"
}
