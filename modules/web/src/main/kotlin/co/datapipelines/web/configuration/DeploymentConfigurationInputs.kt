package co.datapipelines.web.configuration

import co.datapipelines.application.configuration.ConfigurationInputKind
import co.datapipelines.application.configuration.FirstRunInputs
import co.datapipelines.application.configuration.ResolvedConfigurationInput
import co.datapipelines.application.configuration.SettingDefinition
import co.datapipelines.application.configuration.SettingOwner
import co.datapipelines.application.configuration.SettingsCatalog
import co.datapipelines.application.configurationstore.ConfigurationJson
import org.springframework.boot.origin.OriginLookup
import org.springframework.boot.origin.TextResourceOrigin
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.PropertySource
import org.springframework.core.env.SystemEnvironmentPropertySource

/** Resolves only managed settings, when the engine calls the first-run supplier under the lock. */
internal class DeploymentConfigurationInputs(
    private val environment: ConfigurableEnvironment,
    private val catalog: SettingsCatalog,
) {
    fun read(): FirstRunInputs {
        val profiles = environment.activeProfiles.toList()
        val values =
            catalog.settings
                .map { it.definition }
                .filter { it.change.owner == SettingOwner.DATABASE && !it.secret }
                .mapNotNull { definition -> resolve(definition, profiles)?.let { definition.key to it } }
                .toMap()
        return FirstRunInputs(profiles, values)
    }

    private fun resolve(
        definition: SettingDefinition,
        profiles: List<String>,
    ): ResolvedConfigurationInput? =
        environment.propertySources
            .asSequence()
            // Boot's aggregate delegates back to the sources below and discards their precedence for alias lookup.
            .filterNot { it.name == "configurationProperties" }
            .firstNotNullOfOrNull { source -> resolveFrom(source, definition, profiles) }

    private fun resolveFrom(
        source: PropertySource<*>,
        definition: SettingDefinition,
        profiles: List<String>,
    ): ResolvedConfigurationInput? {
        val matchedAlias =
            if (source is SystemEnvironmentPropertySource) {
                definition.aliases.firstNotNullOfOrNull { name -> source.getProperty(name)?.let { name to it } }
            } else {
                null
            }
        val property = matchedAlias?.first ?: definition.key
        val value = matchedAlias?.second ?: source.getProperty(property) ?: return null
        return ResolvedConfigurationInput(
            ConfigurationJson.deploymentValue(definition.shape.type, value.toString()),
            inputKind(source, property, profiles),
            matchedAlias?.first,
        )
    }

    private fun inputKind(
        source: PropertySource<*>,
        property: String,
        profiles: List<String>,
    ): ConfigurationInputKind {
        val origin = OriginLookup.getOrigin(source, property) as? TextResourceOrigin
        val filename = origin?.resource?.filename.orEmpty()
        return when {
            source is SystemEnvironmentPropertySource -> ConfigurationInputKind.ENVIRONMENT
            source.containsProperty("spring.config.activate.on-profile") -> ConfigurationInputKind.PROFILE
            profiles.any { filename.substringBeforeLast('.').endsWith("-$it") } -> ConfigurationInputKind.PROFILE
            origin != null -> ConfigurationInputKind.FILE
            else -> ConfigurationInputKind.UNKNOWN
        }
    }
}
