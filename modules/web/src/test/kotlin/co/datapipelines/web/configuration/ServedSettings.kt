package co.datapipelines.web.configuration

import co.datapipelines.application.configuration.ConfigurationAdmission
import co.datapipelines.application.configuration.ConfigurationAdmissionDecision
import co.datapipelines.application.configuration.ConfigurationBoot
import co.datapipelines.application.configuration.ConfigurationCoordinator
import co.datapipelines.application.configuration.ConfigurationEdit
import co.datapipelines.application.configuration.ConfigurationEngine
import co.datapipelines.application.configuration.ConfigurationFailure
import co.datapipelines.application.configuration.ConfigurationHead
import co.datapipelines.application.configuration.ConfigurationObservations
import co.datapipelines.application.configuration.ConfigurationOutcome
import co.datapipelines.application.configuration.ConfigurationReporter
import co.datapipelines.application.configuration.ConfigurationRevision
import co.datapipelines.application.configuration.ConfigurationSnapshot
import co.datapipelines.application.configuration.ConfigurationSnapshotProvider
import co.datapipelines.application.configuration.ConfigurationState
import co.datapipelines.application.configuration.ConfigurationStore
import co.datapipelines.application.configuration.ConfigurationUpgrade
import co.datapipelines.application.configuration.FirstRunInputs
import co.datapipelines.application.configuration.LockedConfiguration
import co.datapipelines.application.configuration.ObservationOutcome
import co.datapipelines.application.configuration.SettingReading
import co.datapipelines.application.configuration.SettingsAdapterRegistry
import co.datapipelines.application.configuration.SettingsCatalogLoader
import co.datapipelines.application.configuration.StartupInput
import com.fasterxml.jackson.databind.node.IntNode
import java.time.Instant
import java.util.UUID

/**
 * One server over an installation in memory. The database owns the activity setting there, and the shipped adapter and window
 * serve it.
 */
internal class ServedSettings(
    reads: (ConfigurationStore) -> ConfigurationStore = { it },
    observations: ConfigurationObservations? = null,
) {
    val provider = ConfigurationSnapshotProvider()
    val store = MemorySettings()
    val adapters = SettingsAdapterRegistry(listOf(ActivityWindowAdapter { window }))
    private val catalog = SettingsCatalogLoader(adapters).load(MANAGED_ACTIVITY.toByteArray())
    private val engine = engine(provider, reads(store))
    val heard = mutableListOf<ConfigurationAdmission>()
    val coordinator =
        ConfigurationCoordinator(
            engine,
            provider,
            adapters,
            reporter = observations?.let { ConfigurationReporter(it, adapters, { emptyMap() }, UUID::randomUUID) },
        ) { heard += it }

    /** The bean of the running server. Null stands for a server that does not serve the setting. */
    var window: ActivityWindow? = ManagedActivityWindow(coordinator, provider)

    fun initialized(): ServedSettings =
        apply { check(coordinator.initialize() is ConfigurationOutcome.Applied) { "the start was refused" } }

    /** A commit of another server, of which this one hears nothing. */
    fun saveElsewhere(days: Int) {
        val other = engine(ConfigurationSnapshotProvider(), store)
        val saved = other.save(store.head(), listOf(ConfigurationEdit.Set(ActivitySetting.KEY, IntNode(days))))
        check(saved is ConfigurationOutcome.Saved) { "not saved: $saved" }
    }

    private fun engine(
        provider: ConfigurationSnapshotProvider,
        reads: ConfigurationStore,
    ) = ConfigurationEngine(
        catalog = catalog,
        adapters = adapters,
        store = store,
        provider = provider,
        firstRunInputs = { FirstRunInputs() },
        newGeneration = { GENERATION },
        now = { Instant.EPOCH },
        notifier = { _, _ -> },
        reads = reads,
        publishes = false,
    )

    companion object {
        val GENERATION: UUID = UUID.fromString("00000000-0000-4000-8000-000000001363")

        private val MANAGED_ACTIVITY =
            """
            settings:
              - key: ${ActivitySetting.KEY}
                version: 1
                policy: BOTH
                category: Fixture editing
                label: Fixture activity window
                description: Counts drafts edited within this many days.
                example: 7
                example_help: A draft edited 10 days ago drops out.
                default: {kind: literal, value: 14}
                minimum_reader_version: 1
                aliases: [FIXTURE_ACTIVITY_DAYS]
                type: integer
                unit: days
                constraints: {min: 1, max: 36500}
                scope: installation
                owner: database
                change_via: configuration
                apply_mode: next_request
            """.trimIndent()
    }
}

/** The locked state of one installation, committed when the block returns. */
internal class MemorySettings : ConfigurationStore {
    @Volatile
    var outage = false
    private var state: ConfigurationState? = ConfigurationState(firstRun = true)
    private val history = mutableMapOf<ConfigurationHead, ConfigurationRevision>()

    fun head(): ConfigurationHead = checkNotNull(state?.head).id

    /** What a restore of an empty database leaves. */
    fun lose() {
        state = null
    }

    @Synchronized
    override fun <T> withLockedState(block: (LockedConfiguration) -> T): T {
        check(!outage) { "the primary is away" }
        var staged: ConfigurationRevision? = null
        val result =
            block(
                object : LockedConfiguration {
                    override fun readState(): ConfigurationState? = state

                    override fun readRevision(id: ConfigurationHead): ConfigurationRevision? = history[id]

                    override fun append(target: ConfigurationRevision) {
                        staged = target
                    }

                    override fun install(upgrade: ConfigurationUpgrade) = error("no fixture installs a release")
                },
            )
        staged?.let(::commit)
        return result
    }

    private fun commit(target: ConfigurationRevision) {
        history[target.id] = target
        state =
            ConfigurationState(
                firstRun = false,
                generation = target.id.generation,
                headRevision = target.id.revision,
                initializedAt = Instant.EPOCH,
                hasHistory = true,
                head = target,
            )
    }
}

/** Records the names of the calls, and accepts every report it can sample. */
internal class AcceptingObservations : ConfigurationObservations {
    val calls = mutableListOf<String>()

    override fun register(
        boot: ConfigurationBoot,
        startup: Map<String, StartupInput>,
    ): ObservationOutcome = accept("register")

    override fun report(
        boot: ConfigurationBoot,
        sequence: Long,
        applied: ConfigurationHead,
        sample: () -> Map<String, SettingReading>?,
    ): ObservationOutcome = if (sample() == null) ObservationOutcome.UNREADABLE else accept("report")

    override fun attempt(
        boot: ConfigurationBoot,
        sequence: Long,
        attempted: ConfigurationHead,
        failure: ConfigurationFailure,
    ): ObservationOutcome = accept("attempt")

    override fun retire(
        boot: ConfigurationBoot,
        sequence: Long,
    ): ObservationOutcome = accept("retire")

    override fun prune(generation: UUID): Int {
        accept("prune")
        return 0
    }

    private fun accept(call: String): ObservationOutcome {
        calls += call
        return ObservationOutcome.RECORDED
    }
}

/** An admission that a test sets, with nothing published behind it. */
internal class SetAdmission(
    override var admission: ConfigurationAdmission,
) : ConfigurationAdmissionDecision {
    override fun capture(): ConfigurationSnapshot = error("nothing is published")

    override fun reference(): ConfigurationSnapshot = error("nothing is published")
}
