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

    /** The value the consumer is really using, read from the consumer and never from what [activate] was last given. */
    fun readBack(): T?
}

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
        val adapter = editableAdapter(definition) ?: return true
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
        val adapter = editableAdapter(definition) ?: return null
        if (previous?.matches(value, definition.shape) == true) return previous
        val prepared = adapter.snapshot(value.copyValue() ?: NullNode.instance)
        return ConfigurationBinding(value.copyValue(), definition.shape, prepared)
    }

    private fun editableAdapter(definition: SettingDefinition): SettingAdapter<*>? =
        if (definition.uiEditable) find(definition.key) else null

    /** Every editable setting needs its adapter, and every adapter needs its editable setting. */
    internal fun problems(editable: Set<String>): List<CatalogProblem> =
        (editable - settingIds).map {
            CatalogProblem(CatalogProblem.Code.MISSING_ADAPTER, it, "the setting is editable but no adapter is registered for its ID")
        } +
            (settingIds - editable).map {
                CatalogProblem(CatalogProblem.Code.UNKNOWN_ADAPTER, it, "an adapter is registered but the catalog has no editable setting")
            }

    companion object {
        /** No setting is editable in this release, so the production registry is empty. */
        val PRODUCTION = SettingsAdapterRegistry(emptyList())
    }
}
