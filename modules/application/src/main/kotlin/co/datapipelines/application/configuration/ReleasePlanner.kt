package co.datapipelines.application.configuration

import co.datapipelines.application.configuration.ConfigurationReason.INCOMPATIBLE
import co.datapipelines.application.configuration.ConfigurationReason.INPUT_UNAVAILABLE
import co.datapipelines.application.configuration.ConfigurationReason.INVALID_STATE
import co.datapipelines.application.configuration.ConfigurationReason.MISSING_MANAGED_VALUE
import co.datapipelines.application.configuration.ConfigurationReason.MIXED_HISTORY
import co.datapipelines.application.configuration.ConfigurationReason.READER_FLOOR_INCOMPATIBLE
import com.fasterxml.jackson.databind.JsonNode

/**
 * Applies the shipped release history to a materialized state. The startup installer and the host preview both use it, so a
 * preview cannot disagree with the installation that follows. It has no way to write.
 */
class ReleasePlanner(
    catalog: SettingsCatalog,
    adapters: SettingsAdapterRegistry,
    rules: List<ConfigurationRule> = emptyList(),
    private val readerVersion: Int = ConfigurationEngine.READER_CONTRACT_VERSION,
) {
    private val catalog = catalog.detached()
    internal val preparation = ConfigurationPreparation(this.catalog, adapters, rules)

    init {
        require(readerVersion > 0)
    }

    /**
     * Plans the first import of a new installation or every pending step of an initialized one. [inputs] is called once for an
     * import and never for an upgrade, where deployment input has no authority.
     */
    fun planRelease(
        state: ConfigurationState,
        inputs: () -> FirstRunInputs,
        previous: ConfigurationSnapshot? = null,
    ): ReleasePlan {
        val head = state.completedHead()
        return when {
            head != null -> upgrade(head, previous)
            state.isUninitialized() -> import(inputs, previous)
            else -> refused(ReleaseMode.UPGRADE, INVALID_STATE)
        }
    }

    private fun import(
        inputs: () -> FirstRunInputs,
        previous: ConfigurationSnapshot?,
    ): ReleasePlan {
        if (catalog.readerFloor() > readerVersion) return refused(ReleaseMode.IMPORT, READER_FLOOR_INCOMPATIBLE)
        val resolved =
            try {
                inputs()
            } catch (_: RuntimeException) {
                return refused(ReleaseMode.IMPORT, INPUT_UNAVAILABLE)
            }
        val replays = catalog.managedSettings().sortedBy { it.definition.key }.map { firstStep(it, resolved) }
        return finish(ReleaseMode.IMPORT, replays, emptyMap(), emptyMap(), previous)
    }

    private fun firstStep(
        setting: InstalledSetting,
        resolved: FirstRunInputs,
    ): KeyReplay {
        val definition = setting.definition
        val latest = setting.latest
        val origin = ConfigurationImport.resolve(definition, resolved)
        val reason =
            when (origin) {
                is OriginResolution.Refused -> origin.reason
                is OriginResolution.Resolved -> preparation.fieldProblem(definition, origin.origin.value, origin.origin)
            }
        val baseline = (origin as? OriginResolution.Resolved)?.origin
        val after = if (reason == null) InstalledStep(latest.version, managed = true, value = baseline?.value) else null
        val step = PlannedStep(definition.key, latest.version, latest.policy, definition, null, after, passedOwnChecks = reason == null)
        return KeyReplay(listOf(step), baseline, reason?.let { ConfigurationOutcome.Refused(it, definition.key, version = latest.version) })
    }

    private fun upgrade(
        head: ConfigurationRevision,
        previous: ConfigurationSnapshot?,
    ): ReleasePlan {
        if (head.minimumReaderVersion > readerVersion) return refused(ReleaseMode.UPGRADE, READER_FLOOR_INCOMPATIBLE)
        return when (val relation = compareHistories(head.installedCatalog, catalog)) {
            is HistoryRelation.Incoherent -> ReleasePlan(ReleaseMode.UPGRADE, problems = relation.problems, relation = relation)
            HistoryRelation.Mixed -> refused(ReleaseMode.UPGRADE, MIXED_HISTORY, relation)
            HistoryRelation.InstalledAhead -> refused(ReleaseMode.UPGRADE, INCOMPATIBLE, relation)
            HistoryRelation.Equal -> ReleasePlan(ReleaseMode.UPGRADE, relation = relation)
            is HistoryRelation.ShippedAhead -> pending(head, relation, previous)
        }
    }

    private fun pending(
        head: ConfigurationRevision,
        relation: HistoryRelation.ShippedAhead,
        previous: ConfigurationSnapshot?,
    ): ReleasePlan {
        val corrupt = preparation.storedProblem(head)
        val invalid = preparation.storedValueProblems(head)
        return when {
            catalog.readerFloor() > readerVersion -> {
                refused(ReleaseMode.UPGRADE, READER_FLOOR_INCOMPATIBLE, relation)
            }

            head.id.revision == Long.MAX_VALUE -> {
                refused(ReleaseMode.UPGRADE, INVALID_STATE, relation)
            }

            corrupt != null -> {
                ReleasePlan(ReleaseMode.UPGRADE, problems = listOf(corrupt), relation = relation)
            }

            // A release never mends a saved value its own definition refuses: a save on a matching build does.
            invalid.isNotEmpty() -> {
                ReleasePlan(ReleaseMode.UPGRADE, problems = invalid, relation = relation)
            }

            else -> {
                val replays = relation.pending.groupBy { it.key }.map { (key, steps) -> replay(head, key, steps) }
                finish(ReleaseMode.UPGRADE, replays, head.values, head.origins, previous, relation)
            }
        }
    }

    /** Applies every pending step of one key in order. Nothing passes a refused step. */
    private fun replay(
        head: ConfigurationRevision,
        key: String,
        releases: List<SettingRelease>,
    ): KeyReplay {
        val installed = head.installedCatalog.find(key)
        var held = installed?.let { InstalledStep(it.latest.version, it.definition.managed, head.values[key]) }
        var definition = installed?.definition
        var origin = head.origins[key]
        var refusal: ConfigurationOutcome.Refused? = null
        val steps = mutableListOf<PlannedStep>()
        for (release in releases) {
            val current = requireNotNull(release.definition ?: definition) { "missing_release_definition" }
            definition = current
            val step = PlannedStep(key, release.version, release.policy, current, held, null, passedOwnChecks = false)
            if (refusal == null) {
                if (step.promotes) origin = ConfigurationOrigin(release.value, ConfigurationInputKind.RELEASE_SEED, initialAbsent = false)
                val value = if (release.policy == SettingPolicy.DEFINITION_ONLY) held?.value else release.value
                refusal = stepProblem(step, value, origin)?.let { ConfigurationOutcome.Refused(it, key, version = release.version) }
                if (refusal == null) held = InstalledStep(release.version, current.managed, value)
            }
            steps += if (refusal == null) PlannedStep(key, release.version, release.policy, current, step.before, held, true) else step
        }
        return KeyReplay(steps, origin, refusal)
    }

    /** An initialized installation takes a new managed key only with its typed seed, even where absence would be valid. */
    private fun stepProblem(
        step: PlannedStep,
        value: JsonNode?,
        origin: ConfigurationOrigin?,
    ): ConfigurationReason? =
        when {
            !step.definition.managed -> null
            step.promotes && value == null -> MISSING_MANAGED_VALUE
            else -> preparation.fieldProblem(step.definition, value, origin)
        }

    private fun finish(
        mode: ReleaseMode,
        replays: List<KeyReplay>,
        values: Map<String, JsonNode?>,
        origins: Map<String, ConfigurationOrigin>,
        previous: ConfigurationSnapshot?,
        relation: HistoryRelation? = null,
    ): ReleasePlan {
        val steps = replays.flatMap { it.steps }
        val refusals = replays.mapNotNull { it.refusal }
        if (refusals.isNotEmpty()) return ReleasePlan(mode, steps, refusals, relation = relation)
        val managed = replays.filter { it.last.definition.managed }
        val targets = values + managed.associate { it.key to it.last.after?.value }
        val baselines = origins + managed.mapNotNull { replay -> replay.origin?.let { replay.key to it } }
        return when (val prepared = preparation.prepare(catalog, targets, baselines, previous)) {
            is Preparation.Refused -> {
                ReleasePlan(mode, steps.refusing(prepared.failure.key), listOf(prepared.failure), relation = relation)
            }

            is Preparation.Ready -> {
                ReleasePlan(mode, steps, emptyList(), ReleaseCandidate(catalog, targets, baselines, prepared), relation)
            }
        }
    }

    /** A target that did not bind was refused at the last step of its key. */
    private fun List<PlannedStep>.refusing(key: String?): List<PlannedStep> {
        val last = lastOrNull { it.key == key } ?: return this
        return map { if (it === last) it.refused() else it }
    }

    private fun refused(
        mode: ReleaseMode,
        reason: ConfigurationReason,
        relation: HistoryRelation? = null,
    ): ReleasePlan = ReleasePlan(mode, problems = listOf(ConfigurationOutcome.Refused(reason)), relation = relation)

    private class KeyReplay(
        val steps: List<PlannedStep>,
        val origin: ConfigurationOrigin?,
        val refusal: ConfigurationOutcome.Refused?,
    ) {
        val last: PlannedStep get() = steps.last()
        val key: String get() = last.key
    }
}
