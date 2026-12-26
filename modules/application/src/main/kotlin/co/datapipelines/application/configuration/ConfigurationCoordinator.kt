package co.datapipelines.application.configuration

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The only writer of this process's [provider], from its first target on. One lock serializes every read of the primary with
 * the switch, the readback and the report that follow it, so a delayed completion can never replace a newer one.
 *
 * The [reporter] is absent only in a composition that serves nothing. [changed] hears each new admission under the lock and must
 * return at once.
 */
class ConfigurationCoordinator(
    private val engine: ConfigurationEngine,
    private val provider: ConfigurationSnapshotProvider,
    private val adapters: SettingsAdapterRegistry,
    private val participants: List<ConfigurationParticipant> = emptyList(),
    private val reporter: ConfigurationReporter? = null,
    private val changed: (ConfigurationAdmission) -> Unit = {},
) : ConfigurationAdmissionDecision {
    private val work = ReentrantLock()
    private val state = AtomicReference<ConfigurationAdmission>(ConfigurationAdmission.Starting)

    @Volatile
    private var stopped = false

    init {
        val repeated = participants.groupingBy { it.id }.eachCount().filterValues { it > 1 }
        require(repeated.isEmpty()) { "duplicate_configuration_participant" }
    }

    override val admission: ConfigurationAdmission get() = state.get()

    /**
     * Imports or installs what this start owes, reads the committed head back and publishes it with every prepared view. A
     * refusal publishes nothing, and the caller must end the start.
     */
    fun initialize(): ConfigurationOutcome =
        work.withLock {
            val started = engine.initialize()
            val loaded = if (started is ConfigurationOutcome.Applied && started.committed) engine.refresh().outcome else started
            if (loaded !is ConfigurationOutcome.Applied) return@withLock loaded
            switch(loaded.snapshot)?.let { ConfigurationOutcome.Refused(it) } ?: loaded
        }

    /** One read of the primary, the switch it calls for, and a fresh report. It never imports or installs. */
    fun reconcile() =
        work.withLock {
            if (stopped || admission is ConfigurationAdmission.Latched) return@withLock
            val read = engine.refresh()
            val failure =
                when (val outcome = read.outcome) {
                    is ConfigurationOutcome.Applied -> switch(outcome.snapshot)
                    is ConfigurationOutcome.Refused -> outcome.reason
                    ConfigurationOutcome.Unchanged -> null
                    else -> ConfigurationReason.STORE_UNAVAILABLE
                }
            when {
                failure == null -> admit(report())
                failure.latches -> become(ConfigurationAdmission.Latched(failure))
                else -> degrade(failure, read.head)
            }
        }

    /** Deletes what the recent list no longer shows. Its failure says nothing about the target this process serves. */
    fun prune() =
        work.withLock {
            if (!stopped && admission !is ConfigurationAdmission.Latched) provider.capture()?.let { reporter?.prune(it.target.id) }
        }

    /** Ends the reports and retires this start. It waits a bounded time for the work in progress. */
    fun stop(wait: Long = STOP_WAIT_SECONDS) {
        stopped = true
        if (!work.tryLock(wait, TimeUnit.SECONDS)) return
        try {
            if (admission !is ConfigurationAdmission.Latched) reporter?.retire()
        } finally {
            work.unlock()
        }
    }

    override fun capture(): ConfigurationSnapshot =
        when (val now = admission) {
            ConfigurationAdmission.Starting, ConfigurationAdmission.Normal -> published()
            is ConfigurationAdmission.Degraded -> throw ConfigurationUnavailableException(now.reason)
            is ConfigurationAdmission.Latched -> throw ConfigurationUnavailableException(now.reason)
        }

    override fun reference(): ConfigurationSnapshot =
        when (val now = admission) {
            is ConfigurationAdmission.Latched -> throw ConfigurationUnavailableException(now.reason)
            else -> published()
        }

    private fun published(): ConfigurationSnapshot =
        provider.capture() ?: throw ConfigurationUnavailableException(ConfigurationReason.NOT_INITIALIZED)

    /** Prepares everything first. Whatever fails, the former target and its views stay in use as a whole. */
    private fun switch(candidate: ConfigurationSnapshot): ConfigurationReason? {
        val views =
            try {
                participants.associate { it.id to it.prepare(candidate) }
            } catch (_: RuntimeException) {
                return ConfigurationReason.BIND_FAILED
            }
        if (!adapters.activate(candidate, provider.capture())) return ConfigurationReason.BIND_FAILED
        provider.publish(candidate.with(views))
        return null
    }

    private fun report(): ConfigurationReason? = provider.capture()?.let { reporter?.report(it) }

    /** A report under a history that has just changed is not a verdict. The next read of the primary gives it. */
    private fun admit(refused: ConfigurationReason?) {
        val proven = if (refused == ConfigurationReason.GENERATION_CHANGED) proven() else refused
        become(
            when {
                proven == null -> ConfigurationAdmission.Normal
                proven.latches -> ConfigurationAdmission.Latched(proven)
                else -> ConfigurationAdmission.Degraded(proven)
            },
        )
    }

    private fun proven(): ConfigurationReason =
        (engine.refresh().outcome as? ConfigurationOutcome.Refused)?.reason ?: ConfigurationReason.STORE_UNAVAILABLE

    /** Refuses new work before it tries to record why. */
    private fun degrade(
        failure: ConfigurationReason,
        attempted: ConfigurationHead?,
    ) {
        become(ConfigurationAdmission.Degraded(failure))
        val refused = attempted?.let { reporter?.attempt(it, failure) }
        if (refused == ConfigurationReason.GENERATION_CHANGED) admit(refused)
    }

    private fun become(next: ConfigurationAdmission) {
        if (state.getAndSet(next) != next) changed(next)
    }

    private companion object {
        /** Longer than one bounded transaction with its socket grace. */
        const val STOP_WAIT_SECONDS = 15L
    }
}
