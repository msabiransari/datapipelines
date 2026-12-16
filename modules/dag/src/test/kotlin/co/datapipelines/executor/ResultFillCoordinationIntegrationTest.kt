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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.dao.DataAccessResourceFailureException
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

/**
 * #1289 A.2/A.3 — two application servers over one Postgres and one Redis: who computes, who waits, what a waiter is
 * given, and what each failure in between leaves behind. Computations are held by a latch, so every interleaving is
 * the test's own; the one wait on the clock is a lease of three one-second heartbeats running out.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Suppress("TooManyFunctions", "LargeClass") // one test per interleaving of one state machine, over one pair of stores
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

    // ------------------------------------------------------------ capacity of what was replaced (round 2, C1)

    @Test
    fun `a server takes over with one slot although the lost producer never gave its own back`() =
        runBlocking<Unit> {
            val (lost, again) = HeldComputation() to HeldComputation()
            val a = oneSlotServer(lost, installation.forgetfulBudget())
            val b = oneSlotServer(again)
            val first = a.start(config = ONE_SLOT.result)
            eventually(WAIT) { lost.started.get() shouldBe 1 }
            installation.storedFills().shouldBeEmpty()
            val second = b.start(config = ONE_SLOT.result)
            joined(second)
            a.cancellations.cancel(first.id, AbortReason.CANCELLED) shouldBe true
            shouldThrow<ExecutionAbortedException> { first.await() }

            expireProducer()
            again.open()

            second.await().status shouldBe ExecutionStatus.SUCCESS
            installation.attempts() shouldContainExactly listOf("SUPERSEDED", "SUCCEEDED")
            installation.tracker.retainedExecutions(installation.workspaceId, 10) shouldHaveSize 1
            lost.open()
        }

    @Test
    fun `a computation that starts over after an invalidation finds its one slot free`() =
        runBlocking<Unit> {
            val work = HeldComputation()
            val a = oneSlotServer(work, installation.forgetfulBudget())
            val running = a.start(config = ONE_SLOT.result)
            eventually(WAIT) { work.started.get() shouldBe 1 }
            a.coordinator.invalidate(SCOPE, expectedGeneration = 1) shouldBe 2
            work.open()

            running.await().status shouldBe ExecutionStatus.SUCCESS
            work.started.get() shouldBe 2
            installation.attempts() shouldContainExactly listOf("SUPERSEDED", "SUCCEEDED")
            installation.tracker.retainedExecutions(installation.workspaceId, 10) shouldHaveSize 1
        }

    @Test
    fun `a caller that arrives after an invalidation replaces the running computation and takes its one slot`() =
        runBlocking<Unit> {
            val (old, new) = HeldComputation() to HeldComputation("SELECT 7 AS n")
            val a = oneSlotServer(old, installation.forgetfulBudget())
            val b = oneSlotServer(new)
            val first = a.start(config = ONE_SLOT.result)
            eventually(WAIT) { old.started.get() shouldBe 1 }
            b.coordinator.invalidate(SCOPE, expectedGeneration = 1) shouldBe 2
            new.open()
            val second = b.start(config = ONE_SLOT.result)

            second.await().resultRef shouldBe first.await().resultRef
            installation.attempts() shouldContainExactly listOf("SUPERSEDED", "SUCCEEDED")
            installation.tracker.retainedExecutions(installation.workspaceId, 10) shouldHaveSize 1
            old.open()
        }

    @Test
    fun `a lost rejoin waiter leaves the competing attempt for the next caller to replace`() {
        runBlocking {
            withStaleRejoin { rejoin ->
                rejoin.resolve {
                    rejoin.server.coordinator.leave(rejoin.executionId, ResultWaiterState.CANCELLED, null)
                    rejoin.plan
                } shouldBe ResultResolution.Failed(ResultFailure.UNCONFIRMED)
                val afterLostRejoin =
                    rejoin.server.repository
                        .attempt(rejoin.staleAttempt)
                        .shouldNotBeNull()

                rejoin.server.executor
                    .execute(installation.request(config = REJOIN_SLOT.result))
                    .status shouldBe ExecutionStatus.SUCCESS
                afterLostRejoin.state shouldBe FillAttemptState.PRODUCING
                installation.waiter(rejoin.executionId) shouldBe "CANCELLED"
                rejoin.server.repository
                    .attempt(rejoin.staleAttempt)
                    .shouldNotBeNull()
                    .state shouldBe FillAttemptState.FAILED
            }
        }
    }

    @Test
    fun `cancellation after a rejoin commits still frees the fenced attempt's one slot`() {
        runBlocking {
            withStaleRejoin { rejoin ->
                val withdrawing =
                    callers.async {
                        rejoin.resolve {
                            val job = currentCoroutineContext().job
                            rejoin.database.afterCommit = {
                                rejoin.database.afterCommit = null
                                job.cancel()
                            }
                            rejoin.plan
                        }
                    }
                shouldThrow<CancellationException> { withdrawing.await() }
                rejoin.server.repository
                    .attempt(rejoin.staleAttempt)
                    .shouldNotBeNull()
                    .state shouldBe FillAttemptState.FAILED
                // A real execution leaves on cancellation. A direct resolve caller owns that step.
                rejoin.server.coordinator.leave(rejoin.executionId, ResultWaiterState.CANCELLED, null)

                rejoin.server.executor
                    .execute(installation.request(config = REJOIN_SLOT.result))
                    .status shouldBe ExecutionStatus.SUCCESS
                installation.waiter(rejoin.executionId) shouldBe "CANCELLED"
            }
        }
    }

    @Test
    fun `execution admission frees a replaced fill even when its caller never enters the coordinator`() {
        runBlocking {
            withStaleRejoin { rejoin ->
                val original = installation.executions.findById(installation.workspaceId, rejoin.executionId).shouldNotBeNull()
                val id = UUID.randomUUID()
                ExecutionRepository(rejoin.database.jdbc).create(
                    original.copy(executionId = id, rootExecutionId = id),
                    admission = { rejoin.server.coordinator.admit(it, rejoin.plan, Duration.ofSeconds(45)) },
                )

                installation.waiter(id) shouldBe "WAITING"
                rejoin.server.repository
                    .attempt(rejoin.staleAttempt)
                    .shouldNotBeNull()
                    .state shouldBe FillAttemptState.FAILED
                eventually(WAIT) { inflightFills().shouldBeEmpty() }
                rejoin.server.coordinator.leave(id, ResultWaiterState.CANCELLED, null)
                rejoin.server.executor
                    .execute(installation.request(config = REJOIN_SLOT.result))
                    .status shouldBe ExecutionStatus.SUCCESS
            }
        }
    }

    @Test
    fun `bytes of a replaced computation that cannot be deleted stay charged until the cleanup deletes them`() =
        runBlocking<Unit> {
            val work = HeldComputation()
            val failing =
                object : ResultStore by installation.store() {
                    override fun discard(reference: ResultReference): Unit = throw DataAccessResourceFailureException("cache down")
                }
            val a = installation.instance(work, CONFIG, failing, executorBudget = installation.forgetfulBudget()).also(open::add)
            val running = a.start()
            eventually(WAIT) { work.started.get() shouldBe 1 }
            val replaced = installation.strings("SELECT fill_id::text FROM result_fill_attempts").single()
            a.coordinator.invalidate(SCOPE, expectedGeneration = 1) shouldBe 2
            work.open()

            running.await().status shouldBe ExecutionStatus.SUCCESS
            installation.tracker.isPendingDiscard(installation.workspaceId, UUID.fromString(replaced)) shouldBe true
            installation.tracker.retainedExecutions(installation.workspaceId, 10) shouldHaveSize 2
        }

    // ------------------------------------------------------------ a publication nobody confirmed yet (round 2, C2)

    @Test
    fun `a caller that meets an expired publication waits for its manifest, however late and however often it was retried`() =
        runBlocking<Unit> {
            val work = HeldComputation()
            val (settling, look) = CountDownLatch(1) to CountDownLatch(1)
            // Holds whoever settles the publication on this server, so the new caller is admitted before anyone has.
            val slow =
                object : ResultStore by installation.store() {
                    override fun verifyComplete(
                        reference: ResultReference,
                        firstPageRows: Int?,
                    ): StoredResultView? {
                        settling.countDown()
                        look.awaitOpen()
                        return installation.store().verifyComplete(reference, firstPageRows)
                    }
                }
            val a = server(work)
            val b = installation.instance(work, CONFIG, slow).also(open::add)
            a.start()
            eventually(WAIT) { work.started.get() shouldBe 1 }
            val waiting = b.start()
            joined(waiting)
            val visible = CountDownLatch(1)
            a.index.afterPublish = {
                a.crash()
                visible.countDown()
                throw DataAccessResourceFailureException("gone")
            }
            work.open()
            visible.awaitOpen()
            installation.sql(
                "UPDATE result_fill_attempts SET retry_count = 1, lease_until = clock_timestamp() - INTERVAL '2 s', " +
                    "deadline = clock_timestamp() - INTERVAL '1 s'",
            ) shouldBe 1
            settling.awaitOpen()
            val late = b.start()
            joined(late)
            installation.attempts() shouldContainExactly listOf("PUBLISHING")
            look.countDown()

            val served = listOf(waiting, late).map { it.await().resultRef.shouldBeInstanceOf<ResultReference.Reusable>() }
            served.toSet() shouldHaveSize 1
            work.started.get() shouldBe 1
            installation.attempts() shouldContainExactly listOf("SUCCEEDED")
            b.reuse(ExecutorMetrics.REUSE_JOINED) shouldBe 2.0
        }

    @Test
    fun `a caller that asks after an invalidation lets the publication before it finish, and gets a result of its own`() =
        runBlocking<Unit> {
            val a = server({ "SELECT 11 AS n" })
            val b = server({ """SELECT "X" AS n FROM SYSTEM_RANGE(1, 5)""" })
            val (visible, confirm) = CountDownLatch(1) to CountDownLatch(1)
            a.index.afterPublish = {
                visible.countDown()
                confirm.awaitOpen()
            }
            val first = a.start()
            visible.awaitOpen()
            b.coordinator.invalidate(SCOPE, expectedGeneration = 1) shouldBe 2
            val second = b.start()
            joined(second)
            installation.attempts() shouldContainExactly listOf("PUBLISHING")
            confirm.countDown()

            val (before, after) = first.await() to second.await()
            before.resultRef.shouldBeInstanceOf<ResultReference.Reusable>()
            after.resultRef.shouldBeInstanceOf<ResultReference.Reusable>() shouldNotBe before.resultRef
            installation.attempts() shouldContainExactly listOf("SUCCEEDED", "SUCCEEDED")
            installation.strings("SELECT eviction_generation::text FROM result_fill_attempts ORDER BY fence") shouldContainExactly
                listOf("1", "2")
            installation.strings("SELECT retry_count::text FROM result_fill_attempts") shouldContainExactly listOf("0", "0")
            mapOf(before to 1, after to 5).forEach { (result, rows) ->
                b.results
                    .page(result.executionId, reader(), 0, 10)
                    .shouldNotBeNull()
                    .rows shouldHaveSize rows
            }
            // Counted once, for the place it got and not for the one it waited in.
            b.reuse(ExecutorMetrics.REUSE_MISS) shouldBe 1.0
            b.reuse(ExecutorMetrics.REUSE_JOINED) shouldBe 0.0
        }

    @Test
    fun `an invalidation right before a granted publication becomes visible does not take its waiters' result away`() =
        runBlocking<Unit> {
            val a = server({ "SELECT 11 AS n" })
            a.index.beforePublish = { a.coordinator.invalidate(SCOPE, expectedGeneration = 1) shouldBe 2 }
            val first = a.start()

            first.await().status shouldBe ExecutionStatus.SUCCESS
            installation.attempts() shouldContainExactly listOf("SUCCEEDED")
            a.index.beforePublish = { }
            a.start().await().resultRef shouldNotBe first.await().resultRef
        }

    @Test
    fun `a caller that asks after an invalidation settles a publication whose producer is gone, then computes its own`() =
        runBlocking<Unit> {
            val a = server({ "SELECT 11 AS n" })
            val b = server({ "SELECT 7 AS n" })
            val visible = CountDownLatch(1)
            a.index.afterPublish = {
                a.crash()
                visible.countDown()
                throw DataAccessResourceFailureException("gone")
            }
            a.start()
            visible.awaitOpen()
            b.coordinator.invalidate(SCOPE, expectedGeneration = 1) shouldBe 2
            val second = b.start()
            joined(second)
            installation.sql("UPDATE result_fill_attempts SET lease_until = clock_timestamp() WHERE state = 'PUBLISHING'")

            second.await().status shouldBe ExecutionStatus.SUCCESS
            installation.attempts() shouldContainExactly listOf("SUCCEEDED", "SUCCEEDED")
            installation.strings("SELECT eviction_generation::text FROM result_fill_attempts ORDER BY fence") shouldContainExactly
                listOf("1", "2")
        }

    // ------------------------------------------------------------ the lease before the work (round 2, C3)

    @Test
    fun `the lease is visible before the computation starts, however fast that is and however few threads there are`() =
        runBlocking<Unit> {
            listOf(FillInstance.THREADS, 1).forEach { threads ->
                withClue("$threads threads") {
                    installation.reset()
                    val events = CopyOnWriteArrayList<String>()
                    val leases = CopyOnWriteArrayList<Set<String>>()
                    val a =
                        installation
                            .instance({
                                leases += installation.redis.keys("dp:cache:*:lease").orEmpty()
                                events += "compute"
                                "SELECT 7 AS n"
                            }, CONFIG.copy(heartbeatSeconds = 10), threads = threads)
                            .also(open::add)
                    val leased = CopyOnWriteArrayList<String>()
                    a.index.onLease = {
                        leased += ResultReference.leaseKey(it.digest)
                        events += "lease"
                    }
                    a.index.beforePublish = { events += "publish" }

                    a.start().await().status shouldBe ExecutionStatus.SUCCESS

                    events.take(3) shouldContainExactly listOf("lease", "compute", "publish")
                    leases.single() shouldBe setOf(leased.first())
                    installation.attempts() shouldContainExactly listOf("SUCCEEDED")
                }
            }
        }

    // ------------------------------------------------------------ deadlines (round 2, C4)

    @Test
    fun `an execution that reaches its deadline while it waits has timed out, whichever timer notices first`() =
        runBlocking<Unit> {
            // The run's own timer starts after its admission. Behind a slow start the wait is over a second before that
            // timer fires, and the second caller meets a computation past its deadline; otherwise they race.
            listOf(0L, 1_000L).forEach { slowStart ->
                withClue("start delayed by $slowStart ms") {
                    installation.reset()
                    val short = CONFIG.copy(executionTimeoutSeconds = 2)
                    val work = HeldComputation()
                    val (a, b) = server(work, short) to server(work, short)
                    a.slowStartMs = slowStart
                    val first = a.start()
                    eventually(WAIT) { work.started.get() shouldBe 1 }
                    val second = b.start()
                    joined(second)

                    listOf(first, second).forEach { timedOut(it) }
                    work.open()
                }
            }
        }

    @Test
    fun `a computation that outlived its deadline without saying so ends as timed out for whoever still waits`() =
        runBlocking<Unit> {
            val work = HeldComputation()
            val a = server(work)
            val only = a.start()
            eventually(WAIT) { work.started.get() shouldBe 1 }
            installation.sql(
                "UPDATE result_fill_attempts SET owner_id = gen_random_uuid(), lease_until = clock_timestamp() - INTERVAL '2 s', " +
                    "deadline = clock_timestamp() - INTERVAL '1 s'",
            ) shouldBe 1

            shouldThrow<PipelineTimeoutException> { only.await() }
            installation.strings("SELECT failure_code FROM result_fill_attempts") shouldContainExactly
                listOf(PipelineErrorCodes.Execution.TIMEOUT)
            work.open()
        }

    @Test
    fun `a caller with a shorter wait than the computation is told that it is still pending`() =
        runBlocking<Unit> {
            val work = HeldComputation()
            val a = server(work)
            val first = a.start()
            eventually(WAIT) { work.started.get() shouldBe 1 }
            val parent = parentLike(first.id)
            val plan = planFor()

            val resolution =
                a.coordinator.resolve(
                    ResultFillRequest(parent, null, plan, ResultCallerMode.ParentDecision, Duration.ofMillis(80), { plan }, { true }) {
                        error("it joins the computation in progress")
                    },
                    firstPageRows = 5,
                )

            resolution shouldBe ResultResolution.Pending(parent)
            work.open()
            first.await().status shouldBe ExecutionStatus.SUCCESS
        }

    @Test
    fun `a decision for a parent leaves no row behind when it is warm, and its one record goes when it is cold`() =
        runBlocking<Unit> {
            val a = server(HeldComputation().also { it.open() })
            val donor = a.start().await()
            val parent = parentLike(donor.executionId)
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

    private suspend fun timedOut(call: Call) {
        val timeout = PipelineErrorCodes.Execution.TIMEOUT
        shouldThrow<PipelineTimeoutException> { call.await() }.code shouldBe timeout
        installation.status(call.id) shouldBe "FAILED"
        installation.waiter(call.id) shouldBe "FAILED"
        installation.strings("SELECT failure_code FROM result_waiters WHERE execution_id = '${call.id}'") shouldContainExactly
            listOf(timeout)
        installation.strings("SELECT error_json->>'code' FROM pipeline_executions WHERE execution_id = '${call.id}'") shouldContainExactly
            listOf(timeout)
    }

    /** The row of a running execution that is like [donor]'s and waits for nothing. */
    private fun parentLike(donor: UUID): UUID {
        val parent = UUID.randomUUID()
        installation.executions.create(
            requireNotNull(installation.executions.findById(installation.workspaceId, donor))
                .copy(executionId = parent, rootExecutionId = parent, status = ExecutionStatus.RUNNING, completedAt = null),
        )
        return parent
    }

    private fun oneSlotServer(
        work: () -> String,
        executorBudget: ResultBudgetTracker = installation.tracker,
    ): FillInstance = installation.instance(work, ONE_SLOT, executorBudget = executorBudget).also(open::add)

    private class StaleRejoin(
        val server: FillInstance,
        val database: PausableDatabase,
        val executionId: UUID,
        val plan: ReusePlan,
        val staleAttempt: UUID,
        private val from: ReusePlan,
        private val ticket: FillTicket,
    ) {
        suspend fun resolve(replan: suspend () -> ReusePlan): ResultResolution =
            server.coordinator.resolve(
                ResultFillRequest(executionId, null, from, ResultCallerMode.Execution(ticket), Duration.ofSeconds(45), replan, { true }) {
                    error("the rejoining caller must leave before starting a computation")
                },
                firstPageRows = 5,
            )
    }

    private fun inflightFills(): Set<String> =
        installation.redis
            .opsForZSet()
            .range(RedisResultBudgetTracker.inflightKey(installation.workspaceId), 0, -1)
            .orEmpty()

    private suspend fun withStaleRejoin(checkRejoin: suspend (StaleRejoin) -> Unit) {
        val database = PausableDatabase()
        val a = installation.instance({ "SELECT 11 AS n" }, REJOIN_SLOT, database = database.jdbc).also(open::add)
        val done = a.executor.execute(installation.request(config = REJOIN_SLOT.result))
        val executionId = parentLike(done.executionId)
        val from = planFor()
        val ticket =
            a.repository.admitNow(
                FillAdmission(
                    executionId = executionId,
                    pins = from.grant.pins,
                    restore = requireNotNull(from.restore),
                    digest = from.digest,
                    workspaceId = installation.workspaceId,
                    scope = from.scope.hash(),
                    targets = from.targets,
                    ownerId = UUID.randomUUID(),
                    remaining = Duration.ofSeconds(45),
                    contentLifetime = Duration.ofSeconds(from.retention.ttlSeconds),
                ),
            )
        ticket.role shouldBe FillRole.HIT

        policy.generation = { 2L }
        val next = planFor()
        next.digest shouldNotBe from.digest
        val work = HeldComputation()
        val view = PausableDatabase()
        val b =
            installation.instance(work, REJOIN_SLOT, database = view.jdbc, executorBudget = installation.forgetfulBudget()).also(open::add)
        val producer = b.start(config = REJOIN_SLOT.result)
        try {
            eventually(WAIT) { work.started.get() shouldBe 1 }
            view.pause()
            val stale =
                a.repository
                    .assignment(producer.id)
                    .shouldNotBeNull()
                    .attempt
            installation.redis.hasKey("${stale.reference.locator}:meta") shouldBe false
            inflightFills() shouldBe setOf(stale.fillId.toString())
            installation.sql("UPDATE result_fill_attempts SET retry_count = 1 WHERE attempt_id = '${stale.attemptId}'")
            expireProducer()
            checkRejoin(StaleRejoin(a, database, executionId, next, stale.attemptId, from, ticket))
        } finally {
            b.crash()
            view.resume()
            work.open()
        }
    }

    private fun CountDownLatch.awaitOpen() = check(await(HOLD_SECONDS, TimeUnit.SECONDS)) { "the latch was never opened" }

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
        const val HOLD_SECONDS = 40L

        /** One result of one computation at a time is all the workspace may hold. */
        val ONE_SLOT =
            CONFIG.copy(
                result =
                    ResultConfig(
                        workspaceBudgets =
                            mapOf(
                                "22222222-2222-2222-2222-222222222222" to
                                    WorkspaceResultBudget(maxBytes = 600_000_000, maxConcurrentFills = 1, maxResults = 1),
                            ),
                    ),
            )
        val SCOPE =
            ResultCacheScope(UUID.fromString("22222222-2222-2222-2222-222222222222"), mapOf("tenant" to "tenant-1"))

        val REJOIN_SLOT =
            ONE_SLOT.copy(
                result =
                    ONE_SLOT.result.copy(
                        workspaceBudgets = ONE_SLOT.result.workspaceBudgets.mapValues { it.value.copy(maxResults = 5) },
                    ),
            )
    }
}
