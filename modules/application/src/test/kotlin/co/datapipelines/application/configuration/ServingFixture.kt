package co.datapipelines.application.configuration

import java.util.UUID

/** One server process over the memory store of [build]. Only its coordinator publishes to its provider. */
internal class ServingFixture(
    val build: EngineFixture = EngineFixture(),
    participants: List<ConfigurationParticipant> = emptyList(),
    catalog: SettingsCatalog = build.catalog,
) {
    val provider = ConfigurationSnapshotProvider()
    val engine = build.engine(catalog, provider, publishes = false)
    val observations = RecordingObservations()
    val heard = mutableListOf<ConfigurationAdmission>()
    val unrecorded = mutableListOf<RuntimeException>()
    var startupReads = 0
    private var boots = 0
    val reporter =
        ConfigurationReporter(
            observations,
            build.registry,
            startup = {
                startupReads++
                mapOf(WINDOW to StartupInput(StartupInput.State.ABSENT))
            },
            newBoot = { boot(++boots) },
            unrecorded = { unrecorded += it },
        )
    val coordinator = ConfigurationCoordinator(engine, provider, build.registry, participants, reporter) { heard += it }

    /** The first target, imported by an earlier process, loaded and reported by this one. */
    fun serving(): ServingFixture =
        apply {
            build.boot()
            check(coordinator.initialize() is ConfigurationOutcome.Applied) { "the server did not start" }
            coordinator.reconcile()
            check(coordinator.admission == ConfigurationAdmission.Normal) { "not admitted: ${coordinator.admission}" }
        }

    /** Another process commits [value]. This one hears nothing of it. */
    fun saveElsewhere(value: Int): ConfigurationHead {
        val saved = build.set(build.target().id, value)
        check(saved is ConfigurationOutcome.Saved) { "not saved: $saved" }
        return build.target().id
    }

    fun row(): RecordingObservations.Row = observations.rows.getValue(checkNotNull(reporter.boot).id)

    companion object {
        fun boot(number: Int): UUID = UUID.fromString("00000000-0000-4000-9000-00000000000$number")
    }
}

/** The registrations of one installation in memory, under the rules that the locked rows of PostgreSQL enforce. */
internal class RecordingObservations : ConfigurationObservations {
    var installed: UUID = GEN
    var outage = false
    val rows = linkedMapOf<UUID, Row>()
    val calls = mutableListOf<String>()

    data class Row(
        val startup: Map<String, StartupInput>,
        val sequence: Long = 1,
        val applied: Long? = null,
        val readings: Map<String, SettingReading> = emptyMap(),
        val disagreement: Map<String, SettingReading> = emptyMap(),
        val attempted: Long? = null,
        val failure: ConfigurationFailure? = null,
        val retired: Boolean = false,
    )

    override fun register(
        boot: ConfigurationBoot,
        startup: Map<String, StartupInput>,
    ): ObservationOutcome =
        locked("register", boot) {
            check(boot.id !in rows)
            rows[boot.id] = Row(startup)
            ObservationOutcome.RECORDED
        }

    override fun report(
        boot: ConfigurationBoot,
        sequence: Long,
        applied: ConfigurationHead,
        sample: () -> Map<String, SettingReading>?,
    ): ObservationOutcome =
        locked("report", boot) {
            val readings = sample() ?: return@locked ObservationOutcome.UNREADABLE
            val disagrees = readings.values.any { it.result == SettingReading.Result.MISMATCH }
            update(boot, sequence) {
                if (disagrees) {
                    it.copy(attempted = applied.revision, disagreement = readings, failure = ConfigurationFailure.READBACK_MISMATCH)
                } else {
                    it.copy(
                        applied = applied.revision,
                        attempted = applied.revision,
                        readings = readings,
                        disagreement = emptyMap(),
                        failure = null,
                    )
                }
            }
        }

    override fun attempt(
        boot: ConfigurationBoot,
        sequence: Long,
        attempted: ConfigurationHead,
        failure: ConfigurationFailure,
    ): ObservationOutcome =
        locked("attempt", boot) {
            update(boot, sequence) { it.copy(attempted = attempted.revision, disagreement = emptyMap(), failure = failure) }
        }

    override fun retire(
        boot: ConfigurationBoot,
        sequence: Long,
    ): ObservationOutcome = locked("retire", boot) { update(boot, sequence) { it.copy(retired = true) } }

    override fun prune(generation: UUID): Int {
        calls += "prune"
        check(!outage) { CANARY }
        return 0
    }

    private fun locked(
        call: String,
        boot: ConfigurationBoot,
        write: () -> ObservationOutcome,
    ): ObservationOutcome {
        calls += call
        check(!outage) { CANARY }
        return if (boot.generation == installed) write() else ObservationOutcome.GENERATION_CHANGED
    }

    private fun update(
        boot: ConfigurationBoot,
        sequence: Long,
        change: (Row) -> Row,
    ): ObservationOutcome {
        val row = rows[boot.id]?.takeIf { !it.retired && it.sequence < sequence } ?: return ObservationOutcome.NOT_REGISTERED
        rows[boot.id] = change(row).copy(sequence = sequence)
        return ObservationOutcome.RECORDED
    }
}
