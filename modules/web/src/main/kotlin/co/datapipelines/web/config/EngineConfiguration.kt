package co.datapipelines.web.config

import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.PersistenceProperties
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.executor.CancellationFlags
import co.datapipelines.executor.CancellationRegistry
import co.datapipelines.executor.ExecutionCancellationService
import co.datapipelines.executor.ExecutionEventRepository
import co.datapipelines.executor.ExecutionProgress
import co.datapipelines.executor.ExecutionRepository
import co.datapipelines.executor.ExecutionResultReferenceRepository
import co.datapipelines.executor.ExecutionResults
import co.datapipelines.executor.ExecutionSlots
import co.datapipelines.executor.ExecutorConfig
import co.datapipelines.executor.ExecutorDispatcher
import co.datapipelines.executor.ExecutorMetrics
import co.datapipelines.executor.IdempotencyStore
import co.datapipelines.executor.InMemoryCancellationRegistry
import co.datapipelines.executor.JdbcResultRestoreGuard
import co.datapipelines.executor.JdbcWritebackRunner
import co.datapipelines.executor.LocalWritePlanner
import co.datapipelines.executor.PipelineExecutor
import co.datapipelines.executor.RedisCancellationFlags
import co.datapipelines.executor.RedisIdempotencyStore
import co.datapipelines.executor.RedisResultBudgetTracker
import co.datapipelines.executor.RedisResultStore
import co.datapipelines.executor.RedisReusableResultIndex
import co.datapipelines.executor.ResultBindings
import co.datapipelines.executor.ResultBudgetTracker
import co.datapipelines.executor.ResultConfig
import co.datapipelines.executor.ResultDependencyResolver
import co.datapipelines.executor.ResultFillCoordinator
import co.datapipelines.executor.ResultFillMaintenance
import co.datapipelines.executor.ResultFillRepository
import co.datapipelines.executor.ResultOriginAuthorizer
import co.datapipelines.executor.ResultRestoreGuard
import co.datapipelines.executor.ResultRetentionCleanup
import co.datapipelines.executor.ResultRetentionPolicy
import co.datapipelines.executor.ResultSharing
import co.datapipelines.executor.ResultSharingProvider
import co.datapipelines.executor.ResultStore
import co.datapipelines.executor.ResultUrlFactory
import co.datapipelines.executor.ResultWaiterRecovery
import co.datapipelines.executor.SubPipelineRunner
import co.datapipelines.executor.WritebackRunner
import co.datapipelines.executor.fillLease
import co.datapipelines.executor.pipelineExecutor
import co.datapipelines.pipeline.ResultPolicyGate
import co.datapipelines.staging.StagingFactory
import co.datapipelines.templates.WorkspaceTemplateEngines
import io.micrometer.core.instrument.MeterRegistry
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.net.URI
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Executors

/**
 * The execution engine, assembled (module-structure §5.9, dag-executor §5.2).
 *
 * `dag` ships **no** Spring configuration — the two repositories are declared as beans
 * below ([executionRepository], [executionEventRepository]) and everything else is
 * constructed by whoever assembles the application, which is this module. That is also why
 * `mcp-server`'s autoconfiguration is `@ConditionalOnBean(PipelineExecutor::class)`: the MCP
 * surface appears precisely because the beans below exist, and would silently vanish if they did
 * not.
 */
@Configuration
@Suppress("TooManyFunctions")
class EngineConfiguration {
    @Bean
    fun executionRepository(
        jdbc: NamedParameterJdbcTemplate,
        executor: ExecutorProperties,
    ): ExecutionRepository =
        ExecutionRepository(
            jdbc,
            executor.lifecycleWriteTimeoutSeconds,
            // #326 — the crash sweep's statement bound, a constant beside its cadence (never a key).
            sweepStatementTimeoutSeconds = StaleExecutionSweepScheduler.SWEEP_STATEMENT_TIMEOUT_SECONDS,
        )

