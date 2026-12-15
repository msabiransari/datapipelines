package co.datapipelines.executor

import co.datapipelines.persistence.ScheduledJob
import co.datapipelines.pipeline.ResultRetentionProfile
import co.datapipelines.typesystem.ColumnSchema
import co.datapipelines.typesystem.LogicalType
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.data.redis.RedisConnectionFailureException
import org.springframework.data.redis.core.StringRedisTemplate
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/**
 * #1287 — the retention sweep against live Redis: one unreadable or failing entry never stops the pass,
 * and bounded passes reach every tracked entry of every workspace within a stated number of passes.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ResultRetentionCleanupIntegrationTest {
    private val redis: StringRedisTemplate = RedisSupport.template()
    private val now: Instant = Instant.now()
    private val clock: Clock = Clock.fixed(now, ZoneOffset.UTC)
    private val tracker = RedisResultBudgetTracker(redis, clock)
    private val open = RedisResultStore(redis, ResultConfig(), clock = clock, budgetTracker = tracker)
    private val meters = SimpleMeterRegistry()

    @BeforeEach
    fun setUp() {
        RedisSupport.flush(redis)
        meters.clear()
    }

    @Test
    fun `one unreadable header does not stop the pass - it is removed and released, like the ineligible entry`() {
        val ws = UUID.randomUUID()
        val unreadable = put(ws, KEPT, secondsFromNow = 100)
        val ineligible = put(ws, REVOKED, secondsFromNow = 200)
        val valid = put(ws, KEPT, secondsFromNow = 300)
        redis.opsForValue().set("${open.keyFor(unreadable)}:meta", "{not json")

        ResultRetentionCleanup(strict(ws), tracker, meters).sweepOnce()

        isStored(unreadable) shouldBe false
        isStored(ineligible) shouldBe false
        isStored(valid) shouldBe true
        strict(ws).describe(open.keyFor(valid)).shouldNotBeNull()
        tracker.retainedExecutions(ws, 10) shouldContainExactly listOf(valid)
        redis.opsForHash<String, String>().keys(RedisResultBudgetTracker.bytesKey(ws)) shouldBe setOf(valid.toString())
        failures() shouldBe 1.0
    }

    @Test
    fun `an entry and a workspace whose store calls fail are counted and the rest of the pass still runs`() {
        val (first, second) = sortedWorkspaces(2)
        val failing = put(first, REVOKED, secondsFromNow = 100)
        val sibling = put(first, REVOKED, secondsFromNow = 200)
        val inSecond = put(second, REVOKED, secondsFromNow = 100)
        val delegate = strict(first, second)
        val flaky =
            object : ResultStore by delegate {
                override fun recheckPolicy(key: String): Boolean {
                    if (key == delegate.keyFor(failing)) throw RedisConnectionFailureException("down")
                    return delegate.recheckPolicy(key)
                }
            }
        ResultRetentionCleanup(flaky, tracker, meters).sweepOnce()
        isStored(failing) shouldBe true
        isStored(sibling) shouldBe false
        isStored(inSecond) shouldBe false
        tracker.retainedExecutions(first, 10) shouldContainExactly listOf(failing)
        failures() shouldBe 1.0

        val again = put(second, REVOKED, secondsFromNow = 100)
        val brokenWorkspace =
            object : ResultBudgetTracker by tracker {
                override fun pruneExpired(
                    workspaceId: UUID,
                    maxEntries: Int,
                ): List<UUID> =
                    if (workspaceId ==
                        first
                    ) {
                        throw RedisConnectionFailureException("down")
                    } else {
                        tracker.pruneExpired(workspaceId, maxEntries)
                    }
            }
        ResultRetentionCleanup(delegate, brokenWorkspace, meters).sweepOnce()
        isStored(again) shouldBe false
        failures() shouldBe 2.0
    }

    @Test
    fun `an unreadable workspace index ends the pass with nothing processed and no exception`() {
        val broken =
            object : ResultBudgetTracker by ResultBudgetTracker.NONE {
                override fun trackedWorkspacesAfter(
                    afterWorkspace: UUID?,
                    maxWorkspaces: Int,
                ): List<UUID> = throw RedisConnectionFailureException("down")
            }
        ResultRetentionCleanup(open, broken, meters).sweepOnce() shouldBe 0
        failures() shouldBe 1.0
    }

    @Test
    fun `an ineligible entry behind as many eligible ones as the limit is removed within two passes`() {
        val ws = UUID.randomUUID()
        val kept = (1..3).map { put(ws, KEPT, secondsFromNow = 100L + it) }
        val revoked = put(ws, REVOKED, secondsFromNow = 200)

        sweepTimes(2, strict(ws), maxEntries = 3)

        isStored(revoked) shouldBe false
        kept.forEach { isStored(it) shouldBe true }
        tracker.retainedExecutions(ws, 10) shouldContainExactly kept
    }

    @Test
    fun `entries sharing one expiry are all reached within two passes`() {
        val ws = UUID.randomUUID()
        val ids = List(4) { UUID.randomUUID() }.sortedBy(UUID::toString)
        ids.forEachIndexed { index, id -> put(ws, if (index == 3) REVOKED else KEPT, secondsFromNow = 300, id = id) }
        tracker.retainedExecutions(ws, 10) shouldContainExactly ids

        sweepTimes(2, strict(ws), maxEntries = 3)

        isStored(ids.last()) shouldBe false
        ids.dropLast(1).forEach { isStored(it) shouldBe true }
    }

    @Test
    fun `the pass resumes after the last entry it inspected even when that entry is gone`() {
        val ws = UUID.randomUUID()
        val ids = List(5) { UUID.randomUUID() }.sortedBy(UUID::toString)
        ids.forEachIndexed { index, id -> put(ws, if (index == 1 || index == 3) REVOKED else KEPT, secondsFromNow = 300, id = id) }

        // Pass 1 inspects ids 0 and 1 and deletes 1, its own last entry; pass 2 must continue at 2, not restart.
        sweepTimes(2, strict(ws), maxEntries = 2)

        ids.map(::isStored) shouldContainExactly listOf(true, false, true, false, true)
    }

    @Test
    fun `an ineligible entry in a workspace beyond the workspace limit is removed within four passes`() {
        val workspaces = sortedWorkspaces(4)
        workspaces.dropLast(1).forEach { put(it, KEPT, secondsFromNow = 100) }
        val last = workspaces.last()
        val kept = (1..3).map { put(last, KEPT, secondsFromNow = 100L + it) }
        val revoked = put(last, REVOKED, secondsFromNow = 200)

        sweepTimes(4, strict(*workspaces.toTypedArray()), maxEntries = 2, maxWorkspaces = 2)

        isStored(revoked) shouldBe false
        kept.forEach { isStored(it) shouldBe true }
    }

    // ------------------------------------------------------------------------------------ fixtures

    private fun sweepTimes(
        passes: Int,
        store: ResultStore,
        maxEntries: Int,
        maxWorkspaces: Int = 200,
    ) {
        val cleanup = ResultRetentionCleanup(store, tracker, meters, maxWorkspaces, maxEntries)
        repeat(passes) { cleanup.sweepOnce() }
        failures() shouldBe 0.0
    }

    private fun failures(): Double =
        meters
            .find(ScheduledJob.FAILED_TICK_METER)
            .counters()
            .sumOf { it.count() }

    private fun sortedWorkspaces(count: Int): List<UUID> = List(count) { UUID.randomUUID() }.sortedBy(UUID::toString)

    /** A store under a policy that no longer approves [REVOKED]'s profile in [workspaces]. */
    private fun strict(vararg workspaces: UUID): RedisResultStore {
        val binding = RetentionBinding("c", setOf(ResultRetentionProfile.STANDARD))
        val config = ResultConfig(retentionBindings = workspaces.associateWith { mapOf(REVOKED to binding) })
        return RedisResultStore(redis, config, clock = clock, budgetTracker = tracker)
    }

    private fun put(
        workspaceId: UUID,
        pipelineName: String,
        secondsFromNow: Long,
        id: UUID = UUID.randomUUID(),
    ): UUID {
        val retention =
            ResolvedResultRetention(
                secondsFromNow,
                ResultRetentionProfile.SHORT,
                workspaceId = workspaceId,
                pipelineName = pipelineName,
                bodyHash = "h",
            )
        runBlocking { open.materializeRows(id, SCHEMA, sequenceOf(listOf(1)), secondsFromNow, OperationObserver.NONE, retention) }
        return id
    }

    private fun isStored(id: UUID): Boolean = redis.hasKey("${open.keyFor(id)}:meta") || redis.hasKey("${open.keyFor(id)}:rows")

    private companion object {
        const val KEPT = "keep"
        const val REVOKED = "revoked"
        val SCHEMA = listOf(ColumnSchema("id", LogicalType.INTEGER))
    }
}
