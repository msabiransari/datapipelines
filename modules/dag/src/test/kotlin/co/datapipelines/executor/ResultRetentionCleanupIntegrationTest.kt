package co.datapipelines.executor

import co.datapipelines.persistence.ScheduledJob
import co.datapipelines.pipeline.ResultRetentionProfile
import co.datapipelines.typesystem.ColumnSchema
import co.datapipelines.typesystem.LogicalType
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.data.redis.RedisConnectionFailureException
import org.springframework.data.redis.core.SetOperations
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.RedisScript
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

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
        redis.opsForValue().set("${ResultReference.ExecutionSpecific(unreadable).locator}:meta", "{not json")

        ResultRetentionCleanup(strict(ws), tracker, meters).sweepOnce()

        isStored(unreadable) shouldBe false
        isStored(ineligible) shouldBe false
        isStored(valid) shouldBe true
        strict(ws).describe(ResultReference.ExecutionSpecific(valid)).shouldNotBeNull()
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
                override fun recheckPolicy(reference: ResultReference): Boolean {
                    if (reference == ResultReference.ExecutionSpecific(failing)) throw RedisConnectionFailureException("down")
                    return delegate.recheckPolicy(reference)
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

    @Test
    fun `more unfinished workspaces than positions still reach every final entry within the stated passes`() {
        // 5 workspaces x 3 visits each (2 + 2 + 1 entries) with 2 visits per pass and room for 2 positions: 8 passes.
        val workspaces = sortedWorkspaces(5)
        val kept = workspaces.flatMap { ws -> (1..4).map { put(ws, KEPT, secondsFromNow = 100L + it) } }
        val revoked = workspaces.map { put(it, REVOKED, secondsFromNow = 200) }
        val cleanup = ResultRetentionCleanup(strict(*workspaces.toTypedArray()), tracker, meters, 2, 2, maxEntryCursors = 2)

        repeat(8) { cleanup.sweepOnce() }

        revoked.filter(::isStored).shouldBeEmpty()
        kept.filterNot(::isStored).shouldBeEmpty()
        workspaces.forEach { ws -> revoked.forEach { tracker.retainedExecutions(ws, 10) shouldNotContain it } }
        workspaces.sumOf { tracker.retainedExecutions(it, 10).size } shouldBe 20
        failures() shouldBe 0.0
    }

    @Test
    fun `unfinished workspaces outnumbering a pass are continued once per walk and never hold up the next workspace`() {
        // Three large workspaces ahead of a small one, two visits per pass: the walk wraps with three to continue.
        val workspaces = sortedWorkspaces(4)
        val small = workspaces.last()
        workspaces.dropLast(1).forEach { ws -> (1..20).forEach { put(ws, KEPT, secondsFromNow = 100L + it) } }
        put(small, KEPT, secondsFromNow = 100)
        val cleanup = ResultRetentionCleanup(strict(small), tracker, meters, 2, 1)
        repeat(2) { cleanup.sweepOnce() }
        val revoked = put(small, REVOKED, secondsFromNow = 50)

        // 3 continued and 4 walked are 7 visits: 4 passes, however much the large workspaces still hold.
        repeat(4) { cleanup.sweepOnce() }

        isStored(revoked) shouldBe false
        failures() shouldBe 0.0
    }

    @Test
    fun `10,200 workspaces of 501 entries each are finished within 102 default passes and never hold 10,001 positions`() {
        val population = Population(workspaceCount = 10_200, entriesEach = 501)
        val cleanup = ResultRetentionCleanup(population.store(open), population, meters)

        repeat(102) { cleanup.sweepOnce() }

        population.finalEntriesLeft() shouldBe 0
        (population.mostOpenPositions <= ResultRetentionCleanup.DEFAULT_MAX_ENTRY_CURSORS) shouldBe true
        failures() shouldBe 0.0
    }

    @Test
    fun `a workspace emptied by a release while new work registers stays reachable - registration first`() {
        directoryRace(emptiedBy = Emptying.RELEASE, registrationFirst = true)
    }

    @Test
    fun `a workspace emptied by a release while new work registers stays reachable - removal first`() {
        directoryRace(emptiedBy = Emptying.RELEASE, registrationFirst = false)
    }

    @Test
    fun `a workspace emptied by expiry pruning while new work registers stays reachable - registration first`() {
        directoryRace(emptiedBy = Emptying.PRUNE, registrationFirst = true)
    }

    @Test
    fun `a workspace emptied by expiry pruning while new work registers stays reachable - removal first`() {
        directoryRace(emptiedBy = Emptying.PRUNE, registrationFirst = false)
    }

    // ------------------------------------------------------------------------------------ fixtures

    private enum class Emptying { RELEASE, PRUNE }

    /**
     * Worker A empties the workspace and stops at its directory removal. Registration first: worker B reserves and
     * stores a new entry, registering it, before A removes. Removal first: B's commit lands, B stops at its
     * registration, A removes, then B registers. Either way the next sweep must still reach B's entry.
     */
    private fun directoryRace(
        emptiedBy: Emptying,
        registrationFirst: Boolean,
    ) {
        val ws = UUID.randomUUID()
        val old = put(ws, KEPT, secondsFromNow = 100)
        val gateA = DirectoryGate(redis, DirectoryGate.Write.REMOVE)
        val laterClock = Clock.fixed(now.plusSeconds(150), ZoneOffset.UTC)
        val trackerA = RedisResultBudgetTracker(gateA, if (emptiedBy == Emptying.PRUNE) laterClock else clock)
        val storeA = RedisResultStore(gateA, ResultConfig(), clock = clock, budgetTracker = trackerA)
        val gateB = DirectoryGate(redis, DirectoryGate.Write.ADD)
        val trackerB = RedisResultBudgetTracker(if (registrationFirst) redis else gateB, clock)
        val storeB = RedisResultStore(if (registrationFirst) redis else gateB, ResultConfig(), clock = clock, budgetTracker = trackerB)
        val fresh = UUID.randomUUID()
        val pool = Executors.newFixedThreadPool(2)
        try {
            val a =
                pool.submit {
                    when (emptiedBy) {
                        Emptying.RELEASE -> storeA.discard(ResultReference.ExecutionSpecific(old))
                        Emptying.PRUNE -> trackerA.pruneExpired(ws, 10) shouldBe listOf(old)
                    }
                }
            gateA.awaitReached()
            if (registrationFirst) {
                trackerB.reserve(ws, fresh, 10L, ROOMY, now.plusSeconds(120)) shouldBe BudgetReservationOutcome.Admitted
                write(storeB, ws, fresh)
                gateA.release()
                a.get(WAIT_SECONDS, TimeUnit.SECONDS)
            } else {
                val b = pool.submit { write(storeB, ws, fresh) }
                gateB.awaitReached()
                gateA.release()
                a.get(WAIT_SECONDS, TimeUnit.SECONDS)
                gateB.release()
                b.get(WAIT_SECONDS, TimeUnit.SECONDS)
            }
        } finally {
            gateA.release()
            gateB.release()
            pool.shutdownNow()
        }

        tracker.trackedWorkspacesAfter(null, 10) shouldContain ws
        ResultRetentionCleanup(strict(ws), tracker, meters).sweepOnce()
        isStored(fresh) shouldBe false
        tracker.retainedExecutions(ws, 10).shouldBeEmpty()
        tracker.trackedWorkspaces(10).shouldBeEmpty()
        failures() shouldBe 0.0
    }

    private fun write(
        store: RedisResultStore,
        ws: UUID,
        id: UUID,
    ) {
        val retention = ResolvedResultRetention(300, ResultRetentionProfile.SHORT, workspaceId = ws, pipelineName = REVOKED, bodyHash = "h")
        runBlocking { store.materializeRows(id, SCHEMA, sequenceOf(listOf(1)), 300, OperationObserver.NONE, retention) }
    }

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

    private fun isStored(id: UUID): Boolean =
        redis.hasKey("${ResultReference.ExecutionSpecific(id).locator}:meta") ||
            redis.hasKey("${ResultReference.ExecutionSpecific(id).locator}:rows")

    private companion object {
        const val KEPT = "keep"
        const val REVOKED = "revoked"
        const val WAIT_SECONDS = 30L
        val SCHEMA = listOf(ColumnSchema("id", LogicalType.INTEGER))
        val ROOMY = WorkspaceResultBudget(maxBytes = 1_000_000L, maxConcurrentFills = 10, maxResults = 100)
    }
}

