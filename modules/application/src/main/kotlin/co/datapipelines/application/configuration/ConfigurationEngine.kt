package co.datapipelines.application.configuration

import co.datapipelines.application.configuration.ConfigurationReason.COMMIT_FAILED
import co.datapipelines.application.configuration.ConfigurationReason.INCOMPATIBLE
import co.datapipelines.application.configuration.ConfigurationReason.INVALID_STATE
import co.datapipelines.application.configuration.ConfigurationReason.MISSING_SINGLETON
import co.datapipelines.application.configuration.ConfigurationReason.MIXED_HISTORY
import co.datapipelines.application.configuration.ConfigurationReason.STALE
import co.datapipelines.application.configuration.ConfigurationReason.STORE_UNAVAILABLE
import co.datapipelines.application.configuration.ConfigurationReason.UNEXPECTED_FIRST_RUN
import co.datapipelines.application.configuration.ConfigurationReason.VERSION_GAP
import java.time.Instant
import java.util.UUID

/** What one read of the primary found. [head] is the committed target it judged, if the read came that far. */
class ConfigurationRefresh(
    val outcome: ConfigurationOutcome,
    val head: ConfigurationHead?,
)

/** Evaluates configuration under one coherent state lock. Consumers capture the provider after commit. */
class ConfigurationEngine(
    catalog: SettingsCatalog,
    adapters: SettingsAdapterRegistry,
    private val store: ConfigurationStore,
    private val provider: ConfigurationSnapshotProvider,
    private val firstRunInputs: () -> FirstRunInputs,
    private val newGeneration: () -> UUID,
    private val now: () -> Instant,
    private val notifier: ConfigurationChangeNotifier,
    rules: List<ConfigurationRule> = emptyList(),
    private val readerVersion: Int = READER_CONTRACT_VERSION,
    /** The store of [refresh], where a server puts one whose every wait is bounded. */
    private val reads: ConfigurationStore = store,
    /** Whether a commit or a load also publishes here. In a server only [ConfigurationCoordinator] publishes. */
    private val publishes: Boolean = true,
) {
    private val catalog = catalog.detached()
    private val candidates = ConfigurationCandidate(now)
    private val planner = ReleasePlanner(this.catalog, adapters, rules, readerVersion)
    private val preparation = planner.preparation

    /** This build's own definitions. The installed ones belong to each revision. */
    internal val shippedCatalog: SettingsCatalog get() = catalog
    internal val commands = CommandPreparation(this.catalog, preparation, readerVersion, now, newGeneration, provider::capture)

    /** Imports a new installation, installs the pending release steps of an initialized one, or loads its committed head. */
    fun initialize(prior: ConfigurationHead? = null): ConfigurationOutcome =
        locked { tx ->
            val lastApplied = provider.capture()?.target?.id ?: prior
            val state = tx.readState()
            when {
                state == null -> refusal(MISSING_SINGLETON, lastApplied)
                state.firstRun && !state.isUninitialized() -> refusal(INVALID_STATE, lastApplied)
                state.firstRun && lastApplied != null -> refusal(UNEXPECTED_FIRST_RUN, lastApplied)
                state.firstRun -> import(state)
                else -> reconcile(state, lastApplied)
            }
        }

    /**
     * Reads the committed head again for a process that already serves. It classifies the history before it compares revisions,
     * so an unchanged head proves the history as well. It never imports or installs a release.
     */
    fun refresh(): ConfigurationRefresh {
        var seen: ConfigurationHead? = null
        val outcome =
            locked(reads) { tx ->
                val prior = provider.capture()?.target?.id
                val state = tx.readState() ?: return@locked refusal(MISSING_SINGLETON, prior)
                val head = state.completedHead() ?: return@locked refusal(state.unusableHeadReason(prior), prior)
                seen = head.id
                headProblem(head, prior) ?: historyProblem(head, prior) ?: reconcileHead(head, prior)
            }
        return ConfigurationRefresh(outcome, seen)
    }

    /** This build installed all it ships before it served, so an installation behind it has lost a step since. */
    private fun historyProblem(
        head: ConfigurationRevision,
        prior: ConfigurationHead?,
    ): ConfigurationOutcome.Refused? =
        when (val relation = compareHistories(head.installedCatalog, catalog)) {
            is HistoryRelation.Incoherent -> relation.problems.first().copy(requiresFence = prior != null)
            is HistoryRelation.ShippedAhead -> refusal(INVALID_STATE, prior)
            HistoryRelation.Mixed -> refusal(MIXED_HISTORY, prior)
            HistoryRelation.InstalledAhead, HistoryRelation.Equal -> null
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

    /**
     * Checks and binds a repair of [state] without writing or publishing. Unlike [save] it accepts a head whose targets are
     * missing, invalid or in conflict, as long as the baselines, the history and the pointer are whole.
     */
    fun prepareRepair(
        state: ConfigurationState?,
        base: ConfigurationHead,
        edits: List<ConfigurationEdit>,
    ): ConfigurationOutcome = commands.repair(state, base, edits, commands.applied())

    /** For a command that committed its own transaction: publishes to this process, unless its coordinator does, and tells it. */
    internal fun committed(snapshot: ConfigurationSnapshot) {
        if (publishes) provider.publish(snapshot)
        announce(snapshot.target.id)
    }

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
            !commands.canWrite(head.installedCatalog) -> ConfigurationOutcome.Refused(INCOMPATIBLE)
            head.id != base -> ConfigurationOutcome.Refused(STALE)
            else -> preparation.storedProblem(head)?.copy(requiresFence = prior != null)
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

    private fun import(state: ConfigurationState): ConfigurationOutcome {
        val plan = planner.planRelease(state, firstRunInputs, provider.capture())
        val candidate = plan.candidate ?: return plan.problems.first()
        val snapshot = candidate.at(ConfigurationHead(newGeneration(), FIRST_REVISION))
        return ConfigurationOutcome.Applied(snapshot, imported = true)
    }

    private fun upgrade(
        head: ConfigurationRevision,
        plan: ReleasePlan,
        candidate: ReleaseCandidate,
    ): ConfigurationOutcome {
        val snapshot = candidate.at(head.id.copy(revision = head.id.revision + 1))
        return ConfigurationOutcome.Applied(
            snapshot,
            upgrade = ConfigurationUpgrade(snapshot.target, plan.steps, releaseIdentity(catalog)),
        )
    }

    private fun ReleaseCandidate.at(id: ConfigurationHead): ConfigurationSnapshot {
        val target = ConfigurationRevision(id, now(), catalog, values, origins, catalog.readerFloor())
        return ConfigurationSnapshot(target, prepared.bindings, prepared.unsupported)
    }

    private fun reconcile(
        state: ConfigurationState,
        prior: ConfigurationHead?,
    ): ConfigurationOutcome {
        val head = state.completedHead() ?: return refusal(INVALID_STATE, prior)
        return headProblem(head, prior) ?: installOrLoad(state, head, prior)
    }

    private fun installOrLoad(
        state: ConfigurationState,
        head: ConfigurationRevision,
        prior: ConfigurationHead?,
    ): ConfigurationOutcome {
        val plan = planner.planRelease(state, firstRunInputs, provider.capture())
        val candidate = plan.candidate
        return when {
            candidate != null -> upgrade(head, plan, candidate)

            // An older build still serves a newer installation within its reader floor. It only cannot change it.
            plan.problems.isEmpty() || plan.relation == HistoryRelation.InstalledAhead -> reconcileHead(head, prior)

            else -> plan.problems.first().copy(requiresFence = prior != null)
        }
    }

    private fun headProblem(
        head: ConfigurationRevision,
        prior: ConfigurationHead?,
    ): ConfigurationOutcome.Refused? = commands.headProblem(head, prior)?.let { refusal(it, prior) }

    private fun reconcileHead(
        head: ConfigurationRevision,
        prior: ConfigurationHead?,
    ): ConfigurationOutcome {
        preparation.storedProblem(head)?.let { return it.copy(requiresFence = prior != null) }
        return if (head.id == prior) {
            preparation.validate(head.installedCatalog, head.values, head.origins)?.copy(requiresFence = true)
                ?: ConfigurationOutcome.Unchanged
        } else {
            prepare(head) { ConfigurationOutcome.Applied(it) }
        }
    }

    private fun prepare(
        target: ConfigurationRevision,
        result: (ConfigurationSnapshot) -> ConfigurationOutcome,
    ): ConfigurationOutcome =
        when (val prepared = preparation.prepare(target.installedCatalog, target.values, target.origins, provider.capture())) {
            is Preparation.Refused -> prepared.failure
            is Preparation.Ready -> result(ConfigurationSnapshot(target, prepared.bindings, prepared.unsupported))
        }

    private fun locked(
        source: ConfigurationStore = store,
        evaluate: (LockedConfiguration) -> ConfigurationOutcome,
    ): ConfigurationOutcome {
        var writing = false
        val result =
            try {
                source.withLockedState { tx ->
                    evaluate(tx).also { outcome ->
                        writing = outcome.writes()
                        write(outcome, tx)
                    }
                }
            } catch (broken: ConfigurationHistoryException) {
                return ConfigurationOutcome.Refused(VERSION_GAP, broken.key.takeIf { catalog.find(it) != null })
            } catch (_: ConfigurationStructureException) {
                return ConfigurationOutcome.Refused(INVALID_STATE)
            } catch (_: RuntimeException) {
                return ConfigurationOutcome.Refused(if (writing) COMMIT_FAILED else STORE_UNAVAILABLE)
            }
        return when (result) {
            is ConfigurationOutcome.Applied -> published(result)
            is ConfigurationOutcome.Saved -> result.also { if (publishes) provider.publish(it.prepared) }
            else -> result
        }
    }

    private fun ConfigurationOutcome.writes(): Boolean =
        this is ConfigurationOutcome.Saved || (this is ConfigurationOutcome.Applied && committed)

    private fun write(
        outcome: ConfigurationOutcome,
        tx: LockedConfiguration,
    ) {
        when (outcome) {
            is ConfigurationOutcome.Applied -> writeApplied(outcome, tx)
            is ConfigurationOutcome.Saved -> tx.append(outcome.target)
            else -> Unit
        }
    }

    private fun writeApplied(
        outcome: ConfigurationOutcome.Applied,
        tx: LockedConfiguration,
    ) {
        val upgrade = outcome.upgrade
        if (upgrade != null) {
            tx.install(upgrade)
        } else if (outcome.imported) {
            tx.append(outcome.snapshot.target)
        }
    }

    private fun published(result: ConfigurationOutcome.Applied): ConfigurationOutcome {
        val published = !publishes || provider.publish(result.snapshot)
        result.upgrade?.let { announce(it.target.id) }
        return if (published) result else ConfigurationOutcome.Unchanged
    }

    /** The commit stands whether or not anyone hears of it. Other processes also find the head by reading it. */
    private fun announce(id: ConfigurationHead) {
        try {
            notifier.committed(id.generation, id.revision)
        } catch (_: RuntimeException) {
            return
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

internal fun ConfigurationState.isUninitialized(): Boolean =
    firstRun && !hasHistory && generation == null && headRevision == null && initializedAt == null && head == null

internal fun ConfigurationState.completedHead(): ConfigurationRevision? =
    head?.takeIf {
        !firstRun && hasHistory && generation == it.id.generation && headRevision == it.id.revision &&
            it.id.revision > 0 && initializedAt != null && it.minimumReaderVersion > 0
    }
