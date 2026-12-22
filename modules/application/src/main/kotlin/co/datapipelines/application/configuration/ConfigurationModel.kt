package co.datapipelines.application.configuration

import com.fasterxml.jackson.databind.JsonNode
import java.time.Instant
import java.util.UUID

/** The exact base for a candidate, or the identity of one durable revision. */
data class ConfigurationHead(
    val generation: UUID,
    val revision: Long,
)

/** The bounded vocabulary persisted with every import or seed. */
enum class ConfigurationInputKind(
    override val wire: String,
) : CatalogToken {
    ENVIRONMENT("environment"),
    FILE("file"),
    PROFILE("profile"),
    PACKAGED_DEFAULT("packaged_default"),
    RELEASE_SEED("release_seed"),
    UNKNOWN("unknown"),
}

/** A typed reset baseline and its provenance, copied unchanged to later revisions. */
class ConfigurationOrigin(
    value: JsonNode?,
    val inputKind: ConfigurationInputKind,
    val alias: String? = null,
) {
    private val baseline = value.copyValue()
    val value: JsonNode? get() = baseline.copyValue()
}

/** A durable target. Copies JSON containers and catalog data across the port boundary. */
class ConfigurationRevision(
    val id: ConfigurationHead,
    val savedAt: Instant,
    catalog: SettingsCatalog,
    values: Map<String, JsonNode?>,
    origins: Map<String, ConfigurationOrigin>,
    val minimumReaderVersion: Int,
) {
    internal val installedCatalog = catalog.detached()
    private val targets = values.mapValues { it.value.copyValue() }
    private val baselines = origins.toMap()

    val catalog: SettingsCatalog get() = installedCatalog.detached()
    val values: Map<String, JsonNode?> get() = targets.mapValues { it.value.copyValue() }
    val origins: Map<String, ConfigurationOrigin> get() = baselines.toMap()
}

/** The singleton and its selected revision as seen in one locked read. Null at the port means the row is missing. */
data class ConfigurationState(
    val firstRun: Boolean,
    val generation: UUID? = null,
    val headRevision: Long? = null,
    val initializedAt: Instant? = null,
    val hasHistory: Boolean = false,
    val head: ConfigurationRevision? = null,
)

/** Resolved deployment input. The supplier is responsible for conversion from source text to typed JSON. */
class ResolvedConfigurationInput(
    value: JsonNode?,
    val inputKind: ConfigurationInputKind,
    val alias: String? = null,
) {
    private val resolved = value.copyValue()
    val value: JsonNode? get() = resolved.copyValue()
}

/** Inputs resolved under the state lock for the eligible first-run path. */
class FirstRunInputs(
    activeProfiles: List<String> = emptyList(),
    values: Map<String, ResolvedConfigurationInput> = emptyMap(),
) {
    val activeProfiles: List<String> = activeProfiles.toList()
    private val inputs = values.toMap()

    fun find(key: String): ResolvedConfigurationInput? = inputs[key]
}

/** A proposal only carries a key and the input used by its selected action. */
sealed interface ConfigurationEdit {
    val key: String

    class Set(
        override val key: String,
        value: JsonNode?,
    ) : ConfigurationEdit {
        private val proposed = value.copyValue()
        val value: JsonNode? get() = proposed.copyValue()
    }

    class Reset(
        override val key: String,
    ) : ConfigurationEdit

    class Restore(
        override val key: String,
        val fromRevision: Long,
    ) : ConfigurationEdit
}

/** Transaction port. Invoke the block once under the lock, return only after successful commit and roll back on failure. */
interface ConfigurationStore {
    fun <T> withLockedState(block: (LockedConfiguration) -> T): T
}

/** Work against the coherent state protected by [ConfigurationStore]. */
interface LockedConfiguration {
    fun readState(): ConfigurationState?

    fun readRevision(id: ConfigurationHead): ConfigurationRevision?

    /**
     * Stage one revision and its head transition. For import also persist the installed catalog, audit and initialization
     * markers atomically. A save adapter owns receipt and audit metadata in the same transaction.
     */
    fun append(target: ConfigurationRevision)
}

internal fun JsonNode?.copyValue(): JsonNode? = this?.takeUnless { it.isNull }?.deepCopy<JsonNode>()

internal fun SettingsCatalog.detached(): SettingsCatalog =
    SettingsCatalog(
        releases = releases.map { it.copy(definition = it.definition?.detached(), value = it.value?.deepCopy<JsonNode>()) },
        reference =
            reference.map { table ->
                table.copy(
                    headers = table.headers.toList(),
                    columns = table.columns.toList(),
                    keys = table.keys.toList(),
                    cells = table.cells.mapValues { it.value.toMap() },
                )
            },
    )

private fun SettingDefinition.detached(): SettingDefinition =
    copy(
        aliases = aliases.toList(),
        help = help.copy(example = help.example.deepCopy<JsonNode>(), dependencies = help.dependencies.toList()),
        shape =
            shape.copy(
                constraints = shape.constraints.copy(choices = shape.constraints.choices.toList()),
                default = shape.default.detached(),
            ),
    )

private fun SettingDefault.detached(): SettingDefault =
    when (this) {
        is SettingDefault.Literal -> copy(value = value.deepCopy<JsonNode>())
        is SettingDefault.Profile -> copy(profiles = profiles.mapValues { it.value.detached() })
        SettingDefault.Absent, SettingDefault.Required, is SettingDefault.Derived -> this
    }