    /** #326 — the retention DELETE carries the hourly tick's statement bound; appends and reads stay unbounded. */
    @Bean
    fun executionEventRepository(jdbc: NamedParameterJdbcTemplate): ExecutionEventRepository =
        ExecutionEventRepository(jdbc, ExecutionEventRetentionScheduler.RETENTION_STATEMENT_TIMEOUT_SECONDS)

    @Bean
    fun resultConfig(properties: ResultProperties): ResultConfig = properties.toResultConfig()

    @Bean
    fun resultRetentionPolicy(config: ResultConfig): ResultRetentionPolicy = ResultRetentionPolicy(config)

    @Bean
    fun resultPolicyGate(policy: ResultRetentionPolicy): ResultPolicyGate =
        ResultPolicyGate { workspaceId, pipelineName, bodyHash, resultSettings ->
            policy.requireForReleaseOrActivation(workspaceId, pipelineName, bodyHash, resultSettings)
        }

    @Bean
    fun resultBudgetTracker(redis: StringRedisTemplate): ResultBudgetTracker = RedisResultBudgetTracker(redis)

    @Bean
    fun executorConfig(
        executor: ExecutorProperties,
        staging: StagingH2Properties,
        sse: SseProperties,
        pipelines: PipelineProperties,
        executions: ExecutionsProperties,
        result: ResultConfig,
        org: co.datapipelines.pipeline.OrgContext,
    ): ExecutorConfig =
        ExecutorConfig(
            maxParallelNodes = executor.maxParallelNodes,
            maxConcurrentExecutionsPerUser = executor.maxConcurrentExecutionsPerUser,
            maxConcurrentExecutionsPerInstance = executor.effectiveMaxConcurrentExecutionsPerInstance,
            nodeQueryTimeoutSeconds = executor.nodeQueryTimeoutSeconds,
            executionTimeoutSeconds = executor.executionTimeoutSeconds,
            // 108: the middle of the three budgets — one node, wall clock, executor-enforced.
            nodeTimeoutSeconds = executor.nodeTimeoutSeconds,
            nodeTimeoutMaxSeconds = executor.nodeTimeoutMaxSeconds,
            nodeQueryTimeoutMaxSeconds = executor.nodeQueryTimeoutMaxSeconds,
            nodeQueryTimeoutSecondsByDialect = executor.nodeQueryTimeoutSecondsByDialect,
            cancelGraceSeconds = executor.cancelGraceSeconds,
            sourceFetchSize = executor.sourceFetchSize,
            progressWriteIntervalSeconds = executor.progressWriteIntervalSeconds,
            progressSampleIntervalSeconds = executor.progressSampleIntervalSeconds,
            heartbeatSeconds = executor.heartbeatSeconds,
            // #311's caller-side wait reads the CONFIG (the 306 merge's review: the bean had forgotten it).
            lifecycleWriteTimeoutSeconds = executor.lifecycleWriteTimeoutSeconds,
            stagingMaxMemoryMb = staging.maxMemoryMb,
            // dag polls the cross-instance cancel flag on this cadence, and §10.4 promises a
            // cancellation lands "within ~one heartbeat interval" — so it IS the heartbeat.
            cancelPollIntervalSeconds = sse.heartbeatIntervalSeconds,
            maxCompositionDepth = pipelines.maxCompositionDepth,
            // 057: the failure record's detail level — the executions keyspace owns it because
            // every surface (not just the executor) carries the record.
            errorDetail = executions.errorDetail,
            result = result,
            // §3.21 (calculators §0.1): tier 1 of every execution Context. Resolved once here,
            // like every other executor setting — the executor never reads config itself.
            orgContext = org,
        )

    /** Closed on shutdown: the pool's threads are daemons, but the drain should still be orderly. */
    @Bean(destroyMethod = "close")
    fun executorDispatcher(config: ExecutorConfig): ExecutorDispatcher = ExecutorDispatcher.forConfig(config)

