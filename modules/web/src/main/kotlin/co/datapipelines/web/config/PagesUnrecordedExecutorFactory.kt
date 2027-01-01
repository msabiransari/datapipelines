package co.datapipelines.web.config

import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.events.EventEmitter
import co.datapipelines.executor.CancellationFlags
import co.datapipelines.executor.CancellationRegistry
import co.datapipelines.executor.ExecutionProgress
import co.datapipelines.executor.ExecutionSlots
import co.datapipelines.executor.ExecutorConfig
import co.datapipelines.executor.ExecutorDispatcher
import co.datapipelines.executor.ExecutorMetrics
import co.datapipelines.executor.PipelineExecutor
import co.datapipelines.executor.ResultStore
import co.datapipelines.executor.ResultUrlFactory
import co.datapipelines.executor.ScriptSupport
import co.datapipelines.executor.UnrecordedPipelineRunner
import co.datapipelines.executor.UnrecordedSubPipelineRunner
import co.datapipelines.executor.WritebackRunner
import co.datapipelines.executor.pipelineExecutor
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.staging.StagingFactory
import co.datapipelines.templates.WorkspaceTemplateEngines
import java.util.UUID

/**
 * Per-workspace factory for unrecorded DP Pages [PipelineExecutor] instances and their recursive
 * [UnrecordedSubPipelineRunner] (#1352 A3).
 *
 * Uses [EventEmitter.NONE], [ExecutionProgress.NONE], and no lake append port; `executeUnrecorded`
 * bypasses `ExecutionSlots`, `ResultStore`, `ResultSharing`, `ResultBindings`, `LocalWritePlanner`,
 * `CancellationFlags`, and `WritebackRunner` completely.
 */
@Suppress("LongParameterList")
class PagesUnrecordedExecutorFactory(
    private val pipelines: PipelineRepository,
    private val templateEngines: WorkspaceTemplateEngines,
    private val datasourceRegistry: DatasourceRegistry,
    private val stagingFactory: StagingFactory,
    private val writebackRunner: WritebackRunner,
    private val resultStore: ResultStore,
    private val cancellationRegistry: CancellationRegistry,
    private val cancellationFlags: CancellationFlags,
    private val executionSlots: ExecutionSlots,
    private val dispatcher: ExecutorDispatcher,
    private val config: ExecutorConfig,
    private val resultUrls: ResultUrlFactory,
    private val metrics: ExecutorMetrics,
    private val scriptSupport: ScriptSupport,
) {
    val subPipelineRunner: UnrecordedSubPipelineRunner =
        UnrecordedPipelineRunner(
            pipelines = pipelines,
            maxCompositionDepth = config.maxCompositionDepth,
            executorFactory = ::executorFor,
        )

    fun executorFor(workspaceId: UUID): PipelineExecutor =
        pipelineExecutor(
            templateEngine = templateEngines.engineFor(workspaceId),
            datasourceRegistry = datasourceRegistry,
            stagingFactory = stagingFactory,
            writebackRunner = writebackRunner,
            resultStore = resultStore,
            eventEmitter = EventEmitter.NONE,
            cancellationRegistry = cancellationRegistry,
            cancellationFlags = cancellationFlags,
            executionSlots = executionSlots,
            dispatcher = dispatcher,
            config = config,
            resultUrls = resultUrls,
            metrics = metrics,
            progress = ExecutionProgress.NONE,
            scripts = scriptSupport,
            unrecordedSubPipelineRunner = subPipelineRunner,
        )
}
