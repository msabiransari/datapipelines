package co.datapipelines.application.configurationstore

import co.datapipelines.application.configuration.ConfigurationInputKind
import co.datapipelines.application.configuration.SettingReading
import co.datapipelines.application.configuration.StartupInput
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode

/** The `observations_json` document: for each managed key its startup input, and its last reading once there is one. */
internal object ConfigurationObservationJson {
    fun registered(startup: Map<String, StartupInput>): String {
        val document = ConfigurationJson.objectNode()
        startup.toSortedMap().forEach { (key, input) -> document.putObject(key).set<JsonNode>(STARTUP, document(input)) }
        return ConfigurationJson.write(document)
    }

    /** The startup inputs belong to the boot and stay as they were registered. */
    fun sampled(
        stored: String,
        readings: Map<String, SettingReading>,
    ): String {
        val before = ConfigurationJson.read(stored)
        val document = ConfigurationJson.objectNode()
        (before.fieldNames().asSequence() + readings.keys).toSortedSet().forEach { key ->
            val entry = document.putObject(key)
            before
                .path(key)
                .path(STARTUP)
                .takeIf { it.isObject }
                ?.let { entry.set<JsonNode>(STARTUP, it) }
            readings[key]?.let { reading ->
                entry.put(RESULT, reading.result.wire)
                entry.set<JsonNode>(ACTUAL, reading.actual)
            }
        }
        return ConfigurationJson.write(document)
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
}
