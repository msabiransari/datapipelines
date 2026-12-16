package co.datapipelines.executor

import co.datapipelines.events.DataReady
import co.datapipelines.events.ExecutionAborted
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.dao.DataAccessResourceFailureException
import java.time.Duration
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

/**
 * #1289 A.2/A.3 — two application servers over one Postgres and one Redis: who computes, who waits, what a waiter is
 * given, and what each failure in between leaves behind. Computations are held by a latch, so every interleaving is
 * the test's own; the one wait on the clock is a lease of three one-second heartbeats running out.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Suppress("TooManyFunctions") // one test per interleaving
class ResultFillCoordinationIntegrationTest {
    private val policy = GrantingPolicy()
    private val installation = FillInstallation(policy)
    private val callers = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val open = mutableListOf<AutoCloseable>()

    @BeforeEach
    fun setUp() {
        installation.reset()
        policy.denied = emptySet()
        policy.decision = ResultAccessDecision.ALLOWED
        policy.generation = { 1L }
    }

    @AfterEach
    fun tearDown() = open.onEach { it.close() }.clear()

    @Test
    fun `callers on two servers share one computation, one charge, one dataset and one expiry`() =
        runBlocking<Unit> {
            val work = HeldComputation()
            val (a, b) = server(work) to server(work)
            val first = a.start(pageRows = 50)
            eventually(WAIT) { work.started.get() shouldBe 1 }
            val second = b.start(pageRows = 20)
            joined(second)
            installation.tracker.retainedExecutions(installation.workspaceId, 10).shouldBeEmpty()
            work.open()

            val results = listOf(first, second).map { it.await() }

            work.started.get() shouldBe 1
            results.map { it.executionId }.toSet() shouldHaveSize 2
            results.map { it.resultRef }.toSet() shouldHaveSize 1
            installation.storedFills() shouldHaveSize 1
            installation.attempts() shouldContainExactly listOf("SUCCEEDED")
            installation.tracker.retainedExecutions(installation.workspaceId, 10) shouldHaveSize 1
            val ready = listOf(a, b).map { it.emitter.allOf<DataReady>().single() }
            ready.map { it.rows.size } shouldContainExactly listOf(50, 20)
            ready.map { it.totalRows }.toSet() shouldBe setOf(HeldComputation.ROWS)
            ready.map { it.expiresAt }.toSet() shouldHaveSize 1
            ready.map { it.resultUrl }.toSet() shouldHaveSize 2
            results.forEach { installation.waiter(it.executionId) shouldBe "BOUND" }
            a.reuse(ExecutorMetrics.REUSE_MISS) shouldBe 1.0
            b.reuse(ExecutorMetrics.REUSE_JOINED) shouldBe 1.0
            b.emitter.types() shouldHaveSize 3
        }

    @Test
    fun `a joined request takes no capacity of its own, so a workspace with one slot serves both`() =
        runBlocking<Unit> {
            val one = WorkspaceResultBudget(maxBytes = 600_000_000, maxConcurrentFills = 1, maxResults = 1)
            val config = CONFIG.copy(result = ResultConfig(workspaceBudgets = mapOf(installation.workspaceId.toString() to one)))
            val work = HeldComputation()
            val (a, b) = server(work, config) to server(work, config)
            val first = a.start(config = config.result)
            eventually(WAIT) { work.started.get() shouldBe 1 }
            val second = b.start(config = config.result)
            joined(second)
            work.open()

            first.await().resultRef shouldBe second.await().resultRef
        }

    @Test
    fun `cancelling the execution that started the computation ends only that execution`() =
        runBlocking<Unit> {
            val work = HeldComputation()
            val (a, b) = server(work) to server(work)
            val first = a.start()
            eventually(WAIT) { work.started.get() shouldBe 1 }
            val second = b.start()
            joined(second)

            a.cancellations.cancel(first.id, AbortReason.CANCELLED) shouldBe true
            shouldThrow<ExecutionAbortedException> { first.await() }
            installation.waiter(first.id) shouldBe "CANCELLED"
            installation.status(first.id) shouldBe "ABORTED"
            work.open()

            second.await().status shouldBe ExecutionStatus.SUCCESS
            work.started.get() shouldBe 1
            installation.attempts() shouldContainExactly listOf("SUCCEEDED")
            a.emitter.allOf<ExecutionAborted>() shouldHaveSize 1
            // What the computation reported after its initiator had ended was told to nobody.
            a.emitter.events
                .last()
                .shouldBeInstanceOf<ExecutionAborted>()
        }

    @Test
    fun `a cancel flagged on another server ends the waiter there and nothing else`() =
        runBlocking<Unit> {
            val config = CONFIG.copy(cancelPollIntervalSeconds = 1)
            val work = HeldComputation()
            val (a, b) = server(work, config) to server(work, config)
            val first = a.start()
            eventually(WAIT) { work.started.get() shouldBe 1 }
            val second = b.start()
            joined(second)
            b.flags.request(second.id, AbortReason.CANCELLED, ttlSeconds = 60)

            shouldThrow<ExecutionAbortedException> { second.await() }
            work.open()
            first.await().status shouldBe ExecutionStatus.SUCCESS
        }

    @Test
    fun `the last one out stops the computation, and whoever asks next starts a new one`() =
        runBlocking<Unit> {
            val work = HeldComputation()
            val a = server(work)
            val only = a.start()
            eventually(WAIT) { work.started.get() shouldBe 1 }
            a.cancellations.cancel(only.id, AbortReason.CANCELLED)
            shouldThrow<ExecutionAbortedException> { only.await() }

            installation.attempts() shouldContainExactly listOf("FAILED")
            installation.strings("SELECT failure_code FROM result_fill_attempts") shouldContainExactly
                listOf("result.storage_unavailable:abandoned")
            val next = a.start()
            work.open()
            next.await().status shouldBe ExecutionStatus.SUCCESS
            installation.attempts() shouldContainExactly listOf("FAILED", "SUCCEEDED")
            eventually(WAIT) { installation.storedFills() shouldHaveSize 1 }
        }

    @Test
    fun `a waiter whose access was withdrawn while it waited is refused, and the others are served`() =
        runBlocking<Unit> {
            val work = HeldComputation()
            val (a, b) = server(work) to server(work)
            val first = a.start()
            eventually(WAIT) { work.started.get() shouldBe 1 }
            val second = b.start()
            joined(second)
            policy.denied = setOf(second.id)
            work.open()

            first.await().status shouldBe ExecutionStatus.SUCCESS
            val refused = shouldThrow<DatapipelinesException> { second.await() }
            refused.details["reason"] shouldBe "grant_withdrawn"
            installation.waiter(second.id) shouldBe "FAILED"
            b.bindings.locate(second.id).shouldBeInstanceOf<ResultLocation.Admitted>()
            b.emitter.allOf<DataReady>().shouldBeEmpty()
        }

    @Test
    fun `when nobody who waits may read it, the computed result never becomes visible`() =
        runBlocking<Unit> {
            val work = HeldComputation()
            val a = server(work)
            val only = a.start()
            eventually(WAIT) { work.started.get() shouldBe 1 }
            policy.decision = ResultAccessDecision.DENIED
            work.open()

            shouldThrow<DatapipelinesException> { only.await() }.details["reason"] shouldBe "grant_withdrawn"
            installation.pointers().shouldBeEmpty()
            installation.attempts() shouldContainExactly listOf("FAILED")
            eventually(WAIT) { installation.storedFills().shouldBeEmpty() }
        }

    @Test
    fun `one failure is every waiter's failure, with the same code and nothing of its text`() =
        runBlocking<Unit> {
            val tiny = CONFIG.copy(result = ResultConfig(maxSizeBytes = 100))
            val cases =
                mapOf(
                    PipelineErrorCodes.Result.TOO_LARGE to (tiny to HeldComputation()),
                    PipelineErrorCodes.Node.QUERY_EXECUTION_FAILED to (CONFIG to HeldComputation("SELECT * FROM secret_table_name")),
                )
            cases.forEach { (code, case) ->
                withClue(code) {
                    val (config, work) = case
                    val (a, b) = server(work, config) to server(work, config)
                    val first = a.start(config = config.result)
                    eventually(WAIT) { work.started.get() shouldBe 1 }
                    val second = b.start(config = config.result)
                    joined(second)
                    work.open()

                    shouldThrow<PipelineExecutionFailed> { first.await() }.errorCode shouldBe code
                    val told = shouldThrow<DatapipelinesException> { second.await() }
                    told.code shouldBe code
                    (told.message.orEmpty() + told.details).contains("secret_table_name") shouldBe false
                    listOf(first, second).forEach {
                        installation.status(it.id) shouldBe "FAILED"
                        installation.strings(
                            "SELECT error_json->>'code' FROM pipeline_executions WHERE execution_id = '${it.id}'",
                        ) shouldContainExactly listOf(code)
                    }
                }
            }
        }

    @Test
    fun `a lost producer is replaced once by a server that still waits, and its late result changes nothing`() =
        runBlocking<Unit> {
            val (lost, again) = HeldComputation() to HeldComputation("SELECT 7 AS n")
            val (a, b) = server(lost) to server(again)
            val first = a.start()
            eventually(WAIT) { lost.started.get() shouldBe 1 }
            val second = b.start()
            joined(second)
            // Only the second server is left to continue: the first one's caller gave up, its computation did not.
            a.cancellations.cancel(first.id, AbortReason.CANCELLED)
            shouldThrow<ExecutionAbortedException> { first.await() }
            // Another owner and no lease: what the row looks like once its producer is gone for three heartbeats.
            installation.sql("UPDATE result_fill_attempts SET owner_id = gen_random_uuid(), lease_until = clock_timestamp()")
            eventually(WAIT) { again.started.get() shouldBe 1 }
            installation.attempts() shouldContainExactly listOf("SUPERSEDED", "PRODUCING")
            lost.open()
            again.open()

            val served = second.await()
            b.emitter
                .allOf<DataReady>()
                .single()
                .totalRows shouldBe 1
            installation.attempts() shouldContainExactly listOf("SUPERSEDED", "SUCCEEDED")
            eventually(WAIT) { installation.storedFills() shouldContainExactly listOf(served.resultRef.shouldNotBeNull().locator) }
        }

    @Test
    fun `the second loss of a producer ends the attempt for everyone instead of a third computation`() =
        runBlocking<Unit> {
            val work = HeldComputation()
            val a = server(work)
            val only = a.start()
            eventually(WAIT) { work.started.get() shouldBe 1 }
            expireProducer()
            eventually(WAIT) { work.started.get() shouldBe 2 }
            expireProducer()

            val refused = shouldThrow<DatapipelinesException> { only.await() }
            refused.code shouldBe PipelineErrorCodes.Result.STORAGE_UNAVAILABLE
            refused.details["reason"] shouldBe "attempt_unconfirmed"
            work.open()
            work.started.get() shouldBe 2
            installation.attempts() shouldContainExactly listOf("SUPERSEDED", "FAILED")
        }

    @Test
    fun `a producer that died after its fill became visible is settled from that fill's manifest, pointer or not`() =
        runBlocking<Unit> {
            val work = HeldComputation()
            val (a, b) = server(work) to server(work)
            a.start()
            eventually(WAIT) { work.started.get() shouldBe 1 }
            val second = b.start()
            joined(second)
            a.index.afterPublish = {
                installation.redis.delete(ResultReference.currentPointer(it.digest))
                a.crash()
                throw DataAccessResourceFailureException("gone")
            }
            work.open()

            second.await().resultRef.shouldNotBeNull()
            work.started.get() shouldBe 1
            installation.attempts() shouldContainExactly listOf("SUCCEEDED")
        }

    @Test
    fun `a producer that died before its fill became visible leaves no winner and no second computation`() =
        runBlocking<Unit> {
            val work = HeldComputation()
            val (a, b) = server(work) to server(work)
            a.start()
            eventually(WAIT) { work.started.get() shouldBe 1 }
            val second = b.start()
            joined(second)
            a.index.beforePublish = {
                a.crash()
                throw DataAccessResourceFailureException("gone")
            }
            work.open()

            shouldThrow<DatapipelinesException> { second.await() }.details["reason"] shouldBe "attempt_unconfirmed"
            work.started.get() shouldBe 1
            installation.attempts() shouldContainExactly listOf("FAILED")
        }

    @Test
    fun `an invalidation during the computation starts it over once, and one after it leaves bound pages alone`() =
        runBlocking<Unit> {
            val work = HeldComputation()
            val a = server(work)
            val running = a.start()
            eventually(WAIT) { work.started.get() shouldBe 1 }
            a.coordinator.invalidate(SCOPE, expectedGeneration = 1) shouldBe 2
            a.coordinator.invalidate(SCOPE, expectedGeneration = 1) shouldBe 2
            work.open()

            val bound = running.await()
            work.started.get() shouldBe 2
            installation.attempts() shouldContainExactly listOf("SUPERSEDED", "SUCCEEDED")

            a.coordinator.invalidate(SCOPE, expectedGeneration = 2) shouldBe 3
            installation.pointers().shouldBeEmpty()
            val fresh = a.start().await()
            fresh.resultRef shouldNotBe bound.resultRef
            work.started.get() shouldBe 3
            a.results
                .page(bound.executionId, reader(), 200, 50)
                .shouldNotBeNull()
                .rows shouldHaveSize 40
        }

    @Test
    fun `a waiter that looks after the slot moved on gets the result it was assigned, not the one the slot names`() =
        runBlocking<Unit> {
            val work = HeldComputation()
            val view = PausableDatabase()
            val a = server(work)
            val b = installation.instance({ "SELECT 7 AS n" }, CONFIG, database = view.jdbc).also(open::add)
            val first = a.start()
            eventually(WAIT) { work.started.get() shouldBe 1 }
            val second = b.start()
            joined(second)
            view.pause()
            work.open()
            val assigned = first.await()
            a.coordinator.invalidate(SCOPE, expectedGeneration = 1) shouldBe 2
            val replacement = a.start().await()
            replacement.resultRef shouldNotBe assigned.resultRef
            view.resume()

            second.await().resultRef shouldBe assigned.resultRef
            installation.strings("SELECT count(DISTINCT digest)::text FROM result_fill_attempts") shouldContainExactly listOf("1")
        }

    @Test
    fun `a decision for a parent leaves no row behind when it is warm, and its one record goes when it is cold`() =
        runBlocking<Unit> {
            val a = server(HeldComputation().also { it.open() })
            val donor = a.start().await()
            val parent = UUID.randomUUID()
            installation.executions.create(
                requireNotNull(installation.executions.findById(installation.workspaceId, donor.executionId))
                    .copy(executionId = parent, rootExecutionId = parent, status = ExecutionStatus.RUNNING, completedAt = null),
            )
            var computed = 0

            suspend fun decide(generation: Long): ResultResolution {
                policy.generation = { generation }
                val plan = planFor()
                return a.coordinator.resolve(
                    ResultFillRequest(
                        parent,
                        null,
                        plan,
                        ResultCallerMode.ParentDecision,
                        Duration.ofSeconds(20),
                        { plan },
                        { true },
                    ) { work ->
                        computed++
                        val view = a.write(work)
                        work.publish(view)
                    },
                    firstPageRows = 5,
                )
            }

            listOf(1, 1).forEachIndexed { round, expected ->
                val ready = decide(generation = 2).shouldBeInstanceOf<ResultResolution.Ready>()
                withClue("round $round") {
                    ready.firstPage.firstPage shouldHaveSize 5
                    computed shouldBe expected
                    installation.waiter(parent).shouldBeNull()
                }
            }
        }

    // ------------------------------------------------------------ helpers

    private fun planFor(): ReusePlan {
        val request = installation.request()
        val context =
            RunContext.create(
                co.datapipelines.pipeline.OrgContext.DEFAULTS,
                request.pipeline,
                request.parameters,
                UUID.randomUUID(),
                java.time.Instant.now(),
            )
        val ready =
            open
                .filterIsInstance<FillInstance>()
                .first()
                .guard
                .requireReady()
        return ResultReusePlanner(ResultSharing(policy, { ReuseFixtures.DEPENDENCIES }))
            .plan(request, context, request.resolvedResultRetention, ready)
            .shouldNotBeNull()
    }

    private suspend fun FillInstance.write(work: FillWork): StoredResultView {
        store.materializeFillRows(
            work.write,
            listOf(co.datapipelines.typesystem.ColumnSchema("n", co.datapipelines.typesystem.LogicalType.INTEGER)),
            (1..12).map { listOf<Any?>(it) }.asSequence(),
        )
        return store.verifyComplete(work.attempt.reference, 5).shouldNotBeNull()
    }

    private fun expireProducer() =
        installation.sql(
            "UPDATE result_fill_attempts SET owner_id = gen_random_uuid(), lease_until = clock_timestamp() WHERE state = 'PRODUCING'",
        )

    private fun server(
        work: () -> String,
        config: ExecutorConfig = CONFIG,
    ): FillInstance = installation.instance(work, config).also(open::add)

    /** One call in progress, known by the id its row has. */
    private class Call(
        val id: UUID,
        private val result: Deferred<ExecutionResult>,
    ) {
        suspend fun await(): ExecutionResult = result.await()
    }

    private fun FillInstance.start(
        pageRows: Int? = null,
        config: ResultConfig = ResultConfig(),
    ): Call {
        val request = installation.request(pageRows = pageRows, config = config)
        return Call(requireNotNull(request.executionId), callers.async { executor.execute(request) })
    }

    private suspend fun joined(call: Call) = eventually(WAIT) { installation.waiter(call.id) shouldBe "WAITING" }

    private fun reader() = ResultReader(installation.userId, installation.workspaceId, ResultReader.REST)

    private companion object {
        val CONFIG = ExecutorConfig(executionTimeoutSeconds = 60, heartbeatSeconds = 1)
        val WAIT = 15.seconds
        val SCOPE =
            ResultCacheScope(UUID.fromString("22222222-2222-2222-2222-222222222222"), mapOf("tenant" to "tenant-1"))
    }
}
