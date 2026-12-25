package co.datapipelines.web.config

import co.datapipelines.application.ExecutionLauncher
import co.datapipelines.application.endpoints.EndpointServeAudit
import co.datapipelines.auth.AuthAdmissionLimiter
import co.datapipelines.auth.LastUsedWorkspaceStore
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.executor.CancellationFlags
import co.datapipelines.executor.CancellationRegistry
import co.datapipelines.executor.ExecutionCancellationService
import co.datapipelines.executor.ExecutionEventRepository
import co.datapipelines.executor.ExecutionProgress
import co.datapipelines.executor.ExecutionRepository
import co.datapipelines.executor.ExecutionResults
import co.datapipelines.executor.ExecutionSlots
import co.datapipelines.executor.ExecutorConfig
import co.datapipelines.executor.ExecutorDispatcher
import co.datapipelines.executor.ExecutorJson
import co.datapipelines.executor.ExecutorMetrics
import co.datapipelines.executor.IdempotencyStore
import co.datapipelines.executor.ResultBindings
import co.datapipelines.executor.ResultConfig
import co.datapipelines.executor.ResultSharing
import co.datapipelines.executor.ResultStore
import co.datapipelines.executor.ResultUrlFactory
import co.datapipelines.executor.SubPipelineRunner
import co.datapipelines.executor.WritebackRunner
import co.datapipelines.mcp.McpExecutionRunner
import co.datapipelines.persistence.BatchingWriter
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.staging.DuckDbStagingFactory
import co.datapipelines.staging.EngineDispatchingStagingFactory
import co.datapipelines.staging.StagingFactory
import co.datapipelines.templates.WorkspaceTemplateEngines
import co.datapipelines.web.dashboards.runtime.RefreshStreamRegistry
import co.datapipelines.web.executions.CsvDownloadConverter
import co.datapipelines.web.executions.ExecutionVisibility
import co.datapipelines.web.executions.ResultCursor
import co.datapipelines.web.health.DuckDbScratchHealthIndicator
import co.datapipelines.web.health.FileSystemScratchSpaceReader
import co.datapipelines.web.health.ScratchSpace
import co.datapipelines.web.health.ScratchSpaceReader
import co.datapipelines.web.health.StagingHealthIndicator
import co.datapipelines.web.metrics.WebMetrics
import co.datapipelines.web.parameters.stream.ParameterEvaluationStreamRegistry
import co.datapipelines.web.pipelines.ExecutionStreamLauncher
import co.datapipelines.web.pipelines.McpRecordingExecutionRunner
import co.datapipelines.web.pipelines.RecordingExecutionRunner
import co.datapipelines.web.pipelines.SubPipelineExecutionRunner
import co.datapipelines.web.pipelines.WebIdempotencyMetrics
import co.datapipelines.web.ratelimit.RateLimiter
import co.datapipelines.web.ratelimit.RedisAuthAdmissionLimiter
import co.datapipelines.web.ratelimit.RedisRateLimiter
import co.datapipelines.web.sse.ExecutionEventRecorder
import co.datapipelines.web.sse.ExecutionStreamRegistry
import co.datapipelines.web.sse.SseEventLog
import co.datapipelines.web.sse.SseJson
import co.datapipelines.web.sse.SseLogStreamer
import co.datapipelines.web.ui.PipelineNames
import co.datapipelines.web.workspace.RedisLastUsedWorkspaceStore
import io.micrometer.core.instrument.MeterRegistry
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.springframework.beans.factory.ObjectProvider
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService

/**
 * The web surface's own beans: SSE stream machinery, the per-user limiter, the result cursor and
 * the execution launcher (module-structure §5.9 — `web` is the aggregation layer).
 *
 * The SSE payload mapper is `dag`'s [ExecutorJson.mapper] rather than the servlet mapper: the
 * payloads are built from executor data (`Instant`, `ColumnSchema`, `TypeMappingWarning`) and
 * `ExecutorJson` is the mapper whose module set already covers them.
 */
