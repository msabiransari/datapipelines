package co.datapipelines.executor

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import co.datapipelines.persistence.ScheduledJob
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.dao.InvalidDataAccessResourceUsageException
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * [StaleExecutionSweeper]: the cutoff arithmetic, the return contract, and the
 * failed-tick-must-not-crash-the-scheduler boundary. The `UPDATE` itself is covered by
 * `ExecutionRepositoriesIntegrationTest`'s sweep cases against a real database.
 */
class StaleExecutionSweeperTest {
    @Test
    fun `sweeps rows older than the configured timeout`() {
        val executions = mockk<ExecutionRepository>()
        val cutoff = slot<Instant>()
        every { executions.sweepStaleRunningDetailed(capture(cutoff), any()) } returns swept(3)
        val before = Instant.now()

        val swept = StaleExecutionSweeper(executions, Duration.ofMinutes(60), HEARTBEAT).sweepOnce()

        swept shouldBe 3
        // cutoff ≈ now - 60min, within the test's own runtime of slack.
        cutoff.captured.isBefore(before.minus(Duration.ofMinutes(59))) shouldBe true
        cutoff.captured.isAfter(Instant.now().minus(Duration.ofMinutes(61))) shouldBe true
    }

    /**
     * The cutoff that actually reaps (108 §D): THREE heartbeat intervals, not one and not the
     * sixty-minute age.
     *
     * Asserted as arithmetic here and end to end against a real database in
     * `ExecutionRepositoriesIntegrationTest`. Both are needed: this one pins the number the sweep
     * asks for, that one pins which rows the number selects.
     */
    @Test
    fun `the heartbeat cutoff is three intervals, not the stale-timeout`() {
        val executions = mockk<ExecutionRepository>()
        val heartbeatCutoff = slot<Instant>()
        every { executions.sweepStaleRunningDetailed(any(), capture(heartbeatCutoff)) } returns emptyList()
        val before = Instant.now()

        StaleExecutionSweeper(executions, Duration.ofMinutes(60), HEARTBEAT).sweepOnce()

        // ≈ now - 45s: after now-46s and before now-44s, with the test's own runtime as slack.
        heartbeatCutoff.captured.isBefore(before.minus(Duration.ofSeconds(44))) shouldBe true
        heartbeatCutoff.captured.isAfter(Instant.now().minus(Duration.ofSeconds(46))) shouldBe true
    }

    /** #1289: both use one store on one thread, so a store that is down is waited for once and reported once. */
    @Test
    fun `a metadata store that does not answer the recovery of shared results fails the tick without a second wait`() {
        val executions = mockk<ExecutionRepository>()
        val maintenance = mockk<ResultFillMaintenance>()
        every { maintenance.stranded(any()) } throws DataAccessResourceFailureException("no connection")
        val meters = SimpleMeterRegistry()
        val recovery = ResultWaiterRecovery(maintenance, mockk(), mockk())

        StaleExecutionSweeper(executions, Duration.ofMinutes(60), HEARTBEAT, meters, recovery).sweepOnce() shouldBe 0

        verify(exactly = 0) { executions.sweepStaleRunningDetailed(any(), any()) }
        verify(exactly = 0) { maintenance.orphans(any()) }
        meters
            .get(ScheduledJob.FAILED_TICK_METER)
            .tag(ScheduledJob.JOB_TAG, ScheduledJob.STALE_SWEEP.tag)
            .counter()
            .count() shouldBe 1.0
    }

    @Test
    fun `a store that stops answering ends the recovery pass, and one waiter's own failure does not`() {
        val waiters =
            List(3) {
                mockk<StrandedWaiter> {
                    every { executionId } returns UUID.randomUUID()
                    every { running } returns true
                    every { minEvictionGeneration } returns 1L
                    every { parked } answers { callOriginal() }
                    every { attempt } returns
                        mockk {
                            every { state } returns FillAttemptState.FAILED
                            every { failure } returns ResultFailure.EXPIRED
                            every { evictionGeneration } returns 1L
                        }
                }
            }
        listOf(DataAccessResourceFailureException("down") to 1, IllegalStateException("this one") to 3).forEach { (failure, asked) ->
            val maintenance = mockk<ResultFillMaintenance>()
            every { maintenance.stranded(any()) } returns waiters
            every { maintenance.orphans(any()) } returns emptyList()
            every { maintenance.settleFailed(any(), any()) } throws failure

            ResultWaiterRecovery(maintenance, mockk(), mockk()).reconcileOnce() shouldBe 0

            verify(exactly = asked) { maintenance.settleFailed(any(), any()) }
        }
    }

