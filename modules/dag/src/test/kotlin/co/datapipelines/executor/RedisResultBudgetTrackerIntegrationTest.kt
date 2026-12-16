package co.datapipelines.executor

import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.ResultRetentionProfile
import co.datapipelines.typesystem.ColumnSchema
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.LogicalType
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.data.redis.RedisConnectionFailureException
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.RedisScript
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Real-Redis integration tests for [RedisResultBudgetTracker], [RedisResultStore] R3 first-write
 * expiry + policy rechecks, and [ResultRetentionCleanup] (#1287, A.2).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RedisResultBudgetTrackerIntegrationTest {
    private val redis: StringRedisTemplate = RedisSupport.template()
    private val schema = listOf(ColumnSchema("id", LogicalType.INTEGER), ColumnSchema("label", LogicalType.STRING))

    @BeforeEach
    fun setUp() {
        RedisSupport.flush(redis)
    }

    @Test
    fun `concurrent admissions enforce max-concurrent-fills, max-results, and max-bytes atomically`() {
        val now = Instant.now()
        val tracker = RedisResultBudgetTracker(redis, Clock.fixed(now, ZoneOffset.UTC))
        val workspaceId = UUID.randomUUID()
        val budget = WorkspaceResultBudget(maxBytes = 1000L, maxConcurrentFills = 2, maxResults = 3)
        val lease = now.plusSeconds(120)

        // 6 concurrent callers racing for 2 fill slots -> exactly 2 admitted, 4 exhausted.
        val pool = Executors.newFixedThreadPool(6)
        val start = CountDownLatch(1)
        val ids = List(6) { UUID.randomUUID() }
        val futures =
            ids.map { id ->
                pool.submit(
                    Callable {
                        start.await()
                        id to tracker.reserve(workspaceId, id, reservedBytes = 200L, budget = budget, leaseExpiresAt = lease)
                    },
                )
            }
        start.countDown()
        val outcomes = futures.map { it.get() }
        pool.shutdown()

        val admitted = outcomes.filter { it.second == BudgetReservationOutcome.Admitted }.map { it.first }
        val exhausted = outcomes.filter { it.second is BudgetReservationOutcome.Exhausted }
        admitted.size shouldBe 2
        exhausted.size shouldBe 4

        // Commit both admitted executions with small actual bytes (50 each), freeing fill slots.
        admitted.forEach { tracker.commit(workspaceId, it, actualBytes = 50L, expiresAt = now.plusSeconds(300)) }

        // Third execution admitted (3rd result, total bytes 100 + 800 = 900 <= 1000).
        val third = UUID.randomUUID()
        tracker.reserve(workspaceId, third, reservedBytes = 800L, budget = budget, leaseExpiresAt = lease) shouldBe
            BudgetReservationOutcome.Admitted

        // Fourth refused by max-results (2 retained + 1 inflight = 3 == maxResults).
        val fourth = UUID.randomUUID()
        val fourthOutcome = tracker.reserve(workspaceId, fourth, reservedBytes = 50L, budget = budget, leaseExpiresAt = lease)
        fourthOutcome shouldBe BudgetReservationOutcome.Exhausted("max_results")

        // Release third; now reserving 950 bytes fails max_bytes (100 retained + 950 > 1000).
        tracker.release(workspaceId, third)
        val tooHeavy = UUID.randomUUID()
        tracker.reserve(workspaceId, tooHeavy, reservedBytes = 950L, budget = budget, leaseExpiresAt = lease) shouldBe
            BudgetReservationOutcome.Exhausted("max_bytes")

        // Cleanup after expired lease frees capacity without manual release.
        val expiredNow = now.plusSeconds(600)
        val laterTracker = RedisResultBudgetTracker(redis, Clock.fixed(expiredNow, ZoneOffset.UTC))
        laterTracker.reserve(
            workspaceId,
            tooHeavy,
            reservedBytes = 950L,
            budget = budget,
            leaseExpiresAt = expiredNow.plusSeconds(60),
        ) shouldBe
            BudgetReservationOutcome.Admitted
    }

    @Test
    fun `a fill that is reserved again keeps its one slot and its one charge`() {
        val tracker = RedisResultBudgetTracker(redis)
        val workspaceId = UUID.randomUUID()
        val budget = WorkspaceResultBudget(maxBytes = 300L, maxConcurrentFills = 1, maxResults = 1)
        val (fill, other) = UUID.randomUUID() to UUID.randomUUID()
        val lease = Instant.now().plusSeconds(120)

        repeat(2) {
            tracker.reserve(workspaceId, fill, reservedBytes = 200L, budget = budget, leaseExpiresAt = lease) shouldBe
                BudgetReservationOutcome.Admitted
        }
        tracker.reserve(workspaceId, other, reservedBytes = 50L, budget = budget, leaseExpiresAt = lease) shouldBe
            BudgetReservationOutcome.Exhausted("max_concurrent_fills")
        tracker.release(workspaceId, fill)
        tracker.reserve(workspaceId, other, reservedBytes = 300L, budget = budget, leaseExpiresAt = lease) shouldBe
            BudgetReservationOutcome.Admitted
    }

    @Test
    fun `callers racing for the last result slots are admitted exactly up to max-results`() {
        val outcomes = race(WorkspaceResultBudget(maxBytes = 100_000L, maxConcurrentFills = 8, maxResults = 3), bytesEach = 200L)

        outcomes.count { it == BudgetReservationOutcome.Admitted } shouldBe 2
        outcomes.count { it == BudgetReservationOutcome.Exhausted("max_results") } shouldBe 4
    }

    @Test
    fun `callers racing for the last bytes are admitted exactly up to max-bytes`() {
        // 100 retained + 2 x 200 fills the budget to its last byte.
        val outcomes = race(WorkspaceResultBudget(maxBytes = 500L, maxConcurrentFills = 8, maxResults = 20), bytesEach = 200L)

        outcomes.count { it == BudgetReservationOutcome.Admitted } shouldBe 2
        outcomes.count { it == BudgetReservationOutcome.Exhausted("max_bytes") } shouldBe 4
    }

    /** One retained result of 100 bytes, then six callers reserving [bytesEach] at the same instant under [budget]. */
    private fun race(
        budget: WorkspaceResultBudget,
        bytesEach: Long,
    ): List<BudgetReservationOutcome> {
        val now = Instant.now()
        val tracker = RedisResultBudgetTracker(redis, Clock.fixed(now, ZoneOffset.UTC))
        val workspaceId = UUID.randomUUID()
        val retained = UUID.randomUUID()
        tracker.reserve(workspaceId, retained, reservedBytes = 100L, budget = budget, leaseExpiresAt = now.plusSeconds(120)) shouldBe
            BudgetReservationOutcome.Admitted
        tracker.commit(workspaceId, retained, actualBytes = 100L, expiresAt = now.plusSeconds(300))

        val pool = Executors.newFixedThreadPool(RACERS)
        val ready = CountDownLatch(RACERS)
        val start = CountDownLatch(1)
        return try {
            val futures =
                List(RACERS) {
                    pool.submit(
                        Callable {
                            ready.countDown()
                            start.await()
                            tracker.reserve(workspaceId, UUID.randomUUID(), bytesEach, budget, leaseExpiresAt = now.plusSeconds(120))
                        },
                    )
                }
            ready.await()
            start.countDown()
            futures.map { it.get() }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `first-write expiry consumes slow write time, covers empty outputs, and fails if deadline crosses during write`() =
        runBlocking<Unit> {
            val baseTime = Instant.now()
            val clockRef = AtomicReference(baseTime)
            val mutableClock = MutableClock(clockRef)
            val tracker = RedisResultBudgetTracker(redis, mutableClock)
            val store = RedisResultStore(redis, ResultConfig(), clock = mutableClock, budgetTracker = tracker)
            val retention =
                ResolvedResultRetention(
                    60L,
                    ResultRetentionProfile.SHORT,
                    workspaceId = UUID.randomUUID(),
                    pipelineName = "p_slow",
                    bodyHash = "h_slow",
                )

            // Slow write: 10 seconds elapse while pulling rows -> expiry remains baseTime + 60s.
            val slowRows =
                sequence {
                    yield(listOf(1, "first"))
                    clockRef.set(baseTime.plusSeconds(10))
                    yield(listOf(2, "second"))
                }
            val storedSlow = store.materializeRows(UUID.randomUUID(), schema, slowRows, 60L, OperationObserver.NONE, retention)
            storedSlow.expiresAt shouldBe baseTime.plusSeconds(60)
            store.describe(storedSlow.reference).shouldNotBeNull().expiresAt shouldBe baseTime.plusSeconds(60)

            // Verified empty output gets first-write expiry and is readable with 0 rows.
            clockRef.set(baseTime)
            val storedEmpty = store.materializeRows(UUID.randomUUID(), schema, emptySequence(), 60L, OperationObserver.NONE, retention)
            storedEmpty.totalRows shouldBe 0
            storedEmpty.expiresAt shouldBe baseTime.plusSeconds(60)
            store.describe(storedEmpty.reference).shouldNotBeNull().totalRows shouldBe 0

            // Deadline crossed during write -> fails and discards partial state.
            val execExpired = UUID.randomUUID()
            val crossingRows =
                sequence {
                    yield(listOf(1, "before"))
                    clockRef.set(baseTime.plusSeconds(6))
                    yield(listOf(2, "after"))
                }
            val ex =
                shouldThrow<DatapipelinesException> {
                    store.materializeRows(
                        execExpired,
                        schema,
                        crossingRows,
                        60L,
                        OperationObserver.NONE,
                        retention.copy(deadline = baseTime.plusSeconds(5)),
                    )
                }
            ex.code shouldBe PipelineErrorCodes.Result.POLICY_UNAVAILABLE
            ex.details["reason"] shouldBe ResultPolicyReasons.DEADLINE
            store.describe(ResultReference.ExecutionSpecific(execExpired)).shouldBeNull()
        }

    @Test
    fun `tightening, disabling, relaxation, legacy meta read, and cleanup sweep behave safely against Redis`() =
        runBlocking<Unit> {
            val baseTime = Instant.now()
            val mutableClock = MutableClock(AtomicReference(baseTime))
            val workspaceId = UUID.randomUUID()
            val binding = RetentionBinding("approved", setOf(ResultRetentionProfile.LONG, ResultRetentionProfile.EXTENDED))
            val initialConfig = ResultConfig(extendedEnabled = true, retentionBindings = mapOf(workspaceId to mapOf("p_long" to binding)))
            val tracker = RedisResultBudgetTracker(redis, mutableClock)
            val store1 = RedisResultStore(redis, initialConfig, clock = mutableClock, budgetTracker = tracker)
            val longRet =
                ResolvedResultRetention(
                    86_400L,
                    ResultRetentionProfile.LONG,
                    workspaceId = workspaceId,
                    pipelineName = "p_long",
                    bodyHash = "h1",
                )
            val storedLong =
                store1.materializeRows(
                    UUID.randomUUID(),
                    schema,
                    sequenceOf(listOf(1, "a")),
                    86_400L,
                    OperationObserver.NONE,
                    longRet,
                )
            val storedExt =
                store1.materializeRows(
                    UUID.randomUUID(),
                    schema,
                    sequenceOf(listOf(2, "b")),
                    604_800L,
                    OperationObserver.NONE,
                    longRet.copy(profile = ResultRetentionProfile.EXTENDED, ttlSeconds = 604_800L),
                )
            tracker.trackedWorkspaces(100) shouldContain workspaceId

            val store2 = RedisResultStore(redis, tightenedConfig(initialConfig), clock = mutableClock, budgetTracker = tracker)
            (ResultRetentionCleanup(store2, tracker).sweepOnce() >= 2) shouldBe true
            store2.describe(storedExt.reference).shouldBeNull()
            store2.describe(storedLong.reference).shouldNotBeNull().expiresAt shouldBe baseTime.plusSeconds(1800)

            val store3 = RedisResultStore(redis, relaxedConfig(initialConfig), clock = mutableClock, budgetTracker = tracker)
            store3.describe(storedExt.reference).shouldBeNull()
            store3.describe(storedLong.reference).shouldNotBeNull().expiresAt shouldBe baseTime.plusSeconds(1800)
            verifyLegacyMetaReadable(store3, baseTime)
        }

    @Test
    fun `a pending discard Redis could not take while down is recorded once Redis answers again`() {
        val now = Instant.now()
        val down = AtomicBoolean()
        val flaky =
            object : StringRedisTemplate(requireNotNull(redis.connectionFactory)) {
                override fun <T : Any?> execute(
                    script: RedisScript<T>,
                    keys: List<String>,
                    vararg args: Any,
                ): T & Any {
                    if (down.get()) throw RedisConnectionFailureException("down")
                    return super.execute(script, keys, *args)
                }
            }
        val tracker = RedisResultBudgetTracker(flaky, Clock.fixed(now, ZoneOffset.UTC))
        val workspaceId = UUID.randomUUID()
        val (kept, gone) = List(2) { UUID.randomUUID() }
        val budget = WorkspaceResultBudget(maxBytes = 1_000L, maxConcurrentFills = 4, maxResults = 4)
        listOf(kept, gone).forEach {
            tracker.reserve(workspaceId, it, 10L, budget, now.plusSeconds(120)) shouldBe BudgetReservationOutcome.Admitted
            tracker.commit(workspaceId, it, 5L, now.plusSeconds(300))
        }

        down.set(true)
        listOf(kept, gone).forEach { shouldThrow<RedisConnectionFailureException> { tracker.markPendingDiscard(workspaceId, it) } }
        down.set(false)
        // Released meanwhile: its buffered mark goes with it, so nothing is recorded for it later.
        tracker.release(workspaceId, gone)

        tracker.trackedWorkspacesAfter(null, 10) shouldContain workspaceId
        tracker.pendingDiscards(workspaceId, 10) shouldBe listOf(kept)
        tracker.isPendingDiscard(workspaceId, kept) shouldBe true
        tracker.isPendingDiscard(workspaceId, gone) shouldBe false
        tracker.release(workspaceId, kept)
        tracker.pendingDiscards(workspaceId, 10).shouldBeEmpty()
        tracker.trackedWorkspaces(10).shouldBeEmpty()
    }

    @Test
    fun `an abandoned writer that commits keeps its fill slot and its full charge until released`() {
        val now = Instant.now()
        val tracker = RedisResultBudgetTracker(redis, Clock.fixed(now, ZoneOffset.UTC))
        val workspaceId = UUID.randomUUID()
        val (writer, next) = List(2) { UUID.randomUUID() }
        val budget = WorkspaceResultBudget(maxBytes = 1_000L, maxConcurrentFills = 1, maxResults = 4)
        tracker.reserve(workspaceId, writer, 600L, budget, now.plusSeconds(120)) shouldBe BudgetReservationOutcome.Admitted

        tracker.holdAbandoned(workspaceId, writer, now.plusSeconds(180))
        tracker.commit(workspaceId, writer, 5L, now.plusSeconds(300))

        redis.opsForZSet().score(RedisResultBudgetTracker.inflightKey(workspaceId), writer.toString()) shouldBe
            now.plusSeconds(300).toEpochMilli().toDouble()
        tracker.retainedExecutions(workspaceId, 10).shouldBeEmpty()
        tracker.reserve(workspaceId, next, 500L, budget.copy(maxConcurrentFills = 2), now.plusSeconds(120)) shouldBe
            BudgetReservationOutcome.Exhausted("max_bytes")
        tracker.reserve(workspaceId, next, 10L, budget, now.plusSeconds(120)) shouldBe
            BudgetReservationOutcome.Exhausted("max_concurrent_fills")

        tracker.release(workspaceId, writer)
        redis.hasKey(RedisResultBudgetTracker.abandonedKey(workspaceId)) shouldBe false
        tracker.reserve(workspaceId, next, 10L, budget, now.plusSeconds(120)) shouldBe BudgetReservationOutcome.Admitted
    }

    private fun tightenedConfig(base: ResultConfig): ResultConfig =
        base.copy(
            extendedEnabled = false,
            retentionDurations =
                mapOf(
                    ResultRetentionProfile.SHORT to 300L,
                    ResultRetentionProfile.STANDARD to 900L,
                    ResultRetentionProfile.LONG to 1800L,
                    ResultRetentionProfile.EXTENDED to 7200L,
                ),
        )

    private fun relaxedConfig(base: ResultConfig): ResultConfig =
        base.copy(
            retentionDurations =
                mapOf(
                    ResultRetentionProfile.SHORT to 900L,
                    ResultRetentionProfile.STANDARD to 3600L,
                    ResultRetentionProfile.LONG to 172_800L,
                    ResultRetentionProfile.EXTENDED to 604_800L,
                ),
        )

    private fun verifyLegacyMetaReadable(
        store: RedisResultStore,
        baseTime: Instant,
    ) {
        val legacyId = UUID.randomUUID()
        val legacyKey = ResultReference.ExecutionSpecific(legacyId)
        val legacyMeta =
            """{"executionId":"$legacyId","schema":[{"name":"id","type":"INTEGER","nullable":true,"rawType":null}],""" +
                """"totalRows":1,"warnings":[],"bytes":10,"expiresAt":"${baseTime.plusSeconds(300)}"}"""
        redis.opsForList().rightPush("${legacyKey.locator}:rows", "[1]")
        redis.opsForValue().set("${legacyKey.locator}:meta", legacyMeta)
        store.describe(legacyKey).shouldNotBeNull().totalRows shouldBe 1
    }

    private class MutableClock(
        private val current: AtomicReference<Instant>,
    ) : Clock() {
        override fun getZone() = ZoneOffset.UTC

        override fun withZone(zone: java.time.ZoneId?) = this

        override fun instant(): Instant = current.get()
    }

    private companion object {
        const val RACERS = 6
    }
}
