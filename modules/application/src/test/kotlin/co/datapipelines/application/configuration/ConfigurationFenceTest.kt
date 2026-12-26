package co.datapipelines.application.configuration

import co.datapipelines.application.configuration.ConfigurationReason.ALTERED_ENTRY
import co.datapipelines.application.configuration.ConfigurationReason.GENERATION_CHANGED
import co.datapipelines.application.configuration.ConfigurationReason.INVALID_STATE
import co.datapipelines.application.configuration.ConfigurationReason.MISSING_MANAGED_VALUE
import co.datapipelines.application.configuration.ConfigurationReason.MISSING_SINGLETON
import co.datapipelines.application.configuration.ConfigurationReason.MIXED_HISTORY
import co.datapipelines.application.configuration.ConfigurationReason.READER_FLOOR_INCOMPATIBLE
import co.datapipelines.application.configuration.ConfigurationReason.REVISION_REGRESSED
import co.datapipelines.application.configuration.ConfigurationReason.UNEXPECTED_FIRST_RUN
import co.datapipelines.application.configuration.ConfigurationReason.VERSION_GAP
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/** What only a restart ends, and what looks like it and does not. */
class ConfigurationFenceTest {
    @Test
    fun `exactly ten reasons prove that this process must not go on`() {
        ConfigurationReason.entries.filter { it.latches }.toSet() shouldBe
            setOf(
                MISSING_SINGLETON,
                UNEXPECTED_FIRST_RUN,
                INVALID_STATE,
                GENERATION_CHANGED,
                REVISION_REGRESSED,
                READER_FLOOR_INCOMPATIBLE,
                MISSING_MANAGED_VALUE,
                ALTERED_ENTRY,
                MIXED_HISTORY,
                VERSION_GAP,
            )
    }

    @Test
    fun `an installation that is gone or began again latches`() {
        latches(MISSING_SINGLETON) { store.state = null }
        latches(UNEXPECTED_FIRST_RUN) { store.state = ConfigurationState(firstRun = true) }
        latches(INVALID_STATE) { store.state = ConfigurationState(firstRun = false, generation = GEN, headRevision = 2) }
        latches(GENERATION_CHANGED) { store.install(target().revise(id = ConfigurationHead(OTHER_GEN, 3))) }
    }

    @Test
    fun `a head behind the served one latches`() {
        val server = ServingFixture().serving()
        val first = server.build.target()
        server.saveElsewhere(7)
        server.coordinator.reconcile()
        server.build.store.install(first)
        server.coordinator.reconcile()
        server.coordinator.admission shouldBe ConfigurationAdmission.Latched(REVISION_REGRESSED)
    }

    @Test
    fun `a head this build cannot read or whose managed value is lost latches`() {
        latches(READER_FLOOR_INCOMPATIBLE) { store.install(target().revise(next(), floor = Int.MAX_VALUE)) }
        latches(MISSING_MANAGED_VALUE) { store.install(target().revise(next(), values = target().values - WINDOW)) }
        latches(MISSING_MANAGED_VALUE) { store.install(target().revise(next(), origins = target().origins - WINDOW)) }
    }

    @Test
    fun `a history that is not a continuation of the shipped one latches`() {
        val relabelled = engineCatalogText.replaceFirst("label: Fixture window", "label: Another window")
        latches(ALTERED_ENTRY) { store.install(target().revise(next(), catalog = load(relabelled))) }

        val shipped = EngineFixture(replacingWindow)
        val extended = withRelease(engineCatalogText, LIMIT, 2, SettingPolicy.DEFINITION_ONLY, "{kind: literal, value: 36500}")
        latches(MIXED_HISTORY, shipped) { store.install(target().revise(next(), catalog = load(extended))) }
        latches(INVALID_STATE, EngineFixture(replacingWindow)) { store.install(target().revise(next(), catalog = load(engineCatalogText))) }
    }

    @Test
    fun `an unchanged head proves its history as well`() {
        val relabelled = engineCatalogText.replaceFirst("label: Fixture window", "label: Another window")
        latches(ALTERED_ENTRY) { store.install(target().revise(catalog = load(relabelled))) }
    }

    @Test
    fun `an installation ahead of this build is served and its unknown key is not sampled`() {
        val server = ServingFixture().serving()
        val newer = server.build.load(catalogWithManagedExtra)
        val head = server.build.target()
        val origin = head.origins.getValue(LIMIT)
        server.build.store.install(
            head.revise(
                server.build.next(),
                catalog = newer,
                values = head.values + (EXTRA to num(1)),
                origins = head.origins + (EXTRA to origin),
            ),
        )
        server.coordinator.reconcile()
        server.coordinator.admission shouldBe ConfigurationAdmission.Normal
        server
            .row()
            .readings
            .getValue(EXTRA)
            .result shouldBe SettingReading.Result.UNSUPPORTED
        server.row().applied shouldBe 2
    }

    @Test
    fun `a report under a changed generation asks the primary what happened`() {
        val server = ServingFixture().serving()
        server.observations.installed = OTHER_GEN
        server.coordinator.reconcile()
        // The primary still holds the served generation, so nothing is proven and the next read decides.
        server.coordinator.admission shouldBe ConfigurationAdmission.Degraded(ConfigurationReason.STORE_UNAVAILABLE)
        server.observations.installed = GEN
        server.coordinator.reconcile()
        server.coordinator.admission shouldBe ConfigurationAdmission.Normal
    }

    /** Damages a served installation, then repairs it: only a new process may serve it again. */
    private fun latches(
        reason: ConfigurationReason,
        build: EngineFixture = EngineFixture(),
        damage: EngineFixture.() -> Unit,
    ) {
        withClue(reason) {
            val server = ServingFixture(build).serving()
            val good = checkNotNull(build.store.state)
            val writes = build.store.writes.size
            val row = server.row()
            build.damage()

            server.coordinator.reconcile()

            server.coordinator.admission shouldBe ConfigurationAdmission.Latched(reason)
            shouldThrow<ConfigurationUnavailableException> { server.coordinator.capture() }.reason shouldBe reason
            shouldThrow<ConfigurationUnavailableException> { server.coordinator.reference() }.reason shouldBe reason
            build.store.writes.size shouldBe writes

            build.store.state = good
            server.coordinator.reconcile()
            server.coordinator.prune()
            server.coordinator.stop()
            server.coordinator.admission shouldBe ConfigurationAdmission.Latched(reason)
            server.row() shouldBe row

            val restarted = ServingFixture(build)
            check(restarted.coordinator.initialize() is ConfigurationOutcome.Applied)
            restarted.coordinator.reconcile()
            restarted.coordinator.admission shouldBe ConfigurationAdmission.Normal
        }
    }

    private fun EngineFixture.next(): ConfigurationHead = target().id.let { it.copy(revision = it.revision + 1) }
}
