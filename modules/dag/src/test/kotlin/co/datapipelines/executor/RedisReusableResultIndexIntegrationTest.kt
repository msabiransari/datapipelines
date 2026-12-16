package co.datapipelines.executor

import co.datapipelines.pipeline.ResultRetentionProfile
import co.datapipelines.typesystem.ColumnSchema
import co.datapipelines.typesystem.LogicalType
import io.kotest.assertions.withClue
import io.kotest.matchers.longs.shouldBeLessThanOrEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.DefaultRedisScript
import java.util.UUID
import java.util.concurrent.TimeUnit

/** #1288 A.2, #1289 A.2 — publication is conditional on the lease, complete content and the expected generations. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RedisReusableResultIndexIntegrationTest {
    private val redis: StringRedisTemplate = RedisSupport.template()
    private val store = RedisResultStore(redis, ResultConfig())
    private val index = RedisReusableResultIndex(redis)
    private val digest = ResultDigest("0f".repeat(32))
    private val generations = mapOf("data" to 3L, "visibility" to 1L)
    private val namespace = UUID.randomUUID()

    @BeforeEach
    fun setUp() = RedisSupport.flush(redis)

    @Test
    fun `a complete fill is published once, with a pointer that never outlives it and no other change to its manifest`() =
        runBlocking<Unit> {
            for (rows in listOf(3L, 0L)) {
                withClue("$rows rows") {
                    RedisSupport.flush(redis)
                    val attempt = written(rows)
                    val before = header(attempt)

                    index.publish(attempt, generations, rows) shouldBe PublishOutcome.PUBLISHED
                    index.publish(attempt, generations, rows) shouldBe PublishOutcome.PUBLISHED

                    pointed() shouldBe attempt.fillId.toString()
                    header(attempt) shouldBe before.replace("\"published\":false", "\"published\":true")
                    // One atomic read: two separate TTL calls can straddle a millisecond and compare two different moments.
                    val lead =
                        redis.execute(
                            DefaultRedisScript("return redis.call('PTTL', KEYS[1]) - redis.call('PTTL', KEYS[2])", Long::class.java),
                            listOf(ResultReference.currentPointer(digest), "${attempt.reference.locator}:meta"),
                        )
                    lead.shouldNotBeNull() shouldBeLessThanOrEqual 0L
                }
            }
        }

    @Test
    fun `incomplete content, content of other generations and content of another attempt are never published`() =
        runBlocking<Unit> {
            val damage =
                mapOf<String, (FillAttempt) -> Unit>(
                    "a row is missing" to { redis.opsForList().leftPop("${it.reference.locator}:rows") },
                    "the rows are gone" to { redis.delete("${it.reference.locator}:rows") },
                    "the header is gone" to { redis.delete("${it.reference.locator}:meta") },
                    "the header is about to expire" to
                        { redis.expire("${it.reference.locator}:meta", 900, TimeUnit.MILLISECONDS) },
                    "the rows are about to expire" to
                        { redis.expire("${it.reference.locator}:rows", 900, TimeUnit.MILLISECONDS) },
                )
            damage.forEach { (what, apply) ->
                withClue(what) {
                    val attempt = written(rows = 3)
                    apply(attempt)
                    index.publish(attempt, generations, totalRows = 3) shouldBe PublishOutcome.NOT_PUBLISHABLE
                    redis.delete(ResultReference.leaseKey(digest))
                }
            }
            listOf(mapOf("data" to 4L, "visibility" to 1L), mapOf("data" to 3L), generations + ("eviction" to 1L)).forEach { other ->
                withClue(other) {
                    val attempt = written(rows = 1, generations = other)
                    index.publish(attempt, generations, 1) shouldBe PublishOutcome.NOT_PUBLISHABLE
                    redis.delete(ResultReference.leaseKey(digest))
                }
            }
            val attempt = written(rows = 1)
            listOf(attempt.copy(attemptId = UUID.randomUUID()), attempt.copy(namespaceId = UUID.randomUUID())).forEach {
                index.publish(it, generations, 1) shouldBe PublishOutcome.NOT_PUBLISHABLE
            }
            pointed().shouldBeNull()
        }

    @Test
    fun `a delayed writer whose lease went to a later attempt cannot replace the winner`() =
        runBlocking<Unit> {
            val delayed = written(rows = 2, fence = 1)
            val winner = written(rows = 2, fence = 2)
            index.publish(winner, generations, 2) shouldBe PublishOutcome.PUBLISHED

            index.lease(delayed) shouldBe false
            index.publish(delayed, generations, 2) shouldBe PublishOutcome.LEASE_LOST

            pointed() shouldBe winner.fillId.toString()
            header(delayed) shouldContain "\"published\":false"
        }

    @Test
    fun `nothing is published without a lease, and one that ran out is not renewed by its former holder`() =
        runBlocking<Unit> {
            val attempt = written(rows = 1)
            redis.delete(ResultReference.leaseKey(digest))

            index.publish(attempt, generations, 1) shouldBe PublishOutcome.LEASE_LOST
            index.lease(attempt.copy(leaseLeftMs = 0)) shouldBe false
            pointed().shouldBeNull()
        }

    @Test
    fun `a rotation leaves the older fill readable, and only a fill's own pointer and lease are withdrawn`() =
        runBlocking<Unit> {
            val older = written(rows = 2, fence = 1)
            index.publish(older, generations, 2)
            val newer = written(rows = 2, fence = 2)
            index.publish(newer, generations, 2) shouldBe PublishOutcome.PUBLISHED

            index.withdraw(older)
            pointed() shouldBe newer.fillId.toString()
            redis.hasKey(ResultReference.leaseKey(digest)) shouldBe true
            store
                .page(older.reference, 0, 10)
                .shouldNotBeNull()
                .rows.size shouldBe 2

            index.withdraw(newer)
            pointed().shouldBeNull()
            redis.hasKey(ResultReference.leaseKey(digest)) shouldBe false
        }

    @Test
    fun `an unreadable pointer is replaced by the next publication`() =
        runBlocking<Unit> {
            redis.opsForValue().set(ResultReference.currentPointer(digest), "{not json")
            val attempt = written(rows = 1)

            index.publish(attempt, generations, 1) shouldBe PublishOutcome.PUBLISHED
            pointed() shouldBe attempt.fillId.toString()
        }

    private fun pointed(): String? =
        redis
            .opsForValue()
            .get(ResultReference.currentPointer(digest))
            ?.let { ExecutorJson.mapper.readTree(it)["fill_id"].asText() }

    private fun header(attempt: FillAttempt): String = redis.opsForValue().get("${attempt.reference.locator}:meta").shouldNotBeNull()

    /** A leased attempt with its complete, unpublished content. */
    private suspend fun written(
        rows: Long,
        generations: Map<String, Long> = this.generations,
        fence: Long = 1,
    ): FillAttempt {
        val attempt =
            FillAttempt(
                attemptId = UUID.randomUUID(),
                epoch = 1,
                namespaceId = namespace,
                digest = digest,
                workspaceId = UUID.randomUUID(),
                fillId = UUID.randomUUID(),
                fence = fence,
                evictionGeneration = 1,
                ownerId = UUID.randomUUID(),
                retryCount = 0,
                state = FillAttemptState.PRODUCING,
                expiresAt = null,
                failure = null,
                leaseLeftMs = 30_000,
                deadlineLeftMs = 60_000,
            )
        index.lease(attempt) shouldBe true
        val retention = ResolvedResultRetention(ttlSeconds = 300, profile = ResultRetentionProfile.SHORT, cacheDeclared = true)
        store.materializeFillRows(
            ReusableFillWrite(
                attempt.reference,
                retention.copy(workspaceId = attempt.workspaceId, pipelineName = "reports/x"),
                generations,
                FillManifest.of(attempt),
            ),
            listOf(ColumnSchema("n", LogicalType.INTEGER)),
            (1..rows).map { listOf<Any?>(it) }.asSequence(),
        )
        return attempt
    }
}
