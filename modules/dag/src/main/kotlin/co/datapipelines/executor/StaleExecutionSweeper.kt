package co.datapipelines.executor

import co.datapipelines.persistence.FailureShape
import co.datapipelines.persistence.ScheduledJob
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import java.time.Duration
import java.time.Instant

/**
 * The crash sweep's caller (metadata-db §8.3, deployment.md §6.2): flips abandoned `RUNNING` rows
 * to `ABORTED` with `pipeline.execution.instance_lost`, via [ExecutionRepository.sweepStaleRunning].
 *
 * Abandoned means one of two things (108 §D): the row's `heartbeat_at` is older than three
 * heartbeat intervals — ~45 seconds, and the condition that actually matters — or it carries no
 * heartbeat at all and is older than `datapipelines.executions.stale-timeout-minutes`, the
 * pre-V21 backstop that keeps a rolling upgrade from reaping live runs.
 *
 * ## No leader election — every replica may run this (and does)
 * The sweep is one `UPDATE … WHERE status='RUNNING' AND started_at < :t`: naturally idempotent.
 * Two replicas sweeping the same rows race to the same terminal write, and the loser simply
 * updates zero rows. A lock would buy nothing but a new failure mode, so none exists — the
 * next reader reaching for one should re-read this paragraph first.
 *
 * ## Executions that wait for a shared result (#1289)
 * Such a row computes nothing itself, so a missed heartbeat says little about it: its result may be computed, or already
 * finished, on another replica. [ResultWaiterRecovery] settles each one by the attempt it is assigned to first, and the
 * `UPDATE` then passes over every row whose waiter is still unsettled and inside its deadline.
 *
 * ## The DELETE-on-a-stale-row secondary failure (ARCH-AUDIT M2, C3)
 * `DELETE /executions/{id}` against a stale `RUNNING` row writes a Redis cancellation flag no
 * live instance polls and returns 204 — a silent no-op. The sweep closes that window **by
 * construction**: the row reaches `ABORTED` at the next tick, and from then on the same DELETE
 * is refused with `pipeline.execution.not_running` instead of lying. The flag itself expires by
 * TTL; nothing reads it either way.
 *
 * ## Failure handling
 * A metadata-DB fault fails the tick, never the scheduler: the exception is logged and the
 * next tick retries. A sweep that crashed its scheduling thread would re-create exactly the
 * stuck-`RUNNING` hole it exists to close. The `UPDATE` carries a statement bound (#326,
 * [ExecutionRepository]'s `sweepStatementTimeoutSeconds`), so a tick queued behind a lock that
 * never goes ends at the bound as one of these faults (`sql_state=57014`). Every failed tick is
 * counted ([ScheduledJob.FAILED_TICK_METER], `job=stale_sweep`).
 */
class StaleExecutionSweeper(
    private val executions: ExecutionRepository,
    private val staleTimeout: Duration,
    /**
     * `datapipelines.executor.heartbeat-seconds` (108 §D). The reaping cutoff is THREE of these:
     * one missed beat is a slow tick, two is a suspicious box, three is an instance that is gone.
     * Anything tighter reaps live executions on a loaded machine — which is the failure mode that
     * costs data, where waiting an extra 30 seconds costs an operator nothing.
     */
    private val heartbeatInterval: Duration,
    /** The failed-tick counter's registry; null (every direct construction, tests) counts nothing. */
    metrics: MeterRegistry? = null,
    /** #1289 — settles executions that wait for a shared result before the sweep looks at them; null without one. */
    private val waiters: ResultWaiterRecovery? = null,
) {
    private val failedTicks: Counter? =
        metrics?.let { registry ->
            Counter
                .builder(ScheduledJob.FAILED_TICK_METER)
                .description(ScheduledJob.FAILED_TICK_DESCRIPTION)
                .tag(ScheduledJob.JOB_TAG, ScheduledJob.STALE_SWEEP.tag)
                .register(registry)
        }

    /** One increment per execution the sweep itself labelled OUTCOME_UNKNOWN (#1035): the alert hook, ids stay in the log. */
    private val unknownOutcomes: Counter? =
        metrics?.let { registry ->
            Counter
                .builder(UNKNOWN_SWEPT_METER)
                .description(
                    "Executions the stale sweep found inside their commit window and labelled OUTCOME_UNKNOWN; alert on each",
                ).register(registry)
        }

    init {
        require(!staleTimeout.isNegative && !staleTimeout.isZero) { "staleTimeout must be positive, was $staleTimeout" }
        require(!heartbeatInterval.isNegative && !heartbeatInterval.isZero) {
            "heartbeatInterval must be positive, was $heartbeatInterval"
        }
    }

    /**
     * One sweep tick.
     *
     * @return the number of rows swept (0 also when the tick failed — see the class KDoc).
     */
    @Suppress("SwallowedException")
    fun sweepOnce(): Int {
        val now = Instant.now()
        val cutoff = now.minus(staleTimeout)
        val heartbeatCutoff = now.minus(heartbeatInterval.multipliedBy(MISSED_BEATS))
        val sweptRows =
            try {
                waiters?.reconcileOnce()
                executions.sweepStaleRunningDetailed(cutoff, heartbeatCutoff)
            } catch (e: DataAccessException) {
                // The class and the SQLState, never the message: Spring's message carries the
                // statement text and the driver's text (observability §3.4G; #321).
                LOG.warn(
                    "event=execution.sweep_failed cutoff={} heartbeat_cutoff={} error={} sql_state={}",
                    cutoff,
                    heartbeatCutoff,
                    FailureShape.cause(e),
                    FailureShape.sqlState(e),
                )
                failedTicks?.increment()
                return 0
            }
        val swept = sweptRows.size
        alertOnUnknown(sweptRows)
        if (swept > 0) {
            LOG.info(
                "event=execution.swept count={} cutoff={} heartbeat_cutoff={} " +
                    "message=\"stale RUNNING executions settled by their commit boundary " +
                    "(SUCCESS / OUTCOME_UNKNOWN / ABORTED instance_lost)\"",
                swept,
                cutoff,
                heartbeatCutoff,
            )
        }
        return swept
    }

    /**
     * (#1035, write-transactions §7: "alert on each unknown") One ERROR line and one counter increment per
     * execution this tick labelled OUTCOME_UNKNOWN. The line carries the execution id an operator needs to
     * check the customer database — never SQL, rows or credentials.
     */
    private fun alertOnUnknown(swept: List<SweptExecution>) {
        swept.filter { it.status == ExecutionStatus.OUTCOME_UNKNOWN }.forEach { row ->
            LOG.error(
                "event=execution.outcome_unknown source=stale_sweep execution_id={} " +
                    "message=\"instance lost inside the commit window; the writes may have committed, check the target database\"",
                row.executionId,
            )
            unknownOutcomes?.increment()
        }
    }

    companion object {
        /** The per-unknown alert meter of the crash sweep (#1035); observability.md lists it. */
        const val UNKNOWN_SWEPT_METER = "datapipelines.executions.outcome_unknown_swept"

        private val LOG = LoggerFactory.getLogger(StaleExecutionSweeper::class.java)

        /** How many heartbeats an instance may miss before it is declared gone — see the ctor. */
        private const val MISSED_BEATS = 3L
    }
}
