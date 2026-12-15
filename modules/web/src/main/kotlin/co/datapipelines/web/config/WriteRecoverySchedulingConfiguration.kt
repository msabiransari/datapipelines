package co.datapipelines.web.config

import co.datapipelines.application.transition.WriteRecoveryRuntime
import co.datapipelines.application.transition.WriteRecoveryTickReport
import co.datapipelines.persistence.FailureShape
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.Scheduled
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * The write recovery worker's internal maintenance registration (#1286 §A.2; auth.md §8.6.1, metadata-db §5A).
 *
 * One bean, [WriteRecoveryScheduler], ticks `sweep` every five seconds after the previous tick ends, on the jobs' one
 * `dp-scheduled` thread. It names application façades only — no authorization type crosses into this module. With no
 * verified runtime adapter registered (every installation until #1239, #1294, #1298 and #1300 supply theirs), the
 * runtime is inactive: a tick issues no statement, takes no writer lease and activates nothing. A verified runtime is a
 * `WriteRecoveryRuntime` bean assembled with its own isolated metadata pool (bounded checkout) whose statements carry
 * the `BoundedJdbc` 2 s query timeout and socket read bound; its tick spends at most 10 s on work plus at most one
 * attempt bound (5 s) and the abandon grace (1 s) on a writer that does not return, then logs the overrun.
 *
 * No route, tool or request handler reaches this bean (ArchitectureGuardTest B5, EntryInventoryE2eTest).
 */
@Configuration
class WriteRecoverySchedulingConfiguration {
    @Bean
    fun writeRecoveryScheduler(
        runtime: ObjectProvider<WriteRecoveryRuntime>,
        meterRegistry: MeterRegistry,
    ): WriteRecoveryScheduler =
        WriteRecoveryScheduler(runtime.getIfAvailable(WriteRecoveryRuntime::inactive), WriteRecoveryMetrics(meterRegistry))
}

/** The `@Scheduled` adapter over [WriteRecoveryRuntime] — see [WriteRecoverySchedulingConfiguration]. */
class WriteRecoveryScheduler(
    private val runtime: WriteRecoveryRuntime,
    private val metrics: WriteRecoveryMetrics,
) {
    @Scheduled(fixedDelay = SWEEP_INTERVAL_MILLIS)
    @Suppress("TooGenericExceptionCaught") // A failed tick defers recovery; driver and library text never reach the log.
    fun sweep() {
        if (!runtime.isActive) {
            metrics.inactive()
            return
        }
        try {
            metrics.record(runtime.tick())
        } catch (failure: Exception) {
            metrics.failed()
            log.warn("event=write.recovery.tick_failed cause={} sql_state={}", FailureShape.cause(failure), FailureShape.sqlState(failure))
        }
    }

    companion object {
        /** PT5S, `fixedDelay`: a slow tick delays the next one instead of piling onto it. */
        const val SWEEP_INTERVAL_MILLIS = 5_000L
        private val log = LoggerFactory.getLogger(WriteRecoveryScheduler::class.java)
    }
}

/**
 * The worker's meters (observability §4.1): counters with a closed `outcome` tag and two gauges. Counts and ages only —
 * never an identifier, digest, proof or driver message.
 */
class WriteRecoveryMetrics(
    private val registry: MeterRegistry,
) {
    private val backlogMs = AtomicLong()
    private val overrunMs = AtomicLong()

    init {
        Gauge
            .builder(BACKLOG_GAUGE, backlogMs) { it.get().toDouble() / MILLIS_PER_SECOND }
            .description("Age in seconds of the oldest owed decision or pending access transition as of the last write recovery tick")
            .register(registry)
        Gauge
            .builder(OVERRUN_GAUGE, overrunMs) { it.get().toDouble() / MILLIS_PER_SECOND }
            .description("Seconds the last write recovery tick ran past its 10 s work budget")
            .register(registry)
    }

    fun inactive() = tick(TICK_INACTIVE)

    fun failed() = tick(TICK_FAILED)

    fun record(report: WriteRecoveryTickReport) {
        tick(if (report.overrunMs > TimeUnit.SECONDS.toMillis(OVERRUN_ALERT_SECONDS)) TICK_OVERRUN else TICK_COMPLETED)
        decisions(
            "committed" to report.committed,
            "refused" to report.refused,
            "cancelled" to report.cancelled,
            "already_settled" to report.alreadySettled,
            "deferred" to report.deferred,
            "quarantined" to report.quarantined,
            "lease_lost" to report.leaseLost,
            "released" to report.released,
            "abandoned" to report.abandoned,
        )
        transitions(
            "completed" to report.transitionsCompleted,
            "terminated" to report.transitionsTerminated,
            "failed" to report.transitionsFailed,
            "waiting" to report.transitionsWaiting,
        )
        backlogMs.set(maxOf(report.oldestPendingAgeMs ?: 0L, report.oldestTransitionAgeMs ?: 0L))
        overrunMs.set(report.overrunMs)
    }

    private fun tick(outcome: String) {
        Counter
            .builder(TICK_COUNTER)
            .description("Write recovery scheduler ticks by outcome")
            .tag(OUTCOME_TAG, outcome)
            .register(registry)
            .increment()
    }

    private fun decisions(vararg counts: Pair<String, Int>) {
        for ((outcome, n) in counts) {
            if (n > 0) {
                Counter
                    .builder(DECISION_COUNTER)
                    .description("Claimed write recovery decisions by outcome")
                    .tag(OUTCOME_TAG, outcome)
                    .register(registry)
                    .increment(n.toDouble())
            }
        }
    }

    private fun transitions(vararg counts: Pair<String, Int>) {
        for ((outcome, n) in counts) {
            if (n > 0) {
                Counter
                    .builder(TRANSITION_COUNTER)
                    .description("Pending access transitions handled by the write recovery completion phase")
                    .tag(OUTCOME_TAG, outcome)
                    .register(registry)
                    .increment(n.toDouble())
            }
        }
    }

    companion object {
        const val TICK_COUNTER = "datapipelines.write_recovery.ticks"
        const val DECISION_COUNTER = "datapipelines.write_recovery.decisions"
        const val TRANSITION_COUNTER = "datapipelines.write_recovery.transitions"
        const val BACKLOG_GAUGE = "datapipelines.write_recovery.backlog_age"
        const val OVERRUN_GAUGE = "datapipelines.write_recovery.overrun"
        const val OUTCOME_TAG = "outcome"
        const val TICK_INACTIVE = "inactive"
        const val TICK_COMPLETED = "completed"
        const val TICK_OVERRUN = "overrun"
        const val TICK_FAILED = "failed"
        private const val OVERRUN_ALERT_SECONDS = 5L
        private const val MILLIS_PER_SECOND = 1_000.0
    }
}
