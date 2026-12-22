package co.datapipelines.application.configuration

import co.datapipelines.application.configuration.ConfigurationReason.INVALID_STATE
import co.datapipelines.application.configuration.ConfigurationReason.VERSION_GAP
import com.fasterxml.jackson.databind.JsonNode

/** Reads the deployment input of one setting. It answers only for a setting the database owns that is not a secret. */
fun interface DeploymentInputReader {
    fun read(definition: SettingDefinition): ConfigurationInputReading
}

/** Reports what [ReleasePlanner] would do with a state it is given. It has no way to write. */
class ReleasePreview(
    catalog: SettingsCatalog,
    adapters: SettingsAdapterRegistry,
    private val activeProfiles: List<String>,
    private val inputs: DeploymentInputReader,
    rules: List<ConfigurationRule> = emptyList(),
) {
    private val catalog = catalog.detached()
    private val planner = ReleasePlanner(this.catalog, adapters, rules)
    private val preparation = planner.preparation

    /** Null when [state] is contradictory, which no release can mend and no report describes. */
    fun report(state: ConfigurationState): ReleaseReport? {
        val supplied = mutableMapOf<String, JsonNode?>()
        val plan = planner.planRelease(state, { firstRunInputs(supplied) })
        val head = state.completedHead()
        val problems = plan.problems.ifEmpty { listOfNotNull(head?.takeIf { plan.candidate == null }?.let(::loadProblem)) }
        if (problems.any { it.reason == INVALID_STATE }) return null
        val changes = if (head == null) importChanges(plan, supplied) else upgradeChanges(plan, head)
        return ReleaseReport(plan.mode, changes, problems.map { ReportedError(it.key, it.reason) }.sortedWith(ERROR_ORDER))
    }

    /** The installed history of [broken] has a gap, so there is no state to plan from. */
    fun report(broken: ConfigurationHistoryException): ReleaseReport {
        val key = broken.key.takeIf { catalog.find(it) != null }
        return ReleaseReport(ReleaseMode.UPGRADE, emptyList(), listOf(ReportedError(key, VERSION_GAP)))
    }

    /** With nothing to install, startup still has to load the head. */
    private fun loadProblem(head: ConfigurationRevision): ConfigurationOutcome.Refused? =
        preparation.storedProblem(head)
            ?: (preparation.prepare(head.installedCatalog, head.values, head.origins, null) as? Preparation.Refused)?.failure

    private fun firstRunInputs(supplied: MutableMap<String, JsonNode?>): FirstRunInputs {
        val values = mutableMapOf<String, ResolvedConfigurationInput>()
        val unreadable = mutableSetOf<String>()
        for ((definition) in catalog.managedSettings()) {
            when (val reading = inputs.read(definition)) {
                ConfigurationInputReading.Absent -> Unit
                is ConfigurationInputReading.Failed -> unreadable += definition.key
                is ConfigurationInputReading.Resolved -> values[definition.key] = reading.input
            }
        }
        values.forEach { (key, input) -> supplied[key] = input.value }
        return FirstRunInputs(activeProfiles, values, unreadable)
    }

    /** The input of an import row is shown once its step passed its own checks, even when the whole candidate was refused. */
    private fun importChanges(
        plan: ReleasePlan,
        supplied: Map<String, JsonNode?>,
    ): List<ReportedChange> = plan.steps.map { step -> step.reported(supplied[step.key].takeIf { step.passedOwnChecks }) }

    private fun upgradeChanges(
        plan: ReleasePlan,
        head: ConfigurationRevision,
    ): List<ReportedChange> {
        val values = head.values
        val introducing =
            plan.steps
                .filter { it.promotes }
                .distinctBy { it.key }
                .toSet()
        return plan.steps.map { step ->
            val installed = head.installedCatalog.find(step.key)?.definition
            val input =
                when {
                    installed?.managed == true -> values[step.key].takeUnless { installed.secret }
                    step in introducing -> formerInput(step.definition)
                    else -> null
                }
            step.reported(input)
        }
    }

    /**
     * The deployment value that a promotion replaces. The installer never reads it, so one that is missing or unusable is no
     * error here either.
     */
    private fun formerInput(definition: SettingDefinition): JsonNode? {
        val input = (inputs.read(definition) as? ConfigurationInputReading.Resolved)?.input ?: return null
        val value = input.value ?: return null
        val origin = ConfigurationOrigin(value, input.inputKind, initialAbsent = false, alias = input.alias)
        return value.takeIf { preparation.fieldProblem(definition, it, origin) == null }
    }

    private fun PlannedStep.reported(input: JsonNode?): ReportedChange {
        val visible = definition.managed && !definition.secret
        return ReportedChange(key, version, policy, input.takeIf { visible }, after?.value.takeIf { visible })
    }

    private companion object {
        val ERROR_ORDER = compareBy<ReportedError, String?>(nullsFirst()) { it.key }.thenBy { it.reason.wire }
    }
}