@Configuration
@Suppress("TooManyFunctions")
class WebSurfaceConfiguration {
    /** T114: the execution lists' one-batch-query pipeline-name lookup (076 §D). */
    @Bean
    fun pipelineNames(jdbc: NamedParameterJdbcTemplate): PipelineNames = PipelineNames(jdbc)

    /** The per-user limiter the [co.datapipelines.web.ratelimit.RateLimitFilter] enforces. */
    @Bean
    fun rateLimiter(
        redis: StringRedisTemplate,
        properties: RateLimitProperties,
    ): RateLimiter = RedisRateLimiter(redis, properties)

    /**
     * The last-used-workspace store `auth`'s resolution reads at login and writes on
     * `DP-Workspace` switches (design §5.1). The port is `auth`'s; the Redis implementation
     * lives here (module-structure §3.1 rule 3).
     */
    @Bean
    fun lastUsedWorkspaceStore(redis: StringRedisTemplate): LastUsedWorkspaceStore = RedisLastUsedWorkspaceStore(redis)

    /** #1237: shared Redis admission limiter for MFA and OAuth endpoints (fail-closed on Redis outage). */
    @Bean
    fun authAdmissionLimiter(redis: StringRedisTemplate): AuthAdmissionLimiter = RedisAuthAdmissionLimiter(redis)

    /**
     * Actuator resolves `HealthIndicator` beans by name; `h2_factory` is the health-path
     * key rest-api.md §11.1's contract promises (and `HealthController` probes), so the
     * name is pinned explicitly rather than left to the method name.
     */
    @Bean(name = ["h2_factory"])
    fun stagingHealthIndicator(stagingFactory: StagingFactory): StagingHealthIndicator = StagingHealthIndicator(stagingFactory)

    /**
     * #806 — the file-system readings of the DuckDB scratch signal (what the scratch path is, whether the process
     * may write it, its file store's usable bytes). A bean so an assembled test replaces it (`@Primary`) and pins
     * the readings instead of depending on the host's free disk.
     */
    @Bean
    fun scratchSpaceReader(): ScratchSpaceReader = FileSystemScratchSpaceReader()

    /**
     * #806 (owner ruling 2026-11-12) — the DuckDB scratch indicator, status only, on the management port's
     * `/actuator/health`. The name is pinned like `h2_factory`'s; it is NOT one of `HealthController`'s three
     * components, so `/health` and `/ready` never see it. Its threshold is one default reservation.
     */
    @Bean(name = ["duckdb_scratch"])
    fun duckDbScratchHealthIndicator(
        stagingFactory: StagingFactory,
        reader: ScratchSpaceReader,
    ): DuckDbScratchHealthIndicator =
        DuckDbScratchHealthIndicator(
            duckDbScratchSpace(stagingFactory, reader),
            duckDbFactoryOf(stagingFactory).properties.defaultReservationBytes,
        )

