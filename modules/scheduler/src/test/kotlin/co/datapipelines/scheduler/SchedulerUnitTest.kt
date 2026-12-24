package co.datapipelines.scheduler

import co.datapipelines.pipeline.PipelineErrorCodes
import com.github.kagkarlsson.scheduler.Scheduler
import com.github.kagkarlsson.scheduler.SchedulerState
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import java.time.Duration

/** The scheduler's small contracts: code spellings, property bounds, the API-mode start gate, the executor allowlist. */
class SchedulerUnitTest {
    @Test
    fun `the codes are the catalog's - the idempotency row spelled identically, the nineteen §13-19 codes the same set`() {
        ScheduleErrorCodes.IDEMPOTENCY_KEY_REUSED shouldBe PipelineErrorCodes.Limits.IDEMPOTENCY_KEY_REUSED
        // The catalog's copy (§13.19) and the scheduler's are the same nineteen codes (read by reflection;
        // sixteen landed with #9, slice 3 took it to eighteen, #280 to nineteen — the count is read, never literal).
        val catalog =
            PipelineErrorCodes.Schedule::class.java.declaredFields
                .filter {
                    java.lang.reflect.Modifier
                        .isStatic(it.modifiers) && it.type == String::class.java
                }.map { it.get(null) as String }
                .toSet()
        catalog shouldBe ScheduleErrorCodes.ALL
        ScheduleErrorCodes.ALL.all { it.startsWith("schedule.") } shouldBe true
    }

    @Test
    fun `the documented defaults and the bounds that keep shutdown and the window scan honest`() {
        val p = SchedulerProperties()
        listOf(p.enabled, p.threads, p.pollingIntervalSeconds, p.heartbeatIntervalSeconds, p.tickIntervalSeconds) shouldBe
            listOf(true, 3, 10L, 30L, 10L)
        listOf(p.maxConcurrentRuns, p.latenessSeconds, p.catchUpMaxAgeSeconds, p.shutdownWaitSeconds) shouldBe listOf(4, 600L, 86_400L, 5L)
        listOf(p.minIntervalSeconds, p.maxSchedulesPerWorkspace) shouldBe listOf(300L, 100)
        p.startGrace shouldBe Duration.ofMinutes(3)
        p.notifications.maxRecipients shouldBe 20
        SchedulerProperties.Notifications(1).maxRecipients shouldBe 1
        SchedulerProperties.Notifications(100).maxRecipients shouldBe 100
        shouldThrow<IllegalArgumentException> { SchedulerProperties.Notifications(0) }
        shouldThrow<IllegalArgumentException> { SchedulerProperties.Notifications(101) }
        shouldThrow<IllegalArgumentException> { SchedulerProperties(shutdownWaitSeconds = 30) }
        shouldThrow<IllegalArgumentException> { SchedulerProperties(minIntervalSeconds = 30) }
        shouldThrow<IllegalArgumentException> { SchedulerProperties(catchUpMaxAgeSeconds = 700_000) }
        shouldThrow<IllegalArgumentException> { SchedulerProperties(threads = 0) }
    }

    @Test
    fun `API mode - the start gate never starts db-scheduler, a worker instance does unless its admission is fenced (A19)`() {
        fun gate(
            enabled: Boolean,
            fenced: Boolean = false,
        ): Scheduler {
            val state =
                mockk<SchedulerState> {
                    every { isStarted } returns false
                    every { isShuttingDown } returns false
                }
            val scheduler = mockk<Scheduler>(relaxed = true) { every { schedulerState } returns state }
            SchedulerStartGate(scheduler, SchedulerProperties(enabled = enabled)) { fenced }.doStart()
            return scheduler
        }
        val apiMode = gate(enabled = false)
        val worker = gate(enabled = true)
        val fenced = gate(enabled = true, fenced = true)
        verify(exactly = 0) { apiMode.start() }
        verify(exactly = 0) { fenced.start() }
        verify(exactly = 1) { worker.start() }
    }

    @Test
    fun `a fence pauses the polling and closes the gate for the rest of the process`() {
        var pauses = 0
        val admission = SchedulerAdmission(Duration.ZERO, pausePolling = { pauses++ })
        admission.start()
        admission.admit { 1 } shouldBe 1

        admission.fence()

        listOf(admission.isFenced, admission.isOpen, admission.admit { 1 }, pauses) shouldBe listOf(true, false, null, 1)
        admission.start()
        listOf(admission.isOpen, admission.admit { 1 }) shouldBe listOf(false, null)
    }

    @Test
    fun `the deployment closes the gate at once, before anything pauses the polling, and no start opens it`() {
        var closed = false
        var pauses = 0
        val admission = SchedulerAdmission(Duration.ZERO, { closed }, pausePolling = { pauses++ })
        admission.start()
        admission.admit { 1 } shouldBe 1

        val during = admission.admit { 1.also { closed = true } }

        withClue("a launch that was already inside goes on") { during shouldBe 1 }
        listOf(admission.isFenced, admission.isOpen, admission.admit { 1 }, pauses) shouldBe listOf(true, false, null, 0)
        admission.start()
        listOf(admission.isOpen, admission.admit { 1 }) shouldBe listOf(false, null)
    }

    @Test
    fun `executors are an allowlist - an unknown id is refused, a duplicate id refuses to wire`() {
        val executors = JobExecutors(listOf(FakeExecutor()))
        shouldThrow<ScheduleException> { executors.require("shell") }.code shouldBe ScheduleErrorCodes.EXECUTOR_UNKNOWN
        executors.find("shell") shouldBe null
        shouldThrow<IllegalArgumentException> { JobExecutors(listOf(FakeExecutor(), FakeExecutor())) }
    }
}