    @Test
    fun `a recovery query that fails by itself leaves the sweep its turn`() {
        val executions = mockk<ExecutionRepository>()
        every { executions.sweepStaleRunningDetailed(any(), any()) } returns swept(2)
        val maintenance = mockk<ResultFillMaintenance>()
        every { maintenance.stranded(any()) } throws InvalidDataAccessResourceUsageException("unreadable")
        every { maintenance.orphans(any()) } returns emptyList()

        StaleExecutionSweeper(executions, Duration.ofMinutes(60), HEARTBEAT, null, ResultWaiterRecovery(maintenance, mockk(), mockk()))
            .sweepOnce() shouldBe 2
    }

    @Test
    fun `a metadata-db fault fails the tick, not the scheduler`() {
        val executions = mockk<ExecutionRepository>()
        every { executions.sweepStaleRunningDetailed(any(), any()) } throws DataAccessResourceFailureException("metadata DB down")

        val swept = StaleExecutionSweeper(executions, Duration.ofMinutes(60), HEARTBEAT).sweepOnce()

        swept shouldBe 0
    }

    /**
     * #321 (observability §3.4G): the failure line names the store's failure by its class and its
     * SQLState — never its message, which Spring fills with the statement and the driver's text,
     * and never its stack, which would print that message again.
     */
    @Test
    fun `the failure line names the class and the SQLState - never the store's message`() {
        val executions = mockk<ExecutionRepository>()
        every { executions.sweepStaleRunningDetailed(any(), any()) } throws
            DataAccessResourceFailureException("UPDATE refused: $SENTINEL", SQLException("driver: $SENTINEL", SQL_STATE))

        val (swept, lines) = captured { StaleExecutionSweeper(executions, Duration.ofMinutes(60), HEARTBEAT).sweepOnce() }

        swept shouldBe 0
        val warn = lines.single { it.level == Level.WARN }
        warn.formattedMessage shouldContain "event=execution.sweep_failed"
        warn.formattedMessage shouldContain "error=DataAccessResourceFailureException"
        warn.formattedMessage shouldContain "sql_state=$SQL_STATE"
        warn.formattedMessage shouldNotContain SENTINEL
        warn.formattedMessage shouldNotContain "message="
        warn.throwableProxy.shouldBeNull()
    }

    /**
     * #326: every failed tick is counted under `job=stale_sweep` — a statement cancelled at the sweep's
     * bound is one (its `DataAccessException` carries `57014`). A real in-memory registry, read back: a
     * strict double would make the missing increment the only passing state.
     */
    @Test
    fun `a failed tick is counted under job=stale_sweep, a successful one is not`() {
        val registry = SimpleMeterRegistry()
        val executions = mockk<ExecutionRepository>()
        every { executions.sweepStaleRunningDetailed(any(), any()) } returns swept(2) andThenThrows
            DataAccessResourceFailureException("cancelled", SQLException("canceling statement due to statement timeout", "57014"))
        val sweeper = StaleExecutionSweeper(executions, Duration.ofMinutes(60), HEARTBEAT, registry)

        sweeper.sweepOnce() shouldBe 2
        failedTicks(registry) shouldBe 0.0
        sweeper.sweepOnce() shouldBe 0
        failedTicks(registry) shouldBe 1.0
    }

    @Test
    fun `a non-positive timeout is rejected at construction`() {
        val executions = mockk<ExecutionRepository>()
        runCatching { StaleExecutionSweeper(executions, Duration.ZERO, HEARTBEAT) }
            .exceptionOrNull()
            .shouldBeInstanceOf<IllegalArgumentException>()
        runCatching { StaleExecutionSweeper(executions, Duration.ofMinutes(60), Duration.ZERO) }
            .exceptionOrNull()
            .shouldBeInstanceOf<IllegalArgumentException>()
    }

