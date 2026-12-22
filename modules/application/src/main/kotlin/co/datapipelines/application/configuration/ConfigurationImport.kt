package co.datapipelines.application.configuration

import co.datapipelines.application.configuration.ConfigurationReason.INVALID_ALIAS
import co.datapipelines.application.configuration.ConfigurationReason.MISSING_MANAGED_VALUE
import co.datapipelines.application.configuration.ConfigurationReason.MISSING_REQUIRED_INPUT
import co.datapipelines.application.configuration.ConfigurationReason.UNRESOLVED_DERIVED_DEFAULT
import co.datapipelines.application.configuration.ConfigurationReason.UNRESOLVED_PROFILE_DEFAULT
import co.datapipelines.application.configuration.ConfigurationReason.VALIDATION_FAILED

/** Resolves the first target and reset baseline of one key from its deployment input or its default. */
internal object ConfigurationImport {
    fun resolve(
        definition: SettingDefinition,
        resolved: FirstRunInputs,
    ): OriginResolution {
        val input = resolved.find(definition.key)
        return when {
            definition.key in resolved.unreadable -> OriginResolution.Refused(VALIDATION_FAILED)
            input == null -> default(definition.shape.default, resolved.activeProfiles)
            input.alias != null && input.alias !in definition.aliases -> OriginResolution.Refused(INVALID_ALIAS)
            input.value == null && definition.shape.default != SettingDefault.Absent -> OriginResolution.Refused(MISSING_MANAGED_VALUE)
            else -> OriginResolution.Resolved(input.baseline())
        }
    }

    private fun ResolvedConfigurationInput.baseline(): ConfigurationOrigin {
        val supplied = value
        return ConfigurationOrigin(supplied, inputKind, initialAbsent = supplied == null, alias = alias)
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
            SettingDefault.Absent -> OriginResolution.Resolved(ConfigurationOrigin(null, kind, initialAbsent = true))
            is SettingDefault.Literal -> OriginResolution.Resolved(ConfigurationOrigin(value.value, kind, initialAbsent = false))
            SettingDefault.Required -> OriginResolution.Refused(MISSING_REQUIRED_INPUT)
            is SettingDefault.Derived -> OriginResolution.Refused(UNRESOLVED_DERIVED_DEFAULT)
            is SettingDefault.Profile -> OriginResolution.Refused(UNRESOLVED_PROFILE_DEFAULT)
        }
}

internal sealed interface OriginResolution {
    class Resolved(
        val origin: ConfigurationOrigin,
    ) : OriginResolution

    class Refused(
        val reason: ConfigurationReason,
    ) : OriginResolution
}
