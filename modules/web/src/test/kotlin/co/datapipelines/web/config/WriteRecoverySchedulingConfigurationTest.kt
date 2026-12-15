package co.datapipelines.web.config

import co.datapipelines.application.transition.WriteRecoveryRuntime
import co.datapipelines.application.transition.WriteRecoveryTickReport
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.shouldBe
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.dao.QueryTimeoutException
import org.springframework.scheduling.annotation.Scheduled
import java.util.function.Supplier

class WriteRecoverySchedulingConfigurationTest {
    @Test
    fun `without a verified runtime the registered tick is inactive and issues no work`() {
        val registry = SimpleMeterRegistry()
        AnnotationConfigApplicationContext().use { ctx ->
            ctx.registerBean(MeterRegistry::class.java, Supplier { registry })
            ctx.register(WriteRecoverySchedulingConfiguration::class.java)
            ctx.refresh()
            val scheduler = ctx.getBean(WriteRecoveryScheduler::class.java)
            ctx.getBeanNamesForType(WriteRecoveryRuntime::class.java).toList() shouldBe emptyList()
            scheduler.sweep()
            scheduler.sweep()
            registry
                .counter(
                    WriteRecoveryMetrics.TICK_COUNTER,
                    WriteRecoveryMetrics.OUTCOME_TAG,
                    WriteRecoveryMetrics.TICK_INACTIVE,
                ).count() shouldBe
                2.0
            registry.find(WriteRecoveryMetrics.DECISION_COUNTER).counters().isEmpty() shouldBe true
        }
        WriteRecoveryRuntime.inactive().isActive.shouldBeFalse()
    }

    @Test
    fun `the sweep is the one fixed-delay job at PT5S`() {
        val method = WriteRecoveryScheduler::class.java.getMethod("sweep")
        method.getAnnotation(Scheduled::class.java).fixedDelay shouldBe 5_000L
        WriteRecoveryScheduler::class.java.methods.count { it.isAnnotationPresent(Scheduled::class.java) } shouldBe 1
    }

    @Test
    fun `a verified runtime's report becomes bounded outcome counters and two gauges, and a failed tick is counted`() {
        val registry = SimpleMeterRegistry()
        val runtime = mockk<WriteRecoveryRuntime>()
        every { runtime.isActive } returns true
        every { runtime.tick() } returns
            WriteRecoveryTickReport(
                active = true,
                committed = 2,
                cancelled = 1,
                deferred = 3,
                quarantined = 1,
                transitionsCompleted = 1,
                transitionsFailed = 1,
                overrunMs = 6_000,
                oldestPendingAgeMs = 61_000,
                oldestTransitionAgeMs = 2_000,
            ) andThen WriteRecoveryTickReport(active = true) andThenThrows QueryTimeoutException("SENTINEL driver text")
        val scheduler = WriteRecoveryScheduler(runtime, WriteRecoveryMetrics(registry))
        scheduler.sweep()

        fun count(
            name: String,
            outcome: String,
        ) = registry.counter(name, WriteRecoveryMetrics.OUTCOME_TAG, outcome).count()
        count(WriteRecoveryMetrics.TICK_COUNTER, WriteRecoveryMetrics.TICK_OVERRUN) shouldBe 1.0
        count(WriteRecoveryMetrics.DECISION_COUNTER, "committed") shouldBe 2.0
        count(WriteRecoveryMetrics.DECISION_COUNTER, "cancelled") shouldBe 1.0
        count(WriteRecoveryMetrics.DECISION_COUNTER, "deferred") shouldBe 3.0
        count(WriteRecoveryMetrics.DECISION_COUNTER, "quarantined") shouldBe 1.0
        count(WriteRecoveryMetrics.TRANSITION_COUNTER, "completed") shouldBe 1.0
        count(WriteRecoveryMetrics.TRANSITION_COUNTER, "failed") shouldBe 1.0
        registry.get(WriteRecoveryMetrics.BACKLOG_GAUGE).gauge().value() shouldBe 61.0
        registry.get(WriteRecoveryMetrics.OVERRUN_GAUGE).gauge().value() shouldBe 6.0
        scheduler.sweep()
        count(WriteRecoveryMetrics.TICK_COUNTER, WriteRecoveryMetrics.TICK_COMPLETED) shouldBe 1.0
        registry.get(WriteRecoveryMetrics.BACKLOG_GAUGE).gauge().value() shouldBe 0.0
        scheduler.sweep()
        count(WriteRecoveryMetrics.TICK_COUNTER, WriteRecoveryMetrics.TICK_FAILED) shouldBe 1.0
        verify(exactly = 3) { runtime.tick() }
        registry.meters.flatMap { meter -> meter.id.tags.map { it.value } }.none { it.contains("SENTINEL") } shouldBe true
    }
}