    /**
     * The SSE log streamer's executor (`dp-sse-log`): replays (rest-api §10.3) and idempotent-retry
     * follows, and nothing else. Not the `@Scheduled` jobs' — they have their own scheduler,
     * `SweepSchedulingConfiguration.taskScheduler` (#316); before it existed, Spring's registrar
     * fell back to this bean, the context's unique `ScheduledExecutorService`, and a slow sweep tick
     * stalled every replay.
     */
    @Bean(destroyMethod = "shutdown")
    fun sseLogScheduler(): ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "dp-sse-log").apply { isDaemon = true }
        }

    @Bean
    fun sseEventLog(redis: StringRedisTemplate): SseEventLog =
        // SseJson, not ExecutorJson: SSE payloads carry resolved java.time parameter
        // values that dag's mapper deliberately cannot serialize (T36, SseJson KDoc).
        SseEventLog(redis, SseJson.mapper)

    @Bean
    fun sseLogStreamer(
        eventLog: SseEventLog,
        scheduler: ScheduledExecutorService,
        authority: co.datapipelines.web.sse.ExecutionStreamAuthority,
    ): SseLogStreamer = SseLogStreamer(eventLog, SseJson.mapper, scheduler, authority)

    /**
     * #230 (P4): the ONE re-judgement an open execution stream makes of its subscriber before
     * every write — the same predicate a new request would run (liveness, the live `is_admin`
     * snapshot, the request path's workspace resolution, the route's permission and visibility),
     * every read through the existing auth caches.
     */
    @Bean
    fun executionStreamAuthority(
        executions: ExecutionRepository,
        principalLiveness: co.datapipelines.auth.PrincipalLiveness,
        workspaceService: co.datapipelines.auth.WorkspaceService,
        userService: co.datapipelines.auth.UserService,
        mfaRepository: co.datapipelines.auth.MfaRepository,
        sharedLoginDirectory: ObjectProvider<co.datapipelines.auth.SharedLoginDirectoryPort>,
    ): co.datapipelines.web.sse.ExecutionStreamAuthority =
        co.datapipelines.web.sse.ExecutionStreamAuthority(
            executions = executions,
            liveness = principalLiveness,
            workspaces = workspaceService,
            users = userService,
            mfaRepository = mfaRepository,
            sharedLoginDirectory = sharedLoginDirectory.getIfAvailable(),
        )

    /**
     * The execution registry plus the one per-user SSE cap's other two terms (#384). Both are read
     * through [ObjectProvider] — the refresh and evaluation registries take THIS bean eagerly, so an
     * eager reference back would close a cycle; the providers resolve inside [atStreamLimit]'s
     * callback, long after the context is built. The callbacks read each registry's OWN
     * `activeStreamsFor`, never its `atStreamLimit`: summing totals would recurse.
     */
    @Bean
    fun executionStreamRegistry(
        properties: SseProperties,
        cancellationService: ExecutionCancellationService,
        refreshStreams: ObjectProvider<RefreshStreamRegistry>,
        evaluationStreams: ObjectProvider<ParameterEvaluationStreamRegistry>,
        // SseJson, not ExecutorJson: this mapper is the SSE WIRE encoder (ExecutionStream.send).
        // A DATE/TIME parameter reaches execution_started as java.time, and ExecutorJson has no
        // jsr310 — worse, InvalidDefinitionException IS an IOException, which send() catches as
        // "client disconnected", so the stream dies AND cancel-on-disconnect aborts a healthy
        // execution ~30s later. T36, second path (the f659f4a fix covered only the replay log).
    ): ExecutionStreamRegistry =
        ExecutionStreamRegistry(
            properties,
            cancellationService,
            SseJson.mapper,
            otherStreams = { userId ->
                refreshStreams.getObject().activeStreamsFor(userId) +
                    evaluationStreams.getObject().activeStreamsFor(userId)
            },
        )

    @Bean
    fun webMetrics(
        registry: MeterRegistry,
        streams: ExecutionStreamRegistry,
        // #266 — every batching writer in the context (audit, execution_events, replay_log).
        writers: ObjectProvider<BatchingWriter<*>>,
        // #806 — the DuckDB scratch gauges read the factory's budget and the scratch directory's space.
        stagingFactory: StagingFactory,
        scratchSpaceReader: ScratchSpaceReader,
    ): WebMetrics =
        WebMetrics(registry).also { metrics ->
            metrics.bindStreams(streams)
            writers.orderedStream().forEach(metrics::bindPersistence)
            metrics.bindScratch(duckDbFactoryOf(stagingFactory).budget, duckDbScratchSpace(stagingFactory, scratchSpaceReader))
        }

    @Bean
    fun resultCursor(
        executions: ExecutionRepository,
        results: ExecutionResults,
        resultConfig: ResultConfig,
        metrics: WebMetrics,
        visibility: ExecutionVisibility,
        // #1338 r7 V1: a session CSV download is judged again before every page after the first.
        authority: co.datapipelines.web.sse.ExecutionStreamAuthority,
    ): ResultCursor = ResultCursor(executions, results, resultConfig, metrics, visibility, authority)

    /** Puts an opened CSV result on the wire, for both result routes (rest-api §7.5). */
    @Bean
    fun csvDownloadConverter(): CsvDownloadConverter = CsvDownloadConverter()

    /**
     * The scope execute coroutines launch into. `SupervisorJob`: one execution's failure must not
     * cancel another's. The executor does its own dispatcher switching for blocking work
     * (dag-executor §15.2), so the launch context only ever orchestrates.
     *
     * The holder class exists because `CoroutineScope.cancel` is an extension, not a member —
     * `destroyMethod` cannot see it.
     */
    @Bean(destroyMethod = "close")
    fun executionScope(): ExecutionCoroutineScope = ExecutionCoroutineScope()

    /** A [CoroutineScope] with a real `close()` for the container's shutdown drain. */
    class ExecutionCoroutineScope :
        CoroutineScope,
        java.io.Closeable {
        private val job = SupervisorJob()
        override val coroutineContext = job + Dispatchers.Default

        override fun close() {
            job.cancel()
        }
    }

    /**
     * The composition runtime (design 2026-08-13-pipeline-node-type §4.1): dag's `SubPipelineRunner`
     * port implemented over the shared engine collaborators plus the pipeline registry — the one
     * collaborator [McpRecordingExecutionRunner] does not need and this one cannot work without.
     * Both execution entry points (the SSE launcher, the MCP runner) take it so a PIPELINE node
     * behaves identically however the parent was started.
     */
    @Suppress("LongParameterList")
    @Bean
    fun subPipelineRunner(
        lakeAppendPort: co.datapipelines.pipeline.LakeAppendPort? = null,
        scriptSupport: co.datapipelines.executor.ScriptSupport,
        pipelines: PipelineRepository,
        templateEngines: WorkspaceTemplateEngines,
        datasourceRegistry: DatasourceRegistry,
        stagingFactory: StagingFactory,
        writebackRunner: WritebackRunner,
        resultStore: ResultStore,
        cancellationRegistry: CancellationRegistry,
        cancellationFlags: CancellationFlags,
        executionSlots: ExecutionSlots,
        executorDispatcher: ExecutorDispatcher,
        executorConfig: ExecutorConfig,
        resultUrls: ResultUrlFactory,
        executorMetrics: ExecutorMetrics,
        executionProgress: ExecutionProgress,
        persistenceDispatcher: CoroutineDispatcher,
        streams: ExecutionStreamRegistry,
        eventLog: SseEventLog,
        eventRepository: ExecutionEventRepository,
        executionRepository: ExecutionRepository,
        eventRecorder: ExecutionEventRecorder,
        resultBindings: ResultBindings,
    ): SubPipelineRunner =
        SubPipelineExecutionRunner(
            lakeAppendPort = lakeAppendPort,
            pipelines = pipelines,
            templateEngines = templateEngines,
            datasourceRegistry = datasourceRegistry,
            stagingFactory = stagingFactory,
            writebackRunner = writebackRunner,
            resultStore = resultStore,
            cancellationRegistry = cancellationRegistry,
            cancellationFlags = cancellationFlags,
            executionSlots = executionSlots,
            executorDispatcher = executorDispatcher,
            executorConfig = executorConfig,
            resultUrls = resultUrls,
            executorMetrics = executorMetrics,
            executionProgress = executionProgress,
            persistenceDispatcher = persistenceDispatcher,
            streams = streams,
            eventLog = eventLog,
            eventRepository = eventRepository,
            executionRepository = executionRepository,
            scriptSupport = scriptSupport,
            eventRecorder = eventRecorder,
            resultBindings = resultBindings,
        )

    /**
     * The cross-aggregate launch decision (056/D6): resolve the version, bind the parameters,
     * settle the idempotency reservation. Declared here because `modules/application` ships no
     * Spring configuration of its own — `web` is the aggregation layer (§5.9) — and consumed by
     * BOTH surfaces: [executionStreamLauncher] below and, through `mcp-server`'s
     * autoconfiguration, the `pipelines_execute` tool. That shared bean is what makes MCP execute
     * idempotent; before 056 the tool had no reservation at all (ARCH-AUDIT S2/D6).
     */
    @Bean
    fun executionLauncher(
        idempotencyStore: IdempotencyStore,
        idempotency: IdempotencyProperties,
        metrics: WebMetrics,
    ): ExecutionLauncher =
        ExecutionLauncher(
            idempotencyStore = idempotencyStore,
            idempotencyTtlSeconds = idempotency.ttlSeconds,
            metrics = WebIdempotencyMetrics(metrics),
        )

    @Suppress("LongParameterList")
    @Bean
    fun executionStreamLauncher(
        lakeAppendPort: co.datapipelines.pipeline.LakeAppendPort? = null,
        scriptSupport: co.datapipelines.executor.ScriptSupport,
        templateEngines: WorkspaceTemplateEngines,
        datasourceRegistry: DatasourceRegistry,
        stagingFactory: StagingFactory,
        writebackRunner: WritebackRunner,
        resultStore: ResultStore,
        cancellationRegistry: CancellationRegistry,
        cancellationFlags: CancellationFlags,
        executionSlots: ExecutionSlots,
        executorDispatcher: ExecutorDispatcher,
        executorConfig: ExecutorConfig,
        resultUrls: ResultUrlFactory,
        executorMetrics: ExecutorMetrics,
        executionProgress: ExecutionProgress,
        persistenceDispatcher: CoroutineDispatcher,
        streams: ExecutionStreamRegistry,
        eventLog: SseEventLog,
        streamer: SseLogStreamer,
        authority: co.datapipelines.web.sse.ExecutionStreamAuthority,
        eventRepository: ExecutionEventRepository,
        executionRepository: ExecutionRepository,
        launcher: ExecutionLauncher,
        scope: CoroutineScope,
        subPipelineRunner: SubPipelineRunner,
        eventRecorder: ExecutionEventRecorder,
        localWritePlanner: co.datapipelines.executor.LocalWritePlanner,
        resultRetentionPolicy: co.datapipelines.executor.ResultRetentionPolicy,
        resultBudgetTracker: co.datapipelines.executor.ResultBudgetTracker,
        resultBindings: ResultBindings,
        resultSharing: ResultSharing,
        results: ExecutionResults,
    ): ExecutionStreamLauncher =
        ExecutionStreamLauncher(
            lakeAppendPort = lakeAppendPort,
            templateEngines = templateEngines,
            datasourceRegistry = datasourceRegistry,
            stagingFactory = stagingFactory,
            writebackRunner = writebackRunner,
            resultStore = resultStore,
            cancellationRegistry = cancellationRegistry,
            cancellationFlags = cancellationFlags,
            executionSlots = executionSlots,
            executorDispatcher = executorDispatcher,
            executorConfig = executorConfig,
            resultUrls = resultUrls,
            executorMetrics = executorMetrics,
            executionProgress = executionProgress,
            persistenceDispatcher = persistenceDispatcher,
            streams = streams,
            eventLog = eventLog,
            streamer = streamer,
            authority = authority,
            eventRepository = eventRepository,
            executionRepository = executionRepository,
            launcher = launcher,
            // Feeds ExecutionStream too — same reason as above.
            mapper = SseJson.mapper,
            scope = scope,
            subPipelineRunner = subPipelineRunner,
            scriptSupport = scriptSupport,
            eventRecorder = eventRecorder,
            localWritePlanner = localWritePlanner,
            resultRetentionPolicy = resultRetentionPolicy,
            resultBudgetTracker = resultBudgetTracker,
            resultBindings = resultBindings,
            resultSharing = resultSharing,
            results = results,
        )

    /**
     * The recording execution path for MCP-originated runs (P7). `mcp-server`'s autoconfiguration
     * picks this up through its own [McpExecutionRunner] port — `web` depends on `mcp-server`,
     * never the reverse, so the port lives there and the implementation here. Shares every engine
     * collaborator with [executionStreamLauncher]; what it deliberately lacks is anything stream-shaped.
     */
    @Suppress("LongParameterList")
    @Bean
    fun recordingExecutionRunner(
        lakeAppendPort: co.datapipelines.pipeline.LakeAppendPort? = null,
        idempotencyStore: IdempotencyStore,
        scriptSupport: co.datapipelines.executor.ScriptSupport,
        templateEngines: WorkspaceTemplateEngines,
        datasourceRegistry: DatasourceRegistry,
        stagingFactory: StagingFactory,
        writebackRunner: WritebackRunner,
        resultStore: ResultStore,
        cancellationRegistry: CancellationRegistry,
        cancellationFlags: CancellationFlags,
        executionSlots: ExecutionSlots,
        executorDispatcher: ExecutorDispatcher,
        executorConfig: ExecutorConfig,
        resultUrls: ResultUrlFactory,
        executorMetrics: ExecutorMetrics,
        executionProgress: ExecutionProgress,
        persistenceDispatcher: CoroutineDispatcher,
        streams: ExecutionStreamRegistry,
        eventLog: SseEventLog,
        eventRepository: ExecutionEventRepository,
        executionRepository: ExecutionRepository,
        subPipelineRunner: SubPipelineRunner,
        eventRecorder: ExecutionEventRecorder,
        localWritePlanner: co.datapipelines.executor.LocalWritePlanner,
        resultRetentionPolicy: co.datapipelines.executor.ResultRetentionPolicy,
        resultBudgetTracker: co.datapipelines.executor.ResultBudgetTracker,
        resultBindings: ResultBindings,
        resultSharing: ResultSharing,
    ): RecordingExecutionRunner =
        RecordingExecutionRunner(
            lakeAppendPort = lakeAppendPort,
            templateEngines = templateEngines,
            datasourceRegistry = datasourceRegistry,
            stagingFactory = stagingFactory,
            writebackRunner = writebackRunner,
            resultStore = resultStore,
            cancellationRegistry = cancellationRegistry,
            cancellationFlags = cancellationFlags,
            executionSlots = executionSlots,
            executorDispatcher = executorDispatcher,
            executorConfig = executorConfig,
            resultUrls = resultUrls,
            executorMetrics = executorMetrics,
            executionProgress = executionProgress,
            persistenceDispatcher = persistenceDispatcher,
            streams = streams,
            eventLog = eventLog,
            eventRepository = eventRepository,
            executionRepository = executionRepository,
            subPipelineRunner = subPipelineRunner,
            scriptSupport = scriptSupport,
            eventRecorder = eventRecorder,
            idempotencyStore = idempotencyStore,
            // This runner serves the writable roots the stream does not: MCP runs, published
            // endpoints and the scheduler — same planner, same run-admission gate.
            localWritePlanner = localWritePlanner,
            resultRetentionPolicy = resultRetentionPolicy,
            resultBudgetTracker = resultBudgetTracker,
            resultBindings = resultBindings,
            resultSharing = resultSharing,
        )

    /**
     * `mcp-server`'s port over the shared runner (074). A thin adapter, so "how an in-process
     * execution is recorded" has exactly one implementation — the endpoint surface uses the same
     * [RecordingExecutionRunner] with `ExecutionTrigger.ENDPOINT`.
     */
    @Bean
    fun mcpExecutionRunner(runner: RecordingExecutionRunner): McpExecutionRunner = McpRecordingExecutionRunner(runner)
}

/**
 * #806 — the DuckDB factory's scratch directory as the `duckdb_scratch` indicator and the `usable` gauge read it,
 * through the context's one [ScratchSpaceReader] bean. Holds no state of its own, so each reader gets its own.
 */
internal fun duckDbScratchSpace(
    stagingFactory: StagingFactory,
    reader: ScratchSpaceReader,
): ScratchSpace = ScratchSpace(duckDbFactoryOf(stagingFactory).properties.scratchDir, reader)

/**
 * #806 — the DuckDB factory behind the context's [StagingFactory]: the production bean is an
 * [EngineDispatchingStagingFactory] (`DomainConfiguration.stagingFactory`), whose `duckDb` delegate owns the scratch
 * budget and directory. Any other shape fails the context — the scratch signal never degrades silently to nothing.
 */
internal fun duckDbFactoryOf(stagingFactory: StagingFactory): DuckDbStagingFactory =
    when (stagingFactory) {
        is EngineDispatchingStagingFactory -> stagingFactory.duckDb
        is DuckDbStagingFactory -> stagingFactory
        else -> error("the DuckDB scratch signal (#806) needs the DuckDB staging factory, not a ${stagingFactory.javaClass.name}")
    }
