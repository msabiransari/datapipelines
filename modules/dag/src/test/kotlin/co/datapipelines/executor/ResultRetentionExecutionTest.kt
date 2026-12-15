package co.datapipelines.executor

import co.datapipelines.events.DataReady
import co.datapipelines.pipeline.NodeOutput
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineSettings
import co.datapipelines.pipeline.ResultRetentionProfile
import co.datapipelines.pipeline.ResultSettings
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.templates.TemplateEngine
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.data.redis.core.StringRedisTemplate
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * End-to-end executor tests for #1287 A.3 over real H2 staging + real Redis:
 * - policy-controlled LONG is NEVER re-clamped to 3600 even when caller sends 1800;
 * - R01 `cache = true` computes independently on every call (zero sharing/hits);
 * - workspace budget exhaustion refuses 503 BEFORE execution_started or any work, and failures release reservations.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ResultRetentionExecutionTest {
    private val redis: StringRedisTemplate = RedisSupport.template()
    private val workspaceId = UUID.fromString("22222222-2222-2222-2222-222222222222")
    private val userId = UUID.randomUUID()
    private val pipelineId = UUID.randomUUID()

    @BeforeEach
    fun setUp() {
        RedisSupport.flush(redis)
    }

    @Test
    fun `uncached LONG bypasses executor 3600 clamp and overrides caller 1800 header`() =
        runBlocking<Unit> {
            val now = Instant.now()
            val clock = Clock.fixed(now, ZoneOffset.UTC)
            val binding = RetentionBinding("approved", setOf(ResultRetentionProfile.LONG))
            val resultConfig =
                ResultConfig(
                    retentionBindings = mapOf(workspaceId to mapOf("finance/long_p" to binding)),
                )
            val config = ExecutorConfig(result = resultConfig)
            val policy = ResultRetentionPolicy(resultConfig, clock)
            val tracker = RedisResultBudgetTracker(redis, clock)
            val store = RedisResultStore(redis, resultConfig, clock = clock, policy = policy, budgetTracker = tracker)
            val templates = Fixtures.templateEngine(mapOf("t/q.sql" to "SELECT 1 AS n"))
            val pipeline =
                Fixtures
                    .pipeline(
                        nodes =
                            listOf(
                                Fixtures.node("q", source = "tempdb", output = NodeOutput.Caller, template = TemplateRef("t/q.sql", 1)),
                            ),
                        settings = PipelineSettings(result = ResultSettings(retention = ResultRetentionProfile.LONG)),
                    ).copy(name = "finance/long_p")

            ExecutorHarness(
                templateEngine = templates,
                config = config,
                resultStore = store,
                resultRetentionPolicy = policy,
                resultBudgetTracker = tracker,
            ).use { harness ->
                val result =
                    harness.executor.execute(
                        ExecuteRequest(
                            pipelineId = pipelineId,
                            pipelineVersion = 1,
                            pipeline = pipeline,
                            userId = userId,
                            workspaceId = workspaceId,
                            resultTtlSeconds = 1800L,
                        ),
                    )
                result.status shouldBe ExecutionStatus.SUCCESS
                val dataReady =
                    harness.emitter.events
                        .filterIsInstance<DataReady>()
                        .single()
                dataReady.ttlSeconds shouldBe 86_400L
                val view = store.describe(result.resultRef!!).shouldNotBeNull()
                view.ttlSeconds shouldBe 86_400L
                view.expiresAt shouldBe now.plusSeconds(86_400L)
            }
        }

    @Test
    fun `R01 cache true executes independently on every call with distinct execution keys and zero reuse`() =
        runBlocking<Unit> {
            val renders = AtomicInteger(0)
            val templates = mockk<TemplateEngine>()
            every { templates.render(any(), any(), any()) } answers {
                val n = renders.incrementAndGet()
                "SELECT $n AS run_num"
            }
            val resultConfig = ResultConfig()
            val config = ExecutorConfig(result = resultConfig)
            val policy = ResultRetentionPolicy(resultConfig)
            val tracker = RedisResultBudgetTracker(redis)
            val store = RedisResultStore(redis, resultConfig, policy = policy, budgetTracker = tracker)
            val pipeline =
                Fixtures
                    .pipeline(
                        nodes =
                            listOf(
                                Fixtures.node("q", source = "tempdb", output = NodeOutput.Caller, template = TemplateRef("t/q.sql", 1)),
                            ),
                        settings = PipelineSettings(result = ResultSettings(cache = true)),
                    ).copy(name = "finance/cached_p")

            ExecutorHarness(
                templateEngine = templates,
                config = config,
                resultStore = store,
                resultRetentionPolicy = policy,
                resultBudgetTracker = tracker,
            ).use { harness ->
                val first = harness.executor.execute(ExecuteRequest(pipelineId, 1, pipeline, userId, workspaceId))
                val second = harness.executor.execute(ExecuteRequest(pipelineId, 1, pipeline, userId, workspaceId))

                renders.get() shouldBe 2
                first.executionId shouldBe UUID.fromString(first.resultRef!!.removePrefix("dp:result:"))
                (first.executionId != second.executionId) shouldBe true
                store.describe(first.resultRef)!!.firstPage shouldBe listOf(listOf(1))
                store.describe(second.resultRef!!)!!.firstPage shouldBe listOf(listOf(2))
            }
        }

    @Test
    fun `exhausted workspace budget refuses 503 BEFORE execution_started and failure releases reservation`() =
        runBlocking<Unit> {
            val now = Instant.now()
            val clock = Clock.fixed(now, ZoneOffset.UTC)
            val budget = WorkspaceResultBudget(maxBytes = 104_857_600L * 4, maxConcurrentFills = 1, maxResults = 1)
            val resultConfig = ResultConfig(workspaceBudgets = mapOf(workspaceId.toString() to budget))
            val config = ExecutorConfig(result = resultConfig)
            val policy = ResultRetentionPolicy(resultConfig, clock)
            val tracker = RedisResultBudgetTracker(redis, clock)
            val store = RedisResultStore(redis, resultConfig, clock = clock, policy = policy, budgetTracker = tracker)
            val templates =
                Fixtures.templateEngine(
                    mapOf(
                        "t/ok.sql" to "SELECT 1 AS n",
                        "t/bad.sql" to "SELECT * FROM nonexistent_table_xyz",
                    ),
                )
            val okPipeline =
                Fixtures
                    .pipeline(
                        nodes =
                            listOf(
                                Fixtures.node("q", source = "tempdb", output = NodeOutput.Caller, template = TemplateRef("t/ok.sql", 1)),
                            ),
                        settings = PipelineSettings(result = ResultSettings(retention = ResultRetentionProfile.SHORT)),
                    ).copy(name = "finance/b_ok")
            val badPipeline =
                okPipeline.copy(
                    name = "finance/b_bad",
                    nodes =
                        listOf(
                            Fixtures.node("q", source = "tempdb", output = NodeOutput.Caller, template = TemplateRef("t/bad.sql", 1)),
                        ),
                )

            ExecutorHarness(
                templateEngine = templates,
                config = config,
                resultStore = store,
                resultRetentionPolicy = policy,
                resultBudgetTracker = tracker,
            ).use { harness ->
                // Failed run releases its budget reservation so the next run succeeds!
                shouldThrow<PipelineExecutionFailed> {
                    harness.executor.execute(ExecuteRequest(pipelineId, 1, badPipeline, userId, workspaceId))
                }
                val first = harness.executor.execute(ExecuteRequest(pipelineId, 1, okPipeline, userId, workspaceId))
                first.status shouldBe ExecutionStatus.SUCCESS

                // maxResults = 1 is now full -> second run refused 503 BEFORE emitting any event!
                harness.emitter.events.clear()
                val ex =
                    shouldThrow<DatapipelinesException> {
                        harness.executor.execute(ExecuteRequest(pipelineId, 1, okPipeline, userId, workspaceId))
                    }
                ex.code shouldBe PipelineErrorCodes.Result.POLICY_UNAVAILABLE
                ex.details["reason"] shouldBe ResultPolicyReasons.BUDGET
                harness.emitter.events.shouldBeEmpty()
            }
        }
}
