package co.datapipelines.application.configuration

import com.fasterxml.jackson.databind.JsonNode

/** Whether the installation takes its first target from the deployment or continues from its saved head. */
enum class ReleaseMode(
    override val wire: String,
) : CatalogToken {
    IMPORT("import"),
    UPGRADE("upgrade"),
}

/** One key at one installed version. [value] means something only while the database owns the key. */
class InstalledStep(
    val version: Int,
    val managed: Boolean,
    value: JsonNode?,
) {
    private val target = value.copyValue()
    val value: JsonNode? get() = target.copyValue()
}

/**
 * One release step and its effect. [before] is null when the installation held no step of the key, and [after] is null when
 * the step was refused. [definition] is the one in force after the step. [passedOwnChecks] says whether the step passed the
 * checks of its own key; a later refusal of the whole candidate clears [after] and keeps it.
 */
class PlannedStep internal constructor(
    val key: String,
    val version: Int,
    val policy: SettingPolicy,
    val definition: SettingDefinition,
    val before: InstalledStep?,
    val after: InstalledStep?,
    internal val passedOwnChecks: Boolean,
) {
    /** Whether this step brings its key under the database on an initialized installation. */
    val promotes: Boolean get() = definition.managed && before?.managed != true

    internal fun refused(): PlannedStep = PlannedStep(key, version, policy, definition, before, null, passedOwnChecks)
}

/** The outcome of applying the shipped history to one coherent state. Nothing was written. */
class ReleasePlan internal constructor(
    val mode: ReleaseMode,
    /** By key and then version. */
    val steps: List<PlannedStep> = emptyList(),
    /** Every refusal, by key and then reason. */
    val problems: List<ConfigurationOutcome.Refused> = emptyList(),
    /** Present only when there is something to install and nothing was refused. */
    internal val candidate: ReleaseCandidate? = null,
    internal val relation: HistoryRelation? = null,
)

/** A checked and bound target, before it has an identity. */
internal class ReleaseCandidate(
    val catalog: SettingsCatalog,
    val values: Map<String, JsonNode?>,
    val origins: Map<String, ConfigurationOrigin>,
    val prepared: Preparation.Ready,
)

/** The one write that installs a plan's [steps] over an initialized installation. */
class ConfigurationUpgrade internal constructor(
    val target: ConfigurationRevision,
    val steps: List<PlannedStep>,
    /** Names the whole history the installing build shipped, see [co.datapipelines.application.configuration.releaseIdentity]. */
    val releaseIdentity: String,
)
