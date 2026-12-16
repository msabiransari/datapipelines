package co.datapipelines.executor

import co.datapipelines.datasources.Datasource
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.datasources.ResultRowReader
import co.datapipelines.datasources.pooling.ConnectionPool
import co.datapipelines.events.DataReady
import co.datapipelines.events.EventEmitter
import co.datapipelines.events.ExecutionEvent
import co.datapipelines.events.ExecutionStarted
import co.datapipelines.events.NodeCompleted
import co.datapipelines.events.NodeStarted
import co.datapipelines.persistence.ScheduledJob
import co.datapipelines.pipeline.Node
import co.datapipelines.pipeline.NodeOutput
import co.datapipelines.pipeline.NodeType
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineResolver
import co.datapipelines.pipeline.PipelineSettings
import co.datapipelines.pipeline.ResultRetentionProfile
import co.datapipelines.pipeline.ResultSettings
import co.datapipelines.templates.TemplateEngine
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.Dialect
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.data.redis.RedisConnectionFailureException
import org.springframework.data.redis.core.StringRedisTemplate
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.sql.SQLException
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * #1287 — every exit of a policy-controlled root run against live Redis: a run that announces no
 * result leaves neither stored bytes nor a workspace charge, a delete that fails keeps the charge for
 * cleanup, an announced result keeps both, and no exit after the reservation leaks it.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ResultRetentionFailurePathsIntegrationTest {
    private val redis: StringRedisTemplate = RedisSupport.template()
    private val workspaceId = UUID.randomUUID()
    private val config = ResultConfig(workspaceBudgets = mapOf(workspaceId.toString() to ONE_FILL))
    private val policy = ResultRetentionPolicy(config)
    private val tracker = RedisResultBudgetTracker(redis)
    private val store = RedisResultStore(redis, config, policy = policy, budgetTracker = tracker)

    @BeforeEach
    fun setUp() = RedisSupport.flush(redis)

    @Test
    fun `a later node failing after the caller result was stored leaves no result keys and no charge`() {
        runBlocking {
            val stored = AtomicBoolean()
            harness(onEvent = { if (it.isCompletedCaller()) stored.set(storedKeys().size == 2) }).use { h ->
                shouldThrow<PipelineExecutionFailed> { h.executor.execute(request(callerThen("late", "t/bad"))) }
            }
            stored.get() shouldBe true
            nothingHeld()
        }
    }

    @Test
    fun `a timeout after the caller result was stored leaves no result keys and no charge`() {
        runBlocking {
            val stored = AtomicBoolean()
            harness(
                executorConfig = ExecutorConfig(executionTimeoutSeconds = 2, cancelGraceSeconds = 2, result = config),
                onEvent = { if (it.isCompletedCaller()) stored.set(storedKeys().size == 2) },
            ).use { h ->
                shouldThrow<PipelineTimeoutException> { h.executor.execute(request(callerThen("slow", "t/slow"))) }
            }
            stored.get() shouldBe true
            nothingHeld()
        }
    }

    @Test
    fun `a cancellation after the caller result was stored leaves no result keys and no charge`() {
        runBlocking {
            harness().use { h ->
                withTimeout(BUDGET_MS) {
                    val run =
                        async(Dispatchers.Default) {
                            shouldThrow<ExecutionAbortedException> { h.executor.execute(request(callerThen("slow", "t/slow"))) }
                        }
                    while (h.emitter.allOf<NodeStarted>().none { it.nodeId == "slow" }) delay(POLL_MS)
                    storedKeys().size shouldBe 2
                    h.cancellations.cancel(h.emitter.firstOf<ExecutionStarted>().executionId, AbortReason.CANCELLED) shouldBe true
                    run.await()
                }
            }
            nothingHeld()
        }
    }

    @Test
    fun `a caller node that stores its result after the run already timed out is cleaned up when it finishes`() {
        runBlocking {
            val late = LateWriter(store)
            harness(
                resultStore = late,
                executorConfig = ExecutorConfig(executionTimeoutSeconds = 1, cancelGraceSeconds = 1, result = config),
            ).use { h ->
                try {
                    val run = async(Dispatchers.Default) { runCatching { h.executor.execute(request(listOf(caller()))) } }
                    late.enteredMaterialize.awaitOrFail()
                    run.await().exceptionOrNull().shouldBeInstanceOf<PipelineTimeoutException>()

                    // Paused before its first write: the abandoned writer still holds the only fill slot.
                    storedKeys().shouldBeEmpty()
                    held() shouldBe Held(inflight = 1, retained = 0, charges = 1)
                    nextReservation() shouldBe BudgetReservationOutcome.Exhausted("max_concurrent_fills")
                    refusedForBudget(h)

                    // Written, and still inside the caller body: its rows are there and it is still accounted for.
                    late.allowWrite.countDown()
                    late.writtenAndPaused.awaitOrFail()
                    storedKeys().size shouldBe 2
                    held() shouldBe Held(inflight = 1, retained = 0, charges = 1)
                    nextReservation() shouldBe BudgetReservationOutcome.Exhausted("max_concurrent_fills")

                    // The writer stops: its bytes go first, then its charge, and the workspace admits again.
                    late.allowExit.countDown()
                    withTimeout(BUDGET_MS) { while (storedKeys().isNotEmpty() || held() != NOTHING) delay(POLL_MS) }
                    nothingHeld()
                    h.executor.execute(request(listOf(caller()))).status shouldBe ExecutionStatus.SUCCESS
                } finally {
                    late.openAll()
                }
            }
        }
    }

    @Test
    fun `a refused commit ends OUTCOME_UNKNOWN and leaves no result keys and no charge`() {
        runBlocking {
            val source = target()
            transactional(source, refuseCommit = true).use { h ->
                shouldThrow<DatapipelinesException> { h.executor.execute(request(family(source))) }.code shouldBe
                    PipelineErrorCodes.Execution.LOCAL_WRITE_COMMIT_FAILED
                h.emitter
                    .allOf<NodeCompleted>()
                    .map { it.nodeId } shouldContainExactlyInAnyOrder listOf("write", "q")
            }
            nothingHeld()
        }
    }

    @Test
    fun `a confirmed commit whose held result cannot be read back leaves no result keys and no charge`() {
        runBlocking {
            val source = target()
            val reads = AtomicInteger()
            val unreadable =
                object : ResultStore by store {
                    override fun describe(
                        reference: ResultReference,
                        firstPageRows: Int?,
                    ): StoredResultView? =
                        if (reads.incrementAndGet() ==
                            1
                        ) {
                            store.describe(reference, firstPageRows)
                        } else {
                            throw RedisConnectionFailureException("down")
                        }

                    override fun verifyComplete(
                        reference: ResultReference,
                        firstPageRows: Int?,
                    ): StoredResultView? = describe(reference, firstPageRows)
                }
            transactional(source, resultStore = unreadable).use { h ->
                val result = h.executor.execute(request(family(source)))
                result.status shouldBe ExecutionStatus.SUCCESS
                result.resultUnavailable shouldBe true
            }
            nothingHeld()
        }
    }

    @Test
    fun `a confirmed commit whose announcement fails leaves no result keys and no charge`() {
        runBlocking {
            val source = target()
            transactional(source, emitterFailsOn = { if (it is DataReady) IllegalStateException("stream gone") else null }).use { h ->
                val result = h.executor.execute(request(family(source)))
                result.status shouldBe ExecutionStatus.SUCCESS
                result.resultUnavailable shouldBe true
            }
            nothingHeld()
        }
    }

    @Test
    fun `an ordinary success whose announcement fails leaves no result keys and no charge`() {
        runBlocking {
            harness(emitterFailsOn = { if (it is DataReady) IllegalStateException("stream gone") else null }).use { h ->
                shouldThrow<IllegalStateException> { h.executor.execute(request(listOf(caller()))) }
            }
            nothingHeld()
        }
    }

    @Test
    fun `a delete that fails keeps the charge and the index entry for cleanup`() {
        runBlocking {
            val controlId = harness().use { h -> h.executor.execute(request(listOf(caller()))).executionId }
            storedKeys() shouldContainExactlyInAnyOrder keysOf(controlId)
            held() shouldBe Held(inflight = 0, retained = 1, charges = 1)

            val failing = AtomicBoolean()
            val flaky =
                object : StringRedisTemplate(requireNotNull(redis.connectionFactory)) {
                    override fun delete(keys: Collection<String>): Long {
                        if (failing.get()) throw RedisConnectionFailureException("down")
                        return super.delete(keys)
                    }
                }
            val flakyStore = RedisResultStore(flaky, config, policy = policy, budgetTracker = tracker)
            val failedId =
                harness(resultStore = flakyStore, onEvent = { if (it.isCompletedCaller()) failing.set(true) }).use { h ->
                    shouldThrow<PipelineExecutionFailed> { h.executor.execute(request(callerThen("late", "t/bad"))) }
                    h.emitter.firstOf<ExecutionStarted>().executionId
                }
            storedKeys() shouldContainExactlyInAnyOrder keysOf(controlId) + keysOf(failedId)
            tracker.retainedExecutions(workspaceId, 10) shouldContainExactlyInAnyOrder listOf(controlId, failedId)
            held() shouldBe Held(inflight = 0, retained = 2, charges = 2)
            tracker.isPendingDiscard(workspaceId, failedId) shouldBe true
            tracker.isPendingDiscard(workspaceId, controlId) shouldBe false

            // While the store still refuses deletes, the sweep counts the failure and keeps the charge.
            val meters = SimpleMeterRegistry()
            ResultRetentionCleanup(flakyStore, tracker, meters).sweepOnce()
            (failures(meters) > 0.0) shouldBe true
            storedKeys() shouldContainExactlyInAnyOrder keysOf(controlId) + keysOf(failedId)
            held() shouldBe Held(inflight = 0, retained = 2, charges = 2)
            tracker.pendingDiscards(workspaceId, 10) shouldContainExactly listOf(failedId)

            // Recovered, and long before either result expires: the next sweep deletes it, then releases it.
            failing.set(false)
            ResultRetentionCleanup(flakyStore, tracker, meters).sweepOnce()
            storedKeys() shouldContainExactlyInAnyOrder keysOf(controlId)
            tracker.retainedExecutions(workspaceId, 10) shouldContainExactly listOf(controlId)
            redis.opsForHash<String, String>().keys(RedisResultBudgetTracker.bytesKey(workspaceId)) shouldBe setOf(controlId.toString())
            tracker.pendingDiscards(workspaceId, 10).shouldBeEmpty()
            tracker.isPendingDiscard(workspaceId, failedId) shouldBe false
            held() shouldBe Held(inflight = 0, retained = 1, charges = 1)
            store.describe(ResultReference.ExecutionSpecific(controlId)).shouldNotBeNull()
        }
    }

    @Test
    fun `a result waiting for its delete is never served - a read deletes and releases it`() {
        runBlocking {
            val (servedId, pendingId) = List(2) { harness().use { h -> h.executor.execute(request(listOf(caller()))).executionId } }
            tracker.markPendingDiscard(workspaceId, pendingId)

            store.describe(ResultReference.ExecutionSpecific(pendingId)).shouldBeNull()
            store.page(ResultReference.ExecutionSpecific(pendingId), 0, 10).shouldBeNull()
            store.describe(ResultReference.ExecutionSpecific(servedId)).shouldNotBeNull()

            storedKeys() shouldContainExactlyInAnyOrder keysOf(servedId)
            tracker.pendingDiscards(workspaceId, 10).shouldBeEmpty()
            held() shouldBe Held(inflight = 0, retained = 1, charges = 1)
        }
    }

    @Test
    fun `a delivered result keeps its rows, its header and its charge on both success paths`() {
        runBlocking {
            harness().use { h ->
                val result = h.executor.execute(request(listOf(caller())))
                h.emitter.allOf<DataReady>().size shouldBe 1
                storedKeys() shouldContainExactlyInAnyOrder keysOf(result.executionId)
                held() shouldBe Held(inflight = 0, retained = 1, charges = 1)
            }
            RedisSupport.flush(redis)
            val source = target()
            transactional(source).use { h ->
                val result = h.executor.execute(request(family(source)))
                result.resultUnavailable shouldBe false
                storedKeys() shouldContainExactlyInAnyOrder keysOf(result.executionId)
                held() shouldBe Held(inflight = 0, retained = 1, charges = 1)
            }
        }
    }

    @Test
    fun `a result announced just before the caller was cancelled stays stored and charged`() {
        runBlocking {
            lateinit var cancelCaller: () -> Unit
            // The production emitter's shape: the frame is sent, then a cancellation that landed meanwhile is rethrown.
            val sendThenCheck = { recording: RecordingEmitter ->
                object : EventEmitter {
                    override suspend fun emit(event: ExecutionEvent) {
                        recording.emit(event)
                        if (event is DataReady) cancelCaller()
                        currentCoroutineContext().ensureActive()
                    }
                }
            }
            harness(emitterOver = sendThenCheck).use { h ->
                val run =
                    async(Dispatchers.Default) {
                        val job = coroutineContext.job
                        cancelCaller = { job.cancel() }
                        h.executor.execute(request(listOf(caller())))
                    }
                runCatching { run.await() }
                run.isCancelled shouldBe true
                storedKeys() shouldContainExactlyInAnyOrder keysOf(h.emitter.firstOf<DataReady>().executionId)
                held() shouldBe Held(inflight = 0, retained = 1, charges = 1)
            }
        }
    }

    @Test
    fun `a failing execution_started releases the only fill slot and the next run is admitted`() {
        runBlocking {
            val refuse = AtomicBoolean(true)
            harness(
                emitterFailsOn = { if (it is ExecutionStarted && refuse.get()) IllegalStateException("row unwritable") else null },
            ).use { h ->
                shouldThrow<IllegalStateException> { h.executor.execute(request(listOf(caller()))) }
                h.emitter.events.shouldBeEmpty()
                held() shouldBe NOTHING

                refuse.set(false)
                h.executor.execute(request(listOf(caller()))).status shouldBe ExecutionStatus.SUCCESS
            }
        }
    }

    @Test
    fun `a caller cancelled while the reservation is being taken still releases it and emits nothing`() {
        runBlocking {
            val reserved = AtomicBoolean()
            lateinit var cancelCaller: () -> Unit
            val cancelling =
                object : ResultBudgetTracker by tracker {
                    override fun reserve(
                        workspaceId: UUID,
                        executionId: UUID,
                        reservedBytes: Long,
                        budget: WorkspaceResultBudget,
                        leaseExpiresAt: Instant,
                    ): BudgetReservationOutcome =
                        tracker.reserve(workspaceId, executionId, reservedBytes, budget, leaseExpiresAt).also {
                            reserved.set(it == BudgetReservationOutcome.Admitted && held().inflight == 1L)
                            cancelCaller()
                        }
                }
            harness(budgetTracker = cancelling).use { h ->
                val run =
                    async(Dispatchers.Default) {
                        val job = coroutineContext.job
                        cancelCaller = { job.cancel() }
                        h.executor.execute(request(listOf(caller())))
                    }
                runCatching { run.await() }.exceptionOrNull().shouldBeInstanceOf<CancellationException>()
                h.emitter.events.shouldBeEmpty()
            }
            reserved.get() shouldBe true
            nothingHeld()
        }
    }

    @Test
    fun `an unreachable budget store is a catalogued refusal before any event or node`() {
        runBlocking {
            val down = mockk<ResultBudgetTracker>(relaxed = true)
            every { down.reserve(any(), any(), any(), any(), any()) } throws
                RedisConnectionFailureException("Unable to connect to redis-internal.example:6379")
            val templates = templates()
            harness(budgetTracker = down, templates = templates).use { h ->
                val refusal = shouldThrow<DatapipelinesException> { h.executor.execute(request(listOf(caller()))) }
                refusal.code shouldBe PipelineErrorCodes.Result.STORAGE_UNAVAILABLE
                refusal.details["reason"] shouldBe "budget_store_unavailable"
                (refusal.message.orEmpty() + refusal.details) shouldNotContain "redis-internal"
                h.emitter.events.shouldBeEmpty()
            }
            verify(exactly = 0) { templates.render(any(), any(), any()) }
            storedKeys().shouldBeEmpty()
        }
    }

    // ------------------------------------------------------------------------------------ fixtures

    /**
     * A caller result whose write the test steps through: it enters, waits for [allowWrite], writes through the real
     * store, then waits for [allowExit] before its body ends. The waits block the thread, as a driver call can.
     */
    private class LateWriter(
        private val store: ResultStore,
    ) : ResultStore by store {
        val enteredMaterialize = CountDownLatch(1)
        val allowWrite = CountDownLatch(1)
        val writtenAndPaused = CountDownLatch(1)
        val allowExit = CountDownLatch(1)

        override suspend fun materialize(
            executionId: UUID,
            resultSet: ResultSet,
            sourceDialect: Dialect,
            ttlSeconds: Long,
            observer: OperationObserver,
            retention: ResolvedResultRetention?,
        ): StoredResult {
            val schema = ResultRowReader.schemaOf(resultSet.metaData, sourceDialect).columns
            enteredMaterialize.countDown()
            allowWrite.awaitOrFail()
            val stored = store.materializeRows(executionId, schema, sequenceOf(listOf<Any?>(1)), ttlSeconds, observer, retention)
            writtenAndPaused.countDown()
            allowExit.awaitOrFail()
            return stored
        }

        fun openAll() = listOf(enteredMaterialize, allowWrite, writtenAndPaused, allowExit).forEach(CountDownLatch::countDown)
    }

    /** A reservation for a fresh execution in the test workspace, as the next run would take it. */
    private fun nextReservation(): BudgetReservationOutcome =
        tracker.reserve(workspaceId, UUID.randomUUID(), 1L, ONE_FILL, Instant.now().plusSeconds(LEASE_SECONDS))

    private suspend fun refusedForBudget(h: ExecutorHarness) {
        val refusal = shouldThrow<DatapipelinesException> { h.executor.execute(request(listOf(caller()))) }
        refusal.code shouldBe PipelineErrorCodes.Result.POLICY_UNAVAILABLE
        refusal.details["reason"] shouldBe ResultPolicyReasons.BUDGET
    }

    private fun failures(meters: SimpleMeterRegistry): Double =
        meters
            .find(ScheduledJob.FAILED_TICK_METER)
            .counters()
            .sumOf { it.count() }

    /** What the workspace's budget holds: reservations, retained index entries and byte charges. */
    private data class Held(
        val inflight: Long,
        val retained: Long,
        val charges: Long,
    )

    private fun held() =
        Held(
            redis.opsForZSet().zCard(RedisResultBudgetTracker.inflightKey(workspaceId)) ?: 0,
            redis.opsForZSet().zCard(RedisResultBudgetTracker.retainedKey(workspaceId)) ?: 0,
            redis.opsForHash<String, String>().size(RedisResultBudgetTracker.bytesKey(workspaceId)),
        )

    private fun storedKeys(): List<String> =
        redis
            .keys("dp:result:*")
            .orEmpty()
            .filterNot { it.startsWith("dp:result:budget:") }

    private fun keysOf(executionId: UUID) = listOf("dp:result:$executionId:rows", "dp:result:$executionId:meta")

    private fun nothingHeld() {
        storedKeys().shouldBeEmpty()
        held() shouldBe NOTHING
        tracker.trackedWorkspaces(10).shouldBeEmpty()
    }

    private fun ExecutionEvent.isCompletedCaller() = this is NodeCompleted && nodeId == "q"

    private fun caller() = Fixtures.node("q", output = NodeOutput.Caller)

    private fun callerThen(
        id: String,
        template: String,
    ) = listOf(
        caller(),
        Fixtures.node(
            id,
            output = NodeOutput.Tempdb("x"),
            dependsOn = listOf("q"),
            template =
                co.datapipelines.pipeline
                    .TemplateRef(template, 1),
        ),
    )

    private fun request(nodes: List<Node>) =
        Fixtures.request(
            Fixtures.pipeline(nodes, settings = PipelineSettings(result = ResultSettings(retention = ResultRetentionProfile.SHORT))),
            workspaceId = workspaceId,
        )

    private fun templates(): TemplateEngine =
        Fixtures.templateEngine(
            mapOf(
                "q" to "SELECT 1 AS n",
                "t/bad" to "SELECT * FROM nope_xyz",
                "t/slow" to Fixtures.SLOW_SQL,
                "write" to "INSERT INTO tgt VALUES (1)",
            ),
        )

    private fun harness(
        resultStore: ResultStore = store,
        budgetTracker: ResultBudgetTracker = tracker,
        executorConfig: ExecutorConfig = ExecutorConfig(result = config),
        templates: TemplateEngine = templates(),
        onEvent: (ExecutionEvent) -> Unit = {},
        emitterFailsOn: (ExecutionEvent) -> Throwable? = { null },
        emitterOver: (RecordingEmitter) -> EventEmitter = { it },
    ) = ExecutorHarness(
        templateEngine = templates,
        config = executorConfig,
        resultStore = resultStore,
        resultRetentionPolicy = policy,
        resultBudgetTracker = budgetTracker,
        emitterFailsOn = { event ->
            onEvent(event)
            emitterFailsOn(event)
        },
        emitterOver = emitterOver,
    )

    private fun target(): Datasource =
        h2Datasource("retention_target", listOf("CREATE TABLE tgt (id INT)")).copy(dialect = Dialect.POSTGRES)

    private fun family(source: Datasource) =
        listOf(
            Fixtures.node("write", NodeType.DML, source.name),
            Fixtures.node("q", output = NodeOutput.Caller, dependsOn = listOf("write")),
        )

    private fun transactional(
        source: Datasource,
        refuseCommit: Boolean = false,
        resultStore: ResultStore = store,
        emitterFailsOn: (ExecutionEvent) -> Throwable? = { null },
    ): ExecutorHarness {
        val registry = registry(source, refuseCommit)
        return ExecutorHarness(
            templateEngine = templates(),
            registry = registry,
            config = ExecutorConfig(result = config),
            resultStore = resultStore,
            localWritePlanner = LocalWritePlanner(PipelineResolver { _, _, _ -> null }, registry, 8),
            emitterFailsOn = emitterFailsOn,
            resultRetentionPolicy = policy,
            resultBudgetTracker = tracker,
        )
    }

    /** The real registry, except `commit` on the leased connection refuses when [refuseCommit]. */
    private fun registry(
        source: Datasource,
        refuseCommit: Boolean,
    ): DatasourceRegistry {
        val base = FakeDatasourceRegistry(mapOf(source.name to source))
        return object : DatasourceRegistry by base {
            override fun poolFor(datasource: Datasource): ConnectionPool =
                object : ConnectionPool {
                    override val name get() = datasource.name

                    override fun leaseConnection(): Connection {
                        val delegate = DriverManager.getConnection(datasource.jdbcUrl, datasource.username, datasource.secret ?: "")
                        if (!refuseCommit) return delegate
                        return object : Connection by delegate {
                            override fun commit(): Unit = throw SQLException("commit refused (test)")
                        }
                    }

                    override fun close() = Unit
                }
        }
    }

    private companion object {
        val NOTHING = Held(inflight = 0, retained = 0, charges = 0)

        /** One fill at a time, so a single leaked reservation refuses the next run. */
        val ONE_FILL = WorkspaceResultBudget(maxBytes = 1_073_741_824L, maxConcurrentFills = 1, maxResults = 100)
        const val BUDGET_MS = 30_000L
        const val POLL_MS = 20L
        const val LEASE_SECONDS = 60L

        fun CountDownLatch.awaitOrFail() {
            await(BUDGET_MS, TimeUnit.MILLISECONDS) shouldBe true
        }
    }
}
