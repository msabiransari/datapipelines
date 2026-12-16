package co.datapipelines.executor

import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.events.EventEmitter
import co.datapipelines.staging.StagingFactory
import co.datapipelines.templates.TemplateEngine
import java.io.Closeable

/**
 * A fully wired [PipelineExecutor] over real staging (H2), a real dispatcher, and in-memory
 * stand-ins for Redis.
 *
 * Everything the executor's own logic depends on is real: the DAG, the semaphores, the
 * coroutines, the staging database, the JDBC drivers. Only Redis is substituted, and the Redis
 * implementations have their own container-backed suites.
 */
class ExecutorHarness(
    templateEngine: TemplateEngine,
    registry: DatasourceRegistry = FakeDatasourceRegistry(emptyMap()),
    val config: ExecutorConfig = ExecutorConfig(maxParallelNodes = 4, executionTimeoutSeconds = 60),
    val resultStore: ResultStore = InMemoryResultStore(),
    stagingFactory: StagingFactory = Fixtures.stagingFactory(),
    val auditSink: ExecutionAwareAuditSink? = null,
    val cancellations: InMemoryCancellationRegistry = InMemoryCancellationRegistry(),
    val metrics: ExecutorMetrics = ExecutorMetrics.inMemory(),
    /** Injected only by tests that must observe (or forbid) slot acquisition — normally real. */
    executionSlots: ExecutionSlots? = null,
    /** The composition port (design §4.1) — wired by tests that exercise PIPELINE nodes. */
    subPipelineRunner: SubPipelineRunner? = null,
    /** The live-progress sink (108 §D) — wired by tests that observe it; NONE everywhere else. */
    progress: ExecutionProgress = ExecutionProgress.NONE,
    /** The calculator-catalog lookup (121) — wired by tests that exercise a fixture kind. */
    calculatorKinds: (String) -> co.datapipelines.calculators.CalculatorKind? =
        co.datapipelines.calculators.CalculatorRegistry::find,
    /** The SCRIPT-node collaborators (7c, #7) — wired by tests that exercise a SCRIPT node. */
    scripts: ScriptSupport? = null,
    lakeAppendPort: co.datapipelines.pipeline.LakeAppendPort? = null,
    /** The preflight write-set planner (#1033) — null keeps the executor on the pre-feature gate-off. */
    localWritePlanner: LocalWritePlanner? = null,
    /** (#1035) Makes the emitter throw for the events it names — result delivery failing after the commit. */
    emitterFailsOn: (co.datapipelines.events.ExecutionEvent) -> Throwable? = { null },
    resultRetentionPolicy: ResultRetentionPolicy = ResultRetentionPolicy(config.result),
    resultBudgetTracker: ResultBudgetTracker = ResultBudgetTracker.NONE,
    /** #1287 — the emitter the executor is given, over the recording one; the recording one by default. */
    emitterOver: (RecordingEmitter) -> EventEmitter = { it },
    /** #1288 — where a run is bound to its content, and the policy that may share it; neither by default. */
    resultBindings: ResultBindings = ResultBindings.EXECUTION_OWNED,
    resultSharing: ResultSharing = ResultSharing.NONE,
) : Closeable {
    val emitter = RecordingEmitter(emitterFailsOn)
    val flags = InMemoryCancellationFlags()
    val slots =
        executionSlots ?: ExecutionSlots(config.maxConcurrentExecutionsPerUser, config.maxConcurrentExecutionsPerInstance)
            .also { metrics.bindConcurrency(it) }

    /** Deliberately small: a bounded pool is what the deadlock test needs to be honest. */
    private val dispatcher = ExecutorDispatcher.forConfig(config, maxThreads = DISPATCHER_THREADS)

    val executor: PipelineExecutor =
        pipelineExecutor(
            templateEngine = templateEngine,
            datasourceRegistry = registry,
            stagingFactory = stagingFactory,
            writebackRunner = JdbcWritebackRunner(registry, drainMaxBytes = config.result.maxSizeBytes),
            resultStore = resultStore,
            eventEmitter = emitterOver(emitter),
            cancellationRegistry = cancellations,
            progress = progress,
            cancellationFlags = flags,
            executionSlots = slots,
            dispatcher = dispatcher,
            config = config,
            // Test-only fixture: production must inject an absolute builder (F6).
            resultUrls = ResultUrlFactory.RELATIVE,
            metrics = metrics,
            auditSink = auditSink,
            subPipelineRunner = subPipelineRunner,
            calculatorKinds = calculatorKinds,
            scripts = scripts,
            lakeAppendPort = lakeAppendPort,
            localWritePlanner = localWritePlanner,
            resultRetentionPolicy = resultRetentionPolicy,
            resultBudgetTracker = resultBudgetTracker,
            resultBindings = resultBindings,
            resultSharing = resultSharing,
        )

    override fun close() {
        dispatcher.close()
    }

    private companion object {
        const val DISPATCHER_THREADS = 8
    }
}
