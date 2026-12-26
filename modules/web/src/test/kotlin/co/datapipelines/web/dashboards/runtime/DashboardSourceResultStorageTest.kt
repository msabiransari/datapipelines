package co.datapipelines.web.dashboards.runtime

import co.datapipelines.application.dashboards.SourceLaunch
import co.datapipelines.application.dashboards.SourceOutcome
import co.datapipelines.application.endpoints.ReadOnlyPipelineRule
import co.datapipelines.executor.BudgetReservationOutcome
import co.datapipelines.executor.DirectResultSink
import co.datapipelines.executor.ExecuteRequest
import co.datapipelines.executor.ExecutedByKeyKind
import co.datapipelines.executor.ExecutionProgress
import co.datapipelines.executor.ExecutionSlots
import co.datapipelines.executor.ExecutionStatus
import co.datapipelines.executor.ExecutionTrigger
import co.datapipelines.executor.ExecutorConfig
import co.datapipelines.executor.ExecutorDispatcher
import co.datapipelines.executor.ExecutorMetrics
import co.datapipelines.executor.InMemoryCancellationRegistry
import co.datapipelines.executor.RedisCancellationFlags
import co.datapipelines.executor.RedisResultBudgetTracker
import co.datapipelines.executor.RedisResultStore
import co.datapipelines.executor.ResultBudgetTracker
import co.datapipelines.executor.ResultUrlFactory
import co.datapipelines.executor.WorkspaceResultBudget
import co.datapipelines.pipeline.Node
import co.datapipelines.pipeline.NodeOutput
import co.datapipelines.pipeline.NodeType
import co.datapipelines.pipeline.Pipeline
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineResolver
import co.datapipelines.pipeline.PipelineSettings
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.ResultRetentionProfile
import co.datapipelines.pipeline.ResultSettings
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.staging.H2StagingFactory
import co.datapipelines.templates.TemplateEngine
import co.datapipelines.templates.WorkspaceTemplateEngines
import co.datapipelines.web.TestRedis
import co.datapipelines.web.UnreachableStagingBudget
import co.datapipelines.web.pipelines.RecordingExecutionRunner
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * #1287 — a dashboard source whose pipeline declares `settings.result` still delivers directly: its rows reach the
 * refresh's sink and nothing is stored or charged. Real runner, executor, H2 staging and Redis; the same pipeline run
 * without a sink is the control that proves the Redis assertions can see a stored result.
 */
class DashboardSourceResultStorageTest {
    private val redis = TestRedis.template().also(TestRedis::flush)
    private val config = ExecutorConfig(stagingMaxMemoryMb = UnreachableStagingBudget.MEGABYTES)
    private val redisTracker = RedisResultBudgetTracker(redis)
    private val reservations = AtomicInteger()

    /** Counts what it is asked to reserve: a reservation taken and released again leaves nothing in Redis to see. */
    private val tracker =
        object : ResultBudgetTracker by redisTracker {
            override fun reserve(
                workspaceId: UUID,
                executionId: UUID,
                reservedBytes: Long,
                budget: WorkspaceResultBudget,
                leaseExpiresAt: Instant,
            ): BudgetReservationOutcome {
                reservations.incrementAndGet()
                return redisTracker.reserve(workspaceId, executionId, reservedBytes, budget, leaseExpiresAt)
            }
        }
    private val slots = ExecutionSlots(maxPerUser = 5, maxPerInstance = 10)
    private val dispatcher = ExecutorDispatcher.forConfig(config, maxThreads = 4)
    private val workspaceId = UUID.randomUUID()
    private val userId = UUID.randomUUID()

