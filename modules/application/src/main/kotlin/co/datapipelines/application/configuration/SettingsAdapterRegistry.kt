package co.datapipelines.application.configuration

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.NullNode

/**
 * The code behind one editable setting. An adapter is matched to its setting by exact ID, and the catalog file can neither
 * name a class nor carry an expression.
 */
interface SettingAdapter<T : Any> {
    /** The exact ID of the setting this adapter serves. */
    val settingId: String

    /** What is wrong with [candidate] beyond its catalog constraints, or nothing. */
    fun validate(candidate: JsonNode): List<String>

    /** The immutable typed form of a valid [candidate]. */
    fun snapshot(candidate: JsonNode): T

    /** Makes [snapshot] the value the consumer uses from its next request or run. */
    fun activate(snapshot: T)

    /**
     * The value the consumer is really using, read from the consumer and never from what [activate] was last given. Null while
     * the consumer serves nothing.
     */
    fun readBack(): T?

    /** [snapshot] as the typed JSON its setting stores, for the comparison with the target and for the reports. */
    fun encode(snapshot: T): JsonNode = SettingValues.scalar(snapshot)
}

/** One answer of a live consumer. [value] is null when it uses the absent value. */
internal class LiveReading(
    val value: JsonNode?,
)

/**
 * The adapters of this build. Registrations are checked for duplicates before they are indexed, so a second adapter for an
 * ID is refused and never silently replaces the first.
 */
class SettingsAdapterRegistry(
    registrations: List<SettingAdapter<*>>,
) {
    private val byId: Map<String, SettingAdapter<*>>

    init {
        val repeated = registrations.groupingBy { it.settingId }.eachCount().filterValues { it > 1 }
        if (repeated.isNotEmpty()) {
            throw SettingsCatalogException(
                repeated.map { (id, count) ->
                    CatalogProblem(CatalogProblem.Code.DUPLICATE_ADAPTER, id, "$count adapters are registered, exactly one is allowed")
                },
            )
        }
        byId = registrations.associateBy { it.settingId }
    }

    val settingIds: Set<String> get() = byId.keys

    fun find(settingId: String): SettingAdapter<*>? = byId[settingId]

    internal fun accepts(
        definition: SettingDefinition,
        value: JsonNode?,
    ): Boolean {
        val adapter = consumerOf(definition) ?: return true
        return try {
            adapter.validate(value.copyValue() ?: NullNode.instance).isEmpty()
        } catch (_: RuntimeException) {
            false
        }
    }

    internal fun prepare(
        definition: SettingDefinition,
        value: JsonNode?,
        previous: ConfigurationBinding?,
    ): ConfigurationBinding? {
        val adapter = consumerOf(definition) ?: return null
        if (previous?.matches(value, definition.shape) == true) return previous
        val prepared = adapter.snapshot(value.copyValue() ?: NullNode.instance)
        return ConfigurationBinding(value.copyValue(), definition.shape, prepared)
    }

    /**
     * Gives the consumers their prepared parts of [next], which differ from the parts of [previous]. False when one refused, and
     * then those already changed have their former part back.
     */
    internal fun activate(
        next: ConfigurationSnapshot,
        previous: ConfigurationSnapshot?,
    ): Boolean {
        val changed = byId.keys.filter { next.bound(it) != null && next.bound(it) !== previous?.bound(it) }
        val given = mutableListOf<String>()
        return try {
            changed.forEach { key ->
                given += key
                activate(next, key)
            }
            true
        } catch (_: RuntimeException) {
            previous?.let { former -> given.forEach { restore(former, it) } }
            false
        }
    }

    /** Gives one consumer its part of [snapshot], if it has one. */
    internal fun activate(
        snapshot: ConfigurationSnapshot,
        key: String,
    ) {
        snapshot.bound(key)?.let { typed(key)?.activate(it) }
    }

    /** What the consumer of [key] answers now, or null when it serves nothing. */
    internal fun readBack(key: String): LiveReading? {
        val adapter = typed(key)
        return adapter?.readBack()?.let { LiveReading(adapter.encode(it).copyValue()) }
    }

    private fun restore(
        former: ConfigurationSnapshot,
        key: String,
    ) {
        try {
            activate(former, key)
        } catch (_: RuntimeException) {
            // The next readback shows what this consumer really uses.
            return
        }
    }

    /** The provider hands an adapter only what the same adapter prepared. */
    @Suppress("UNCHECKED_CAST")
    private fun typed(key: String): SettingAdapter<Any>? = byId[key] as SettingAdapter<Any>?

    /** A setting keeps its consumer while editing is suspended, so eligibility for edits does not matter here. */
    private fun consumerOf(definition: SettingDefinition): SettingAdapter<*>? =
        if (definition.managed && !definition.secret) find(definition.key) else null

    /**
     * Every setting in [required] needs its adapter, and every adapter needs its setting in [permitted]. An editable setting
     * requires one. A managed setting that is not secret permits one, so its consumer survives a suspension of the edits.
     */
    internal fun problems(
        required: Set<String>,
        permitted: Set<String> = required,
    ): List<CatalogProblem> =
        (required - settingIds).map {
            CatalogProblem(CatalogProblem.Code.MISSING_ADAPTER, it, "the setting is editable but no adapter is registered for its ID")
        } +
            (settingIds - permitted).map {
                CatalogProblem(
                    CatalogProblem.Code.UNKNOWN_ADAPTER,
                    it,
                    "an adapter is registered but the catalog has no setting that the database owns and that is not secret",
                )
            }

    companion object {
        /** An adapter-free loader for isolated catalogs. The shipped registry is supplied by the composition root. */
        val PRODUCTION = SettingsAdapterRegistry(emptyList())
    }
}
