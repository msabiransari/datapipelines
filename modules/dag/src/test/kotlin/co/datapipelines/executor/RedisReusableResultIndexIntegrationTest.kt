package co.datapipelines.executor

import co.datapipelines.pipeline.ResultRetentionProfile
import co.datapipelines.typesystem.ColumnSchema
import co.datapipelines.typesystem.LogicalType
import io.kotest.assertions.withClue
import io.kotest.matchers.longs.shouldBeLessThanOrEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.DefaultRedisScript
import java.util.UUID
import java.util.concurrent.TimeUnit

/** #1288 A.2 — publication is conditional on complete content, expected generations and the pointer the caller saw. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RedisReusableResultIndexIntegrationTest {
    private val redis: StringRedisTemplate = RedisSupport.template()
    private val store = RedisResultStore(redis, ResultConfig())
    private val index = RedisReusableResultIndex(redis)
    private val digest = ResultDigest("0f".repeat(32))
    private val generations = mapOf("data" to 3L, "visibility" to 1L)
    private val empty = SlotSnapshot(pointer = null, fill = null)

    @BeforeEach
    fun setUp() = RedisSupport.flush(redis)

    @Test
    fun `a complete fill is published and found, with a pointer that never outlives it`() =
        runBlocking<Unit> {
            val fill = write(rows = 3)

            index.publish(fill, empty, generations, totalRows = 3) shouldBe PublishOutcome.PUBLISHED

            index
                .current(digest, generations)
                .fill
                .shouldNotBeNull()
                .reference shouldBe fill
            // One atomic read: two separate TTL calls can straddle a millisecond and compare two different moments.
            val lead =
                redis.execute(
                    DefaultRedisScript("return redis.call('PTTL', KEYS[1]) - redis.call('PTTL', KEYS[2])", Long::class.java),
                    listOf(ResultReference.currentPointer(digest), "${fill.locator}:meta"),
                )
            lead.shouldNotBeNull() shouldBeLessThanOrEqual 0L
        }

    @Test
    fun `an empty result is complete`() =
        runBlocking<Unit> {
            val fill = write(rows = 0)

            index.publish(fill, empty, generations, totalRows = 0) shouldBe PublishOutcome.PUBLISHED
            index
                .current(digest, generations)
                .fill
                .shouldNotBeNull()
                .reference shouldBe fill
        }

    @Test
    fun `incomplete content is never published`() =
        runBlocking<Unit> {
            val damage =
                mapOf<String, (ResultReference.Reusable) -> Unit>(
                    "a row is missing" to { redis.opsForList().leftPop("${it.locator}:rows") },
                    "the rows are gone" to { redis.delete("${it.locator}:rows") },
                    "the header is gone" to { redis.delete("${it.locator}:meta") },
                    "the header is about to expire" to { redis.expire("${it.locator}:meta", 900, TimeUnit.MILLISECONDS) },
                    "the rows are about to expire" to { redis.expire("${it.locator}:rows", 900, TimeUnit.MILLISECONDS) },
                )
            damage.forEach { (what, apply) ->
                withClue(what) {
                    val fill = write(rows = 3)
                    apply(fill)
                    index.publish(fill, empty, generations, totalRows = 3) shouldBe PublishOutcome.NOT_PUBLISHABLE
                    redis.hasKey(ResultReference.currentPointer(digest)) shouldBe false
                }
            }
        }

    @Test
    fun `content written under other generations is never published`() =
        runBlocking<Unit> {
            val others = listOf(mapOf("data" to 4L, "visibility" to 1L), mapOf("data" to 3L), generations + ("eviction" to 1L))

            others.forEach { other ->
                withClue(other) {
                    index.publish(write(rows = 1, generations = other), empty, generations, 1) shouldBe PublishOutcome.NOT_PUBLISHABLE
                }
            }
        }

    @Test
    fun `the slower of two fills leaves the pointer and keeps its own content`() =
        runBlocking<Unit> {
            val slower = write(rows = 2)
            val faster = write(rows = 2)
            index.publish(faster, empty, generations, 2) shouldBe PublishOutcome.PUBLISHED

            index.publish(slower, empty, generations, 2) shouldBe PublishOutcome.POINTER_MOVED

            index
                .current(digest, generations)
                .fill
                .shouldNotBeNull()
                .reference shouldBe faster
            store.describe(slower).shouldNotBeNull().totalRows shouldBe 2
        }

    @Test
    fun `a rotation replaces the pointer it saw and leaves the older fill readable`() =
        runBlocking<Unit> {
            val older = write(rows = 2)
            index.publish(older, empty, generations, 2)
            val newer = write(rows = 2)

            index.publish(newer, index.current(digest, generations), generations, 2) shouldBe PublishOutcome.PUBLISHED

            index
                .current(digest, generations)
                .fill
                .shouldNotBeNull()
                .reference shouldBe newer
            store
                .page(older, 0, 10)
                .shouldNotBeNull()
                .rows.size shouldBe 2
        }

    @Test
    fun `a stale pointer is ignored`() =
        runBlocking<Unit> {
            val fill = write(rows = 2)
            index.publish(fill, empty, generations, 2)
            index.current(digest, generations + ("data" to 4L)).fill.shouldBeNull()
            index.current(ResultDigest("1f".repeat(32)), generations).fill.shouldBeNull()

            redis.opsForList().leftPop("${fill.locator}:rows")
            index.current(digest, generations).fill.shouldBeNull()

            redis.opsForValue().set(ResultReference.currentPointer(digest), "{not json")
            val unreadable = index.current(digest, generations)
            unreadable.fill.shouldBeNull()
            // And the next computed fill may still take the slot over.
            index.publish(write(rows = 1), unreadable, generations, 1) shouldBe PublishOutcome.PUBLISHED
        }

    @Test
    fun `stage validates complete and empty fills privately without touching the current pointer`() =
        runBlocking<Unit> {
            val nonEmpty = write(rows = 3)
            index.stage(nonEmpty, generations, totalRows = 3) shouldBe true
            redis.hasKey(ResultReference.currentPointer(digest)) shouldBe false

            val emptyFill = write(rows = 0)
            index.stage(emptyFill, generations, totalRows = 0) shouldBe true
            redis.hasKey(ResultReference.currentPointer(digest)) shouldBe false

            redis.opsForList().rightPop("${nonEmpty.locator}:rows")
            index.stage(nonEmpty, generations, totalRows = 3) shouldBe false
            index.stage(write(rows = 1, generations = mapOf("data" to 9L)), generations, totalRows = 1) shouldBe false
            val expiring = write(rows = 1)
            redis.expire("${expiring.locator}:meta", 900, TimeUnit.MILLISECONDS)
            index.stage(expiring, generations, totalRows = 1) shouldBe false
            redis.hasKey(ResultReference.currentPointer(digest)) shouldBe false
        }

    private suspend fun write(
        rows: Int,
        generations: Map<String, Long> = this.generations,
    ): ResultReference.Reusable {
        val reference = ResultReference.Reusable(digest, UUID.randomUUID())
        val retention = ResolvedResultRetention(ttlSeconds = 300, profile = ResultRetentionProfile.SHORT, cacheDeclared = true)
        store.materializeFillRows(
            ReusableFillWrite(reference, retention.copy(workspaceId = UUID.randomUUID(), pipelineName = "reports/x"), generations),
            listOf(ColumnSchema("n", LogicalType.INTEGER)),
            (1..rows).map { listOf<Any?>(it) }.asSequence(),
        )
        return reference
    }
}
