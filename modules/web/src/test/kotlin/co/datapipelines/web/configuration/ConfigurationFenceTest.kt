package co.datapipelines.web.configuration

import co.datapipelines.application.configuration.ConfigurationAdmission
import co.datapipelines.application.configuration.ConfigurationReason
import co.datapipelines.scheduler.SchedulerAdmission
import co.datapipelines.web.config.ExecutionDrainLifecycle
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.time.Duration
import java.util.concurrent.BlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@Timeout(value = 1, unit = TimeUnit.MINUTES)
class ConfigurationFenceTest {
    private val steps: BlockingQueue<String> = LinkedBlockingQueue()
    private val scheduler = SchedulerAdmission(Duration.ZERO, pausePolling = { steps += "polling paused" }).apply { start() }
    private val executions =
        mockk<ExecutionDrainLifecycle> {
            every { drain(any()) } answers { 0.also { steps += "drained, gate open: ${scheduler.isOpen}" } }
        }
    private val fence = ConfigurationFence({ scheduler }, { executions })

    @Test
    fun `a latch closes the scheduler for good and then drains the executions`() {
        fence.onChange(ConfigurationAdmissionChanged(LATCHED))

        listOf(steps.take(), steps.take()) shouldBe listOf("polling paused", "drained, gate open: false")
        scheduler.start()
        scheduler.isOpen shouldBe false
    }

    @Test
    fun `a second latch does nothing more`() {
        fence.onChange(ConfigurationAdmissionChanged(LATCHED))
        steps.take()
        steps.take()

        fence.onChange(ConfigurationAdmissionChanged(LATCHED))

        steps.poll(QUIET_MILLIS, TimeUnit.MILLISECONDS) shouldBe null
    }

    @Test
    fun `the caller does not wait for the work, which is done under its lock`() {
        val release = CountDownLatch(1)
        every { executions.drain(any()) } answers {
            release.await()
            steps += "drained"
            0
        }

        fence.onChange(ConfigurationAdmissionChanged(LATCHED))
        steps.take() shouldBe "polling paused"
        steps.shouldBeEmpty()
        release.countDown()

        steps.take() shouldBe "drained"
    }

    @Test
    fun `every other admission leaves the scheduler and the executions alone`() {
        for (admission in listOf(ConfigurationAdmission.Starting, ConfigurationAdmission.Normal, DEGRADED)) {
            fence.onChange(ConfigurationAdmissionChanged(admission))
        }

        steps.poll(QUIET_MILLIS, TimeUnit.MILLISECONDS) shouldBe null
        scheduler.isOpen shouldBe true
    }

    private companion object {
        const val QUIET_MILLIS = 200L
        val LATCHED = ConfigurationAdmission.Latched(ConfigurationReason.GENERATION_CHANGED)
        val DEGRADED = ConfigurationAdmission.Degraded(ConfigurationReason.STORE_UNAVAILABLE)
    }
}
