package co.datapipelines.web.configuration

import co.datapipelines.application.configuration.ProductionRunningValues
import co.datapipelines.application.configuration.RunningValueOrigin
import org.springframework.boot.context.properties.source.ConfigurationProperty
import org.springframework.boot.context.properties.source.ConfigurationPropertyName
import org.springframework.boot.context.properties.source.ConfigurationPropertySources
import org.springframework.boot.origin.Origin
import org.springframework.boot.origin.OriginLookup
import org.springframework.boot.origin.PropertySourceOrigin
import org.springframework.boot.origin.TextResourceOrigin
import org.springframework.core.env.CommandLinePropertySource
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.PropertySource
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.env.SystemEnvironmentPropertySource
import org.springframework.core.io.ClassPathResource
import org.springframework.core.io.Resource
import org.springframework.util.PropertyPlaceholderHelper
import org.springframework.util.SystemPropertyUtils

/**
 * Startup-captured provenance for the 18 reviewed deployment settings (#1430).
 * Only the closed set of reviewed keys (plus the deprecated executor global concurrency alias) is inspected, once at
 * startup. Never re-resolves arbitrary placeholders or enumerates environment variables at poll time.
 */
class DeploymentRunningValueProvenance internal constructor(
    private val entries: Map<String, Slot>,
) {
    /** Returns the startup-proven origin for [key], verifying consumer defaults against [actualValue]. */
    fun originFor(
        key: String,
        actualValue: Long,
    ): RunningValueOrigin =
        when (val slot = entries[key]) {
            is Slot.Fixed -> slot.origin
            is Slot.ConsumerDefault -> if (actualValue == slot.expected) RunningValueOrigin.DEFAULT else RunningValueOrigin.UNKNOWN
            null -> RunningValueOrigin.UNKNOWN
        }

    internal sealed interface Slot {
        data class Fixed(
            val origin: RunningValueOrigin,
        ) : Slot

        data class ConsumerDefault(
            val expected: Long,
        ) : Slot
    }

    private enum class SourceClass {
        PACKAGED,
        EXPLICIT,
        UNKNOWN,
    }

    companion object {
        internal const val DEPRECATED_GLOBAL_CONCURRENCY_KEY = "datapipelines.executor.max-concurrent-executions-global"

        private const val CONFIGURATION_PROPERTIES_SOURCE = "configurationProperties"
        private const val MAX_PLACEHOLDER_LOOKUPS = 16

        private val PACKAGED_RESOURCES =
            setOf(
                "application.yml",
                "application-development.yml",
                "application-hardened.yml",
            )

        private val CONSUMER_DEFAULTS: Map<String, Long> =
            mapOf(
                ProductionRunningValues.RECONCILE_SECONDS to ConfigurationRefreshProperties.DEFAULT_RECONCILE_SECONDS.toLong(),
                ProductionRunningValues.EXPIRY_SECONDS to ConfigurationRefreshProperties.DEFAULT_EXPIRY_SECONDS.toLong(),
                ProductionRunningValues.POLL_SECONDS to ConfigurationRefreshProperties.DEFAULT_POLL_SECONDS.toLong(),
                ProductionRunningValues.RETENTION_SECONDS to ConfigurationRefreshProperties.DEFAULT_RETENTION_SECONDS.toLong(),
                ProductionRunningValues.MAX_PARALLEL_NODES to 4L,
                ProductionRunningValues.MAX_CONCURRENT_PER_USER to 10L,
                ProductionRunningValues.MAX_CONCURRENT_PER_INSTANCE to 100L,
                ProductionRunningValues.NODE_QUERY_TIMEOUT_SECONDS to 60L,
                ProductionRunningValues.EXECUTION_TIMEOUT_SECONDS to 600L,
                ProductionRunningValues.NODE_TIMEOUT_SECONDS to 300L,
                ProductionRunningValues.NODE_TIMEOUT_MAX_SECONDS to 900L,
                ProductionRunningValues.NODE_QUERY_TIMEOUT_MAX_SECONDS to 900L,
                ProductionRunningValues.CANCEL_GRACE_SECONDS to 5L,
                ProductionRunningValues.SOURCE_FETCH_SIZE to 1000L,
                ProductionRunningValues.PROGRESS_WRITE_INTERVAL_SECONDS to 5L,
                ProductionRunningValues.PROGRESS_SAMPLE_INTERVAL_SECONDS to 1L,
                ProductionRunningValues.HEARTBEAT_SECONDS to 15L,
                ProductionRunningValues.LIFECYCLE_WRITE_TIMEOUT_SECONDS to 10L,
            )

        private val PLACEHOLDERS =
            PropertyPlaceholderHelper(
                SystemPropertyUtils.PLACEHOLDER_PREFIX,
                SystemPropertyUtils.PLACEHOLDER_SUFFIX,
                SystemPropertyUtils.VALUE_SEPARATOR,
                SystemPropertyUtils.ESCAPE_CHARACTER,
                false,
            )

        fun capture(environment: ConfigurableEnvironment): DeploymentRunningValueProvenance {
            val packagedUrls = packagedResourceUrls()
            val captured =
                ProductionRunningValues.DEPLOYMENT_KEYS.associateWith { key ->
                    captureOne(environment, key, packagedUrls)
                }
            return DeploymentRunningValueProvenance(captured)
        }

        private fun captureOne(
            environment: ConfigurableEnvironment,
            key: String,
            packagedUrls: Set<String>,
        ): Slot {
            if (key == ProductionRunningValues.MAX_CONCURRENT_PER_INSTANCE && isDeprecatedGlobalAliasSet(environment)) {
                return Slot.Fixed(RunningValueOrigin.EXPLICIT)
            }
            val entry = findProperty(environment, key)
            if (entry == null) {
                val defaultVal = CONSUMER_DEFAULTS[key] ?: return Slot.Fixed(RunningValueOrigin.UNKNOWN)
                return Slot.ConsumerDefault(defaultVal)
            }
            return Slot.Fixed(classifyEntry(environment, entry, packagedUrls))
        }

        private fun isDeprecatedGlobalAliasSet(environment: ConfigurableEnvironment): Boolean {
            val alias = findProperty(environment, DEPRECATED_GLOBAL_CONCURRENCY_KEY) ?: return false
            val raw: Any? = alias.value
            return raw != null && (raw !is String || raw.isNotBlank())
        }

        private fun findProperty(
            environment: ConfigurableEnvironment,
            key: String,
        ): ConfigurationProperty? {
            val name = ConfigurationPropertyName.of(key)
            return ConfigurationPropertySources.get(environment).firstNotNullOfOrNull { it.getConfigurationProperty(name) }
        }

        private fun classifyEntry(
            environment: ConfigurableEnvironment,
            entry: ConfigurationProperty,
            packagedUrls: Set<String>,
        ): RunningValueOrigin {
            val propertyOrigin = entry.origin as? PropertySourceOrigin ?: return RunningValueOrigin.UNKNOWN
            return when (classifySource(propertyOrigin.propertySource, propertyOrigin.origin, packagedUrls)) {
                SourceClass.EXPLICIT -> RunningValueOrigin.EXPLICIT
                SourceClass.UNKNOWN -> RunningValueOrigin.UNKNOWN
                SourceClass.PACKAGED -> classifyPackagedValue(environment, entry.value, packagedUrls)
            }
        }

        private fun classifyPackagedValue(
            environment: ConfigurableEnvironment,
            raw: Any?,
            packagedUrls: Set<String>,
        ): RunningValueOrigin {
            if (raw !is String || SystemPropertyUtils.PLACEHOLDER_PREFIX !in raw) return RunningValueOrigin.DEFAULT
            var lookups = 0
            var sawExplicit = false
            var sawUnknown = false
            val sources = underlyingSources(environment)
            val failed =
                runCatching {
                    PLACEHOLDERS.replacePlaceholders(raw) { name ->
                        lookups++
                        if (lookups > MAX_PLACEHOLDER_LOOKUPS) error("placeholder_depth_exceeded")
                        val hit = sources.firstNotNullOfOrNull { source -> source.getProperty(name)?.let { source to it.toString() } }
                        if (hit == null) {
                            null
                        } else {
                            val (source, text) = hit
                            when (classifySource(source, originOf(source, name), packagedUrls)) {
                                SourceClass.EXPLICIT -> sawExplicit = true
                                SourceClass.PACKAGED -> Unit
                                SourceClass.UNKNOWN -> sawUnknown = true
                            }
                            text
                        }
                    }
                }.isFailure
            return when {
                failed || sawUnknown -> RunningValueOrigin.UNKNOWN
                sawExplicit -> RunningValueOrigin.EXPLICIT
                else -> RunningValueOrigin.DEFAULT
            }
        }

        private fun underlyingSources(environment: ConfigurableEnvironment): List<PropertySource<*>> =
            environment.propertySources.filterNot { it.name == CONFIGURATION_PROPERTIES_SOURCE }

        @Suppress("UNCHECKED_CAST")
        private fun originOf(
            source: PropertySource<*>,
            name: String,
        ): Origin? = (source as? OriginLookup<String>)?.getOrigin(name)

        private fun classifySource(
            source: PropertySource<*>,
            origin: Origin?,
            packagedUrls: Set<String>,
        ): SourceClass {
            val textOrigin = unwrapTextOrigin(origin)
            return when {
                source is CommandLinePropertySource<*> -> {
                    SourceClass.EXPLICIT
                }

                source is SystemEnvironmentPropertySource -> {
                    SourceClass.EXPLICIT
                }

                source.name == StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME -> {
                    SourceClass.EXPLICIT
                }

                textOrigin != null -> {
                    if (isPackagedResource(
                            textOrigin.resource,
                            packagedUrls,
                        )
                    ) {
                        SourceClass.PACKAGED
                    } else {
                        SourceClass.EXPLICIT
                    }
                }

                else -> {
                    SourceClass.UNKNOWN
                }
            }
        }

        private fun unwrapTextOrigin(origin: Origin?): TextResourceOrigin? =
            when (origin) {
                is TextResourceOrigin -> origin
                is PropertySourceOrigin -> origin.origin as? TextResourceOrigin
                else -> null
            }

        private fun isPackagedResource(
            resource: Resource?,
            packagedUrls: Set<String>,
        ): Boolean {
            if (resource == null) return false
            val url = runCatching { resource.url.toExternalForm() }.getOrNull()
            if (url != null && url in packagedUrls) return true
            if (resource is ClassPathResource) {
                val path = resource.path.removePrefix("/").removePrefix("BOOT-INF/classes/")
                return path in PACKAGED_RESOURCES
            }
            return false
        }

        private fun packagedResourceUrls(): Set<String> {
            val loaders =
                listOfNotNull(
                    DeploymentRunningValueProvenance::class.java.classLoader,
                    Thread.currentThread().contextClassLoader,
                ).distinct()
            return loaders
                .flatMap { loader ->
                    PACKAGED_RESOURCES.flatMap { name ->
                        loader
                            .getResources(name)
                            .asSequence()
                            .map { it.toExternalForm() }
                            .toList()
                    }
                }.toSet()
        }
    }
}