    @Bean
    fun executionSlots(
        config: ExecutorConfig,
        metrics: ExecutorMetrics,
    ): ExecutionSlots =
        ExecutionSlots(
            maxPerUser = config.maxConcurrentExecutionsPerUser,
            maxPerInstance = config.maxConcurrentExecutionsPerInstance,
        ).also { metrics.bindConcurrency(it) }

    @Bean
    fun executorMetrics(registry: MeterRegistry): ExecutorMetrics = ExecutorMetrics(registry)

    @Bean
    fun resultStore(
        redis: StringRedisTemplate,
        config: ResultConfig,
        metrics: ExecutorMetrics,
        policy: ResultRetentionPolicy,
        budgetTracker: ResultBudgetTracker,
    ): ResultStore = RedisResultStore(redis, config, metrics, policy = policy, budgetTracker = budgetTracker)

    /** #1288 — which stored content an execution's result is; its writes take the lifecycle writes' statement bound. */
    @Bean
    fun resultBindings(
        jdbc: NamedParameterJdbcTemplate,
        executor: ExecutorProperties,
    ): ResultBindings = ExecutionResultReferenceRepository(jdbc, executor.lifecycleWriteTimeoutSeconds)

    /**
     * #1288 — the server-owned decision that one run may be served another's result. This build ships NONE: every run
     * computes its own. There is no key, header or route that changes it; enabling sharing is a change of this bean.
     */
    @Bean
    fun resultSharingProvider(): ResultSharingProvider = ResultSharingProvider.NONE

    /** #1289 — whether the metadata store and the cache still belong together; asked before reusable content is shared. */
    @Bean
    fun resultRestoreGuard(
        jdbc: NamedParameterJdbcTemplate,
        redis: StringRedisTemplate,
        executor: ExecutorProperties,
        metrics: ExecutorMetrics,
        provider: ResultSharingProvider,
    ): ResultRestoreGuard =
        JdbcResultRestoreGuard(jdbc, redis, executor.lifecycleWriteTimeoutSeconds, metrics, provider::reconcileAfterRestore)

    /** #1289 — the settlements made from outside a run, and the bounded deletion of what they leave behind. */
    @Bean
    fun resultFillMaintenance(
        jdbc: NamedParameterJdbcTemplate,
        executor: ExecutorProperties,
        config: ExecutorConfig,
    ): ResultFillMaintenance = ResultFillMaintenance(jdbc, config.fillLease().toMillis(), executor.lifecycleWriteTimeoutSeconds)

    /** #1289 — one computation per shared result. Without a [resultSharingProvider] that grants something it has no work. */
    @Suppress("LongParameterList")
    @Bean(destroyMethod = "close")
    fun resultFillCoordinator(
        jdbc: NamedParameterJdbcTemplate,
        bindings: ResultBindings,
        maintenance: ResultFillMaintenance,
        guard: ResultRestoreGuard,
        redis: StringRedisTemplate,
        resultStore: ResultStore,
        provider: ResultSharingProvider,
        originAuthorizer: ResultOriginAuthorizer,
        executor: ExecutorProperties,
        config: ExecutorConfig,
        dispatcher: ExecutorDispatcher,
        cancellations: CancellationRegistry,
        metrics: ExecutorMetrics,
        budgetTracker: ResultBudgetTracker,
    ): ResultFillCoordinator =
        ResultFillCoordinator(
            ResultFillRepository(jdbc, bindings, config.fillLease(), executor.lifecycleWriteTimeoutSeconds),
            maintenance,
            guard,
            RedisReusableResultIndex(redis),
            resultStore,
            provider,
            originAuthorizer,
            config,
            dispatcher,
            cancellations,
            metrics,
            budgetTracker,
        )

    /** #1289 — settles executions that wait for a shared result on an instance that is gone; the stale sweep runs it. */
    @Bean
    fun resultWaiterRecovery(
        maintenance: ResultFillMaintenance,
        coordinator: ResultFillCoordinator,
        resultStore: ResultStore,
        budgetTracker: ResultBudgetTracker,
        metrics: ExecutorMetrics,
    ): ResultWaiterRecovery = ResultWaiterRecovery(maintenance, coordinator, resultStore, budgetTracker, metrics)