    /**
     * #1035 (write-transactions §7: "alert on each unknown"): every root the sweep labels OUTCOME_UNKNOWN is one
     * ERROR line naming its execution id and one increment of the alert meter; SUCCESS and ABORTED roots raise
     * neither, and the line carries no SQL or message of the store. A real registry, read back.
     */
    @Test
    fun `each execution the sweep labels OUTCOME_UNKNOWN raises its own alert, others raise none`() {
        val registry = SimpleMeterRegistry()
        val unknownA = UUID.randomUUID()
        val unknownB = UUID.randomUUID()
        val others =
            listOf(SweptExecution(UUID.randomUUID(), ExecutionStatus.ABORTED), SweptExecution(UUID.randomUUID(), ExecutionStatus.SUCCESS))
        val executions = mockk<ExecutionRepository>()
        every { executions.sweepStaleRunningDetailed(any(), any()) } returns
            others + SweptExecution(unknownA, ExecutionStatus.OUTCOME_UNKNOWN) + SweptExecution(unknownB, ExecutionStatus.OUTCOME_UNKNOWN)

        val (swept, lines) = captured { StaleExecutionSweeper(executions, Duration.ofMinutes(60), HEARTBEAT, registry).sweepOnce() }

        swept shouldBe 4
        val alerts = lines.filter { it.level == Level.ERROR }
        alerts.size shouldBe 2
        alerts.all { it.formattedMessage.contains("event=execution.outcome_unknown") } shouldBe true
        alerts.map { it.formattedMessage }.let { messages ->
            messages.any { it.contains("execution_id=$unknownA") } shouldBe true
            messages.any { it.contains("execution_id=$unknownB") } shouldBe true
        }
        registry.counter(StaleExecutionSweeper.UNKNOWN_SWEPT_METER).count() shouldBe 2.0
    }

    @Test
    fun `a sweep with no unknown outcome raises no alert`() {
        val registry = SimpleMeterRegistry()
        val executions = mockk<ExecutionRepository>()
        every { executions.sweepStaleRunningDetailed(any(), any()) } returns
            listOf(SweptExecution(UUID.randomUUID(), ExecutionStatus.ABORTED))

        val (_, lines) = captured { StaleExecutionSweeper(executions, Duration.ofMinutes(60), HEARTBEAT, registry).sweepOnce() }

        lines.none { it.level == Level.ERROR } shouldBe true
        registry.counter(StaleExecutionSweeper.UNKNOWN_SWEPT_METER).count() shouldBe 0.0
    }

    private fun swept(count: Int) = List(count) { SweptExecution(UUID.randomUUID(), ExecutionStatus.ABORTED) }

    private fun failedTicks(registry: SimpleMeterRegistry): Double =
        registry.counter(ScheduledJob.FAILED_TICK_METER, ScheduledJob.JOB_TAG, "stale_sweep").count()

    /** Runs [block] with the sweeper's logger captured; returns its value and every line it logged. */
    private fun <T> captured(block: () -> T): Pair<T, List<ILoggingEvent>> {
        val logger = LoggerFactory.getLogger(StaleExecutionSweeper::class.java) as ch.qos.logback.classic.Logger
        // raw-list-appender: synchronous — the sweep runs on the test thread; read after detach
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        val value =
            try {
                block()
            } finally {
                logger.detachAppender(appender)
            }
        return value to appender.list.toList()
    }

    private companion object {
        /** The shipped `heartbeat-seconds`, so the arithmetic above is the arithmetic that ships. */
        val HEARTBEAT: Duration = Duration.ofSeconds(15)

        /** Stands in for a refused row's text in the store's message; a log line must never carry it. */
        const val SENTINEL = "SENTINEL-ROW-TEXT"

        /** `connection_failure` — a state the driver, not the message, reports. */
        const val SQL_STATE = "08006"
    }
}
