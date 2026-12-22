package co.datapipelines.application.configuration

import co.datapipelines.application.configuration.ConfigurationReason.ADAPTER_REJECTED
import co.datapipelines.application.configuration.ConfigurationReason.CROSS_FIELD
import co.datapipelines.application.configuration.ConfigurationReason.INVALID_VALUE
import co.datapipelines.application.configuration.ConfigurationReason.MISSING_MANAGED_VALUE
import com.fasterxml.jackson.databind.JsonNode

/** A registered invariant over a complete local managed candidate. */
fun interface ConfigurationRule {
    fun accepts(values: Map<String, JsonNode?>): Boolean
}

/** Shared typed validation for import, live commands and offline repair. */
class ConfigurationValidator(
    private val adapters: SettingsAdapterRegistry,
    rules: List<ConfigurationRule> = emptyList(),
) {
    private val rules = rules.toList()

    /** Returns a safe refusal for the first invalid field or rule. [catalog] supplies the definitions in force. */
    fun validate(
        catalog: SettingsCatalog,
        values: Map<String, JsonNode?>,
        origins: Map<String, ConfigurationOrigin> = emptyMap(),
    ): ConfigurationOutcome.Refused? = validate(catalog.managedSettings(), values, origins)

    internal fun validate(
        managed: List<InstalledSetting>,
        values: Map<String, JsonNode?>,
        origins: Map<String, ConfigurationOrigin>,
    ): ConfigurationOutcome.Refused? {
        for (setting in managed) {
            fieldProblem(setting.definition, values, origins[setting.definition.key])?.let { return it }
        }
        val localValues = managed.associate { it.definition.key to values[it.definition.key].copyValue() }
        return if (rules.all { accepts(it, localValues) }) null else ConfigurationOutcome.Refused(CROSS_FIELD)
    }

    /** The first problem of one key under [definition], without the rules between keys. */
    internal fun fieldProblem(
        definition: SettingDefinition,
        values: Map<String, JsonNode?>,
        origin: ConfigurationOrigin?,
    ): ConfigurationOutcome.Refused? {
        val key = definition.key
        val value = values[key].copyValue()
        val reason =
            when {
                key !in values -> MISSING_MANAGED_VALUE
                value == null && !definition.allowsAbsent(origin) -> MISSING_MANAGED_VALUE
                value != null && SettingValues.problem(value, definition.shape) != null -> INVALID_VALUE
                !adapters.accepts(definition, value) -> ADAPTER_REJECTED
                else -> null
            }
        return reason?.let { ConfigurationOutcome.Refused(it, key) }
    }

    private fun accepts(
        rule: ConfigurationRule,
        values: Map<String, JsonNode?>,
    ): Boolean =
        try {
            rule.accepts(values.mapValues { it.value.copyValue() })
        } catch (_: RuntimeException) {
            false
        }
}

internal fun SettingsCatalog.managedSettings(): List<InstalledSetting> = settings.filter { it.definition.managed }

internal val SettingDefinition.managed: Boolean get() = change.owner == SettingOwner.DATABASE

/** Profile defaults can resolve to absence. Provenance identifies that stored baseline without reading current profiles. */
internal fun SettingDefinition.allowsAbsent(origin: ConfigurationOrigin?): Boolean =
    when (val default = shape.default) {
        SettingDefault.Absent -> true
        is SettingDefault.Profile -> default.hasAbsentBaseline(origin)
        else -> false
    }

private fun SettingDefault.Profile.hasAbsentBaseline(origin: ConfigurationOrigin?): Boolean {
    if (origin == null || origin.value != null) return false
    return when (origin.inputKind) {
        ConfigurationInputKind.PACKAGED_DEFAULT -> {
            profiles[SettingDefault.FALLBACK] == SettingDefault.Absent
        }

        ConfigurationInputKind.PROFILE -> {
            profiles.any { (name, value) ->
                name != SettingDefault.FALLBACK && value == SettingDefault.Absent
            }
        }

        else -> {
            false
        }
    }
}
