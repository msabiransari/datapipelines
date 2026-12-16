package co.datapipelines.executor

import co.datapipelines.events.DataReady
import co.datapipelines.events.PipelineCompleted
import co.datapipelines.events.SseEventType
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.templates.TemplateEngine
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.data.redis.core.StringRedisTemplate
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * The executor's half of #1288 over real Redis and a real scratch database: what is computed, what is bound, what is
 * announced and in which order, and what a failure in between leaves behind. [renders] counts computations: the
 * node's SQL is rendered once per run of the node and never on a hit.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ResultReuseExecutionIntegrationTest {
    private val redis: StringRedisTemplate = RedisSupport.template()
    private val workspaceId = UUID.fromString("22222222-2222-2222-2222-222222222222")
    private val userId = UUID.randomUUID()
    private val pipelineId = UUID.randomUUID()
    private val now = AtomicReference(Instant.now())
    private val clock =
        object : Clock() {
            override fun getZone(): ZoneId = ZoneOffset.UTC

            override fun withZone(zone: ZoneId?): Clock = this

            override fun instant(): Instant = now.get()
        }
    private val renders = AtomicInteger()
    private val meters = SimpleMeterRegistry()
    private val bindings = RecordingBindings()
    private val policy = GrantingPolicy()
    private val config = ResultConfig()
    private val retention = ResultRetentionPolicy(config, clock)
    private val tracker = RedisResultBudgetTracker(redis)
    private val store = RedisResultStore(redis, config, clock = clock, policy = retention, budgetTracker = tracker)
    private val index = FailingIndex(RedisReusableResultIndex(redis, clock))

    @BeforeEach
    fun setUp() {
        RedisSupport.flush(redis)
        now.set(Instant.now())
        renders.set(0)
        meters.clear()
        bindings.bound.clear()
        bindings.accepts = { true }
        policy.decision = ResultAccessDecision.ALLOWED
        policy.granting = true
        policy.generation = { 1L }
        index.failLookup = false
        index.failPublish = false
    }

    @Test
    fun `two equal eligible runs are two executions over one computation and one stored dataset`() =
        runBlocking<Unit> {
            harness().use { h ->
                val first = h.executor.execute(request(pageRows = 50))
                val second = h.executor.execute(request(pageRows = 20))

                renders.get() shouldBe 1
                first.executionId shouldNotBe second.executionId
                second.resultRef.shouldBeInstanceOf<ResultReference.Reusable>() shouldBe first.resultRef
                storedFills() shouldHaveSize 1
                bindings.bound.values
                    .map { it.reference }
                    .toSet() shouldBe setOf(first.resultRef)
                val (a, b) = h.emitter.allOf<DataReady>()
                listOf(a.rows.size, b.rows.size) shouldContainExactly listOf(50, 20)
                listOf(a.totalRows, b.totalRows) shouldContainExactly listOf(ROWS, ROWS)
                a.expiresAt shouldBe b.expiresAt
                a.resultUrl shouldNotBe b.resultUrl
            }
        }

    @Test
    fun `a hit's history is its own three events with no node in them`() =
        runBlocking<Unit> {
            harness().use { h ->
                h.executor.execute(request())
                val second = h.executor.execute(request())

                val events = h.emitter.events.filter { it.executionId == second.executionId }
                events.map { it.type } shouldContainExactly
                    listOf(SseEventType.EXECUTION_STARTED, SseEventType.PIPELINE_COMPLETED, SseEventType.DATA_READY)
                events
                    .filterIsInstance<PipelineCompleted>()
                    .single()
                    .nodeStats
                    .shouldBeEmpty()
                second.nodeStats.shouldBeEmpty()
                reuse(ExecutorMetrics.REUSE_HIT) shouldBe 1.0
                reuse(ExecutorMetrics.REUSE_MISS) shouldBe 1.0
            }
        }

    @Test
    fun `a later hit reports the seconds that are left and never moves the expiry`() =
        runBlocking<Unit> {
            harness().use { h ->
                h.executor.execute(request())
                now.updateAndGet { it.plusSeconds(100) }
                h.executor.execute(request())

                val (a, b) = h.emitter.allOf<DataReady>()
                a.ttlSeconds - b.ttlSeconds shouldBe 100
                b.expiresAt shouldBe a.expiresAt
            }
        }

    @Test
    fun `a fill with less than a whole second left is not a hit, and the older one keeps serving its run`() =
        runBlocking<Unit> {
            harness().use { h ->
                val first = h.executor.execute(request())
                val expiresAt =
                    h.emitter
                        .allOf<DataReady>()
                        .single()
                        .expiresAt
                now.set(expiresAt.minusMillis(900))
                val second = h.executor.execute(request())

                renders.get() shouldBe 2
                second.resultRef shouldNotBe first.resultRef
                store.describe(first.resultRef.shouldNotBeNull()).shouldNotBeNull().totalRows shouldBe ROWS
            }
        }

    @Test
    fun `another principal computes its own`() =
        runBlocking<Unit> {
            harness().use { h ->
                h.executor.execute(request())
                policy.principal = "principal-2"
                h.executor.execute(request())
                policy.principal = "principal-1"

                renders.get() shouldBe 2
                storedFills() shouldHaveSize 2
            }
        }

    @Test
    fun `generations that move during a computation drop the candidate and decide once more`() =
        runBlocking<Unit> {
            // The grant reads 1, the check after the computation reads 2, everything after that reads 2.
            val looks = AtomicInteger()
            policy.generation = { if (looks.incrementAndGet() == 1) 1L else 2L }
            harness().use { h ->
                val result = h.executor.execute(request())

                renders.get() shouldBe 2
                storedFills() shouldContainExactly listOf(result.resultRef.shouldNotBeNull().locator)
                reuse(ExecutorMetrics.REUSE_GENERATION_CONFLICT) shouldBe 1.0
                tracker.retainedExecutions(workspaceId, 10) shouldContainExactly listOf(result.resultRef.contentId)
            }
        }

    @Test
    fun `generations that move twice end the run as unavailable with nothing stored or bound`() =
        runBlocking<Unit> {
            val looks = AtomicInteger()
            policy.generation = { looks.incrementAndGet().toLong() }
            harness().use { h ->
                val refused = shouldThrow<DatapipelinesException> { h.executor.execute(request()) }

                refused.code shouldBe PipelineErrorCodes.Result.STORAGE_UNAVAILABLE
                refused.details["reason"] shouldBe "generations_changed"
                renders.get() shouldBe 2
                storedFills().shouldBeEmpty()
                tracker.retainedExecutions(workspaceId, 10).shouldBeEmpty()
                bindings.bound.values.none { it.expiresAt.isAfter(now.get()) && it.executionId == executionOf(h) } shouldBe true
                h.emitter.count(SseEventType.DATA_READY) shouldBe 0
            }
        }

    @Test
    fun `a policy that denies at binding time announces nothing`() =
        runBlocking<Unit> {
            harness().use { h ->
                h.executor.execute(request())
                policy.decision = ResultAccessDecision.DENIED
                val before = h.emitter.events.size
                val refused = shouldThrow<DatapipelinesException> { h.executor.execute(request()) }

                refused.details["reason"] shouldBe "grant_withdrawn"
                h.emitter.events
                    .drop(before)
                    .map { it.type } shouldContainExactly listOf(SseEventType.EXECUTION_STARTED, SseEventType.PIPELINE_FAILED)
            }
        }

    @Test
    fun `an unconfirmed binding never announces success, for a computed, a shared and an ordinary result`() =
        runBlocking<Unit> {
            val failures = listOf<() -> Boolean>({ false }, { throw DataAccessResourceFailureException("metadata down") })
            for (failure in failures) {
                for (cache in listOf(true, false)) {
                    withClue("cache=$cache") {
                        RedisSupport.flush(redis)
                        bindings.accepts = failure
                        harness().use { h ->
                            val refused = shouldThrowAny { h.executor.execute(request(cache = cache)) }

                            (refused as DatapipelinesException).details["reason"] shouldBe "binding_unconfirmed"
                            h.emitter.types().filter { it != SseEventType.NODE_PROGRESS } shouldContainExactly
                                listOf(
                                    SseEventType.EXECUTION_STARTED,
                                    SseEventType.NODE_STARTED,
                                    SseEventType.NODE_COMPLETED,
                                    SseEventType.PIPELINE_FAILED,
                                )
                        }
                        storedFills().shouldBeEmpty()
                        pointers().shouldBeEmpty()
                    }
                }
            }
        }

    @Test
    fun `the binding is committed before the success event and before the URL`() =
        runBlocking<Unit> {
            harness().use { h ->
                var announcedAtBinding: Int? = null
                bindings.accepts = {
                    announcedAtBinding = h.emitter.count(SseEventType.PIPELINE_COMPLETED) + h.emitter.count(SseEventType.DATA_READY)
                    true
                }
                val result = h.executor.execute(request())

                announcedAtBinding shouldBe 0
                val success = bindings.successes.getValue(result.executionId)
                success.rowCount shouldBe ROWS
                success.schema.map { it.name } shouldBe listOf("n")
                success.settlesStatus shouldBe true
            }
        }

    @Test
    fun `a cancellation that lands after the binding finds a success that is already announced`() =
        runBlocking<Unit> {
            harness().use { h ->
                lateinit var running: Job
                bindings.accepts = {
                    running.cancel()
                    true
                }
                running =
                    CoroutineScope(
                        Dispatchers.Default,
                    ).async(start = kotlinx.coroutines.CoroutineStart.LAZY) { h.executor.execute(request()) }
                running.join()

                h.emitter.count(SseEventType.PIPELINE_COMPLETED) shouldBe 1
                h.emitter.count(SseEventType.DATA_READY) shouldBe 1
                h.emitter.count(SseEventType.EXECUTION_ABORTED) shouldBe 0
            }
        }

    @Test
    fun `one run's cancellation before its binding leaves the other run's fill alone`() =
        runBlocking<Unit> {
            harness().use { h ->
                val first = h.executor.execute(request())
                // The row is already ABORTED when this run tries to bind, which is what a cancelled run's binding meets.
                bindings.accepts = { false }
                shouldThrowAny { h.executor.execute(request()) }

                store.describe(first.resultRef.shouldNotBeNull()).shouldNotBeNull().totalRows shouldBe ROWS
                tracker.retainedExecutions(workspaceId, 10) shouldContainExactly listOf(first.resultRef.contentId)
            }
        }

    @Test
    fun `a lookup that cannot be read computes the run's own result`() =
        runBlocking<Unit> {
            index.failLookup = true
            harness().use { h ->
                val result = h.executor.execute(request())

                result.resultRef shouldBe ResultReference.ExecutionSpecific(result.executionId)
                storedFills().shouldBeEmpty()
                reuse(ExecutorMetrics.REUSE_LOOKUP_FAILED) shouldBe 1.0
            }
        }

    @Test
    fun `a fill that cannot be published still serves the run that computed it and nobody else`() =
        runBlocking<Unit> {
            index.failPublish = true
            harness().use { h ->
                val first = h.executor.execute(request())
                val second = h.executor.execute(request())

                renders.get() shouldBe 2
                first.resultRef shouldNotBe second.resultRef
                pointers().shouldBeEmpty()
            }
        }

    @Test
    fun `an over-sized result is stored for nobody and the next run computes again`() =
        runBlocking<Unit> {
            val small = config.copy(maxSizeBytes = 100)
            val tiny = RedisResultStore(redis, small, clock = clock, policy = ResultRetentionPolicy(small, clock), budgetTracker = tracker)
            harness(resultStore = tiny).use { h ->
                repeat(2) { shouldThrowAny { h.executor.execute(request()) } }

                renders.get() shouldBe 2
                storedFills().shouldBeEmpty()
                pointers().shouldBeEmpty()
                tracker.retainedExecutions(workspaceId, 10).shouldBeEmpty()
            }
        }

    @Test
    fun `an empty result is a complete fill and is reused`() =
        runBlocking<Unit> {
            harness(sql = "SELECT 1 AS n WHERE 1 = 0").use { h ->
                h.executor.execute(request())
                val second = h.executor.execute(request())

                renders.get() shouldBe 1
                h.emitter.allOf<DataReady>().map { it.totalRows } shouldContainExactly listOf(0L, 0L)
                store
                    .describe(second.resultRef.shouldNotBeNull())
                    .shouldNotBeNull()
                    .firstPage
                    .shouldBeEmpty()
            }
        }

    @Test
    fun `one fill is one charge however many runs it serves`() =
        runBlocking<Unit> {
            harness().use { h ->
                val first = h.executor.execute(request())
                repeat(3) { h.executor.execute(request()) }

                tracker.retainedExecutions(workspaceId, 10) shouldContainExactly listOf(first.resultRef.shouldNotBeNull().contentId)
                tracker.referenceOf(workspaceId, first.resultRef.contentId) shouldBe first.resultRef
            }
        }

    @Test
    fun `without a granting policy every run computes and owns its result`() =
        runBlocking<Unit> {
            policy.granting = false
            harness().use { h ->
                val results = List(2) { h.executor.execute(request()) }

                renders.get() shouldBe 2
                results.forEach { it.resultRef shouldBe ResultReference.ExecutionSpecific(it.executionId) }
            }
            harness(sharing = ResultSharing.NONE).use { h ->
                val result = h.executor.execute(request())
                result.resultRef shouldBe ResultReference.ExecutionSpecific(result.executionId)
                bindings.bound.getValue(result.executionId).reference shouldBe result.resultRef
            }
            storedFills().shouldBeEmpty()
        }

    @Test
    fun `the stored header names no execution, no caller and no URL`() =
        runBlocking<Unit> {
            harness().use { h ->
                val result = h.executor.execute(request())

                val header = redis.opsForValue().get("${result.resultRef.shouldNotBeNull().locator}:meta").shouldNotBeNull()
                val tree = ExecutorJson.mapper.readTree(header)
                withClue(header) {
                    (tree["executionId"]?.takeUnless { it.isNull }).shouldBeNull()
                    listOf(result.executionId, userId).none { header.contains(it.toString()) } shouldBe true
                    header.contains("/executions/") shouldBe false
                    tree["fillId"].asText() shouldBe result.resultRef.contentId.toString()
                    tree["attemptId"].asText().length shouldBe 36
                    tree["generations"]["data"].asLong() shouldBe 1
                }
            }
        }

    @Test
    fun `an executor with a policy and no durable bindings does not start`() {
        shouldThrow<IllegalStateException> { harness(resultBindings = ResultBindings.EXECUTION_OWNED) }
    }

    private fun executionOf(h: ExecutorHarness): UUID =
        h.emitter.events
            .first()
            .executionId

    private fun storedFills(): List<String> =
        redis
            .keys("dp:cache:*:meta")
            .orEmpty()
            .map { it.removeSuffix(":meta") }

    private fun pointers(): Set<String> = redis.keys("dp:cache:*:current").orEmpty()

    private fun reuse(outcome: String): Double = meters.counter(ExecutorMetrics.RESULT_REUSE, "outcome", outcome).count()

    private fun request(
        cache: Boolean = true,
        pageRows: Int? = null,
    ): ExecuteRequest {
        val pipeline = ReuseFixtures.cachedPipeline(cache)
        return ExecuteRequest(
            pipelineId = pipelineId,
            pipelineVersion = 1,
            pipeline = pipeline,
            userId = userId,
            workspaceId = workspaceId,
            readOnly = true,
            resultPageRows = pageRows,
            resolvedResultRetention =
                retention.resolveForExecution(workspaceId, pipeline.name, "h-p", pipeline.settings.result, null),
        )
    }

    private fun harness(
        sql: String = """SELECT "X" AS n FROM SYSTEM_RANGE(1, $ROWS)""",
        resultStore: ResultStore = store,
        resultBindings: ResultBindings = bindings,
        sharing: ResultSharing = ResultSharing(policy, { ReuseFixtures.DEPENDENCIES }, index),
    ): ExecutorHarness {
        val templates = mockk<TemplateEngine>()
        every { templates.render(any(), any(), any()) } answers {
            renders.incrementAndGet()
            sql
        }
        return ExecutorHarness(
            templateEngine = templates,
            config = ExecutorConfig(result = config, executionTimeoutSeconds = Duration.ofMinutes(1).seconds),
            resultStore = resultStore,
            metrics = ExecutorMetrics(meters),
            resultRetentionPolicy = retention,
            resultBudgetTracker = tracker,
            resultBindings = resultBindings,
            resultSharing = sharing,
        )
    }

    private companion object {
        const val ROWS = 240L
    }
}
