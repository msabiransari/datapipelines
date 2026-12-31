package co.datapipelines.executor

import co.datapipelines.datasources.Datasource
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.datasources.pooling.ConnectionPool
import co.datapipelines.events.DataReady
import co.datapipelines.events.EventEmitter
import co.datapipelines.events.ExecutionEvent
import co.datapipelines.events.ExecutionStarted
import co.datapipelines.events.PipelineCompleted
import co.datapipelines.events.PipelineFailed
import co.datapipelines.pipeline.NodeOutput
import co.datapipelines.pipeline.NodeType
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineResolver
import co.datapipelines.pipeline.PipelineSettings
import co.datapipelines.pipeline.ResultRetentionProfile
import co.datapipelines.pipeline.ResultSettings
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.typesystem.ColumnSchema
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.Dialect
import co.datapipelines.typesystem.LogicalType
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource
import java.sql.Connection
import java.sql.DriverManager
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.sql.DataSource

/** #1288 A.2 — the binding and the success are one commit, and an execution without one is never read as a legacy one. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Suppress("LargeClass") // houses PostgreSQL settlement, Unconfirmed and cursor tests without a new pregate exemption
class ExecutionResultReferenceRepositoryIntegrationTest {
    private val dataSource by lazy { SharedPostgres.dataSource() }
    private val jdbc by lazy { NamedParameterJdbcTemplate(dataSource) }
    private val executions by lazy { ExecutionRepository(jdbc) }
    private val events by lazy { ExecutionEventRepository(jdbc) }
    private val bindings by lazy { ExecutionResultReferenceRepository(jdbc, writeTimeoutSeconds = 10) }
    private val customerDb by lazy { SharedPostgres.scratchDatabase("d3_settlement") }
    private val redis by lazy { RedisSupport.template() }
    private lateinit var userId: UUID
    private lateinit var pipelineId: UUID
    private val expiresAt = Instant.now().plusSeconds(300).truncatedTo(ChronoUnit.MILLIS)

    @BeforeEach
    fun setUp() {
        SharedPostgres.ownerJdbc.execute("TRUNCATE users, auth_identities CASCADE")
        jdbc.jdbcTemplate.execute("INSERT INTO workspaces (id, name, display_name) VALUES ('$WORKSPACE', 'default', 'Default')")
        userId = UUID.randomUUID()
        pipelineId = UUID.randomUUID()
        SharedPostgres.insertHumanUser(
            jdbc = jdbc.jdbcTemplate,
            email = "u@example.com",
            displayName = "Test User",
            provider = "google",
            providerSubject = "sub",
            id = userId,
        )
        jdbc.jdbcTemplate.execute(
            "INSERT INTO pipelines (id, name, display_name, owner_id, current_version, workspace_id)" +
                " VALUES ('$pipelineId', 'reports/x', 'X', '$userId', 1, '$WORKSPACE')",
        )
        jdbc.jdbcTemplate.execute(
            "INSERT INTO pipeline_versions (pipeline_id, version, body_json, body_hash, status, created_by, released_by, released_at)" +
                " VALUES ('$pipelineId', 1, CAST('{}' AS jsonb), 'h', 'RELEASED', '$userId', '$userId', NOW())",
        )
    }

    @Test
    fun `a binding commits the success, the counts and every pin together, and reads back whole`() {
        listOf(
            { id: UUID -> ResultReference.ExecutionSpecific(id) },
            { _: UUID -> ResultReference.Reusable(ResultDigest("0f".repeat(32)), UUID.randomUUID()) },
        ).forEach { referenceOf ->
            val id = running(required = true)
            val binding = binding(id, referenceOf(id))

            bindings.bindSuccess(binding, success()) shouldBe true

            (bindings.locate(id) as ResultLocation.Bound).binding shouldBe binding
            val row = executions.findById(WORKSPACE, id).shouldNotBeNull()
            row.status shouldBe ExecutionStatus.SUCCESS
            row.resultAccess shouldBe binding.pins
            row.resultRowCount shouldBe 240
            row.resultSizeBytes shouldBe 4_096
            row.durationMs shouldBe 12
            row.completedAt.shouldNotBeNull()
        }
    }

    @Test
    fun `a child's binding is written and its row stays RUNNING until its family settles`() {
        val id = running(required = true)

        bindings.bindSuccess(binding(id), success().copy(settlesStatus = false)) shouldBe true

        executions.findById(WORKSPACE, id).shouldNotBeNull().status shouldBe ExecutionStatus.RUNNING
        (bindings.locate(id) as ResultLocation.Bound).binding.executionId shouldBe id
    }

    @Test
    fun `an ended, an unknown and an unmarked execution are never bound`() {
        val ended = running(required = true)
        executions.complete(ended, ExecutionStatus.ABORTED, Instant.now(), 1, "[]")
        val cases = mapOf("ended" to ended, "unknown" to UUID.randomUUID(), "unmarked" to running(required = false))

        cases.forEach { (what, id) ->
            withClue(what) {
                bindings.bindSuccess(binding(id), success()) shouldBe false
                count(id) shouldBe 0
            }
        }
        executions.findById(WORKSPACE, ended).shouldNotBeNull().status shouldBe ExecutionStatus.ABORTED
        executions.findById(WORKSPACE, cases.getValue("unmarked")).shouldNotBeNull().status shouldBe ExecutionStatus.RUNNING
    }

    /** The sweep's record is a guess about another instance; a run that is alive after all replaces it, error and all. */
    @Test
    fun `a live run another instance recorded as lost is bound and its record corrected, a child of one is not`() {
        val lost = listOf(true, false).associateWith { running(required = true) }
        executions.sweepStaleRunning(Instant.now().plusSeconds(60), Instant.now().plusSeconds(60))
        lost.values.forEach { executions.findById(WORKSPACE, it).shouldNotBeNull().status shouldBe ExecutionStatus.ABORTED }

        lost.forEach { (settles, id) -> bindings.bindSuccess(binding(id), success().copy(settlesStatus = settles)) shouldBe settles }

        val corrected = executions.findById(WORKSPACE, lost.getValue(true)).shouldNotBeNull()
        corrected.status shouldBe ExecutionStatus.SUCCESS
        corrected.errorJson.shouldBeNull()
        executions.findById(WORKSPACE, lost.getValue(false)).shouldNotBeNull().status shouldBe ExecutionStatus.ABORTED
    }

    @Test
    fun `a binding the database refuses leaves the execution running`() {
        val id = running(required = true)
        val blank = binding(id).let { it.copy(pins = it.pins.copy(operationId = " ")) }
        val anothers = binding(id, ResultReference.ExecutionSpecific(UUID.randomUUID()))

        listOf(blank, anothers).forEach { refused ->
            shouldThrow<DataIntegrityViolationException> { bindings.bindSuccess(refused, success()) }
            executions.findById(WORKSPACE, id).shouldNotBeNull().status shouldBe ExecutionStatus.RUNNING
        }
        bindings.locate(id) shouldBe ResultLocation.Unbound
    }

    @Test
    fun `only a row from before references may be read by its own id`() {
        val legacy = running(required = false)
        val marked = running(required = true)

        bindings.locate(legacy) shouldBe ResultLocation.Legacy(ResultReference.ExecutionSpecific(legacy))
        bindings.locate(marked) shouldBe ResultLocation.Unbound
        bindings.locate(UUID.randomUUID()) shouldBe ResultLocation.Unbound
    }

    @Test
    fun `an execution has one binding for good, and it goes with the execution`() {
        val id = running(required = true)
        bindings.bindSuccess(binding(id), success()) shouldBe true
        bindings.bindSuccess(binding(id).copy(expiresAt = expiresAt.plusSeconds(1)), success()) shouldBe false
        (bindings.locate(id) as ResultLocation.Bound).binding.expiresAt shouldBe expiresAt

        SharedPostgres.ownerJdbc.update("DELETE FROM pipeline_executions WHERE execution_id = ?", id)
        count(id) shouldBe 0
    }

    @Test
    fun `expired bindings go oldest first and at most the batch, and their executions then answer as expired`() {
        val ids =
            (1..3).map { n ->
                running(
                    required = true,
                ).also { bindings.bindSuccess(binding(it).copy(expiresAt = expiresAt.plusSeconds(n.toLong())), success()) }
            }

        val firstPins = (bindings.locate(ids[0]) as ResultLocation.Bound).binding.pins
        bindings.deleteExpiredBefore(expiresAt.plusSeconds(3), limit = 1) shouldBe 1
        bindings.locate(ids[0]) shouldBe ResultLocation.Admitted(ids[0], firstPins, referenceRequired = true)
        bindings.deleteExpiredBefore(expiresAt.plusSeconds(3), limit = 10) shouldBe 1
        count(ids[2]) shouldBe 1
        executions.findById(WORKSPACE, ids[0]).shouldNotBeNull().status shouldBe ExecutionStatus.SUCCESS
    }

    @Test
    fun `settleBinding blocks on the row lock and settles commit and rollback for roots and provisional children`() {
        assertLockSettlement(settlesStatus = false, commitFirst = true, commitConfirmed = false, expected = BindingSettlement.Bound)
        assertLockSettlement(settlesStatus = false, commitFirst = false, commitConfirmed = false, expected = BindingSettlement.FencedFailed)
        assertLockSettlement(settlesStatus = true, commitFirst = true, commitConfirmed = false, expected = BindingSettlement.Bound)
        assertLockSettlement(settlesStatus = true, commitFirst = false, commitConfirmed = false, expected = BindingSettlement.FencedFailed)
        assertLockSettlement(
            settlesStatus = true,
            commitFirst = false,
            commitConfirmed = true,
            expected = BindingSettlement.FencedUnavailable,
        )
    }

    @Test
    fun `executor delayed binding commit reconciles cleanly over live Postgres and Redis without premature terminal events`() =
        runBlocking<Unit> {
            RedisSupport.flush(redis)
            val store = RedisResultStore(redis, ResultConfig())
            val tracker = RedisResultBudgetTracker(redis)
            val locked = CountDownLatch(1)
            val releaseCommit = CountDownLatch(1)
            val wrapped =
                delayedBindWrapper(bindings) { binding, success ->
                    dataSource.connection.use { conn ->
                        conn.autoCommit = false
                        val txRepo = ExecutionResultReferenceRepository(NamedParameterJdbcTemplate(SingleConnectionDataSource(conn, true)))
                        txRepo.bindSuccess(binding, success) shouldBe true
                        locked.countDown()
                        releaseCommit.await(15, TimeUnit.SECONDS) shouldBe true
                        conn.commit()
                        true
                    }
                }
            val emitter = pgEmitter()
            d3Harness(store, tracker, wrapped, emitter, lifecycleTimeoutSeconds = 1).use { h ->
                val runId = UUID.randomUUID()
                val future = CompletableFuture.supplyAsync { runBlocking { h.executor.execute(d3Request(runId)) } }
                locked.await(10, TimeUnit.SECONDS) shouldBe true
                awaitLockWaiter()
                executions.findById(WORKSPACE, runId).shouldNotBeNull().status shouldBe ExecutionStatus.RUNNING
                events.findByExecution(runId).map { it.eventType }.none { it in TERMINAL_EVENTS } shouldBe true

                releaseCommit.countDown()
                val result = future.get(20, TimeUnit.SECONDS)
                result.status shouldBe ExecutionStatus.SUCCESS
                executions.findById(WORKSPACE, runId).shouldNotBeNull().status shouldBe ExecutionStatus.SUCCESS
                count(runId) shouldBe 1
                events.findByExecution(runId).map { it.eventType }.takeLast(2) shouldBe listOf("pipeline_completed", "data_ready")
                store.describe(ResultReference.ExecutionSpecific(runId)).shouldNotBeNull().totalRows shouldBe 3L
            }
        }

    @Test
    fun `executor timed-out binding fences before late bind arrival and cleans up Redis bytes and budget`() =
        runBlocking<Unit> {
            RedisSupport.flush(redis)
            val store = RedisResultStore(redis, ResultConfig())
            val tracker = RedisResultBudgetTracker(redis)
            val entered = CountDownLatch(1)
            val allowLate = CountDownLatch(1)
            val lateResult = AtomicBoolean(true)
            val wrapped =
                delayedBindWrapper(bindings) { binding, success ->
                    entered.countDown()
                    allowLate.await(15, TimeUnit.SECONDS) shouldBe true
                    bindings.bindSuccess(binding, success).also { lateResult.set(it) }
                }
            val emitter = pgEmitter()
            d3Harness(store, tracker, wrapped, emitter, lifecycleTimeoutSeconds = 1).use { h ->
                val runId = UUID.randomUUID()
                val err = shouldThrow<DatapipelinesException> { h.executor.execute(d3Request(runId)) }
                err.code shouldBe PipelineErrorCodes.Result.STORAGE_UNAVAILABLE
                err.details["reason"] shouldBe "binding_unconfirmed"
                entered.await(5, TimeUnit.SECONDS) shouldBe true
                executions.findById(WORKSPACE, runId).shouldNotBeNull().status shouldBe ExecutionStatus.FAILED
                count(runId) shouldBe 0
                events.findByExecution(runId).map { it.eventType } shouldContain "pipeline_failed"
                events.findByExecution(runId).map { it.eventType } shouldNotContain "data_ready"

                allowLate.countDown()
                awaitUntil { !lateResult.get() && redis.keys("dp:result:$runId*").orEmpty().isEmpty() }
                lateResult.get() shouldBe false
                count(runId) shouldBe 0
                tracker.retainedExecutions(WORKSPACE, 10).shouldBeEmpty()
            }
        }

    @Test
    fun `postgres cursor round-trips unmatched left join, float8 non-finite doubles and all 11 logical types`() =
        runBlocking<Unit> {
            RedisSupport.flush(redis)
            val store = RedisResultStore(redis, ResultConfig())

            val joinRef =
                materializePg(
                    store,
                    "DROP TABLE IF EXISTS c1_o; DROP TABLE IF EXISTS c1_c; " +
                        "CREATE TABLE c1_c (id INT PRIMARY KEY, name TEXT NOT NULL); " +
                        "CREATE TABLE c1_o (id INT PRIMARY KEY, c_id INT); " +
                        "INSERT INTO c1_c VALUES (1, 'a'); INSERT INTO c1_o VALUES (1, 1), (2, NULL)",
                    "SELECT o.id, c.name FROM c1_o o LEFT JOIN c1_c c ON c.id = o.c_id ORDER BY o.id",
                )
            val joinView = assertAllStoreReads(store, joinRef, listOf(listOf(1, "a"), listOf(2, null)))
            joinView.schema[1].nullable shouldBe false

            for (token in listOf("NaN", "Infinity", "-Infinity")) {
                val floatRef = materializePg(store, "", "SELECT '$token'::float8 AS f")
                val floatView = assertAllStoreReads(store, floatRef, listOf(listOf(token)))
                floatView.schema[0].isApproximateNumeric shouldBe true
            }

            val allTypesSql =
                "SELECT true AS b, 7::int AS i, 9::bigint AS l, 1.50::numeric(6,2) AS d, " +
                    "1.5e300::float8 AS f, 12345678901234567890.10::numeric(30,2) AS bd, 1e-20::numeric AS ubd, " +
                    "'x' AS s, '\\x0102'::bytea AS y, DATE '2026-02-28' AS dt, DATE '12026-01-01' AS dt_far, " +
                    "DATE '0044-03-15 BC' AS dt_bc, TIME '23:59:59.5' AS t, " +
                    "TIMESTAMPTZ '2026-02-28 10:00:00Z' AS ts, TIMESTAMP '12026-01-01 00:00:00' AS ts_far, " +
                    "TIMESTAMP '0044-03-15 12:00:00 BC' AS ts_bc, NULL AS nn"
            val allRef = materializePg(store, "", allTypesSql)
            val allView = store.describe(allRef).shouldNotBeNull()
            store.page(allRef, offset = 0, limit = 10).shouldNotBeNull().rows shouldBe allView.firstPage
            store.verifyComplete(allRef).shouldNotBeNull().firstPage shouldBe allView.firstPage
            allView.firstPage.size shouldBe 1

            val nullRef =
                store
                    .materializeRows(
                        UUID.randomUUID(),
                        listOf(ColumnSchema("nn", LogicalType.NULL)),
                        sequenceOf(listOf(null)),
                        300,
                    ).reference
            val nullView = assertAllStoreReads(store, nullRef, listOf(listOf(null)))
            val coveredTypes = (allView.schema + nullView.schema).map { it.type }.toSet()
            coveredTypes shouldBe LogicalType.entries.toSet()
        }

    private fun materializePg(
        store: RedisResultStore,
        setup: String,
        sql: String,
    ): ResultReference =
        DriverManager.getConnection(customerDb.jdbcUrl, customerDb.username, customerDb.password).use { conn ->
            conn.createStatement().use { stmt ->
                if (setup.isNotEmpty()) stmt.execute(setup)
                stmt.executeQuery(sql).use { rs ->
                    runBlocking { store.materialize(UUID.randomUUID(), rs, Dialect.POSTGRES, 300).reference }
                }
            }
        }

    private fun assertAllStoreReads(
        store: RedisResultStore,
        ref: ResultReference,
        expected: List<List<Any?>>,
    ): StoredResultView {
        val described = store.describe(ref).shouldNotBeNull()
        described.firstPage shouldBe expected
        store.page(ref, offset = 0, limit = 10).shouldNotBeNull().rows shouldBe expected
        store.verifyComplete(ref).shouldNotBeNull().firstPage shouldBe expected
        return described
    }

    @Test
    fun `confirmed local write settles lost-ack committed binding and fenced failed binding with a single customer write`() =
        runBlocking<Unit> {
            resetCustomerOrders()
            // Case 1: lost ack after BIND_SQL committed -> SUCCESS, result_unavailable = false, 1 reference, 1 customer row.
            runConfirmedWriteCase(commitBeforeThrow = true)
            customerOrderCount() shouldBe 1

            resetCustomerOrders()
            // Case 2: timed-out / fenced binding after confirmed write -> SUCCESS, result_unavailable = true, 0 refs, 1 customer row.
            runConfirmedWriteCase(commitBeforeThrow = false)
            customerOrderCount() shouldBe 1
        }

    private fun runConfirmedWriteCase(commitBeforeThrow: Boolean) =
        runBlocking<Unit> {
            RedisSupport.flush(redis)
            val store = RedisResultStore(redis, ResultConfig())
            val tracker = RedisResultBudgetTracker(redis)
            val allowLate = CountDownLatch(1)
            val lateResult = AtomicBoolean(true)
            val wrapped =
                delayedBindWrapper(bindings) { binding, success ->
                    if (commitBeforeThrow) {
                        bindings.bindSuccess(binding, success) shouldBe true
                        throw DataAccessResourceFailureException("lost ack after commit")
                    } else {
                        allowLate.await(15, TimeUnit.SECONDS) shouldBe true
                        bindings.bindSuccess(binding, success).also { lateResult.set(it) }
                    }
                }
            val ds = pgCustomerDatasource()
            val registry = pgCustomerRegistry(ds)
            val planner =
                LocalWritePlanner(
                    PipelineResolver {
                        _,
                        _,
                        _,
                        ->
                        null
                    },
                    registry,
                    maxCompositionDepth = 4,
                    commitLedger = commitLedger(),
                )
            confirmedWriteHarness(store, tracker, wrapped, registry, planner).use { h ->
                val runId = UUID.randomUUID()
                val res = h.executor.execute(confirmedWriteRequest(runId, confirmedWritePipeline(ds.name)))
                res.status shouldBe ExecutionStatus.SUCCESS
                val row = executions.findById(WORKSPACE, runId).shouldNotBeNull()
                row.status shouldBe ExecutionStatus.SUCCESS
                jdbc.queryForObject(
                    "SELECT commit_confirmed_at IS NOT NULL FROM pipeline_executions WHERE execution_id = :id",
                    mapOf("id" to runId),
                    Boolean::class.java,
                ) shouldBe true
                if (commitBeforeThrow) {
                    res.resultUnavailable shouldBe false
                    row.resultUnavailable shouldBe false
                    count(runId) shouldBe 1
                    events.findByExecution(runId).map { it.eventType } shouldContain "data_ready"
                    store.describe(ResultReference.ExecutionSpecific(runId)).shouldNotBeNull().totalRows shouldBe 1L
                } else {
                    res.resultUnavailable shouldBe true
                    row.resultUnavailable shouldBe true
                    count(runId) shouldBe 0
                    events.findByExecution(runId).map { it.eventType } shouldNotContain "data_ready"
                    allowLate.countDown()
                    awaitUntil { !lateResult.get() && redis.keys("dp:result:$runId*").orEmpty().isEmpty() }
                    lateResult.get() shouldBe false
                }
            }
        }

    @Test
    fun `unconfirmed first settlement emits no terminal event and second settlement handles Bound, FencedFailed and Unconfirmed`() =
        runBlocking<Unit> {
            runOrdinaryUnconfirmedCase(
                commitOnRelease = true,
                secondUnreachable = false,
                expected = BindingSettlement.Bound,
            )
            runOrdinaryUnconfirmedCase(
                commitOnRelease = false,
                secondUnreachable = false,
                expected = BindingSettlement.FencedFailed,
            )
            runOrdinaryUnconfirmedCase(
                commitOnRelease = false,
                secondUnreachable = true,
                expected = BindingSettlement.Unconfirmed,
            )
        }

    @Test
    fun `confirmed write unconfirmed first settlement emits no terminal event and FencedUnavailable frees bytes`() =
        runBlocking<Unit> {
            resetCustomerOrders()
            RedisSupport.flush(redis)
            val tracker = RedisResultBudgetTracker(redis)
            val store = RedisResultStore(redis, ResultConfig(), policy = ResultRetentionPolicy(ResultConfig()), budgetTracker = tracker)
            val releaseBind = CountDownLatch(1)
            val secondOutcome = AtomicReference<BindingSettlement?>()
            val wrapped =
                unconfirmedBindingsWrapper(
                    releaseBind = releaseBind,
                    commitOnRelease = false,
                    secondUnreachable = false,
                    secondOutcome = secondOutcome,
                )
            val ds = pgCustomerDatasource()
            val registry = pgCustomerRegistry(ds)
            val planner =
                LocalWritePlanner(
                    PipelineResolver { _, _, _ -> null },
                    registry,
                    maxCompositionDepth = 4,
                    commitLedger = commitLedger(),
                )
            confirmedWriteHarness(store, tracker, wrapped, registry, planner).use { h ->
                val runId = UUID.randomUUID()
                val pipeline = confirmedWritePipeline(ds.name, ResultRetentionProfile.SHORT)
                val res = h.executor.execute(confirmedWriteRequest(runId, pipeline, withRetention = true))
                res.status shouldBe ExecutionStatus.SUCCESS
                res.resultUnavailable shouldBe true
                customerOrderCount() shouldBe 1
                assertFirstUnconfirmedState(runId, tracker)

                releaseBind.countDown()
                awaitUntil { secondOutcome.get() == BindingSettlement.FencedUnavailable }
                awaitUntil { redis.keys("dp:result:$runId*").orEmpty().isEmpty() && tracker.retainedExecutions(WORKSPACE, 10).isEmpty() }
                redis.keys("dp:result:$runId*").orEmpty().shouldBeEmpty()
                tracker.retainedExecutions(WORKSPACE, 10).shouldBeEmpty()
                customerOrderCount() shouldBe 1
                val row = executions.findById(WORKSPACE, runId).shouldNotBeNull()
                row.status shouldBe ExecutionStatus.SUCCESS
                row.resultUnavailable shouldBe true
            }
        }

    private suspend fun runOrdinaryUnconfirmedCase(
        commitOnRelease: Boolean,
        secondUnreachable: Boolean,
        expected: BindingSettlement,
    ) {
        RedisSupport.flush(redis)
        val tracker = RedisResultBudgetTracker(redis)
        val store = RedisResultStore(redis, ResultConfig(), policy = ResultRetentionPolicy(ResultConfig()), budgetTracker = tracker)
        val releaseBind = CountDownLatch(1)
        val secondOutcome = AtomicReference<BindingSettlement?>()
        val wrapped =
            unconfirmedBindingsWrapper(
                releaseBind = releaseBind,
                commitOnRelease = commitOnRelease,
                secondUnreachable = secondUnreachable,
                secondOutcome = secondOutcome,
            )
        val emitter = pgEmitter()
        d3Harness(store, tracker, wrapped, emitter, lifecycleTimeoutSeconds = 1).use { h ->
            val runId = UUID.randomUUID()
            val err = shouldThrow<DatapipelinesException> { h.executor.execute(d3Request(runId)) }
            err.code shouldBe PipelineErrorCodes.Result.STORAGE_UNAVAILABLE
            err.details["reason"] shouldBe "binding_unconfirmed"
            assertFirstUnconfirmedState(runId, tracker)

            releaseBind.countDown()
            awaitUntil { secondOutcome.get() == expected }
            if (expected == BindingSettlement.FencedFailed) {
                awaitUntil { redis.keys("dp:result:$runId*").orEmpty().isEmpty() && tracker.retainedExecutions(WORKSPACE, 10).isEmpty() }
                redis.keys("dp:result:$runId*").orEmpty().shouldBeEmpty()
                tracker.retainedExecutions(WORKSPACE, 10).shouldBeEmpty()
            } else {
                Thread.sleep(150)
                store.describe(ResultReference.ExecutionSpecific(runId)).shouldNotBeNull().totalRows shouldBe 3L
                tracker.retainedExecutions(WORKSPACE, 10) shouldContain runId
            }
        }
    }

    private fun assertFirstUnconfirmedState(
        runId: UUID,
        tracker: RedisResultBudgetTracker,
    ) {
        events.findByExecution(runId).map { it.eventType }.none { it in UNCONFIRMED_TERMINAL_EVENTS } shouldBe true
        redis.hasKey("dp:result:$runId:meta") shouldBe true
        redis.hasKey("dp:result:$runId:rows") shouldBe true
        tracker.retainedExecutions(WORKSPACE, 10) shouldContain runId
    }

    private fun unconfirmedBindingsWrapper(
        releaseBind: CountDownLatch,
        commitOnRelease: Boolean,
        secondUnreachable: Boolean,
        secondOutcome: AtomicReference<BindingSettlement?>,
    ): ResultBindings {
        val settleCalls = AtomicInteger()
        val unreachable = unreachableBindings()
        return object : ResultBindings by bindings {
            override fun bindSuccess(
                binding: ExecutionResultBinding,
                success: BoundSuccess,
            ): Boolean {
                releaseBind.await(15, TimeUnit.SECONDS) shouldBe true
                return if (commitOnRelease) bindings.bindSuccess(binding, success) else false
            }

            override fun settleBinding(
                executionId: UUID,
                success: BoundSuccess,
                commitConfirmed: Boolean,
            ): BindingSettlement {
                val call = settleCalls.incrementAndGet()
                val result =
                    if (call == 1 || secondUnreachable) {
                        unreachable.settleBinding(executionId, success, commitConfirmed)
                    } else {
                        bindings.settleBinding(executionId, success, commitConfirmed)
                    }
                if (call >= 2) secondOutcome.set(result)
                return result
            }
        }
    }

    private fun unreachableBindings(): ExecutionResultReferenceRepository {
        val broken =
            java.lang.reflect.Proxy.newProxyInstance(
                DataSource::class.java.classLoader,
                arrayOf(DataSource::class.java),
            ) { _, method, _ ->
                if (method.name == "getConnection") {
                    throw java.sql.SQLTransientConnectionException("metadata database unreachable")
                }
                null
            } as DataSource
        return ExecutionResultReferenceRepository(NamedParameterJdbcTemplate(broken), writeTimeoutSeconds = 1)
    }

    private fun confirmedWritePipeline(
        datasourceName: String,
        retention: ResultRetentionProfile? = null,
    ) = Fixtures.pipeline(
        nodes =
            listOf(
                Fixtures.node(
                    id = "w",
                    type = NodeType.DML,
                    source = datasourceName,
                    output = NodeOutput.Discard,
                    template = TemplateRef("write", 1),
                ),
                Fixtures.node(
                    id = "r",
                    source = datasourceName,
                    dependsOn = listOf("w"),
                    output = NodeOutput.Caller,
                    template = TemplateRef("read", 1),
                ),
            ),
        settings = retention?.let { PipelineSettings(result = ResultSettings(retention = it)) } ?: PipelineSettings(),
    )

    private fun commitLedger() =
        object : CommitLedger {
            override fun recordAttempt(executionId: UUID): Boolean = executions.markCommitAttempt(executionId)

            override fun recordConfirmed(executionId: UUID): Boolean = executions.markCommitConfirmed(executionId)

            override fun recordResultUnavailable(executionId: UUID): Boolean = executions.markResultUnavailable(executionId)
        }

    private fun confirmedWriteHarness(
        store: RedisResultStore,
        tracker: RedisResultBudgetTracker,
        resultBindings: ResultBindings,
        registry: DatasourceRegistry,
        planner: LocalWritePlanner,
    ) = ExecutorHarness(
        templateEngine =
            Fixtures.templateEngine(
                mapOf(
                    "write" to "INSERT INTO d3_orders (label) VALUES ('paid')",
                    "read" to "SELECT id, label FROM d3_orders ORDER BY id",
                ),
            ),
        registry = registry,
        config = ExecutorConfig(result = ResultConfig(), lifecycleWriteTimeoutSeconds = 1),
        resultStore = store,
        emitterOver = { pgEmitter() },
        localWritePlanner = planner,
        resultRetentionPolicy = ResultRetentionPolicy(ResultConfig()),
        resultBudgetTracker = tracker,
        resultBindings = resultBindings,
    )

    private fun confirmedWriteRequest(
        runId: UUID,
        pipeline: co.datapipelines.pipeline.Pipeline,
        withRetention: Boolean = false,
    ) = ExecuteRequest(
        executionId = runId,
        pipelineId = pipelineId,
        pipelineVersion = 1,
        pipeline = pipeline,
        userId = userId,
        workspaceId = WORKSPACE,
        triggeredVia = ExecutionTrigger.ENDPOINT,
        resultAccess = d3Pins(runId),
        resolvedResultRetention =
            if (withRetention) {
                ResultRetentionPolicy(ResultConfig()).resolveForExecution(WORKSPACE, pipeline.name, "h", pipeline.settings.result, null)
            } else {
                null
            },
    )

    private fun assertLockSettlement(
        settlesStatus: Boolean,
        commitFirst: Boolean,
        commitConfirmed: Boolean,
        expected: BindingSettlement,
    ) {
        val id = running(required = true)
        if (commitConfirmed) {
            executions.markCommitAttempt(id)
            executions.markCommitConfirmed(id)
        }
        val success = success().copy(settlesStatus = settlesStatus)
        dataSource.connection.use { conn ->
            conn.autoCommit = false
            val txRepo = ExecutionResultReferenceRepository(NamedParameterJdbcTemplate(SingleConnectionDataSource(conn, true)))
            txRepo.bindSuccess(binding(id), success) shouldBe true
            val settler = CompletableFuture.supplyAsync { bindings.settleBinding(id, success, commitConfirmed) }
            awaitLockWaiter()
            if (commitFirst) conn.commit() else conn.rollback()
            settler.get(15, TimeUnit.SECONDS) shouldBe expected
        }
        val row = executions.findById(WORKSPACE, id).shouldNotBeNull()
        when (expected) {
            BindingSettlement.Bound -> {
                row.status shouldBe if (settlesStatus) ExecutionStatus.SUCCESS else ExecutionStatus.RUNNING
                count(id) shouldBe 1
            }

            BindingSettlement.FencedFailed -> {
                row.status shouldBe ExecutionStatus.FAILED
                count(id) shouldBe 0
                bindings.bindSuccess(binding(id), success) shouldBe false
            }

            BindingSettlement.FencedUnavailable -> {
                row.status shouldBe ExecutionStatus.SUCCESS
                row.resultUnavailable shouldBe true
                count(id) shouldBe 0
                bindings.bindSuccess(binding(id), success) shouldBe false
            }

            BindingSettlement.Unconfirmed -> {
                error("unexpected Unconfirmed")
            }
        }
    }

    private fun awaitLockWaiter() {
        awaitUntil {
            val waiters =
                SharedPostgres.ownerJdbc.queryForObject(
                    "SELECT COUNT(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND query LIKE '%FOR UPDATE%'",
                    Int::class.java,
                ) ?: 0
            waiters >= 1
        }
    }

    private fun awaitUntil(predicate: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (!predicate() && System.nanoTime() < deadline) Thread.sleep(25)
        predicate() shouldBe true
    }

    private fun delayedBindWrapper(
        delegate: ExecutionResultReferenceRepository,
        onBind: (ExecutionResultBinding, BoundSuccess) -> Boolean,
    ): ResultBindings =
        object : ResultBindings by delegate {
            override fun bindSuccess(
                binding: ExecutionResultBinding,
                success: BoundSuccess,
            ): Boolean = onBind(binding, success)
        }

    private fun pgEmitter(): EventEmitter {
        val seq = AtomicInteger()
        return EventEmitter { event ->
            val confirmed =
                when (event) {
                    is ExecutionStarted -> {
                        executions.create(
                            ExecutionRecord(
                                executionId = event.executionId,
                                pipelineId = event.pipelineId,
                                pipelineVersion = event.pipelineVersion,
                                status = ExecutionStatus.RUNNING,
                                parametersJson = "{}",
                                executedBy = userId,
                                triggeredVia = ExecutionTrigger.ENDPOINT,
                                resultReferenceRequired = event.storesCallerResult,
                                resultAccess = event.resultAccess,
                            ),
                        )
                        true
                    }

                    is PipelineCompleted -> {
                        executions.complete(
                            event.executionId,
                            ExecutionStatus.SUCCESS,
                            event.completedAt,
                            event.durationMs,
                            ExecutorJson.write(event.nodeStats),
                            resultRowCount = event.resultRowCount,
                            resultSizeBytes = event.resultSizeBytes,
                            resultUnavailable = event.resultUnavailable,
                        )
                    }

                    is PipelineFailed -> {
                        executions.complete(
                            event.executionId,
                            event.status,
                            event.failedAt,
                            event.durationMs,
                            ExecutorJson.write(event.nodeStats),
                            errorJson = ExecutorJson.write(event.error),
                            failedNodeId = event.failedNodeId,
                        )
                    }

                    else -> {
                        true
                    }
                }
            if (confirmed) recordEvent(event, seq.incrementAndGet())
        }
    }

    private fun recordEvent(
        event: ExecutionEvent,
        id: Int,
    ) = events.append(ExecutionEventRecord(event.executionId, id, event.type.wire, event.timestamp, """{"type":"${event.type.wire}"}"""))

    private fun d3Harness(
        store: RedisResultStore,
        tracker: RedisResultBudgetTracker,
        resultBindings: ResultBindings,
        emitter: EventEmitter,
        lifecycleTimeoutSeconds: Int,
    ): ExecutorHarness =
        ExecutorHarness(
            templateEngine = Fixtures.templateEngine(mapOf("q.sql" to """SELECT "X" AS n FROM SYSTEM_RANGE(1, 3)""")),
            config = ExecutorConfig(result = ResultConfig(), lifecycleWriteTimeoutSeconds = lifecycleTimeoutSeconds),
            resultStore = store,
            emitterOver = { emitter },
            resultRetentionPolicy = ResultRetentionPolicy(ResultConfig()),
            resultBudgetTracker = tracker,
            resultBindings = resultBindings,
        )

    private fun d3Request(runId: UUID): ExecuteRequest {
        val pipeline =
            Fixtures.pipeline(
                nodes = listOf(Fixtures.node("q", output = NodeOutput.Caller, template = TemplateRef("q.sql", 1))),
                settings = PipelineSettings(result = ResultSettings(retention = ResultRetentionProfile.SHORT)),
            )
        return ExecuteRequest(
            executionId = runId,
            pipelineId = pipelineId,
            pipelineVersion = 1,
            pipeline = pipeline,
            userId = userId,
            workspaceId = WORKSPACE,
            triggeredVia = ExecutionTrigger.ENDPOINT,
            resultAccess = d3Pins(runId),
            resolvedResultRetention =
                ResultRetentionPolicy(ResultConfig()).resolveForExecution(WORKSPACE, pipeline.name, "h", pipeline.settings.result, null),
        )
    }

    private fun d3Pins(runId: UUID) =
        ResultAccessPins(userId, userId, WORKSPACE, ResultAudience.ENDPOINT, "GET", "/orders/$runId", "endpoint:1", 1)

    private fun resetCustomerOrders() {
        DriverManager.getConnection(customerDb.jdbcUrl, customerDb.username, customerDb.password).use { conn ->
            conn.createStatement().use { stmt ->
                stmt.execute("DROP TABLE IF EXISTS d3_orders")
                stmt.execute("CREATE TABLE d3_orders (id SERIAL PRIMARY KEY, label TEXT NOT NULL)")
            }
        }
    }

    private fun customerOrderCount(): Int =
        DriverManager.getConnection(customerDb.jdbcUrl, customerDb.username, customerDb.password).use { conn ->
            conn.createStatement().use { stmt ->
                stmt.executeQuery("SELECT COUNT(*) FROM d3_orders").use { rs ->
                    rs.next()
                    rs.getInt(1)
                }
            }
        }

    private fun pgCustomerDatasource() =
        Datasource(
            name = "pg_customer",
            displayName = "PG Customer",
            dialect = Dialect.POSTGRES,
            jdbcUrl = customerDb.jdbcUrl,
            username = customerDb.username,
            secret = customerDb.password,
        )

    private fun pgCustomerRegistry(ds: Datasource): DatasourceRegistry {
        val base = FakeDatasourceRegistry(mapOf(ds.name to ds))
        return object : DatasourceRegistry by base {
            override fun poolFor(datasource: Datasource): ConnectionPool =
                object : ConnectionPool {
                    override val name get() = datasource.name

                    override fun leaseConnection(): Connection =
                        DriverManager.getConnection(datasource.jdbcUrl, datasource.username, datasource.secret ?: "")

                    override fun close() = Unit
                }
        }
    }

    private fun running(required: Boolean): UUID =
        UUID.randomUUID().also { id ->
            executions.create(
                ExecutionRecord(
                    executionId = id,
                    pipelineId = pipelineId,
                    pipelineVersion = 1,
                    status = ExecutionStatus.RUNNING,
                    parametersJson = "{}",
                    executedBy = userId,
                    triggeredVia = ExecutionTrigger.ENDPOINT,
                    resultReferenceRequired = required,
                ),
            )
            executions.findById(WORKSPACE, id)?.completedAt.shouldBeNull()
        }

    private fun count(id: UUID): Int =
        jdbc.queryForObject("SELECT COUNT(*) FROM execution_result_references WHERE execution_id = :id", mapOf("id" to id), Int::class.java)
            ?: -1

    private fun success() = BoundSuccess(Instant.now(), 12, 240, 4_096, listOf(ColumnSchema("n", LogicalType.INTEGER)))

    private fun binding(
        id: UUID,
        reference: ResultReference = ResultReference.ExecutionSpecific(id),
    ) = ExecutionResultBinding(
        executionId = id,
        reference = reference,
        pins =
            ResultAccessPins(
                callerId = userId,
                actorId = UUID.randomUUID(),
                workspaceId = WORKSPACE,
                audience = ResultAudience.ENDPOINT,
                method = "GET",
                normalizedRoute = "/orders/1",
                operationId = "endpoint:7",
                operationVersion = 3,
                scope = mapOf("tenant" to "t-1"),
                revisions = mapOf("role" to "4"),
                keyId = "fixture-key",
                policyGranted = true,
            ),
        resource = PinnedResource(pipelineId, 1, "h"),
        attribution =
            ResultAttribution(
                triggeredVia = "ENDPOINT",
                correlationId = UUID.randomUUID(),
                keyKind = "api",
                profile = ResultRetentionProfile.LONG,
                pipelineName = "reports/x",
                bodyHash = "h",
                writtenAt = expiresAt.minusSeconds(60),
            ),
        expiresAt = expiresAt,
    )

    private companion object {
        val WORKSPACE: UUID = UUID.fromString("defa0000-0000-0000-0000-000000000001")
        val TERMINAL_EVENTS = setOf("pipeline_completed", "pipeline_failed", "execution_aborted")
        val UNCONFIRMED_TERMINAL_EVENTS = TERMINAL_EVENTS + "data_ready"
    }
}
