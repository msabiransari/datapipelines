package co.datapipelines.application.configuration

import co.datapipelines.application.configuration.ConfigurationReason.BIND_FAILED
import co.datapipelines.application.configuration.ConfigurationReason.COMMIT_FAILED
import co.datapipelines.application.configuration.ConfigurationReason.GENERATION_CHANGED
import co.datapipelines.application.configuration.ConfigurationReason.INCOMPATIBLE
import co.datapipelines.application.configuration.ConfigurationReason.INVALID_STATE
import co.datapipelines.application.configuration.ConfigurationReason.MISSING_MANAGED_VALUE
import co.datapipelines.application.configuration.ConfigurationReason.MISSING_SINGLETON
import co.datapipelines.application.configuration.ConfigurationReason.READER_FLOOR_INCOMPATIBLE
import co.datapipelines.application.configuration.ConfigurationReason.REVISION_REGRESSED
import co.datapipelines.application.configuration.ConfigurationReason.STALE
import co.datapipelines.application.configuration.ConfigurationReason.STORE_UNAVAILABLE
import co.datapipelines.application.configuration.ConfigurationReason.UNEXPECTED_FIRST_RUN
import java.time.Instant
import java.util.UUID

/** Evaluates configuration under one coherent state lock. Consumers capture the provider after commit. */
class ConfigurationEngine(
    catalog: SettingsCatalog,
    private val adapters: SettingsAdapterRegistry,
    private val store: ConfigurationStore,
    private val provider: ConfigurationSnapshotProvider,
    firstRunInputs: () -> FirstRunInputs,
    private val newGeneration: () -> UUID,
    private val now: () -> Instant,
    rules: List<ConfigurationRule> = emptyList(),
    private val readerVersion: Int = READER_CONTRACT_VERSION,
) {
    private val catalog = catalog.detached()
    private val importer = ConfigurationImport(firstRunInputs)
    private val candidates = ConfigurationCandidate(now)
    private val validator = ConfigurationValidator(adapters, rules)

    init {
        require(readerVersion > 0)
    }

    /** On a completed installation, reconciles solely from the locked primary state. */
    fun initialize(prior: ConfigurationHead? = null): ConfigurationOutcome =
        locked { tx ->
            val lastApplied = provider.capture()?.target?.id ?: prior
            val state = tx.readState()
            when {
                state == null -> refusal(MISSING_SINGLETON, lastApplied)
                state.firstRun && !state.isUninitialized() -> refusal(INVALID_STATE, lastApplied)
                state.firstRun && lastApplied != null -> refusal(UNEXPECTED_FIRST_RUN, lastApplied)
                state.firstRun -> import()
                else -> reconcile(state, lastApplied)
            }
        }

    /** Checks the entire proposal and prepares its bindings without writing or publishing. */
    fun preview(
        base: ConfigurationHead,
        edits: List<ConfigurationEdit>,
    ): ConfigurationOutcome = change(base, edits, save = false)

    /** Checks and binds a fresh candidate, commits it and then attempts local publication. */
    fun save(
        base: ConfigurationHead,
        edits: List<ConfigurationEdit>,
    ): ConfigurationOutcome = change(base, edits, save = true)

    private fun change(
        base: ConfigurationHead,
        edits: List<ConfigurationEdit>,
        save: Boolean,
    ): ConfigurationOutcome =
        locked { tx ->
            val prior = provider.capture()?.target?.id
            val state = tx.readState() ?: return@locked refusal(MISSING_SINGLETON, prior)
            val head = state.completedHead() ?: return@locked refusal(state.unusableHeadReason(prior), prior)
            val refused = headProblem(head, prior) ?: changeProblem(head, prior, base)
            refused ?: evaluateChange(head, edits, save, tx)
        }

    private fun ConfigurationState.unusableHeadReason(prior: ConfigurationHead?): ConfigurationReason =
        if (firstRun && isUninitialized() && prior != null) UNEXPECTED_FIRST_RUN else INVALID_STATE

    private fun changeProblem(
        head: ConfigurationRevision,
        prior: ConfigurationHead?,
        base: ConfigurationHead,
    ): ConfigurationOutcome.Refused? =
        when {
            !canWrite(head.installedCatalog) -> ConfigurationOutcome.Refused(INCOMPATIBLE)
            head.id != base -> ConfigurationOutcome.Refused(STALE)
            else -> storedProblem(head)?.copy(requiresFence = prior != null)
        }

    private fun evaluateChange(
        head: ConfigurationRevision,
        edits: List<ConfigurationEdit>,
        save: Boolean,
        tx: LockedConfiguration,
    ): ConfigurationOutcome =
        when (val result = candidates.evaluate(head, edits, tx::readRevision)) {
            is ConfigurationOutcome.Preview -> {
                prepare(result.target) { snapshot ->
                    if (save) ConfigurationOutcome.Saved(snapshot) else result
                }
            }

            else -> {
                result
            }
        }

    private fun canWrite(installed: SettingsCatalog): Boolean =
        installed.settings.all { setting ->
            val local = catalog.find(setting.definition.key)
            local != null && setting.latest.version <= local.latest.version
        }

    private fun import(): ConfigurationOutcome {
        val floor = catalog.settings.maxOfOrNull { it.latest.minimumReaderVersion } ?: READER_CONTRACT_VERSION
        if (floor > readerVersion) return ConfigurationOutcome.Refused(READER_FLOOR_INCOMPATIBLE)
        return when (val resolved = importer.resolve(catalog)) {
            is ImportResolution.Refused -> {
                resolved.failure
            }

            is ImportResolution.Resolved -> {
                val target =
                    ConfigurationRevision(
                        id = ConfigurationHead(newGeneration(), FIRST_REVISION),
                        savedAt = now(),
                        catalog = catalog,
                        values = resolved.origins.mapValues { it.value.value },
                        origins = resolved.origins,
                        minimumReaderVersion = floor,
                    )
                prepare(target) { ConfigurationOutcome.Applied(it, imported = true) }
            }
        }
    }

    private fun reconcile(
        state: ConfigurationState,
        prior: ConfigurationHead?,
    ): ConfigurationOutcome {
        val head = state.completedHead() ?: return refusal(INVALID_STATE, prior)
        return headProblem(head, prior) ?: reconcileHead(head, prior)
    }

    private fun headProblem(
        head: ConfigurationRevision,
        prior: ConfigurationHead?,
    ): ConfigurationOutcome.Refused? =
        when {
            head.minimumReaderVersion > readerVersion -> refusal(READER_FLOOR_INCOMPATIBLE, prior)
            prior != null && head.id.generation != prior.generation -> refusal(GENERATION_CHANGED, prior)
            prior != null && head.id.revision < prior.revision -> refusal(REVISION_REGRESSED, prior)
            else -> null
        }

    private fun reconcileHead(
        head: ConfigurationRevision,
        prior: ConfigurationHead?,
    ): ConfigurationOutcome {
        storedProblem(head)?.let { return it.copy(requiresFence = prior != null) }
        return if (head.id == prior) {
            validator.validate(locallyManaged(head), head.values, head.origins)?.copy(requiresFence = true)
                ?: ConfigurationOutcome.Unchanged
        } else {
            prepare(head) { ConfigurationOutcome.Applied(it) }
        }
    }

    private fun storedProblem(head: ConfigurationRevision): ConfigurationOutcome.Refused? {
        val installed = head.installedCatalog
        val floor = installed.settings.maxOfOrNull { it.latest.minimumReaderVersion } ?: READER_CONTRACT_VERSION
        if (head.minimumReaderVersion < floor) return ConfigurationOutcome.Refused(INVALID_STATE)
        val values = head.values
        val origins = head.origins
        for (local in catalog.managedSettings()) {
            val key = local.definition.key
            val definition = installed.find(key)?.definition
            if (definition?.managed != true || key !in values || key !in origins) {
                return ConfigurationOutcome.Refused(MISSING_MANAGED_VALUE, key)
            }
            if (!definition.allowsAbsent(origins[key]) && (values[key] == null || origins[key]?.value == null)) {
                return ConfigurationOutcome.Refused(MISSING_MANAGED_VALUE, key)
            }
        }
        return null
    }

    private fun prepare(
        target: ConfigurationRevision,
        result: (ConfigurationSnapshot) -> ConfigurationOutcome,
    ): ConfigurationOutcome {
        val managed = locallyManaged(target)
        val values = target.values
        validator.validate(managed, values, target.origins)?.let { return it }
        val previous = provider.capture()
        val bindings = linkedMapOf<String, ConfigurationBinding>()
        for ((definition) in managed) {
            val key = definition.key
            try {
                adapters.prepare(definition, values[key], previous?.binding(key))?.let { bindings[key] = it }
            } catch (_: RuntimeException) {
                return ConfigurationOutcome.Refused(BIND_FAILED, key)
            }
        }
        val unsupported =
            target.installedCatalog
                .managedSettings()
                .map { it.definition.key }
                .toSet() -
                managed.map { it.definition.key }.toSet()
        return result(ConfigurationSnapshot(target, bindings, unsupported))
    }

    private fun locallyManaged(target: ConfigurationRevision): List<InstalledSetting> =
        target.installedCatalog.managedSettings().filter { catalog.find(it.definition.key)?.definition?.managed == true }

    private fun locked(evaluate: (LockedConfiguration) -> ConfigurationOutcome): ConfigurationOutcome {
        var writing = false
        val result =
            try {
                store.withLockedState { tx ->
                    val result = evaluate(tx)
                    val write =
                        when (result) {
                            is ConfigurationOutcome.Applied -> result.snapshot.target.takeIf { result.imported }
                            is ConfigurationOutcome.Saved -> result.target
                            else -> null
                        }
                    if (write != null) {
                        writing = true
                        tx.append(write)
                    }
                    result
                }
            } catch (_: RuntimeException) {
                return ConfigurationOutcome.Refused(if (writing) COMMIT_FAILED else STORE_UNAVAILABLE)
            }
        return when (result) {
            is ConfigurationOutcome.Applied -> if (provider.publish(result.snapshot)) result else ConfigurationOutcome.Unchanged
            is ConfigurationOutcome.Saved -> result.also { provider.publish(it.prepared) }
            else -> result
        }
    }

    private fun refusal(
        reason: ConfigurationReason,
        prior: ConfigurationHead?,
    ): ConfigurationOutcome.Refused = ConfigurationOutcome.Refused(reason, requiresFence = prior != null)

    companion object {
        const val READER_CONTRACT_VERSION = 1
        private const val FIRST_REVISION = 1L
    }
}

private fun ConfigurationState.isUninitialized(): Boolean =
    !hasHistory && generation == null && headRevision == null && initializedAt == null && head == null

private fun ConfigurationState.completedHead(): ConfigurationRevision? =
    head?.takeIf {
        !firstRun && hasHistory && generation == it.id.generation && headRevision == it.id.revision &&
            it.id.revision > 0 && initializedAt != null && it.minimumReaderVersion > 0
    }
