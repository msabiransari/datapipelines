package co.datapipelines.web.config

import co.datapipelines.executor.OperationObserver
import co.datapipelines.executor.RedisResultBudgetTracker
import co.datapipelines.executor.RedisResultStore
import co.datapipelines.executor.ResolvedResultRetention
import co.datapipelines.executor.ResultConfig
import co.datapipelines.executor.ResultReference
import co.datapipelines.executor.ResultRetentionCleanup
import co.datapipelines.pipeline.ResultRetentionProfile
import co.datapipelines.typesystem.ColumnSchema
import co.datapipelines.typesystem.LogicalType
import co.datapipelines.web.TestRedis
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.springframework.boot.context.event.ApplicationReadyEvent
import java.util.UUID

/** #1287 — the startup retention pass can never fail the start: an exception leaving a ready listener would. */
class ResultRetentionStartupCleanupTest {
    private val redis = TestRedis.template().also(TestRedis::flush)

    @Test
    fun `an unreadable stored header is removed at startup and the start continues`() {
        val tracker = RedisResultBudgetTracker(redis)
        val store = RedisResultStore(redis, ResultConfig(), budgetTracker = tracker)
        val workspaceId = UUID.randomUUID()
        val executionId = UUID.randomUUID()
        val retention =
            ResolvedResultRetention(
                600L,
                ResultRetentionProfile.SHORT,
                workspaceId = workspaceId,
                pipelineName = "finance/p",
                bodyHash = "h",
            )
        val schema = listOf(ColumnSchema("id", LogicalType.INTEGER))
        runBlocking { store.materializeRows(executionId, schema, sequenceOf(listOf(1)), 600L, OperationObserver.NONE, retention) }
        tracker.retainedExecutions(workspaceId, 10) shouldBe listOf(executionId)
        redis.opsForValue().set("${ResultReference.ExecutionSpecific(executionId).locator}:meta", "{not json")

        start(ResultRetentionCleanup(store, tracker))

        redis.hasKey("${ResultReference.ExecutionSpecific(executionId).locator}:meta") shouldBe false
        redis.hasKey("${ResultReference.ExecutionSpecific(executionId).locator}:rows") shouldBe false
        tracker.retainedExecutions(workspaceId, 10).shouldBeEmpty()
    }

    @Test
    fun `a cleanup that throws does not stop the start`() {
        val broken = mockk<ResultRetentionCleanup> { every { sweepOnce() } throws RuntimeException("boom") }

        start(broken)

        verify(exactly = 1) { broken.sweepOnce() }
    }

    private fun start(cleanup: ResultRetentionCleanup) =
        EngineConfiguration().resultRetentionStartupCleanup(cleanup).onApplicationEvent(mockk<ApplicationReadyEvent>())
}
