package co.datapipelines.web.configuration

import co.datapipelines.application.configuration.ConfigurationInputKind
import co.datapipelines.application.configuration.ConfigurationInputReading
import co.datapipelines.application.configuration.FirstRunInputs
import co.datapipelines.application.configuration.ResolvedConfigurationInput
import co.datapipelines.application.configuration.SettingDefinition
import co.datapipelines.application.configuration.SettingOwner
import co.datapipelines.application.configuration.SettingsCatalog
import co.datapipelines.application.configurationstore.ConfigurationJson
import org.springframework.boot.context.properties.source.ConfigurationPropertyName
import org.springframework.boot.context.properties.source.ConfigurationPropertySources
import org.springframework.boot.origin.PropertySourceOrigin
import org.springframework.boot.origin.TextResourceOrigin
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.PropertySource
import org.springframework.core.env.SystemEnvironmentPropertySource
import org.springframework.util.PropertyPlaceholderHelper
import org.springframework.util.SystemPropertyUtils

/** Resolves only managed settings: all of them for the first import, or one at a time for the host preview. */
internal class DeploymentConfigurationInputs(
    private val environment: ConfigurableEnvironment,
    private val catalog: SettingsCatalog,
) {
    fun read(): FirstRunInputs {
        val profiles = environment.activeProfiles.toList()
        val values =
            catalog.settings
                .map { it.definition }
                .filter { it.readable }
                .mapNotNull { definition -> resolve(definition, profiles)?.let { definition.key to it } }
                .toMap()
        return FirstRunInputs(profiles, values)
    }

    /**
     * Resolves one setting as [read] resolves each. Reads nothing for a setting the database does not own or a secret one. A
     * failure says neither what the text was nor which name it referenced.
     */
    fun read(definition: SettingDefinition): ConfigurationInputReading =
        try {
            definition
                .takeIf { it.readable }
                ?.let { resolve(it, environment.activeProfiles.toList()) }
                ?.let(ConfigurationInputReading::Resolved)
                ?: ConfigurationInputReading.Absent
        } catch (_: RuntimeException) {
            ConfigurationInputReading.Failed(UNREADABLE)
        }

    private val SettingDefinition.readable: Boolean get() = change.owner == SettingOwner.DATABASE && !secret

    private fun resolve(
        definition: SettingDefinition,
        profiles: List<String>,
    ): ResolvedConfigurationInput? {
        val name = ConfigurationPropertyName.of(definition.key)
        val entry =
            ConfigurationPropertySources
                .get(environment)
                .firstNotNullOfOrNull { it.getConfigurationProperty(name) } ?: return null
        val value = entry.value
        val resolved = if (value is String) resolveText(value) else Resolution(value.toString(), false, null)
        val origin = inputOrigin(resolved, entry.origin as? PropertySourceOrigin, definition.aliases, profiles)
        return ResolvedConfigurationInput(
            ConfigurationJson.deploymentValue(definition.shape.type, resolved.text),
            origin.kind,
            origin.alias,
        )
    }

    private fun resolveText(raw: String): Resolution {
        var answered = false
        var last: PlaceholderAnswer? = null
        val text =
            try {
                placeholders.replacePlaceholders(raw) { name ->
                    // Boot includes the attached configurationProperties source for relaxed placeholder lookup.
                    last =
                        environment.propertySources.firstNotNullOfOrNull { source ->
                            source.getProperty(name)?.let { PlaceholderAnswer(source, name, it.toString()) }
                        }
                    if (last != null) answered = true
                    last?.text
                }
            } catch (_: IllegalArgumentException) {
                throw IllegalArgumentException("invalid_deployment_placeholder")
            }
        return Resolution(text, answered, last)
    }

    private fun inputOrigin(
        resolved: Resolution,
        entry: PropertySourceOrigin?,
        aliases: List<String>,
        profiles: List<String>,
    ): InputOrigin {
        val answer = resolved.last
        return when {
            !resolved.answered && entry != null -> {
                InputOrigin(entryKind(entry, profiles), approvedEnvironmentAlias(entry.propertySource, entry.propertyName, aliases))
            }

            // An answer with a placeholder opener can change during parsing, even if the final text matches it.
            answer != null &&
                answer.source is SystemEnvironmentPropertySource &&
                SystemPropertyUtils.PLACEHOLDER_PREFIX !in answer.text &&
                answer.text == resolved.text -> {
                InputOrigin(ConfigurationInputKind.ENVIRONMENT, approvedEnvironmentAlias(answer.source, answer.name, aliases))
            }

            else -> {
                InputOrigin(ConfigurationInputKind.UNKNOWN, null)
            }
        }
    }

    private fun entryKind(
        entry: PropertySourceOrigin,
        profiles: List<String>,
    ): ConfigurationInputKind {
        val source = entry.propertySource
        val location = entry.origin as? TextResourceOrigin
        val filename = location?.resource?.filename.orEmpty()
        return when {
            source is SystemEnvironmentPropertySource -> ConfigurationInputKind.ENVIRONMENT
            source.containsProperty("spring.config.activate.on-profile") -> ConfigurationInputKind.PROFILE
            profiles.any { filename.substringBeforeLast('.').endsWith("-$it") } -> ConfigurationInputKind.PROFILE
            location != null -> ConfigurationInputKind.FILE
            else -> ConfigurationInputKind.UNKNOWN
        }
    }

    private data class InputOrigin(
        val kind: ConfigurationInputKind,
        val alias: String?,
    )

    private data class Resolution(
        val text: String,
        val answered: Boolean,
        val last: PlaceholderAnswer?,
    )

    private data class PlaceholderAnswer(
        val source: PropertySource<*>,
        val name: String,
        val text: String,
    )

    private companion object {
        const val UNREADABLE = "invalid_deployment_input"

        val placeholders =
            PropertyPlaceholderHelper(
                SystemPropertyUtils.PLACEHOLDER_PREFIX,
                SystemPropertyUtils.PLACEHOLDER_SUFFIX,
                SystemPropertyUtils.VALUE_SEPARATOR,
                SystemPropertyUtils.ESCAPE_CHARACTER,
                false,
            )
    }
}

internal fun approvedEnvironmentAlias(
    source: PropertySource<*>,
    name: String,
    declared: List<String>,
): String? = name.takeIf { source is SystemEnvironmentPropertySource && it in declared && source.source.containsKey(it) }
