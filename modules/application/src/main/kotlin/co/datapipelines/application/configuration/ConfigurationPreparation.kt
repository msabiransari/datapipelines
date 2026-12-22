package co.datapipelines.application.configuration

import co.datapipelines.application.configuration.ConfigurationReason.BIND_FAILED
import co.datapipelines.application.configuration.ConfigurationReason.INVALID_STATE
import co.datapipelines.application.configuration.ConfigurationReason.INVALID_VALUE
import co.datapipelines.application.configuration.ConfigurationReason.MISSING_MANAGED_VALUE
import com.fasterxml.jackson.databind.JsonNode

internal sealed interface Preparation {
    class Ready(
        val bindings: Map<String, ConfigurationBinding>,
        val unsupported: Set<String>,
    ) : Preparation

    class Refused(
        val failure: ConfigurationOutcome.Refused,
    ) : Preparation
}

/** Checks and binds one complete target for this build's [catalog]. Startup, a save and the upgrade preview share it. */
internal class ConfigurationPreparation(
    private val catalog: SettingsCatalog,
    private val adapters: SettingsAdapterRegistry,
    rules: List<ConfigurationRule>,
) {
    private val validator = ConfigurationValidator(adapters, rules)

    fun fieldProblem(
        definition: SettingDefinition,
        value: JsonNode?,
        origin: ConfigurationOrigin?,
    ): ConfigurationReason? = validator.fieldProblem(definition, mapOf(definition.key to value), origin)?.reason

    fun validate(
        installed: SettingsCatalog,
        values: Map<String, JsonNode?>,
        origins: Map<String, ConfigurationOrigin>,
    ): ConfigurationOutcome.Refused? = validator.validate(locallyManaged(installed), values, origins)

    fun prepare(
        installed: SettingsCatalog,
        values: Map<String, JsonNode?>,
        origins: Map<String, ConfigurationOrigin>,
        previous: ConfigurationSnapshot?,
    ): Preparation {
        validate(installed, values, origins)?.let { return Preparation.Refused(it) }
        val managed = locallyManaged(installed)
        val bindings = linkedMapOf<String, ConfigurationBinding>()
        for ((definition) in managed) {
            val key = definition.key
            try {
                adapters.prepare(definition, values[key], previous?.binding(key))?.let { bindings[key] = it }
            } catch (_: RuntimeException) {
                return Preparation.Refused(ConfigurationOutcome.Refused(BIND_FAILED, key))
            }
        }
        val local = managed.mapTo(mutableSetOf()) { it.definition.key }
        return Preparation.Ready(bindings, installed.managedSettings().mapTo(mutableSetOf()) { it.definition.key } - local)
    }

    /**
     * Whether a completed [head] is whole under the versions it has installed. A baseline is null exactly when it was recorded
     * absent at its creation, whatever the definition in force says about absence today.
     */
    fun storedProblem(head: ConfigurationRevision): ConfigurationOutcome.Refused? {
        val installed = head.installedCatalog
        if (head.minimumReaderVersion < installed.readerFloor()) return ConfigurationOutcome.Refused(INVALID_STATE)
        val values = head.values
        val origins = head.origins
        return locallyManaged(installed)
            .map { it.definition }
            .firstOrNull { definition ->
                val origin = origins[definition.key]
                val lostValue = values[definition.key] == null && !definition.allowsAbsent(origin)
                definition.key !in values || origin == null || lostValue || (origin.value == null) != origin.initialAbsent
            }?.let { ConfigurationOutcome.Refused(MISSING_MANAGED_VALUE, it.key) }
    }

    /**
     * What a repair cannot mend in [head]: a baseline that is missing or lost its value. The repaired targets are checked
     * afterwards, as one whole result.
     */
    fun baselineProblem(head: ConfigurationRevision): ConfigurationOutcome.Refused? {
        val installed = head.installedCatalog
        if (head.minimumReaderVersion < installed.readerFloor()) return ConfigurationOutcome.Refused(INVALID_STATE)
        val origins = head.origins
        return installed
            .managedSettings()
            .map { it.definition.key }
            .firstOrNull { key -> origins[key].let { it == null || (it.value == null) != it.initialAbsent } }
            ?.let { ConfigurationOutcome.Refused(INVALID_STATE, it) }
    }

    /**
     * Why [revision] cannot be shown whole. It judges every managed key under the definition the revision installed, so a key
     * this build does not define counts too.
     */
    fun shownProblem(revision: ConfigurationRevision): ConfigurationOutcome.Refused? {
        baselineProblem(revision)?.let { return it }
        val values = revision.values
        val origins = revision.origins
        return revision.installedCatalog
            .managedSettings()
            .map { it.definition }
            .firstNotNullOfOrNull { definition ->
                val value = values[definition.key]
                val lost = definition.key !in values || (value == null && !definition.allowsAbsent(origins[definition.key]))
                val reason =
                    when {
                        lost -> MISSING_MANAGED_VALUE
                        value != null && SettingValues.problem(value, definition.shape) != null -> INVALID_VALUE
                        else -> null
                    }
                reason?.let { ConfigurationOutcome.Refused(it, definition.key) }
            }
    }

    /**
     * Every saved value of [head] that does not fit the type and limits of the definition the installation holds for it, by
     * key. It asks no adapter, rule or binder of this build: the build that saved a value accepted it, and this build checks
     * the whole candidate it plans. A null value is [storedProblem]'s to judge.
     */
    fun storedValueProblems(head: ConfigurationRevision): List<ConfigurationOutcome.Refused> {
        val values = head.values
        return locallyManaged(head.installedCatalog)
            .map { it.definition }
            .filter { definition -> values[definition.key].copyValue()?.let { SettingValues.problem(it, definition.shape) } != null }
            .map { ConfigurationOutcome.Refused(INVALID_VALUE, it.key) }
            .sortedBy { it.key }
    }

    private fun locallyManaged(installed: SettingsCatalog): List<InstalledSetting> =
        installed.managedSettings().filter { catalog.find(it.definition.key)?.definition?.managed == true }
}

/** The lowest reader contract that every installed setting accepts. */
internal fun SettingsCatalog.readerFloor(): Int =
    settings.maxOfOrNull { it.latest.minimumReaderVersion } ?: ConfigurationEngine.READER_CONTRACT_VERSION
