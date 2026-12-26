package co.datapipelines.web.configuration

import co.datapipelines.application.configuration.ConfigurationAdmission
import co.datapipelines.application.configuration.ConfigurationReason
import co.datapipelines.web.config.ExecutionDrainLifecycle
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.springframework.boot.web.server.context.WebServerGracefulShutdownLifecycle

class ConfigurationRefreshLifecycleTest {
    private val observations = AcceptingObservations()
    private val served = ServedSettings(observations = observations).initialized()
    private val lifecycle = ConfigurationRefreshLifecycle(served.coordinator, ConfigurationWake())

    @Test
    fun `the start reads the primary and reports, and only then admits`() {
        served.coordinator.admission shouldBe ConfigurationAdmission.Starting

        lifecycle.start()

        served.coordinator.admission shouldBe ConfigurationAdmission.Normal
        lifecycle.isRunning shouldBe true
        observations.calls shouldBe listOf("register", "report")
    }

    @Test
    fun `the stop retires the registration, and a tick that comes later records nothing`() {
        lifecycle.start()

        lifecycle.stop()
        ConfigurationReconciliationJob(served.coordinator).reconcile()

        lifecycle.isRunning shouldBe false
        observations.calls shouldBe listOf("register", "report", "retire")
    }

    @Test
    fun `a primary that is away does not stop the start, and the next tick admits`() {
        served.store.outage = true
        lifecycle.start()
        served.coordinator.admission shouldBe ConfigurationAdmission.Degraded(ConfigurationReason.STORE_UNAVAILABLE)

        served.store.outage = false
        ConfigurationReconciliationJob(served.coordinator).reconcile()

        served.coordinator.admission shouldBe ConfigurationAdmission.Normal
        observations.calls shouldBe listOf("register", "report", "prune")
    }

    @Test
    fun `an installation that changed since it was loaded ends the start and names the reason`() {
        served.store.lose()

        shouldThrow<IllegalStateException> { lifecycle.start() }.message shouldContain "(missing_singleton)"
    }

    @Test
    fun `it starts before the port opens and stops after the drains and the graceful stop of the web server`() {
        lifecycle.phase shouldBeLessThan WebServerGracefulShutdownLifecycle(mockk()).phase
        lifecycle.phase shouldBeLessThan ExecutionDrainLifecycle.PHASE
        lifecycle.phase shouldBeGreaterThan 0
    }
}
