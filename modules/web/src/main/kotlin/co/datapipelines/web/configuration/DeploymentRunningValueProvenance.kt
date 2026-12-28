package co.datapipelines.web.configuration

import co.datapipelines.application.configuration.ProductionRunningValues
import co.datapipelines.application.configuration.RunningValueOrigin
import org.springframework.boot.context.properties.source.ConfigurationProperty
import org.springframework.boot.context.properties.source.ConfigurationPropertyName
import org.springframework.boot.context.properties.source.ConfigurationPropertySources
import org.springframework.boot.origin.Origin
import org.springframework.boot.origin.OriginLookup
import org.springframework.boot.origin.OriginTrackedResource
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
import java.net.URL
import java.nio.file.Path
import java.nio.file.Paths

/**
 * Startup-captured provenance for the 18 reviewed deployment settings (#1430).
 * Only the closed set of reviewed keys (plus the deprecated executor global concurrency alias) is inspected, once at
 * startup. Never re-resolves arbitrary placeholders or enumerates environment variables at poll time.
 *
 * A packaged file proves `default` only from the running application's own artifact root: the one place
 * `co.datapipelines.DatapipelinesApplication` is loaded from. In a JAR that is the entry prefix the application class
 * shares with its shipped resources (a Spring Boot fat JAR's `BOOT-INF/classes`, a nested or a plain JAR). In an
 * exploded run it is the classes directory and the resources directory the build pairs with it: Gradle's
 * `build/resources/main` beside `build/classes/<language>/main`, IntelliJ's `out/production/resources` beside
 * `out/production/classes`, or the classes directory itself when it holds the resources. Nothing else is packaged:
 * an external file or an operator classpath directory is `explicit`, a dependency JAR, a second application or an
 * unresolvable resource is `unknown`, and a resource's file name alone never decides.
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

    /** The running application's own artifact: the one place its entry class is loaded from. */
    private sealed interface AppArtifactRoot {
        /** Whether [url] is one of the packaged resource files inside this root. */
        fun isPackaged(url: URL): Boolean

        /** A JAR. Its entries share one URL prefix, whichever launcher or nesting produced it. */
        class Jar(
            private val rootPrefix: String,
        ) : AppArtifactRoot {
            override fun isPackaged(url: URL): Boolean = PACKAGED_RESOURCES.any { url.toExternalForm() == rootPrefix + it }
        }

        /** An exploded run: the classes directory and the resources directory the build pairs with it, if any. */
        class Exploded(
            private val ownDirectories: List<Path>,
        ) : AppArtifactRoot {
            override fun isPackaged(url: URL): Boolean {
                if (url.protocol != "file") return false
                val path = runCatching { Paths.get(url.toURI()).normalize() }.getOrNull() ?: return false
                return ownDirectories.any { dir -> PACKAGED_RESOURCES.any { path == dir.resolve(it).normalize() } }
            }
        }
    }

    companion object {
        internal const val DEPRECATED_GLOBAL_CONCURRENCY_KEY = "datapipelines.executor.max-concurrent-executions-global"

        private const val APP_ANCHOR_CLASS = "co/datapipelines/DatapipelinesApplication.class"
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

        /** Captures the origin of every reviewed deployment key; [classLoader] loads the application and its configuration. */
        fun capture(
            environment: ConfigurableEnvironment,
            classLoader: ClassLoader? = defaultClassLoader(),
        ): DeploymentRunningValueProvenance {
            val appRoot = establishAppRoot(classLoader)
            val captured =
                ProductionRunningValues.DEPLOYMENT_KEYS.associateWith { key ->
                    captureOne(environment, key, appRoot)
                }
            return DeploymentRunningValueProvenance(captured)
        }

        /** The context class loader at capture (the launcher's in a packaged run), else the one this class runs on. */
        private fun defaultClassLoader(): ClassLoader? =
            Thread.currentThread().contextClassLoader ?: DeploymentRunningValueProvenance::class.java.classLoader

        /** The application's own artifact root, or null unless [classLoader] loads the application from exactly one place. */
        private fun establishAppRoot(classLoader: ClassLoader?): AppArtifactRoot? {
            val loader = classLoader ?: return null
            val anchors =
                loader
                    .getResources(APP_ANCHOR_CLASS)
                    .asSequence()
                    .distinctBy { it.toExternalForm() }
                    .toList()
            val anchor = anchors.singleOrNull() ?: return null
            if (!anchor.toExternalForm().endsWith(APP_ANCHOR_CLASS)) return null
            return when (anchor.protocol) {
                "jar" -> AppArtifactRoot.Jar(anchor.toExternalForm().removeSuffix(APP_ANCHOR_CLASS))
                "file" -> explodedRoot(anchor)
                else -> null
            }
        }

        /** The directories of an exploded application: the anchor's classes directory and the resources paired with it. */
        private fun explodedRoot(anchor: URL): AppArtifactRoot? {
            val classesDir =
                runCatching { Paths.get(anchor.toURI()).normalize() }
                    .getOrNull()
                    ?.parent
                    ?.parent
                    ?.parent ?: return null
            val gradle =
                classesDir.fileName.toString() == "main" && classesDir.parent
                    ?.parent
                    ?.fileName
                    ?.toString() == "classes"
            val intellij = classesDir.fileName.toString() == "classes" && classesDir.parent?.fileName?.toString() == "production"
            val resources =
                when {
                    gradle -> {
                        classesDir.parent.parent.parent
                            .resolve("resources/main")
                    }

                    intellij -> {
                        classesDir.parent.resolve("resources")
                    }

                    else -> {
                        null
                    }
                }
            return AppArtifactRoot.Exploded(listOfNotNull(classesDir, resources))
        }

        private fun captureOne(
            environment: ConfigurableEnvironment,
            key: String,
            appRoot: AppArtifactRoot?,
        ): Slot {
            if (key == ProductionRunningValues.MAX_CONCURRENT_PER_INSTANCE && isDeprecatedGlobalAliasSet(environment)) {
                return Slot.Fixed(RunningValueOrigin.EXPLICIT)
            }
            val entry = findProperty(environment, key)
            if (entry == null) {
                val defaultVal = CONSUMER_DEFAULTS[key] ?: return Slot.Fixed(RunningValueOrigin.UNKNOWN)
                return Slot.ConsumerDefault(defaultVal)
            }
            return Slot.Fixed(classifyEntry(environment, entry, appRoot))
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
            appRoot: AppArtifactRoot?,
        ): RunningValueOrigin {
            val propertyOrigin = entry.origin as? PropertySourceOrigin ?: return RunningValueOrigin.UNKNOWN
            return when (classifySource(propertyOrigin.propertySource, propertyOrigin.origin, appRoot)) {
                SourceClass.EXPLICIT -> RunningValueOrigin.EXPLICIT
                SourceClass.UNKNOWN -> RunningValueOrigin.UNKNOWN
                SourceClass.PACKAGED -> classifyPackagedValue(environment, entry.value, appRoot)
            }
        }

        private fun classifyPackagedValue(
            environment: ConfigurableEnvironment,
            raw: Any?,
            appRoot: AppArtifactRoot?,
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
                            when (classifySource(source, originOf(source, name), appRoot)) {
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
            appRoot: AppArtifactRoot?,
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
                    classifyResource(textOrigin.resource, appRoot)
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

        /**
         * Classifies by where the resource is, never by what it is called. A file outside the application's root is an
         * operator's external file; anything else the root does not own, or that cannot be resolved, proves nothing.
         */
        private fun classifyResource(
            rawResource: Resource?,
            appRoot: AppArtifactRoot?,
        ): SourceClass {
            var tracked = rawResource
            while (tracked is OriginTrackedResource) tracked = tracked.resource
            val resource = tracked
            val url = if (resource == null) null else runCatching { resource.url }.getOrNull()
            return when {
                resource == null || url == null -> {
                    SourceClass.UNKNOWN
                }

                appRoot != null && appRoot.isPackaged(url) -> {
                    SourceClass.PACKAGED
                }

                url.protocol == "file" && (appRoot != null || resource !is ClassPathResource) -> {
                    SourceClass.EXPLICIT
                }

                else -> {
                    SourceClass.UNKNOWN
                }
            }
        }
    }
}
