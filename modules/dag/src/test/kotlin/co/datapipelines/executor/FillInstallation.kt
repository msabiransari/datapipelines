package co.datapipelines.executor

import co.datapipelines.events.EventEmitter
import co.datapipelines.events.ExecutionAborted
import co.datapipelines.events.ExecutionEvent
import co.datapipelines.events.ExecutionStarted
import co.datapipelines.events.PipelineCompleted
import co.datapipelines.events.PipelineFailed
import co.datapipelines.templates.TemplateEngine
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.delay
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DelegatingDataSource
import java.io.Closeable
import java.sql.Connection
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * One installation's metadata rows, cache and sharing policy over the module's real Postgres and Redis (#1289). Each
 * [instance] is an application server over them: an executor, a coordinator and a recovery of its own.
 */
class FillInstallation(
    sharing: GrantingPolicy = GrantingPolicy(),
    time: Clock = Clock.systemUTC(),
) {
    val policy: GrantingPolicy = sharing
    val clock: Clock = time
    val redis: StringRedisTemplate = RedisSupport.template()
    val jdbc by lazy { NamedParameterJdbcTemplate(SharedPostgres.dataSource()) }
    val executions by lazy { ExecutionRepository(jdbc) }
    val tracker = RedisResultBudgetTracker(redis)
    val workspaceId: UUID = UUID.fromString("22222222-2222-2222-2222-222222222222")
    var userId: UUID = UUID.randomUUID()
    var pipelineId: UUID = UUID.randomUUID()

    fun reset() {
        RedisSupport.flush(redis)
        val owner = SharedPostgres.ownerJdbc
        owner.execute("TRUNCATE users, auth_identities CASCADE")
        owner.execute(
            "TRUNCATE result_restore_state, result_fill_heads, result_fill_attempts, result_waiters, " +
                "result_purge_targets, result_purge_markers CASCADE",
        )
        userId = UUID.randomUUID()
        pipelineId = UUID.randomUUID()
        owner.execute("INSERT INTO workspaces (id, name, display_name) VALUES ('$workspaceId', 'fills', 'Fills') ON CONFLICT DO NOTHING")
        SharedPostgres.insertHumanUser(
            jdbc = owner,
            email = "fills@example.com",
            displayName = "Test User",
            provider = "google",
            providerSubject = "fills",
            id = userId,
        )
        owner.execute(
            "INSERT INTO pipelines (id, name, display_name, owner_id, current_version, workspace_id)" +
                " VALUES ('$pipelineId', 'reports/shared_rows', 'X', '$userId', 1, '$workspaceId')",
        )
        owner.execute(
            "INSERT INTO pipeline_versions (pipeline_id, version, body_json, body_hash, status, created_by, released_by, released_at)" +
                " VALUES ('$pipelineId', 1, CAST('{}' AS jsonb), 'h-p', 'RELEASED', '$userId', '$userId', NOW())",
        )
    }

    fun store(config: ResultConfig = ResultConfig()) =
        RedisResultStore(redis, config, clock = clock, policy = ResultRetentionPolicy(config, clock), budgetTracker = tracker)

    /** [sql] answers every render, so a test can count or hold the computations. */
    fun instance(
        sql: () -> String,
        config: ExecutorConfig = ExecutorConfig(executionTimeoutSeconds = 60),
        store: ResultStore = store(config.result),
        meters: SimpleMeterRegistry = SimpleMeterRegistry(),
        budgetTracker: ResultBudgetTracker = tracker,
        resultBindings: ResultBindings? = null,
        database: NamedParameterJdbcTemplate = jdbc,
        executorBudget: ResultBudgetTracker = budgetTracker,
        threads: Int = FillInstance.THREADS,
    ) = FillInstance(this, sql, config, store, meters, budgetTracker, resultBindings, database, executorBudget, threads)

    /** The tracker as an executor uses it that never gets to give anything back: its server is gone, or slow to tidy up. */
    fun forgetfulBudget(): ResultBudgetTracker =
        object : ResultBudgetTracker by tracker {
            override fun release(
                workspaceId: UUID,
                executionId: UUID,
            ) = Unit
        }

    fun request(
        cache: Boolean = true,
        pageRows: Int? = null,
        config: ResultConfig = ResultConfig(),
    ): ExecuteRequest {
        val pipeline = ReuseFixtures.cachedPipeline(cache)
        return ExecuteRequest(
            executionId = UUID.randomUUID(),
            pipelineId = pipelineId,
            pipelineVersion = 1,
            pipeline = pipeline,
            userId = userId,
            workspaceId = workspaceId,
            readOnly = true,
            resultPageRows = pageRows,
            resolvedResultRetention =
                ResultRetentionPolicy(config, clock).resolveForExecution(workspaceId, pipeline.name, "h-p", pipeline.settings.result, null),
        )
    }

    fun storedFills(): List<String> =
        redis
            .keys("dp:cache:*:meta")
            .orEmpty()
            .map { it.removeSuffix(":meta") }

    fun pointers(): Set<String> = redis.keys("dp:cache:*:current").orEmpty()

    fun status(executionId: UUID): String? =
        strings("SELECT status FROM pipeline_executions WHERE execution_id = '$executionId'").singleOrNull()

    fun attempts(): List<String> = strings("SELECT state FROM result_fill_attempts ORDER BY retry_count, fence")

    fun waiter(executionId: UUID): String? = strings("SELECT state FROM result_waiters WHERE execution_id = '$executionId'").singleOrNull()

    fun strings(sql: String): List<String> =
        jdbc.jdbcTemplate.queryForList(sql, String::class.java).map { checkNotNull(it) { "SQL NULL read by: $sql" } }

    fun sql(statement: String): Int = jdbc.jdbcTemplate.update(statement)
}

@Suppress("LongParameterList") // everything a test may give one server of its own
class FillInstance(
    over: FillInstallation,
    sql: () -> String,
    settings: ExecutorConfig,
    contents: ResultStore,
    registry: SimpleMeterRegistry,
    budgetTracker: ResultBudgetTracker,
    resultBindings: ResultBindings?,
    database: NamedParameterJdbcTemplate,
    /** What the executor reserves and releases through; the coordinator always has [budgetTracker]. */
    executorBudget: ResultBudgetTracker,
    threads: Int,
) : Closeable {
    private val installation: FillInstallation = over
    val config: ExecutorConfig = settings
    val store: ResultStore = contents
    val meters: SimpleMeterRegistry = registry
    private val executions = if (database === installation.jdbc) installation.executions else ExecutionRepository(database)
    private val dispatcher = ExecutorDispatcher.forConfig(config, maxThreads = threads)
    private val metrics = ExecutorMetrics(meters)
    val cancellations = InMemoryCancellationRegistry()
    val bindings = HookedBindings(ExecutionResultReferenceRepository(database, writeTimeoutSeconds = 10))
    val index = FailingIndex(RedisReusableResultIndex(installation.redis, installation.clock))
    val guard =
        FailingGuard(
            JdbcResultRestoreGuard(
                database,
                installation.redis,
                metrics = metrics,
            ) { installation.policy.reconcileAfterRestore(it) },
        )
    val repository = ResultFillRepository(database, bindings, config.fillLease())
    val maintenance = ResultFillMaintenance(database, config.fillLease().toMillis())
    val coordinator =
        ResultFillCoordinator(
            repository,
            maintenance,
            guard,
            index,
            store,
            installation.policy,
            ResultOriginAuthorizer.ALLOW_ALL,
            config,
            dispatcher,
            cancellations,
            metrics,
            budgetTracker,
        )
    val recovery = ResultWaiterRecovery(maintenance, coordinator, store, budgetTracker, metrics)
    val sweeper =
        StaleExecutionSweeper(installation.executions, Duration.ofMinutes(60), Duration.ofSeconds(config.heartbeatSeconds), null, recovery)

    /** How long an execution of this server takes between its admission and its work, as behind a slow database. */
    @Volatile
    var slowStartMs = 0L

    private val harness =
        ExecutorHarness(
            templateEngine =
                mockk<TemplateEngine>().also { engine -> every { engine.render(any(), any(), any()) } answers { sql() } },
            config = config,
            resultStore = store,
            cancellations = cancellations,
            metrics = metrics,
            resultRetentionPolicy = ResultRetentionPolicy(config.result, installation.clock),
            resultBudgetTracker = executorBudget,
            emitterOver = { RowEmitter(installation.userId, executions, it) { slowStartMs } },
            resultBindings = resultBindings ?: bindings,
            resultSharing = ResultSharing(installation.policy, { ReuseFixtures.DEPENDENCIES }, coordinator),
        )
    val executor get() = harness.executor
    val emitter get() = harness.emitter
    val flags get() = harness.flags
    val results =
        ExecutionResults(
            store,
            bindings,
            ResultRetentionPolicy(config.result, installation.clock),
            installation.policy,
            metrics,
            clock = installation.clock,
            fills = coordinator,
        )

    fun reuse(outcome: String): Double = meters.counter(ExecutorMetrics.RESULT_REUSE, "outcome", outcome).count()

    /** The server is gone: nothing of it runs or reports any more, and nothing is tidied up. */
    fun crash() = close()

    override fun close() {
        coordinator.close()
        harness.close()
        dispatcher.close()
    }

    companion object {
        const val THREADS = 8
    }
}

/** Writes the rows the web layer's emitter writes, so admission, binding and the terminal status meet a real execution. */
class RowEmitter(
    user: UUID,
    rows: ExecutionRepository,
    recording: EventEmitter,
    private val startDelayMs: () -> Long = { 0L },
) : EventEmitter {
    private val userId = user
    private val executions = rows
    private val next: EventEmitter = recording

    override suspend fun emit(event: ExecutionEvent) {
        when (event) {
            is ExecutionStarted -> executions.create(record(event), admission = event.admission)
            is PipelineCompleted -> complete(event.executionId, ExecutionStatus.SUCCESS, event.completedAt)
            is PipelineFailed -> complete(event.executionId, event.status, event.failedAt, ExecutorJson.write(event.error))
            is ExecutionAborted -> complete(event.executionId, ExecutionStatus.ABORTED, event.abortedAt)
            else -> Unit
        }
        if (event is ExecutionStarted) delay(startDelayMs())
        next.emit(event)
    }

    private fun complete(
        executionId: UUID,
        status: ExecutionStatus,
        at: Instant,
        error: String? = null,
    ) = executions.complete(executionId, status, at, 1, "[]", errorJson = error)

    private fun record(event: ExecutionStarted) =
        ExecutionRecord(
            executionId = event.executionId,
            pipelineId = event.pipelineId,
            pipelineVersion = event.pipelineVersion,
            status = ExecutionStatus.RUNNING,
            parametersJson = "{}",
            executedBy = userId,
            triggeredVia = ExecutionTrigger.REST,
            startedAt = event.startedAt,
            resultReferenceRequired = event.storesCallerResult,
            resultAccess = event.resultAccess,
        )
}

/** One server's way to the shared database, which a test closes to stop that server's next look and nothing else. */
class PausableDatabase : DelegatingDataSource(SharedPostgres.dataSource()) {
    @Volatile
    private var gate = CountDownLatch(0)

    @Volatile
    var afterCommit: (() -> Unit)? = null

    val jdbc = NamedParameterJdbcTemplate(this)

    fun pause() {
        gate = CountDownLatch(1)
    }

    fun resume() = gate.countDown()

    override fun getConnection(): Connection {
        check(gate.await(HOLD_SECONDS, TimeUnit.SECONDS)) { "the database was never opened again" }
        val connection = super.getConnection()
        return object : Connection by connection {
            override fun commit() {
                connection.commit()
                afterCommit?.invoke()
            }
        }
    }

    private companion object {
        const val HOLD_SECONDS = 40L
    }
}

/** The real bindings, with a say before each one and a record of those that took effect. */
class HookedBindings(
    private val delegate: ResultBindings,
) : ResultBindings by delegate {
    val bound = ConcurrentHashMap<UUID, ExecutionResultBinding>()
    val successes = ConcurrentHashMap<UUID, BoundSuccess>()

    @Volatile
    var accepts: () -> Boolean = { true }

    override fun bindSuccess(
        binding: ExecutionResultBinding,
        success: BoundSuccess,
    ): Boolean {
        if (!accepts() || !delegate.bindSuccess(binding, success)) return false
        successes[binding.executionId] = success
        bound[binding.executionId] = binding
        return true
    }
}

/** An index that fails on demand before or after its work, and lets a test act right before a publication. */
class FailingIndex(
    private val delegate: ReusableResultIndex,
) : ReusableResultIndex by delegate {
    @Volatile
    var failPublish = false

    @Volatile
    var failPublishAfterApply = false

    @Volatile
    var beforePublish: (FillAttempt) -> Unit = { }

    @Volatile
    var afterPublish: (FillAttempt) -> Unit = { }

    /** Told of every lease that was written, after it was. */
    @Volatile
    var onLease: (FillAttempt) -> Unit = { }

    override fun lease(attempt: FillAttempt): Boolean = delegate.lease(attempt).also { onLease(attempt) }

    override fun publish(
        attempt: FillAttempt,
        generations: Map<String, Long>,
        totalRows: Long,
    ): PublishOutcome {
        beforePublish(attempt)
        if (failPublish) throw DataAccessResourceFailureException("publish down")
        val outcome = delegate.publish(attempt, generations, totalRows)
        afterPublish(attempt)
        if (failPublishAfterApply) throw DataAccessResourceFailureException("lost publish ack")
        return outcome
    }
}

class FailingGuard(
    private val delegate: ResultRestoreGuard,
) : ResultRestoreGuard {
    @Volatile
    var failing = false

    override fun requireReady(): ResultRestoreState {
        if (failing) throw DataAccessResourceFailureException("authority down")
        return delegate.requireReady()
    }
}

/** A computation a test holds: [reached] once per computation that started, all of them going on after [open]. */
class HeldComputation(
    private val sql: String = """SELECT "X" AS n FROM SYSTEM_RANGE(1, $ROWS)""",
) : () -> String {
    private val gate = CountDownLatch(1)
    val started = AtomicInteger()

    override fun invoke(): String {
        started.incrementAndGet()
        check(gate.await(HOLD_SECONDS, TimeUnit.SECONDS)) { "the computation was never let go" }
        return sql
    }

    fun open() = gate.countDown()

    companion object {
        const val ROWS = 240L
        private const val HOLD_SECONDS = 40L
    }
}
