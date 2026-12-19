package co.datapipelines.executor

import co.datapipelines.events.DataReady
import co.datapipelines.events.NodeFailed
import co.datapipelines.events.PipelineCompleted
import co.datapipelines.events.PipelineFailed
import co.datapipelines.events.SseEventType
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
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
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.seconds

/**
 * The executor's half of #1288 over real Redis and a real scratch database: what is computed, what is bound, what is
 * announced and in which order, and what a failure in between leaves behind. [renders] counts computations: the
 * node's SQL is rendered once per run of the node and never on a hit.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Suppress("TooManyFunctions") // one test per reuse, staging, activation, retry and sanitization contract
class ResultReuseExecutionIntegrationTest {
    private val now = AtomicReference(Instant.now())
    private val clock =
        object : Clock() {
            override fun getZone(): ZoneId = ZoneOffset.UTC

            override fun withZone(zone: ZoneId?): Clock = this

            override fun instant(): Instant = now.get()
        }
    private val policy = GrantingPolicy()
    private val installation = FillInstallation(policy, clock)
    private val redis = installation.redis
    private val tracker = installation.tracker
    private val workspaceId get() = installation.workspaceId
    private val renders = AtomicInteger()
    private val meters = SimpleMeterRegistry()
    private val config = ResultConfig()
    private val store = installation.store(config)

    @BeforeEach
    fun setUp() {
        installation.reset()
        now.set(Instant.now())
        renders.set(0)
        meters.clear()
        policy.principal = "principal-1"
        policy.tenant = "tenant-1"
        policy.contextRevision = "1"
        policy.decision = ResultAccessDecision.ALLOWED
        policy.granting = true
        policy.generation = { 1L }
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
                h.bindings.bound.values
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
                installation.sql("UPDATE result_fill_attempts SET expires_at = clock_timestamp() + INTERVAL '900 milliseconds'")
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
                refused.details["reason"] shouldBe "generation_churn"
                renders.get() shouldBe 2
                h.bindings.bound.isEmpty() shouldBe true
                installation.attempts() shouldContainExactly listOf("SUPERSEDED", "FAILED")
                h.emitter.count(SseEventType.DATA_READY) shouldBe 0
                // The waiter can observe the committed failure while the producer still deletes the staged bytes.
                eventually {
                    storedFills().shouldBeEmpty()
                    tracker.retainedExecutions(workspaceId, 10).shouldBeEmpty()
                }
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
                        installation.reset()
                        harness().use { h ->
                            h.bindings.accepts = failure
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
                        // The shared computation succeeded and is recorded before anyone is bound; this run alone failed.
                        storedFills() shouldHaveSize if (cache) 1 else 0
                        pointers() shouldHaveSize if (cache) 1 else 0
                    }
                }
            }
        }

    @Test
    fun `the binding is committed before the success event and before the URL`() =
        runBlocking<Unit> {
            harness().use { h ->
                var announcedAtBinding: Int? = null
                h.bindings.accepts = {
                    announcedAtBinding = h.emitter.count(SseEventType.PIPELINE_COMPLETED) + h.emitter.count(SseEventType.DATA_READY)
                    true
                }
                val result = h.executor.execute(request())

                announcedAtBinding shouldBe 0
                val success = h.bindings.successes.getValue(result.executionId)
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
                h.bindings.accepts = {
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
                h.bindings.accepts = { false }
                shouldThrowAny { h.executor.execute(request()) }

                store.describe(first.resultRef.shouldNotBeNull()).shouldNotBeNull().totalRows shouldBe ROWS
                tracker.retainedExecutions(workspaceId, 10) shouldContainExactly listOf(first.resultRef.contentId)
            }
        }

    @Test
    fun `a lookup that cannot be read computes the run's own result`() =
        runBlocking<Unit> {
            harness().use { h ->
                h.guard.failing = true
                val result = h.executor.execute(request())

                result.resultRef shouldBe ResultReference.ExecutionSpecific(result.executionId)
                storedFills().shouldBeEmpty()
                reuse(ExecutorMetrics.REUSE_LOOKUP_FAILED) shouldBe 1.0
            }
        }

    @Test
    fun `a fill whose publication cannot be proven serves nobody, not even the run that computed it`() =
        runBlocking<Unit> {
            harness().use { h ->
                h.index.failPublish = true
                val refused = shouldThrow<DatapipelinesException> { h.executor.execute(request()) }

                refused.code shouldBe PipelineErrorCodes.Result.STORAGE_UNAVAILABLE
                refused.details["reason"] shouldBe "attempt_unconfirmed"
                h.bindings.bound.isEmpty() shouldBe true
                pointers().shouldBeEmpty()
                eventually { storedFills().shouldBeEmpty() }
                eventually { tracker.retainedExecutions(workspaceId, 10).shouldBeEmpty() }

                h.index.failPublish = false
                h.executor.execute(request())
                renders.get() shouldBe 2
                installation.attempts() shouldContainExactly listOf("FAILED", "SUCCEEDED")
            }
        }

    @Test
    fun `an over-sized result is stored for nobody and the next run computes again`() =
        runBlocking<Unit> {
            val small = config.copy(maxSizeBytes = 100)
            val tiny = installation.store(small)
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
            installation.attempts().shouldBeEmpty()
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
                    listOf(result.executionId, installation.userId).none { header.contains(it.toString()) } shouldBe true
                    header.contains("/executions/") shouldBe false
                    tree["fillId"].asText() shouldBe result.resultRef.contentId.toString()
                    tree["attemptId"].asText().length shouldBe 36
                    tree["generations"]["data"].asLong() shouldBe 1
                }
            }
        }

    @Test
    fun `an executor with a policy and without durable bindings or a coordinator does not start`() {
        shouldThrow<IllegalStateException> { harness(resultBindings = ResultBindings.EXECUTION_OWNED) }
        shouldThrow<IllegalStateException> {
            ExecutorHarness(
                mockk(),
                resultBindings = mockk(),
                resultSharing = ResultSharing(policy, { ReuseFixtures.DEPENDENCIES }, fills = null),
            )
        }
    }

    @Test
    fun `content damaged before its publication is refused and cleaned up with zero bindings or pointer`() =
        runBlocking<Unit> {
            harness().use { h ->
                h.index.beforePublish = { redis.opsForList().rightPop("${it.reference.locator}:rows") }
                val refused = shouldThrow<DatapipelinesException> { h.executor.execute(request()) }
                refused.code shouldBe PipelineErrorCodes.Result.STORAGE_UNAVAILABLE
                refused.details["reason"] shouldBe "content_unreadable"
                h.bindings.bound.isEmpty() shouldBe true
                pointers().shouldBeEmpty()
                eventually { storedFills().shouldBeEmpty() }
                eventually { tracker.retainedExecutions(workspaceId, 10).shouldBeEmpty() }
                h.emitter.count(SseEventType.DATA_READY) shouldBe 0
            }
        }

    @Test
    fun `a run whose binding is refused fails alone and leaves the recorded fill to the next one`() =
        runBlocking<Unit> {
            harness().use { h ->
                var attemptsDuringBind = emptyList<String>()
                h.bindings.accepts = {
                    attemptsDuringBind = installation.attempts()
                    false
                }
                val refused = shouldThrow<DatapipelinesException> { h.executor.execute(request()) }
                refused.code shouldBe PipelineErrorCodes.Result.STORAGE_UNAVAILABLE
                refused.details["reason"] shouldBe "binding_unconfirmed"
                attemptsDuringBind shouldContainExactly listOf("SUCCEEDED")
                h.bindings.bound.isEmpty() shouldBe true
                h.emitter.count(SseEventType.DATA_READY) shouldBe 0

                h.bindings.accepts = { true }
                h.executor.execute(request())
                renders.get() shouldBe 1
            }
        }

    @Test
    fun `a lost publication ack is settled from the fill's own manifest before anyone is bound`() =
        runBlocking<Unit> {
            harness().use { h ->
                h.index.failPublishAfterApply = true
                var attemptsDuringBind = emptyList<String>()
                h.bindings.accepts = {
                    attemptsDuringBind = installation.attempts()
                    true
                }
                val producer = h.executor.execute(request())
                attemptsDuringBind shouldContainExactly listOf("SUCCEEDED")
                pointers() shouldHaveSize 1

                val consumer = h.executor.execute(request())
                renders.get() shouldBe 1
                consumer.resultRef shouldBe producer.resultRef
                store.describe(producer.resultRef.shouldNotBeNull()).shouldNotBeNull().totalRows shouldBe ROWS
                tracker.retainedExecutions(workspaceId, 10) shouldContainExactly listOf(producer.resultRef.contentId)
            }
        }

    @Test
    fun `generation movement under unchanged authority binds generation 2 consistently and drops generation 1`() =
        runBlocking<Unit> {
            val looks = AtomicInteger()
            policy.generation = { if (looks.incrementAndGet() == 1) 1L else 2L }
            harness().use { h ->
                val result = h.executor.execute(request())
                val ref = result.resultRef.shouldBeInstanceOf<ResultReference.Reusable>()
                val binding = h.bindings.bound.getValue(result.executionId)
                val header = ExecutorJson.mapper.readTree(redis.opsForValue().get("${ref.locator}:meta").shouldNotBeNull())

                binding.reference shouldBe ref
                binding.pins.scope shouldBe mapOf("tenant" to "tenant-1")
                binding.pins.revisions shouldBe mapOf("context" to "1")
                binding.pins.policyGranted shouldBe true
                header["generations"]["data"].asLong() shouldBe 2L
                storedFills() shouldContainExactly listOf(ref.locator)
                tracker.retainedExecutions(workspaceId, 10) shouldContainExactly listOf(ref.contentId)
            }
        }

    @Test
    fun `generation movement alongside changed or withdrawn authority refuses immediately without binding`() =
        runBlocking<Unit> {
            val mutations =
                listOf<Pair<String, () -> Unit>>(
                    "tenant" to { policy.tenant = "tenant-2" },
                    "context_revision" to { policy.contextRevision = "2" },
                    "granting_revoked" to { policy.granting = false },
                )
            mutations.forEach { (what, mutate) ->
                withClue(what) {
                    setUp()
                    val looks = AtomicInteger()
                    policy.generation = {
                        if (looks.incrementAndGet() == 1) {
                            1L
                        } else {
                            mutate()
                            2L
                        }
                    }
                    harness().use { h ->
                        val refused = shouldThrow<DatapipelinesException> { h.executor.execute(request()) }
                        refused.code shouldBe PipelineErrorCodes.Result.STORAGE_UNAVAILABLE
                        refused.details["reason"] shouldBe "grant_withdrawn"
                        h.bindings.bound.isEmpty() shouldBe true
                        h.emitter.count(SseEventType.DATA_READY) shouldBe 0
                    }
                }
            }
        }

    @Test
    fun `retry hit after attempt 0 ran nodes preserves truthful node history while a pure hit emits three events`() =
        runBlocking<Unit> {
            harness().use { h ->
                // Pre-populate generation 2 so attempt 1 finds a published fill after attempt 0 computes generation 1.
                policy.generation = { 2L }
                val seed = h.executor.execute(request())
                renders.set(0)

                val looks = AtomicInteger()
                policy.generation = { if (looks.incrementAndGet() == 1) 1L else 2L }
                val retryHit = h.executor.execute(request())
                val retryEvents = h.emitter.events.filter { it.executionId == retryHit.executionId }
                val retryCompleted = retryEvents.filterIsInstance<PipelineCompleted>().single()

                retryHit.resultRef shouldBe seed.resultRef
                retryEvents.map { it.type } shouldContain SseEventType.NODE_STARTED
                retryEvents.map { it.type } shouldContain SseEventType.NODE_COMPLETED
                retryCompleted.nodeStats shouldHaveSize 1

                policy.generation = { 2L }
                val pureHit = h.executor.execute(request())
                val pureEvents = h.emitter.events.filter { it.executionId == pureHit.executionId }
                pureEvents.map { it.type } shouldContainExactly
                    listOf(SseEventType.EXECUTION_STARTED, SseEventType.PIPELINE_COMPLETED, SseEventType.DATA_READY)
                pureEvents
                    .filterIsInstance<PipelineCompleted>()
                    .single()
                    .nodeStats
                    .shouldBeEmpty()
            }
        }

    @Test
    fun `storage failures at budget, write and node boundaries are cause-less and hide private locators under full error detail`() =
        runBlocking<Unit> {
            val diag = "ERR upstream-redis-diag host=10.0.0.9:6379 key=dp:cache:{deadbeef}:fill-1"
            val badTracker =
                object : ResultBudgetTracker by tracker {
                    override fun reserve(
                        workspaceId: UUID,
                        executionId: UUID,
                        reservedBytes: Long,
                        budget: WorkspaceResultBudget,
                        leaseExpiresAt: Instant,
                    ): BudgetReservationOutcome = throw DataAccessResourceFailureException(diag)
                }
            harness(errorDetail = ErrorDetail.FULL, budgetTracker = badTracker).use { h ->
                val err = shouldThrow<DatapipelinesException> { h.executor.execute(request()) }
                err.code shouldBe PipelineErrorCodes.Result.STORAGE_UNAVAILABLE
                err.cause.shouldBeNull()
                val failed = h.emitter.allOf<PipelineFailed>().single()
                failed.error.exception.shouldBeNull()
                val serialized = ExecutorJson.write(failed.error)
                listOf("upstream-redis-diag", "10.0.0.9", "dp:cache").forEach { serialized shouldNotContain it }
            }

            val badStore =
                object : ResultStore by store {
                    override suspend fun materializeFill(
                        fill: ReusableFillWrite,
                        resultSet: java.sql.ResultSet,
                        sourceDialect: co.datapipelines.typesystem.Dialect,
                        observer: OperationObserver,
                    ): StoredResult = throw DataAccessResourceFailureException(diag)
                }
            harness(errorDetail = ErrorDetail.FULL, resultStore = badStore).use { h ->
                val err = shouldThrow<PipelineExecutionFailed> { h.executor.execute(request()) }
                err.errorCode shouldBe PipelineErrorCodes.Result.STORAGE_UNAVAILABLE
                err.cause.shouldBeNull()
                val nodeFailed = h.emitter.allOf<NodeFailed>().single()
                val pipeFailed = h.emitter.allOf<PipelineFailed>().single()
                nodeFailed.error.exception.shouldBeNull()
                pipeFailed.error.exception.shouldBeNull()
                val serialized = ExecutorJson.write(nodeFailed.error) + ExecutorJson.write(pipeFailed.error)
                listOf("upstream-redis-diag", "10.0.0.9", "dp:cache").forEach { serialized shouldNotContain it }
            }
        }

    @Test
    fun `a fill that vanished after its success is recomputed once as a miss`() =
        runBlocking<Unit> {
            harness().use { h ->
                val first = h.executor.execute(request())
                val lost = first.resultRef.shouldBeInstanceOf<ResultReference.Reusable>()
                redis.delete(listOf("${lost.locator}:meta", "${lost.locator}:rows"))

                val second = h.executor.execute(request())

                val secondRef = second.resultRef.shouldBeInstanceOf<ResultReference.Reusable>()
                secondRef shouldNotBe lost
                renders.get() shouldBe 2
                h.bindings.bound
                    .getValue(second.executionId)
                    .reference shouldBe secondRef
                reuse(ExecutorMetrics.REUSE_GENERATION_CONFLICT) shouldBe 0.0
            }
        }

    @Test
    fun `a fill that lost rows is a miss, and one with a damaged header is refused and never served short`() =
        runBlocking<Unit> {
            harness().use { h ->
                val short =
                    h.executor
                        .execute(request())
                        .resultRef
                        .shouldBeInstanceOf<ResultReference.Reusable>()
                redis.opsForList().rightPush("${short.locator}:rows", "[1]")

                val whole =
                    h.executor
                        .execute(request())
                        .resultRef
                        .shouldBeInstanceOf<ResultReference.Reusable>()
                whole shouldNotBe short
                renders.get() shouldBe 2

                redis.opsForValue().set("${whole.locator}:meta", "{damaged")
                val refused = shouldThrow<DatapipelinesException> { h.executor.execute(request()) }
                refused.code shouldBe PipelineErrorCodes.Result.STORAGE_UNAVAILABLE
                refused.details["reason"] shouldBe "content_unreadable"
                renders.get() shouldBe 2
            }
        }

    /** The computation ends on its own after its runs are answered; what it leaves behind is looked at until it has. */
    private suspend fun eventually(check: () -> Unit) =
        io.kotest.assertions.nondeterministic
            .eventually(5.seconds) { check() }

    private fun storedFills(): List<String> = installation.storedFills()

    private fun pointers(): Set<String> = installation.pointers()

    private fun reuse(outcome: String): Double = meters.counter(ExecutorMetrics.RESULT_REUSE, "outcome", outcome).count()

    private fun request(
        cache: Boolean = true,
        pageRows: Int? = null,
    ): ExecuteRequest = installation.request(cache, pageRows)

    private fun harness(
        sql: String = """SELECT "X" AS n FROM SYSTEM_RANGE(1, $ROWS)""",
        resultStore: ResultStore = store,
        resultBindings: ResultBindings? = null,
        errorDetail: ErrorDetail = ErrorDetail.STRUCTURED,
        budgetTracker: ResultBudgetTracker = tracker,
    ): FillInstance =
        installation.instance(
            sql = {
                renders.incrementAndGet()
                sql
            },
            config = ExecutorConfig(result = config, executionTimeoutSeconds = 60, errorDetail = errorDetail),
            store = resultStore,
            meters = meters,
            budgetTracker = budgetTracker,
            resultBindings = resultBindings,
        )

    private companion object {
        const val ROWS = 240L
    }
}