    /** #1288 — the reuse mechanism behind [resultSharingProvider]: the resolved graph and the shared computations. */
    @Bean
    fun resultSharing(
        provider: ResultSharingProvider,
        dependencies: ResultDependencyResolver,
        coordinator: ResultFillCoordinator,
        originAuthorizer: ResultOriginAuthorizer,
    ): ResultSharing = ResultSharing(provider, dependencies, coordinator, originAuthorizer)

    /** #1288 — the one reader of stored results: binding, access, expiry, then the bytes. */
    @Bean
    fun executionResults(
        resultStore: ResultStore,
        bindings: ResultBindings,
        policy: ResultRetentionPolicy,
        provider: ResultSharingProvider,
        metrics: ExecutorMetrics,
        originAuthorizer: ResultOriginAuthorizer,
        fills: ResultFillCoordinator,
    ): ExecutionResults =
        ExecutionResults(resultStore, bindings, policy, provider, metrics, originAuthorizer = originAuthorizer, fills = fills)

    @Bean
    fun resultRetentionCleanup(
        resultStore: ResultStore,
        budgetTracker: ResultBudgetTracker,
        meterRegistry: MeterRegistry,
    ): ResultRetentionCleanup = ResultRetentionCleanup(resultStore, budgetTracker, meterRegistry)

    /**
     * #1287 — rechecks retained policy-controlled Redis results against current local config at startup. An
     * exception leaving an `ApplicationReadyEvent` listener fails the start, and cleanup is never worth that.
     */
    @Bean
    fun resultRetentionStartupCleanup(
        cleanup: ResultRetentionCleanup,
    ): org.springframework.context.ApplicationListener<org.springframework.boot.context.event.ApplicationReadyEvent> =
        org.springframework.context.ApplicationListener {
            try {
                cleanup.sweepOnce()
            } catch (
                @Suppress("TooGenericExceptionCaught") e: RuntimeException,
            ) {
                log.warn("event=result.retention_cleanup_failed error={}", e.javaClass.simpleName)
            }
        }

    @Bean
    fun cancellationFlags(redis: StringRedisTemplate): CancellationFlags = RedisCancellationFlags(redis)

    @Bean
    fun cancellationRegistry(): CancellationRegistry = InMemoryCancellationRegistry()

    @Bean
    fun executionCancellationService(
        registry: CancellationRegistry,
        flags: CancellationFlags,
        config: ExecutorConfig,
    ): ExecutionCancellationService = ExecutionCancellationService(registry, flags, config)

    /**
     * The shutdown drain (deployment.md §8.3.1): on SIGTERM, readiness flips, then every local
     * execution is cancelled — statements first — and the flush is awaited. See
     * [ExecutionDrainLifecycle]'s KDoc for why the phase and the step order are the contract.
     */
    @Bean
    fun executionDrainLifecycle(
        cancellationService: ExecutionCancellationService,
        registry: CancellationRegistry,
        publisher: org.springframework.context.ApplicationEventPublisher,
    ): ExecutionDrainLifecycle = ExecutionDrainLifecycle(cancellationService, registry, publisher)

    @Bean
    fun idempotencyStore(redis: StringRedisTemplate): IdempotencyStore = RedisIdempotencyStore(redis)

    @Bean
    fun writebackRunner(
        registry: DatasourceRegistry,
        result: ResultConfig,
    ): WritebackRunner =
        // (write-transactions §5) The same-registration drain's byte ceiling is the configured
        // result budget (`datapipelines.result.max-size-bytes`), not a private constant: a source
        // too large to retain under the operator's own limit refuses the write before anything
        // is written. Wired here — the one assembly point — so the drain and the result store
        // cap mean the same number for the same rows.
        JdbcWritebackRunner(registry, drainMaxBytes = result.maxSizeBytes)

