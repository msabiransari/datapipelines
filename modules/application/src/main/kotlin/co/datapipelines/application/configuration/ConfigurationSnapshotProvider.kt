package co.datapipelines.application.configuration

import com.fasterxml.jackson.databind.JsonNode
import java.util.concurrent.atomic.AtomicReference

/** A compatible installed managed key for which this binary has no local definition. */
data object UnsupportedConfigurationKey {
    val reason: String get() = "unsupported_key"
    val actual: JsonNode? = null
}

/** A complete, immutable target and the objects prepared for local consumers. */
class ConfigurationSnapshot internal constructor(
    val target: ConfigurationRevision,
    private val bindings: Map<String, ConfigurationBinding>,
    unsupportedKeys: Set<String>,
    private val views: Map<String, Any> = emptyMap(),
) {
    private val unsupported = unsupportedKeys.associateWith { UnsupportedConfigurationKey }
    val unsupportedKeys: Map<String, UnsupportedConfigurationKey> get() = unsupported.toMap()

    /** The prepared immutable object for this consumer, if present. */
    fun bound(key: String): Any? = bindings[key]?.consumer

    /** What the participant [id] prepared from this very target, if it takes part. */
    fun view(id: String): Any? = views[id]

    internal fun binding(key: String): ConfigurationBinding? = bindings[key]

    internal fun with(views: Map<String, Any>): ConfigurationSnapshot =
        ConfigurationSnapshot(target, bindings, unsupported.keys, views.toMap())
}

internal class ConfigurationBinding(
    val input: JsonNode?,
    shape: SettingShape,
    val consumer: Any,
) {
    private val type = shape.type
    private val unit = shape.unit
    private val constraints = shape.constraints

    fun matches(
        value: JsonNode?,
        shape: SettingShape,
    ): Boolean = input == value && type == shape.type && unit == shape.unit && constraints == shape.constraints
}

/** One stable provider for an instance. A request captures it once and keeps that snapshot for its lifetime. */
class ConfigurationSnapshotProvider {
    private val current = AtomicReference<ConfigurationSnapshot>()

    fun capture(): ConfigurationSnapshot? = current.get()

    /** Publish only prepared committed state. A late publication cannot replace a newer state or move across generations. */
    internal fun publish(candidate: ConfigurationSnapshot): Boolean {
        while (true) {
            val previous = current.get()
            if (previous != null && !candidate.target.id.isAfter(previous.target.id)) return false
            if (current.compareAndSet(previous, candidate)) return true
        }
    }

    private fun ConfigurationHead.isAfter(previous: ConfigurationHead): Boolean =
        generation == previous.generation && revision > previous.revision
}