    private val pipeline =
        Pipeline(
            schemaVersion = Pipeline.SUPPORTED_SCHEMA_VERSION,
            name = "finance/source",
            displayName = "Source",
            description = "d",
            settings = PipelineSettings(result = ResultSettings(cache = true, retention = ResultRetentionProfile.SHORT)),
            parameters = emptyMap(),
            nodes =
                listOf(
                    Node(
                        id = "q",
                        description = "query",
                        type = NodeType.DQL,
                        source = "tempdb",
                        template = TemplateRef("t/q.sql", 1),
                        output = NodeOutput.Caller,
                        dependsOn = emptyList(),
                    ),
                ),
        )

    private val runner =
        RecordingExecutionRunner(
            templateEngines =
                mockk<WorkspaceTemplateEngines> {
                    every { engineFor(workspaceId) } returns
                        mockk<TemplateEngine> { every { render(any(), any(), any()) } returns "SELECT 7 AS n" }
                },
            datasourceRegistry = mockk(),
            stagingFactory = H2StagingFactory(UnreachableStagingBudget.properties()),
            writebackRunner = mockk(),
            resultStore = RedisResultStore(redis, config.result, budgetTracker = tracker),
            cancellationRegistry = InMemoryCancellationRegistry(),
            cancellationFlags = RedisCancellationFlags(redis),
            executionSlots = slots,
            executorDispatcher = dispatcher,
            executorConfig = config,
            resultUrls = ResultUrlFactory.RELATIVE,
            executorMetrics = ExecutorMetrics.inMemory(),
            executionProgress = ExecutionProgress.NONE,
            persistenceDispatcher = Dispatchers.IO,
            streams = mockk(relaxed = true),
            eventLog = mockk(relaxed = true),
            eventRepository = mockk(relaxed = true),
            executionRepository = mockk(relaxed = true),
            idempotencyStore = mockk(),
            resultBudgetTracker = tracker,
        )

    @AfterEach
    fun stopDispatcher() = dispatcher.close()

    @Test
    fun `a source's rows reach its sink and neither a stored result nor a charge is left`() {
        val delivered = mutableListOf<List<Any?>>()
        val starter =
            RecordingSourceStarter(
                runner,
                ReadOnlyPipelineRule(PipelineResolver { _, _, _ -> null }, maxCompositionDepth = 1),
                mockk<PipelineRepository> {
                    every { findVersionDetail(any(), any(), any()) } returns
                        mockk { every { status } returns PipelineVersionStatus.RELEASED }
                },
            )

        runBlocking { starter.run(launch { _, rows -> delivered += rows }) { } }.shouldBeInstanceOf<SourceOutcome.Succeeded>()

        delivered.map { row -> row.map { (it as Number).toInt() } } shouldContainExactly listOf(listOf(7))
        resultKeys().shouldBeEmpty()
        tracker.trackedWorkspaces(10).shouldBeEmpty()
        reservations.get() shouldBe 0

        // The control: without a sink the same declaration stores its rows and charges the workspace.
        val stored =
            runBlocking {
                runner.run(ExecuteRequest(UUID.randomUUID(), 1, pipeline, userId, workspaceId), workspaceId, ExecutionTrigger.MCP)
            }
        stored.status shouldBe ExecutionStatus.SUCCESS
        reservations.get() shouldBe 1
        tracker.retainedExecutions(workspaceId, 10) shouldContainExactly listOf(stored.executionId)
        redis.hasKey("dp:result:${stored.executionId}:meta") shouldBe true
    }

    /** Every result and budget key in Redis: rows, headers, reservations and charges share the prefix. */
    private fun resultKeys(): List<String> = redis.keys("dp:result:*").orEmpty().toList()

    private fun launch(sink: DirectResultSink) =
        SourceLaunch(
            refreshId = UUID.randomUUID(),
            sourceName = "revenue",
            workspaceId = workspaceId,
            userId = userId,
            executedByKeyKind = ExecutedByKeyKind.USER,
            pipelineId = UUID.randomUUID(),
            pipelineVersion = 1,
            pipeline = pipeline,
            parameters = emptyMap(),
            sink = sink,
            slot = runBlocking { checkNotNull(slots.acquireInstanceOnly(1, Duration.ZERO)).next() },
        )
}
