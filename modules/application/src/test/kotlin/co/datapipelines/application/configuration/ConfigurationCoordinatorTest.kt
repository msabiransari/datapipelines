package co.datapipelines.application.configuration

import co.datapipelines.application.configuration.ConfigurationReason.BIND_FAILED
import co.datapipelines.application.configuration.ConfigurationReason.INVALID_VALUE
import co.datapipelines.application.configuration.ConfigurationReason.NOT_INITIALIZED
import co.datapipelines.application.configuration.ConfigurationReason.READBACK_MISMATCH
import co.datapipelines.application.configuration.ConfigurationReason.STORE_UNAVAILABLE
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class ConfigurationCoordinatorTest {
    @Test
    fun `the first start imports, reads the committed head back and serves it with every view`() {
        val view = WindowView()
        val server = ServingFixture(participants = listOf(view))
        shouldThrow<ConfigurationUnavailableException> { server.coordinator.capture() }.reason shouldBe NOT_INITIALIZED

        val started = server.coordinator.initialize()

        val served = server.coordinator.capture()
        started.shouldBeInstanceOf<ConfigurationOutcome.Applied>().imported shouldBe false
        served.target shouldBe server.build.target()
        served.view(view.id) shouldBe 14
        served.view("another") shouldBe null
        server.build.window.active
            ?.value shouldBe 14
        server.build.store.writes.size shouldBe 1
        server.coordinator.admission shouldBe ConfigurationAdmission.Starting
        server.observations.calls shouldBe emptyList()

        server.coordinator.reconcile()

        server.heard shouldContainExactly listOf(ConfigurationAdmission.Normal)
        server.observations.calls shouldContainExactly listOf("register", "report")
        server.row().applied shouldBe 1
    }

    @Test
    fun `a start whose views or consumers fail publishes nothing`() {
        val view = WindowView().apply { fail = true }
        val unprepared = ServingFixture(participants = listOf(view))
        unprepared.coordinator.initialize().reason() shouldBe BIND_FAILED
        unprepared.provider.capture() shouldBe null

        val refused = ServingFixture()
        refused.build.limit.failActivation = true
        refused.coordinator.initialize().reason() shouldBe BIND_FAILED
        refused.provider.capture() shouldBe null
    }

    @Test
    fun `two views may not share a name`() {
        shouldThrow<IllegalArgumentException> { ServingFixture(participants = listOf(WindowView(), WindowView())) }
    }

    @Test
    fun `a committed target arrives with its view, its consumer and its report`() {
        val view = WindowView()
        val server = ServingFixture(participants = listOf(view)).serving()
        val before = server.coordinator.capture()
        server.saveElsewhere(7)
        server.coordinator.capture() shouldBe before

        server.coordinator.reconcile()

        val after = server.coordinator.capture()
        (after.target.values[WINDOW] to after.view(view.id)) shouldBe (num(7) to 7)
        (before.target.values[WINDOW] to before.view(view.id)) shouldBe (num(14) to 14)
        server.build.window.active
            ?.value shouldBe 7
        server.row().let { it.applied to it.attempted } shouldBe (2L to 2L)
        server
            .row()
            .readings
            .getValue(WINDOW)
            .let { it.result to it.actual } shouldBe (SettingReading.Result.READ to num(7))
        server.heard shouldContainExactly listOf(ConfigurationAdmission.Normal)
    }

    @Test
    fun `an unchanged head samples the consumers again`() {
        val server = ServingFixture().serving()
        val sequence = server.row().sequence
        server.coordinator.reconcile()
        server.row().sequence shouldBe sequence + 1
        server.build.store.writes.size shouldBe 1
    }

    @Test
    fun `a failed preparation keeps the former target and its view as one until it succeeds`() {
        val view = WindowView()
        val server = ServingFixture(participants = listOf(view)).serving()
        server.saveElsewhere(7)
        view.fail = true

        server.coordinator.reconcile()

        server.shouldRefuse(BIND_FAILED)
        val kept = server.coordinator.reference()
        (kept.target.id.revision to kept.view(view.id)) shouldBe (1L to 14)
        server.build.window.active
            ?.value shouldBe 14
        server.row().let { Triple(it.applied, it.attempted, it.failure) } shouldBe Triple(1L, 2L, ConfigurationFailure.BIND_FAILED)

        view.fail = false
        server.coordinator.reconcile()

        server.coordinator
            .capture()
            .target.id.revision shouldBe 2
        server.heard shouldContainExactly
            listOf(ConfigurationAdmission.Normal, ConfigurationAdmission.Degraded(BIND_FAILED), ConfigurationAdmission.Normal)
    }

    @Test
    fun `a consumer that refuses the switch leaves every consumer on the former target`() {
        val server = ServingFixture().serving()
        val base = server.build.target().id
        val both = listOf(ConfigurationEdit.Set(LIMIT, num(30)), ConfigurationEdit.Set(WINDOW, num(7)))
        server.build.engine
            .save(base, both)
            .shouldBeInstanceOf<ConfigurationOutcome.Saved>()
        server.build.limit.failActivation = true

        server.coordinator.reconcile()

        server.shouldRefuse(BIND_FAILED)
        server.build.window.active
            ?.value shouldBe 14
        server.build.limit.active
            ?.value shouldBe 36_500
        server.build.limit.failActivation = false
        server.coordinator.reconcile()
        server.coordinator.admission shouldBe ConfigurationAdmission.Normal
        server.build.limit.active
            ?.value shouldBe 30
    }

    @Test
    fun `an unreachable primary closes new work without a record of an unknown head`() {
        val server = ServingFixture().serving()
        val row = server.row()
        server.build.store.failRead = true

        server.coordinator.reconcile()

        server.shouldRefuse(STORE_UNAVAILABLE)
        server.coordinator
            .reference()
            .target.id.revision shouldBe 1
        server.row() shouldBe row
        server.build.store.failRead = false
        server.coordinator.reconcile()
        server.coordinator.admission shouldBe ConfigurationAdmission.Normal
    }

    @Test
    fun `a stored value outside its limits closes new work until the row is good again`() {
        val server = ServingFixture().serving()
        val good = server.build.target()
        server.build.reviseValues(WINDOW to num(OUT_OF_RANGE))

        server.coordinator.reconcile()

        server.shouldRefuse(INVALID_VALUE)
        server.row().let { it.attempted to it.failure } shouldBe (1L to ConfigurationFailure.VALIDATION_FAILED)
        server.build.store.install(good)
        server.coordinator.reconcile()
        server.coordinator.admission shouldBe ConfigurationAdmission.Normal
        server.row().failure shouldBe null
    }

    @Test
    fun `a consumer that uses another value is reported with that value and not served`() {
        val server = ServingFixture().serving()
        val sample = server.row().readings
        server.build.window.active = BoundNumber(9)

        server.coordinator.reconcile()

        server.shouldRefuse(READBACK_MISMATCH)
        server
            .row()
            .disagreement
            .getValue(WINDOW)
            .let { it.result to it.actual } shouldBe (SettingReading.Result.MISMATCH to num(9))
        server.row().readings shouldBe sample
        server.row().failure shouldBe ConfigurationFailure.READBACK_MISMATCH
        server.build.window.active = BoundNumber(14)
        server.observations.outage = true
        server.coordinator.reconcile()
        server.shouldRefuse(ConfigurationReason.STORE_UNAVAILABLE)
        server.observations.outage = false
        server.coordinator.reconcile()
        server.coordinator.admission shouldBe ConfigurationAdmission.Normal
        server.row().disagreement shouldBe emptyMap()
    }

    @Test
    fun `a consumer that cannot be asked is a failed attempt and keeps the last sample`() {
        val server = ServingFixture().serving()
        val sample = server.row().readings
        server.build.window.failReading = true

        server.coordinator.reconcile()

        server.shouldRefuse(READBACK_MISMATCH)
        server.row().readings shouldBe sample
        server.row().disagreement shouldBe emptyMap()
        server.row().failure shouldBe ConfigurationFailure.READBACK_MISMATCH
    }

    @Test
    fun `a consumer that serves again gets the latest approved value before its reading counts`() {
        val server = ServingFixture().serving()
        server.build.window.serving = false
        server.saveElsewhere(7)
        server.coordinator.reconcile()
        server.coordinator.admission shouldBe ConfigurationAdmission.Normal
        server
            .row()
            .readings
            .getValue(WINDOW)
            .let { it.result to it.actual } shouldBe (SettingReading.Result.INACTIVE to null)

        server.build.window.active = BoundNumber(14)
        server.build.window.serving = true
        server.coordinator.reconcile()

        server.build.window.active
            ?.value shouldBe 7
        server
            .row()
            .readings
            .getValue(WINDOW)
            .let { it.result to it.actual } shouldBe (SettingReading.Result.READ to num(7))
        server.coordinator.admission shouldBe ConfigurationAdmission.Normal
    }

    @Test
    fun `a stop retires the registration and ends the work of this process`() {
        val server = ServingFixture().serving()
        val row = checkNotNull(server.reporter.boot).id
        server.coordinator.stop()
        server.observations.rows
            .getValue(row)
            .retired shouldBe true
        server.reporter.boot shouldBe null
        val calls = server.observations.calls.toList()
        server.saveElsewhere(7)
        server.coordinator.reconcile()
        server.coordinator.prune()
        server.observations.calls shouldBe calls
        server.coordinator
            .capture()
            .target.id.revision shouldBe 1
    }

    @Test
    fun `a stop does not wait longer than it is told for work that hangs`() {
        val held = CountDownLatch(1)
        val inside = CountDownLatch(1)
        val view = WindowView()
        val server = ServingFixture(participants = listOf(view)).serving()
        server.saveElsewhere(7)
        view.during = {
            inside.countDown()
            held.await()
        }
        val worker = thread { server.coordinator.reconcile() }
        inside.await(10, TimeUnit.SECONDS) shouldBe true
        server.coordinator.stop(wait = 0)
        server.observations.calls.contains("retire") shouldBe false
        held.countDown()
        worker.join()
    }

    @Test
    fun `the cleanup failing changes nothing for the target in use`() {
        val server = ServingFixture().serving()
        server.observations.outage = true
        server.coordinator.prune()
        server.observations.calls.last() shouldBe "prune"
        server.unrecorded.size shouldBe 1
        server.coordinator.admission shouldBe ConfigurationAdmission.Normal
    }

    private fun ServingFixture.shouldRefuse(reason: ConfigurationReason) {
        coordinator.admission shouldBe ConfigurationAdmission.Degraded(reason)
        shouldThrow<ConfigurationUnavailableException> { coordinator.capture() }.reason shouldBe reason
    }
}

/** A view of one value of the target, as a page or a limiter would prepare it. */
internal class WindowView : ConfigurationParticipant {
    override val id = "window-view"
    var fail = false
    var during: () -> Unit = {}

    override fun prepare(candidate: ConfigurationSnapshot): Any {
        during()
        check(!fail) { CANARY }
        return checkNotNull(candidate.target.values[WINDOW]).intValue()
    }
}
