package co.datapipelines.application.configuration

import co.datapipelines.application.configuration.ConfigurationReason.INPUT_UNAVAILABLE
import co.datapipelines.application.configuration.ConfigurationReason.INVALID_ALIAS
import co.datapipelines.application.configuration.ConfigurationReason.MISSING_MANAGED_VALUE
import co.datapipelines.application.configuration.ConfigurationReason.MISSING_REQUIRED_INPUT
import co.datapipelines.application.configuration.ConfigurationReason.UNRESOLVED_DERIVED_DEFAULT
import co.datapipelines.application.configuration.ConfigurationReason.UNRESOLVED_PROFILE_DEFAULT

internal sealed interface ImportResolution {
    class Resolved(
        val origins: Map<String, ConfigurationOrigin>,
    ) : ImportResolution

    class Refused(
        val failure: ConfigurationOutcome.Refused,
    ) : ImportResolution
}

internal class ConfigurationImport(
    private val inputs: () -> FirstRunInputs,
) {
    fun resolve(catalog: SettingsCatalog): ImportResolution {
        val resolved =
            try {
                inputs()
            } catch (_: RuntimeException) {
                return ImportResolution.Refused(ConfigurationOutcome.Refused(INPUT_UNAVAILABLE))
            }
        val origins = linkedMapOf<String, ConfigurationOrigin>()
        for ((definition) in catalog.managedSettings()) {
            when (val origin = origin(definition, resolved)) {
                is OriginResolution.Resolved -> origins[definition.key] = origin.origin
                is OriginResolution.Refused -> return ImportResolution.Refused(ConfigurationOutcome.Refused(origin.reason, definition.key))
            }
        }
        return ImportResolution.Resolved(origins)
    }

    private fun origin(
        definition: SettingDefinition,
        resolved: FirstRunInputs,
    ): OriginResolution {
        val input = resolved.find(definition.key)
        return when {
            input == null -> default(definition.shape.default, resolved.activeProfiles)
            input.alias != null && input.alias !in definition.aliases -> OriginResolution.Refused(INVALID_ALIAS)
            input.value == null && definition.shape.default != SettingDefault.Absent -> OriginResolution.Refused(MISSING_MANAGED_VALUE)
            else -> OriginResolution.Resolved(ConfigurationOrigin(input.value, input.inputKind, input.alias))
        }
    }

    private fun default(
        value: SettingDefault,
        activeProfiles: List<String>,
    ): OriginResolution =
        if (value is SettingDefault.Profile) profile(value, activeProfiles) else literal(value, ConfigurationInputKind.PACKAGED_DEFAULT)

    private fun profile(
        value: SettingDefault.Profile,
        activeProfiles: List<String>,
    ): OriginResolution {
        val active = activeProfiles.toSet() - SettingDefault.FALLBACK
        val matching = value.profiles.filterKeys { it in active }
        val kind = if (matching.isEmpty()) ConfigurationInputKind.PACKAGED_DEFAULT else ConfigurationInputKind.PROFILE
        val selected = if (matching.isEmpty()) value.profiles[SettingDefault.FALLBACK] else matching.values.singleOrNull()
        return if (selected == null) OriginResolution.Refused(UNRESOLVED_PROFILE_DEFAULT) else literal(selected, kind)
    }

    private fun literal(
        value: SettingDefault,
        kind: ConfigurationInputKind,
    ): OriginResolution =
        when (value) {
            SettingDefault.Absent -> OriginResolution.Resolved(ConfigurationOrigin(null, kind))
            is SettingDefault.Literal -> OriginResolution.Resolved(ConfigurationOrigin(value.value, kind))
            SettingDefault.Required -> OriginResolution.Refused(MISSING_REQUIRED_INPUT)
            is SettingDefault.Derived -> OriginResolution.Refused(UNRESOLVED_DERIVED_DEFAULT)
            is SettingDefault.Profile -> OriginResolution.Refused(UNRESOLVED_PROFILE_DEFAULT)
        }

    private sealed interface OriginResolution {
        class Resolved(
            val origin: ConfigurationOrigin,
        ) : OriginResolution

        class Refused(
            val reason: ConfigurationReason,
        ) : OriginResolution
    }
}