/**
 * A template that stops once, at its first directory write of the [pausing] kind, until the test lets it go. A
 * directory write is any call naming the workspace directory key, whichever way the tracker writes it.
 */
private class DirectoryGate(
    redis: StringRedisTemplate,
    private val pausing: Write,
) : StringRedisTemplate(requireNotNull(redis.connectionFactory)) {
    enum class Write { ADD, REMOVE }

    private val reached = CountDownLatch(1)
    private val released = CountDownLatch(1)
    private val armed = AtomicBoolean(true)

    fun awaitReached() {
        reached.await(WAIT_SECONDS, TimeUnit.SECONDS) shouldBe true
    }

    fun release() = released.countDown()

    private fun pass(write: Write) {
        if (write == pausing && armed.compareAndSet(true, false)) {
            reached.countDown()
            released.await(WAIT_SECONDS, TimeUnit.SECONDS)
        }
    }

    override fun <T : Any?> execute(
        script: RedisScript<T>,
        keys: List<String>,
        vararg args: Any,
    ): T & Any {
        if (keys == listOf(RedisResultBudgetTracker.WORKSPACES_KEY)) {
            pass(if ("HDEL" in script.scriptAsString) Write.REMOVE else Write.ADD)
        }
        return super.execute(script, keys, *args)
    }

    override fun opsForSet(): SetOperations<String, String> {
        val base = super.opsForSet()
        return object : SetOperations<String, String> by base {
            override fun add(
                key: String,
                vararg values: String,
            ): Long? {
                if (key == RedisResultBudgetTracker.WORKSPACES_KEY) pass(Write.ADD)
                return base.add(key, *values)
            }

            override fun remove(
                key: String,
                vararg values: Any,
            ): Long? {
                if (key == RedisResultBudgetTracker.WORKSPACES_KEY) pass(Write.REMOVE)
                return base.remove(key, *values)
            }
        }
    }

    private companion object {
        const val WAIT_SECONDS = 30L
    }
}