    /**
     * (write-transactions §3.1) The run-admission write-set planner: a ROOT execution of a
     * writable run walks its pinned graph — children resolved through the same repository
     * [co.datapipelines.pipeline.PipelineResolver] composition validation uses — and enrolls one
     * local write transaction when every eligible write targets a single registration. The
     * depth bound is the executor's own `max-composition-depth`, the same limit
     * [co.datapipelines.web.pipelines.SubPipelineExecutionRunner] enforces at runtime, so the
     * walk admits exactly the shapes the family can actually run.
     */
    @Bean
    fun localWritePlanner(
        pipelineResolver: co.datapipelines.pipeline.PipelineResolver,
        datasourceRegistry: DatasourceRegistry,
        config: ExecutorConfig,
        executionRepository: co.datapipelines.executor.ExecutionRepository,
    ): LocalWritePlanner =
        LocalWritePlanner(
            pipelineResolver,
            datasourceRegistry,
            config.maxCompositionDepth,
            co.datapipelines.executor.CommitLedger
                .over(executionRepository),
        )

    /**
     * **Carry-forward #3 — the absolute `result_url` builder.**
     *
     * rest-api §6.4.7 requires `data_ready.result_url` to be absolute, and `PipelineExecutor` takes
     * this with **no default** precisely so "forgot to wire the base URL" is a startup failure
     * rather than a wire-invalid payload nobody notices.
     *
     * The host comes from `datapipelines.auth.base-url` and from nowhere else — never from a
     * request header. Deriving it from `Host`/`X-Forwarded-Host` is exactly the hole that key
     * exists to close (auth.md §5.2): an attacker-supplied header would put an attacker's host in
     * a URL we hand to a client, and the SSE payload is emitted from a background coroutine where
     * there is no request to read anyway.
     *
     * With no base URL configured the factory stays relative — correct, safe and obviously so,
     * rather than a plausible-looking absolute URL built from a guess.
     */
    @Bean
    fun resultUrlFactory(authProperties: AuthProperties): ResultUrlFactory {
        val base =
            authProperties.baseUrl
                ?.trim()
                ?.trimEnd('/')
                ?.takeIf { it.isNotEmpty() }
                ?: return ResultUrlFactory.RELATIVE
        // Parsed once at startup: a malformed base-url must fail fast, not produce a broken URL
        // on every completed execution.
        val origin = URI.create(base)
        require(origin.scheme != null && origin.host != null) {
            "datapipelines.auth.base-url must be an absolute origin (scheme + host), was '$base'"
        }
        return ResultUrlFactory { executionId: UUID -> "$base$RESULT_PATH_PREFIX$executionId/result" }
    }

