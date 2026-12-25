package co.datapipelines.executor

import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.Dialect
import io.kotest.assertions.nondeterministic.eventually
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.data.redis.core.types.Expiration
import java.sql.ResultSet
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.seconds

/**
 * #1289 A.3/A.4 — what is left when servers, backups or access go away: waiters whose instance is lost, the stale sweep,
 * removal for good, a restored store, and the bounded deletion of the records.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Suppress("TooManyFunctions") // one test per thing that can be lost
class ResultFillRecoveryIntegrationTest {
    private val policy = GrantingPolicy()
    private val installation = FillInstallation(policy)
    private val callers = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val open = mutableListOf<AutoCloseable>()

    @BeforeEach
    fun setUp() {
        installation.reset()
        policy.denied = emptySet()
        policy.decision = ResultAccessDecision.ALLOWED
        policy.reconciled = true
        policy.generation = { 1L }
    }

    @AfterEach
    fun tearDown() = open.onEach { it.close() }.clear()

    // ------------------------------------------------------------ waiters and the sweep

    @Test
    fun `a waiter whose server is gone is bound to its own attempt, not to the one the slot names now`() =
        runBlocking<Unit> {
            val (a, b) = server(rows(3)) to server(rows(5))
            val waiting = stranded(a)
            a.coordinator.invalidate(SCOPE, 1)
            val replacement = b.executor.execute(installation.request())
            installation.strings("SELECT count(*)::text FROM result_fill_heads WHERE current_attempt_id IS NOT NULL") shouldBe listOf("1")

            b.sweeper.sweepOnce()

            installation.status(waiting) shouldBe "SUCCESS"
            installation.waiter(waiting) shouldBe "BOUND"
            val page = b.results.page(waiting, reader(), 0, 10).shouldNotBeNull()
            page.rows shouldHaveSize 3
            b.results
                .page(replacement.executionId, reader(), 0, 10)
                .shouldNotBeNull()
                .rows shouldHaveSize 5
        }

    @Test
    fun `a recovered waiter is authorized again before it is bound`() =
        runBlocking<Unit> {
            val a = server(rows(3))
            val waiting = stranded(a)
            policy.denied = setOf(waiting)

            a.sweeper.sweepOnce()

            installation.status(waiting) shouldBe "FAILED"
            installation.waiter(waiting) shouldBe "FAILED"
            error(waiting) shouldBe PipelineErrorCodes.Result.STORAGE_UNAVAILABLE
        }

    @Test
    fun `a lost waiter admitted after invalidation cannot bind to the earlier publication`() {
        runBlocking {
            val query = AtomicReference("SELECT 11 AS n")
            val a = server(query::get)
            val view = PausableDatabase()
            val b = installation.instance(rows(5), CONFIG, database = view.jdbc).also(open::add)
            val visible = CountDownLatch(1)
            val confirm = CountDownLatch(1)
            a.index.afterPublish = {
                visible.countDown()
                check(confirm.await(15, TimeUnit.SECONDS)) { "publication was never released" }
            }
            val (first, original) = a.start()
            try {
                check(visible.await(15, TimeUnit.SECONDS)) { "publication never reached Redis" }
                val publishing =
                    a.repository
                        .assignment(first)
                        .shouldNotBeNull()
                        .attempt
                publishing.leased shouldBe true
                a.coordinator.readable(publishing, firstPageRows = 1).shouldNotBeNull()
                a.coordinator.invalidate(SCOPE, expectedGeneration = 1) shouldBe 2
                val (second, later) = b.start()
                eventually(WAIT) { installation.waiter(second) shouldBe "WAITING" }
                installation.strings("SELECT min_eviction_generation::text FROM result_waiters WHERE execution_id = '$second'") shouldBe
                    listOf("2")
                installation.attempts() shouldBe listOf("PUBLISHING")
                view.pause()
                b.crash()
                later.cancel()

                confirm.countDown()
                original.await().status shouldBe ExecutionStatus.SUCCESS
                installation.waiter(first) shouldBe "BOUND"
                ageHeartbeats(second)
                installation.status(second) shouldBe "RUNNING"
                installation.waiter(second) shouldBe "WAITING"

                a.sweeper.sweepOnce()

                assertLostWithoutResult(a, second)
                query.set(rows(5)())
                assertCurrentAndOriginalResult(a, first)
            } finally {
                confirm.countDown()
                view.resume()
            }
        }
    }

    @Test
    fun `the primary refuses a direct bind below the recorded waiter generation`() {
        runBlocking {
            val a = server(rows(1))
            val waiting = stranded(a)
            val original =
                a.bindings.bound.values
                    .single()
            val success =
                a.bindings.successes.values
                    .single()
            installation.sql("UPDATE result_waiters SET min_eviction_generation = 2 WHERE execution_id = '$waiting'")

            a.repository.bind(original.copy(executionId = waiting), success) shouldBe WaiterBinding.REFUSED
            installation.waiter(waiting) shouldBe "WAITING"
            a.bindings.locate(waiting).shouldBeInstanceOf<ResultLocation.Admitted>()
        }
    }

    @Test
    fun `a missed heartbeat does not end an execution whose result is still computed elsewhere`() =
        runBlocking<Unit> {
            val work = HeldComputation()
            val a = server(work)
            val b = server(work)
            val first = a.start()
            eventually(WAIT) { work.started.get() shouldBe 1 }
            val second = b.start()
            eventually(WAIT) { installation.waiter(second.first) shouldBe "WAITING" }
            b.crash()
            shouldThrowAny { second.second.await() }
            // The crash of this fixture unwinds politely; a real one leaves the rows as they were, with an old heartbeat.
            silence(second.first)

            a.sweeper.sweepOnce()
            installation.status(second.first) shouldBe "RUNNING"

            work.open()
            first.second.await()
            silence(second.first)
            a.sweeper.sweepOnce()
            installation.status(second.first) shouldBe "SUCCESS"
            a.results
                .page(second.first, reader(), 200, 50)
                .shouldNotBeNull()
                .rows shouldHaveSize 40
        }

    @Test
    fun `an execution nobody can finish is swept as lost, and one past its deadline as timed out`() =
        runBlocking<Unit> {
            val cases =
                mapOf(
                    "30 seconds" to PipelineErrorCodes.Execution.INSTANCE_LOST,
                    "-1 seconds" to PipelineErrorCodes.Execution.TIMEOUT,
                )
            cases.forEach { (left, code) ->
                withClue(left) {
                    val a = server(rows(3))
                    val waiting = stranded(a)
                    installation.sql(
                        "UPDATE result_fill_attempts SET state = 'PRODUCING', expires_at = NULL, " +
                            "lease_until = clock_timestamp() - INTERVAL '1 s'",
                    )
                    installation.sql("UPDATE result_waiters SET deadline = clock_timestamp() + INTERVAL '$left' WHERE state = 'WAITING'")

                    a.sweeper.sweepOnce()

                    installation.status(waiting) shouldBe if (code == PipelineErrorCodes.Execution.TIMEOUT) "FAILED" else "ABORTED"
                    error(waiting) shouldBe code
                    installation.reset()
                }
            }
        }

    @Test
    fun `a publication nobody finished is settled by its manifest, and an abandoned attempt gives its bytes and capacity back`() =
        runBlocking<Unit> {
            val a = server(rows(3))
            val waiting = stranded(a)
            installation.sql("UPDATE result_fill_attempts SET state = 'PUBLISHING', lease_until = clock_timestamp() - INTERVAL '1 s'")
            a.recovery.reconcileOnce()
            installation.attempts() shouldContainExactly listOf("SUCCEEDED")
            a.recovery.reconcileOnce()
            installation.status(waiting) shouldBe "SUCCESS"

            installation.sql(
                "UPDATE result_fill_attempts SET state = 'PRODUCING', expires_at = NULL, lease_until = clock_timestamp() - INTERVAL '1 s'",
            )
            a.recovery.reconcileOnce()
            installation.attempts() shouldContainExactly listOf("FAILED")
            installation.storedFills().shouldBeEmpty()
            installation.tracker.retainedExecutions(installation.workspaceId, 10).shouldBeEmpty()
        }

    // ------------------------------------------------------------ removal

    @Test
    fun `removed content stays unreadable when its bytes come back, under an unchanged epoch`() =
        runBlocking<Unit> {
            val a = server(rows(3))
            val done = a.executor.execute(installation.request())
            val snapshot = snapshot()
            a.results.page(done.executionId, reader(), 0, 10).shouldNotBeNull()

            a.coordinator.purge(SUBJECT, PurgeReason.PRIVACY) shouldBe 1
            a.coordinator.purge(SUBJECT, PurgeReason.PRIVACY) shouldBe 0
            installation.storedFills().shouldBeEmpty()
            restore(snapshot)
            installation.storedFills() shouldHaveSize 1

            a.results.page(done.executionId, reader(), 0, 10).shouldBeNull()
            a.results.describe(done.executionId, reader()).shouldBeNull()
            val again = a.executor.execute(installation.request())
            again.resultRef shouldNotBe done.resultRef
            installation.attempts() shouldContainExactly listOf("SUCCEEDED", "SUCCEEDED")
        }

    @Test
    fun `a removal reaches a computation in progress, whose waiters learn that it expired and nothing else`() =
        runBlocking<Unit> {
            val work = HeldComputation()
            val a = server(work)
            val running = a.start()
            eventually(WAIT) { work.started.get() shouldBe 1 }
            a.coordinator.purge(SUBJECT.copy(target = ResultTarget.Datasource("unrelated")), PurgeReason.RETENTION) shouldBe 0

            a.coordinator.purge(SUBJECT, PurgeReason.RETENTION) shouldBe 1
            work.open()

            val refused = shouldThrow<DatapipelinesException> { running.second.await() }
            refused.code shouldBe PipelineErrorCodes.Result.EXPIRED
            refused.details.keys shouldBe setOf("execution_id")
            eventually(WAIT) { installation.storedFills().shouldBeEmpty() }
            installation.pointers().shouldBeEmpty()
        }

    @Test
    fun `a removal frees the one slot of a computation in progress at once, whatever its producer does`() =
        runBlocking<Unit> {
            val one = WorkspaceResultBudget(maxBytes = 600_000_000, maxConcurrentFills = 1, maxResults = 1)
            val config = CONFIG.copy(result = ResultConfig(workspaceBudgets = mapOf(WORKSPACE.toString() to one)))
            val work = HeldComputation()
            val a = installation.instance(work, config, executorBudget = installation.forgetfulBudget()).also(open::add)
            val b = installation.instance(rows(3), config).also(open::add)
            val request = installation.request(config = config.result)
            val running = callers.async { a.executor.execute(request) }
            eventually(WAIT) { work.started.get() shouldBe 1 }
            installation.storedFills().shouldBeEmpty()

            a.coordinator.purge(SUBJECT, PurgeReason.PRIVACY) shouldBe 1
            val fresh = b.executor.execute(installation.request(config = config.result))

            fresh.status shouldBe ExecutionStatus.SUCCESS
            installation.tracker.retainedExecutions(WORKSPACE, 10) shouldContainExactly
                listOf((fresh.resultRef as ResultReference.Reusable).fillId)
            shouldThrow<DatapipelinesException> { running.await() }.code shouldBe PipelineErrorCodes.Result.EXPIRED
            work.open()
        }

    @Test
    fun `a computation whose producer was lost gives its slot back when its last waiter leaves`() =
        runBlocking<Unit> {
            val work = HeldComputation()
            val view = PausableDatabase()
            val a =
                installation
                    .instance(work, CONFIG, database = view.jdbc, executorBudget = installation.forgetfulBudget())
                    .also(open::add)
            val observer = server(rows(1))
            val running = a.start()
            eventually(WAIT) { work.started.get() shouldBe 1 }
            // Its server sees and renews nothing from here on, as if it were gone.
            view.pause()
            installation.sql("UPDATE result_fill_attempts SET lease_until = clock_timestamp() - INTERVAL '1 s'")
            inflight() shouldHaveSize 1

            observer.coordinator.leave(running.first, ResultWaiterState.CANCELLED, null)

            installation.attempts() shouldContainExactly listOf("FAILED")
            inflight().shouldBeEmpty()
            view.resume()
            shouldThrowAny { running.second.await() }
            work.open()
        }

    @Test
    fun `bytes that could not be deleted are owed, denied meanwhile, and deleted by the next cleanup`() =
        runBlocking<Unit> {
            var down = true
            val failing =
                object : ResultStore by installation.store() {
                    override fun discard(reference: ResultReference) {
                        if (down) throw DataAccessResourceFailureException("cache down")
                        installation.store().discard(reference)
                    }
                }
            val a = server(rows(3), failing)
            val done = a.executor.execute(installation.request())
            a.coordinator.purge(SUBJECT, PurgeReason.PRIVACY) shouldBe 1
            installation.storedFills() shouldHaveSize 1
            a.results.page(done.executionId, reader(), 0, 10).shouldBeNull()

            a.recovery.cleanUpOnce() shouldBe 0
            down = false
            a.recovery.cleanUpOnce() shouldBe 1
            installation.storedFills().shouldBeEmpty()
            installation.strings("SELECT reason FROM result_purge_markers") shouldContainExactly listOf("PRIVACY")
        }

    // ------------------------------------------------------------ restore

    @Test
    fun `servers that start together open one epoch, and a matching marker keeps it`() {
        val guards = List(4) { server(rows(1)).guard }
        val pool = Executors.newFixedThreadPool(guards.size)
        val states =
            pool
                .invokeAll(
                    guards.map { guard ->
                        java.util.concurrent.Callable { guard.requireReady() }
                    },
                ).map { it.get(30, TimeUnit.SECONDS) }
        pool.shutdown()

        states.toSet() shouldHaveSize 1
        states.first().epoch shouldBe 1
        installation.redis.opsForValue().get(JdbcResultRestoreGuard.MARKER_KEY) shouldBe states.first().marker
        guards.first().requireReady() shouldBe states.first()
    }

    @Test
    fun `an old reference does not survive a restore nobody can date`() =
        runBlocking<Unit> {
            val causes =
                mapOf<String, (ResultRestoreState) -> Unit>(
                    "the cache lost its marker" to { installation.redis.delete(JdbcResultRestoreGuard.MARKER_KEY) },
                    "the cache is from another time" to {
                        installation.redis.opsForValue().set(
                            JdbcResultRestoreGuard.MARKER_KEY,
                            it.copy(namespaceId = UUID.randomUUID()).marker,
                        )
                    },
                    "the cache is ahead" to {
                        installation.redis.opsForValue().set(JdbcResultRestoreGuard.MARKER_KEY, it.copy(epoch = 9).marker)
                    },
                    "an operator quarantined it" to { installation.sql("UPDATE result_restore_state SET mode = 'QUARANTINED'") },
                )
            causes.forEach { (what, cause) ->
                withClue(what) {
                    installation.reset()
                    val a = server(rows(3))
                    val done = a.executor.execute(installation.request())
                    val before = a.guard.requireReady()
                    a.results.page(done.executionId, reader(), 0, 10).shouldNotBeNull()
                    cause(before)

                    a.results.page(done.executionId, reader(), 0, 10).shouldBeNull()

                    val after = a.guard.requireReady()
                    after.epoch shouldBe if (what == "the cache is ahead") 10 else 2
                    after.namespaceId shouldNotBe before.namespaceId
                    after.installationId shouldBe before.installationId
                    val fresh = a.executor.execute(installation.request())
                    (fresh.resultRef as ResultReference.Reusable).digest shouldNotBe (done.resultRef as ResultReference.Reusable).digest
                }
            }
        }

    @Test
    fun `while the policy has not reconciled, nothing shared is served and every run computes its own`() =
        runBlocking<Unit> {
            val a = server(rows(3))
            val done = a.executor.execute(installation.request())
            policy.reconciled = false
            installation.redis.delete(JdbcResultRestoreGuard.MARKER_KEY)

            shouldThrow<DatapipelinesException> { a.results.page(done.executionId, reader(), 0, 10) }.details["reason"] shouldBe
                "authority_unavailable"
            val own = a.executor.execute(installation.request())
            own.resultRef shouldBe ResultReference.ExecutionSpecific(own.executionId)
            installation.strings("SELECT mode FROM result_restore_state") shouldContainExactly listOf("QUARANTINED")

            policy.reconciled = true
            a.results.page(done.executionId, reader(), 0, 10).shouldBeNull()
            installation.strings("SELECT mode FROM result_restore_state") shouldContainExactly listOf("READY")
        }

    @Test
    fun `a rotation drains the computations of the epoch before it`() =
        runBlocking<Unit> {
            val staged = CompletableDeferred<ResultReference.Reusable>()
            val store = installation.store()
            val heldPublication =
                object : ResultStore by store {
                    override suspend fun materializeFill(
                        fill: ReusableFillWrite,
                        resultSet: ResultSet,
                        sourceDialect: Dialect,
                        observer: OperationObserver,
                    ): StoredResult {
                        store.materializeFill(fill, resultSet, sourceDialect, observer)
                        staged.complete(fill.reference)
                        awaitCancellation()
                    }
                }
            val a = server(rows(3), heldPublication)
            val running = a.start()
            val reference = withTimeout(WAIT) { staged.await() }
            installation.storedFills() shouldContainExactly listOf(reference.locator)
            installation.tracker.retainedExecutions(WORKSPACE, 10) shouldContainExactly listOf(reference.fillId)
            installation.redis.delete(JdbcResultRestoreGuard.MARKER_KEY)
            a.guard.requireReady().epoch shouldBe 2

            shouldThrow<DatapipelinesException> { running.second.await() }.details["reason"] shouldBe "authority_unavailable"
            installation.attempts() shouldContainExactly listOf("FAILED")
            eventually(WAIT) {
                installation.storedFills().shouldBeEmpty()
                installation.tracker.retainedExecutions(WORKSPACE, 10).shouldBeEmpty()
            }
        }

    // ------------------------------------------------------------ cleanup

    @Test
    fun `records go in bounded batches once nothing needs them, and the ones in use stay`() =
        runBlocking<Unit> {
            val a = server(rows(1))
            repeat(3) { round ->
                policy.generation = { round + 1L }
                a.executor.execute(installation.request())
            }
            a.maintenance.cleanUp(100).total shouldBe 0
            installation.sql("UPDATE result_waiters SET retain_until = clock_timestamp() - INTERVAL '1 s'")
            installation.sql("UPDATE result_purge_targets SET retain_until = clock_timestamp() - INTERVAL '1 s'")
            a.maintenance.cleanUp(2).let {
                it.waiters shouldBe 2
                it.targets shouldBe 2
                it.attempts shouldBe 0
            }
            installation.sql("UPDATE result_fill_attempts SET retain_until = clock_timestamp() - INTERVAL '1 s'")

            a.recovery.cleanUpOnce()

            listOf("result_waiters", "result_purge_targets", "result_fill_attempts", "result_fill_heads").forEach {
                withClue(it) { installation.strings("SELECT count(*)::text FROM $it") shouldBe listOf("0") }
            }
            installation.strings("SELECT count(*)::text FROM result_restore_state") shouldBe listOf("1")
        }

    // ------------------------------------------------------------ helpers

    private fun inflight(): Set<String> =
        installation.redis
            .opsForZSet()
            .range(RedisResultBudgetTracker.inflightKey(WORKSPACE), 0, -1)
            .orEmpty()

    private fun rows(count: Int): () -> String = { """SELECT "X" AS n FROM SYSTEM_RANGE(1, $count)""" }

    private fun server(
        sql: () -> String,
        store: ResultStore = installation.store(),
    ): FillInstance = installation.instance(sql, CONFIG, store).also(open::add)

    private fun FillInstance.start(): Pair<UUID, Deferred<ExecutionResult>> {
        val request = installation.request()
        return requireNotNull(request.executionId) to callers.async { executor.execute(request) }
    }

    /** An execution that waited for a finished attempt when its server disappeared: its rows, and nobody to end them. */
    private suspend fun stranded(server: FillInstance): UUID {
        val done = server.executor.execute(installation.request())
        val waiting = UUID.randomUUID()
        val row = requireNotNull(installation.executions.findById(installation.workspaceId, done.executionId))
        installation.executions.create(
            row.copy(executionId = waiting, rootExecutionId = waiting, status = ExecutionStatus.RUNNING, completedAt = null),
        )
        installation.sql(
            """
            INSERT INTO result_waiters
                (execution_id, attempt_id, min_eviction_generation, original_context_json, deadline, heartbeat_at, state, retain_until)
            SELECT '$waiting', attempt_id, min_eviction_generation, original_context_json,
                   clock_timestamp() + INTERVAL '30 s', clock_timestamp(), 'WAITING', retain_until
              FROM result_waiters WHERE execution_id = '${done.executionId}'
            """.trimIndent(),
        )
        silence(waiting)
        return waiting
    }

    private fun ageHeartbeats(executionId: UUID) {
        installation.sql("UPDATE pipeline_executions SET heartbeat_at = now() - INTERVAL '60 s' WHERE execution_id = '$executionId'")
        installation.sql("UPDATE result_waiters SET heartbeat_at = now() - INTERVAL '60 s' WHERE execution_id = '$executionId'")
    }

    private fun assertLostWithoutResult(
        server: FillInstance,
        executionId: UUID,
    ) {
        installation.waiter(executionId) shouldBe "CANCELLED"
        installation.status(executionId) shouldBe "ABORTED"
        error(executionId) shouldBe PipelineErrorCodes.Execution.INSTANCE_LOST
        server.bindings.locate(executionId).shouldBeInstanceOf<ResultLocation.Admitted>()
        server.results.page(executionId, reader(), 0, 10).shouldBeNull()
        server.results.describe(executionId, reader()).shouldBeNull()
    }

    private suspend fun assertCurrentAndOriginalResult(
        server: FillInstance,
        first: UUID,
    ) {
        val third = server.executor.execute(installation.request())
        third.status shouldBe ExecutionStatus.SUCCESS
        server.repository
            .assignment(third.executionId)
            .shouldNotBeNull()
            .attempt.evictionGeneration shouldBe 2
        server.results
            .page(third.executionId, reader(), 0, 10)
            .shouldNotBeNull()
            .rows shouldHaveSize 5
        server.results
            .page(first, reader(), 0, 10)
            .shouldNotBeNull()
            .rows shouldBe listOf(listOf(11))
    }

    /** Puts the rows of [executionId] back to how a server that vanished a minute ago leaves them. */
    private fun silence(executionId: UUID) {
        installation.sql(
            "UPDATE pipeline_executions SET status = 'RUNNING', completed_at = NULL, error_json = NULL, " +
                "heartbeat_at = NOW() - INTERVAL '60 s' WHERE execution_id = '$executionId' AND status <> 'SUCCESS'",
        )
        installation.sql(
            "UPDATE result_waiters SET state = 'WAITING', failure_code = NULL, heartbeat_at = clock_timestamp() - INTERVAL '60 s' " +
                "WHERE execution_id = '$executionId'",
        )
    }

    private fun error(executionId: UUID): String? =
        installation.strings("SELECT error_json->>'code' FROM pipeline_executions WHERE execution_id = '$executionId'").singleOrNull()

    private fun snapshot(): Map<String, ByteArray> =
        installation.redis
            .keys("dp:cache:*")
            .orEmpty()
            .associateWith { requireNotNull(installation.redis.dump(it)) }

    private fun restore(snapshot: Map<String, ByteArray>) =
        snapshot.forEach { (key, bytes) -> installation.redis.restore(key, bytes, Expiration.seconds(300), true) }

    private fun reader() = ResultReader(installation.userId, installation.workspaceId, ResultReader.REST)

    private companion object {
        val CONFIG = ExecutorConfig(executionTimeoutSeconds = 60, heartbeatSeconds = 1)
        val WAIT = 15.seconds
        val WORKSPACE: UUID = UUID.fromString("22222222-2222-2222-2222-222222222222")
        val SCOPE = ResultCacheScope(WORKSPACE, mapOf("tenant" to "tenant-1"))
        val SUBJECT = ResultPurgeTarget(WORKSPACE, ResultTarget.Pipeline("p"))
    }
}
