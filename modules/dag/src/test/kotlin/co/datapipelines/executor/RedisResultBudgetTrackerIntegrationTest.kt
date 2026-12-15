package co.datapipelines.executor

import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.ResultRetentionProfile
import co.datapipelines.typesystem.ColumnSchema
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.LogicalType
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.data.redis.core.StringRedisTemplate
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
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
        laterTracker.reserve(workspaceId, tooHeavy, reservedBytes = 950L, budget = budget, leaseExpiresAt = expiredNow.plusSeconds(60)) shouldBe
            BudgetReservationOutcome.Admitted
    }

    @Test
    fun `first-write expiry consumes slow write time, covers empty outputs, and fails if deadline crosses during write`() =
        runBlocking<Unit> {
            val baseTime = Instant.now()
            val clockRef = AtomicReference(baseTime)
            val mutableClock = MutableClock(clockRef)
            val workspaceId = UUID.randomUUID()
            val config = ResultConfig()
            val tracker = RedisResultBudgetTracker(redis, mutableClock)
            val store = RedisResultStore(redis, config, clock = mutableClock, budgetTracker = tracker)

            val retention =
                ResolvedResultRetention(
                    ttlSeconds = 60L,
                    profile = ResultRetentionProfile.SHORT,
                    workspaceId = workspaceId,
                    pipelineName = "p_slow",
                    bodyHash = "h_slow",
                )

            // Slow write: 10 seconds elapse while pulling rows -> expiry remains baseTime + 60s (NOT baseTime + 70s!).
            val execSlow = UUID.randomUUID()
            val slowRows =
                sequence {
                    yield(listOf(1, "first"))
                    clockRef.set(baseTime.plusSeconds(10))
                    yield(listOf(2, "second"))
                }
            val storedSlow = store.materializeRows(execSlow, schema, slowRows, ttlSeconds = 60L, observer = OperationObserver.NONE, retention = retention)
            storedSlow.expiresAt shouldBe baseTime.plusSeconds(60)
            val viewSlow = store.describe(storedSlow.key).shouldNotBeNull()
            viewSlow.expiresAt shouldBe baseTime.plusSeconds(60)

            // Verified empty output gets first-write expiry and is readable with 0 rows.
            clockRef.set(baseTime)
            val execEmpty = UUID.randomUUID()
            val storedEmpty = store.materializeRows(execEmpty, schema, emptySequence(), ttlSeconds = 60L, observer = OperationObserver.NONE, retention = retention)
            storedEmpty.totalRows shouldBe 0
            storedEmpty.expiresAt shouldBe baseTime.plusSeconds(60)
            store.describe(storedEmpty.key).shouldNotBeNull().totalRows shouldBe 0

            // Deadline crossed during write -> fails result.expired and discards partial state!
            val boundedRetention = retention.copy(deadline = baseTime.plusSeconds(5))
            val execExpired = UUID.randomUUID()
            val crossingRows =
                sequence {
                    yield(listOf(1, "before"))
                    clockRef.set(baseTime.plusSeconds(6))
                    yield(listOf(2, "after"))
                }
            val ex =
                shouldThrow<DatapipelinesException> {
                    store.materializeRows(execExpired, schema, crossingRows, ttlSeconds = 60L, observer = OperationObserver.NONE, retention = boundedRetention)
                }
            ex.code shouldBe PipelineErrorCodes.Result.POLICY_UNAVAILABLE
            ex.details["reason"] shouldBe ResultPolicyReasons.DEADLINE
            store.describe(store.keyFor(execExpired)).shouldBeNull()
        }

    @Test
    fun `tightening, disabling, relaxation, legacy meta read, and cleanup sweep behave safely against Redis`() =
        runBlocking<Unit> {
            val baseTime = Instant.now()
            val clockRef = AtomicReference(baseTime)
            val mutableClock = MutableClock(clockRef)
            val workspaceId = UUID.randomUUID()
            val binding = RetentionBinding("approved", setOf(ResultRetentionProfile.LONG, ResultRetentionProfile.EXTENDED))
            val initialConfig =
                ResultConfig(
                    extendedEnabled = true,
                    retentionBindings = mapOf(workspaceId to mapOf("p_long" to binding)),
                )
            val tracker = RedisResultBudgetTracker(redis, mutableClock)
            val store1 = RedisResultStore(redis, initialConfig, clock = mutableClock, budgetTracker = tracker)

            val execLong = UUID.randomUUID()
            val execExt = UUID.randomUUID()
            val longRetention =
                ResolvedResultRetention(
                    ttlSeconds = 86_400L,
                    profile = ResultRetentionProfile.LONG,
                    workspaceId = workspaceId,
                    pipelineName = "p_long",
                    bodyHash = "h1",
                )
            val extRetention = longRetention.copy(profile = ResultRetentionProfile.EXTENDED, ttlSeconds = 604_800L)

            val storedLong = store1.materializeRows(execLong, schema, sequenceOf(listOf(1, "a")), 86_400L, OperationObserver.NONE, longRetention)
            val storedExt = store1.materializeRows(execExt, schema, sequenceOf(listOf(2, "b")), 604_800L, OperationObserver.NONE, extRetention)
            tracker.trackedWorkspaces(100) shouldContain workspaceId

            // Tighten LONG to 1800s and disable EXTENDED.
            val tighterConfig =
                initialConfig.copy(
                    extendedEnabled = false,
                    retentionDurations =
                        mapOf(
                            ResultRetentionProfile.SHORT to 300L,
                            ResultRetentionProfile.STANDARD to 900L,
                            ResultRetentionProfile.LONG to 1800L,
                            ResultRetentionProfile.EXTENDED to 7200L,
                        ),
                )
            val store2 = RedisResultStore(redis, tighterConfig, clock = mutableClock, budgetTracker = tracker)
            val cleanup = ResultRetentionCleanup(store2, tracker)
            val processed = cleanup.sweepOnce()

            (processed >= 2) shouldBe true
            store2.describe(storedExt.key).shouldBeNull()
            store2.describe(storedLong.key).shouldNotBeNull().expiresAt shouldBe baseTime.plusSeconds(1800)

            // Subsequent relaxation to 172800s NEVER extends past originalExpiresAt (86400s), nor resurrects deleted EXTENDED!
            val relaxedConfig =
                initialConfig.copy(
                    retentionDurations =
                        mapOf(
                            ResultRetentionProfile.SHORT to 900L,
                            ResultRetentionProfile.STANDARD to 3600L,
                            ResultRetentionProfile.LONG to 172_800L,
                            ResultRetentionProfile.EXTENDED to 604_800L,
                        ),
                )
            val store3 = RedisResultStore(redis, relaxedConfig, clock = mutableClock, budgetTracker = tracker)
            store3.describe(storedExt.key).shouldBeNull()
            // Tightened expiry in meta is now 1800s (cannot be extended back out!).
            store3.describe(storedLong.key).shouldNotBeNull().expiresAt shouldBe baseTime.plusSeconds(1800)

            // Legacy meta without #1287 fields remains readable cleanly.
            val legacyId = UUID.randomUUID()
            val legacyKey = store3.keyFor(legacyId)
            val legacyMeta =
                """{"executionId":"$legacyId","schema":[{"name":"id","type":"INTEGER","nullable":true,"rawType":null}],""" +
                    """"totalRows":1,"warnings":[],"bytes":10,"expiresAt":"${baseTime.plusSeconds(300)}"}"""
            redis.opsForList().rightPush("$legacyKey:rows", "[1]")
            redis.opsForValue().set("$legacyKey:meta", legacyMeta)
            store3.describe(legacyKey).shouldNotBeNull().totalRows shouldBe 1
        }

    private class MutableClock(
        private val current: AtomicReference<Instant>,
    ) : Clock() {
        override fun getZone() = ZoneOffset.UTC

        override fun withZone(zone: java.time.ZoneId?) = this

        override fun instant(): Instant = current.get()
    }
}
