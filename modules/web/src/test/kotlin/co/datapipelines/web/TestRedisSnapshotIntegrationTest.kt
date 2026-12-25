package co.datapipelines.web

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/**
 * [TestRedis] resets the keyspace between tests with `FLUSHALL`. With save points configured the server writes a snapshot
 * inside that command, so a slow disk outlasts the 2 s client timeout and a test fails in its `setUp` (#1384).
 */
class TestRedisSnapshotIntegrationTest {
    @Test
    fun `the shared Redis keeps nothing on disk, so a flush never waits for it`() {
        val redis = TestRedis.template()
        redis.execute { it.serverCommands().getConfig("save") }?.getProperty("save") shouldBe ""
        redis.execute { it.serverCommands().getConfig("appendonly") }?.getProperty("appendonly") shouldBe "no"

        redis.opsForValue().set("snapshot-probe", "1")
        TestRedis.flush(redis)

        redis.hasKey("snapshot-probe") shouldBe false
        TestRedis.dataFiles().shouldBeEmpty()
    }
}