    @Suppress("LongParameterList")
    @Bean
    fun pipelineExecutorBean(
        lakeAppendPort: co.datapipelines.pipeline.LakeAppendPort? = null,
        templateEngines: WorkspaceTemplateEngines,
        datasourceRegistry: DatasourceRegistry,
        stagingFactory: StagingFactory,
        writebackRunner: WritebackRunner,
        resultStore: ResultStore,
        cancellationRegistry: CancellationRegistry,
        cancellationFlags: CancellationFlags,
        executionSlots: ExecutionSlots,
        dispatcher: ExecutorDispatcher,
        config: ExecutorConfig,
        resultUrls: ResultUrlFactory,
        metrics: ExecutorMetrics,
        subPipelineRunner: SubPipelineRunner,
        progress: ExecutionProgress,
        scriptSupport: co.datapipelines.executor.ScriptSupport,
        localWritePlanner: LocalWritePlanner,
        resultRetentionPolicy: ResultRetentionPolicy,
        resultBudgetTracker: ResultBudgetTracker,
        resultBindings: ResultBindings,
        resultSharing: ResultSharing,
    ): PipelineExecutor =
        pipelineExecutor(
            // The shared bean is a bean-of-record (mcp-server's @ConditionalOnBean); no
            // production run goes through it — the per-run executors above carry the run's
            // own workspace engine. Binding its engine to the NIL UUID (deliberately no
            // workspace) keeps an accidental render fail-closed: it resolves nothing rather
            // than reading any real workspace's templates.
            templateEngine = templateEngines.engineFor(INERT_BEAN_WORKSPACE),
            datasourceRegistry = datasourceRegistry,
            stagingFactory = stagingFactory,
            writebackRunner = writebackRunner,
            resultStore = resultStore,
            // Per-execution: the real emitter is constructed by the SSE layer for each run, because
            // it captures that run's stream, correlation id and `triggered_via`. The executor is
            // built once, so the bean-level emitter must be inert — a shared stateful emitter here
            // would cross-wire two concurrent executions' streams.
            eventEmitter = co.datapipelines.events.EventEmitter.NONE,
            cancellationRegistry = cancellationRegistry,
            cancellationFlags = cancellationFlags,
            executionSlots = executionSlots,
            dispatcher = dispatcher,
            config = config,
            resultUrls = resultUrls,
            metrics = metrics,
            // Same port the per-run executors get (composition is runner-agnostic): leaving this
            // one unwired would make a PIPELINE node fail "not wired" only on whichever path
            // happens to use the shared bean.
            subPipelineRunner = subPipelineRunner,
            progress = progress,
            scripts = scriptSupport,
            lakeAppendPort = lakeAppendPort,
            localWritePlanner = localWritePlanner,
            resultRetentionPolicy = resultRetentionPolicy,
            resultBudgetTracker = resultBudgetTracker,
            resultBindings = resultBindings,
            resultSharing = resultSharing,
        )

    /**
     * Where the event emitter's blocking JDBC/Redis writes run — since #266 the execution row's own
     * writes (the RUNNING insert, the terminal UPDATE) and the batching writers' DIRECT fallbacks;
     * the batches themselves run on each writer's own threads.
     *
     * A pool `web` owns, not the executor's: dag-executor §15.2 sizes `ExecutorDispatcher` for SQL
     * work against source databases, and putting the surface's bookkeeping on it would make
     * execution throughput a function of metadata-DB latency. Not `Dispatchers.IO` either — the
     * same argument the executor makes against sharing a JVM-wide pool applies here. Sized by
     * `datapipelines.persistence.writers` (§3.32; the constant it replaces was 4, the default).
     */
    @Bean(destroyMethod = "shutdown")
    fun eventPersistenceExecutor(persistence: PersistenceProperties): java.util.concurrent.ExecutorService =
        Executors.newFixedThreadPool(persistence.writers) { runnable ->
            Thread(runnable, "dp-event-persist").apply { isDaemon = true }
        }

    @Bean
    fun eventPersistenceDispatcher(
        // @Qualifier-pinned: `sseLogScheduler` is also an ExecutorService (ScheduledExecutorService
        // extends it), so an unqualified by-type injection is ambiguous once both beans share one
        // context — which only the assembled application does; module slice tests never saw it.
        // (The jobs' `taskScheduler`, #316, is an Executor but not an ExecutorService: it adds no
        // candidate here, and nothing injects it — Spring's @Scheduled registrar looks it up.)
        @Qualifier("eventPersistenceExecutor") executor: java.util.concurrent.ExecutorService,
    ): CoroutineDispatcher = executor.asCoroutineDispatcher()

    private companion object {
        val log: Logger = LoggerFactory.getLogger(EngineConfiguration::class.java)

        const val RESULT_PATH_PREFIX = "/api/v1/executions/"

        /**
         * The deliberately-workspace-less binding of the shared executor bean's engine (see
         * [pipelineExecutorBean]): the NIL UUID is no workspace, so template resolution through
         * it finds nothing and fails closed.
         */
        val INERT_BEAN_WORKSPACE: UUID = UUID.fromString("00000000-0000-0000-0000-000000000000")
    }
}