/**
 * A synthetic population in memory: [workspaceCount] workspaces, each holding [entriesEach] entries under one expiry,
 * of which only the last is ineligible. Its index never wraps within one read, and it records the most workspaces
 * that held an unfinished position at once, which is the cleanup's position count.
 */
private class Population(
    workspaceCount: Int,
    private val entriesEach: Int,
) : ResultBudgetTracker {
    private val workspaces: List<UUID> = List(workspaceCount) { UUID(it + 1L, 0L) }.sortedBy(UUID::toString)
    private val names = workspaces.map(UUID::toString)
    private val finished = HashSet<Long>()
    private val open = HashSet<Long>()
    var mostOpenPositions = 0
        private set

    fun finalEntriesLeft(): Int = workspaces.size - finished.size

    /** Judges by the entry's place alone: the last one of each workspace is the ineligible one. Deletes nothing real. */
    fun store(delegate: ResultStore): ResultStore =
        object : ResultStore by delegate {
            override fun recheckPolicy(reference: ResultReference): Boolean =
                reference.contentId.leastSignificantBits != entriesEach.toLong()

            override fun discard(reference: ResultReference) = Unit
        }

    override fun trackedWorkspaces(maxWorkspaces: Int): List<UUID> = workspaces.take(maxWorkspaces)

    override fun trackedWorkspacesAfter(
        afterWorkspace: UUID?,
        maxWorkspaces: Int,
    ): List<UUID> {
        val from = afterWorkspace?.let { names.binarySearch(it.toString()).let { at -> if (at >= 0) at + 1 else -at - 1 } } ?: 0
        return (workspaces.drop(from) + workspaces.take(from)).take(maxWorkspaces)
    }

    override fun retainedExecutionsAfter(
        workspaceId: UUID,
        cursor: RetainedCursor?,
        maxEntries: Int,
    ): RetainedBatch {
        val ws = workspaceId.mostSignificantBits
        val size = if (ws in finished) entriesEach - 1 else entriesEach
        val start = cursor?.member?.toInt()?.plus(1) ?: 0
        val end = minOf(start + maxEntries, size)
        val next = if (end < size) RetainedCursor(0L, (end - 1).toString()) else null
        if (next == null) open -= ws else open += ws
        mostOpenPositions = maxOf(mostOpenPositions, open.size)
        return RetainedBatch((start until end).map { UUID(ws, it + 1L) }, next)
    }

    override fun release(
        workspaceId: UUID,
        executionId: UUID,
    ) {
        if (executionId.leastSignificantBits == entriesEach.toLong()) finished += workspaceId.mostSignificantBits
    }

    override fun reserve(
        workspaceId: UUID,
        executionId: UUID,
        reservedBytes: Long,
        budget: WorkspaceResultBudget,
        leaseExpiresAt: Instant,
    ): BudgetReservationOutcome = BudgetReservationOutcome.Admitted

    override fun commit(
        workspaceId: UUID,
        executionId: UUID,
        actualBytes: Long,
        expiresAt: Instant,
    ) = Unit

    override fun updateExpiry(
        workspaceId: UUID,
        executionId: UUID,
        newExpiresAt: Instant,
    ) = Unit

    override fun pruneExpired(
        workspaceId: UUID,
        maxEntries: Int,
    ): List<UUID> = emptyList()

    override fun retainedExecutions(
        workspaceId: UUID,
        maxEntries: Int,
    ): List<UUID> = retainedExecutionsAfter(workspaceId, null, maxEntries).executionIds
}
