package co.datapipelines.executor

import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.ColumnSchema
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.Dialect
import co.datapipelines.typesystem.LogicalType
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.data.redis.connection.RedisConnectionFactory
import org.springframework.data.redis.core.StringRedisTemplate
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/**
 * [RedisResultStore] against a real Redis and a real JDBC cursor (dag-executor.md §6.4.2, D9).
 *
 * The in-memory stand-in the unit suites use cannot prove any of this: the key layout, the fixed
 * expiry, `LRANGE` paging stability, or that the size cap aborts a drain **mid-stream** rather than
 * after buffering.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RedisResultStoreIntegrationTest {
    private val redis: StringRedisTemplate = RedisSupport.template()
    private val h2: Connection =
        DriverManager.getConnection(
            "jdbc:h2:mem:rs_${UUID.randomUUID()};DB_CLOSE_DELAY=-1;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE",
            "sa",
            "",
        )

    @BeforeEach
    fun setUp() {
        RedisSupport.flush(redis)
    }

    @Test
    fun `materialize then describe round-trips the schema, the rows and the totals`() =
        runBlocking<Unit> {
            val executionId = UUID.randomUUID()
            val store = store()

            val stored = store.materialize(executionId, rows(1, 3), Dialect.H2, TTL_SECONDS)

            stored.reference.locator shouldBe "dp:result:$executionId"
            stored.totalRows shouldBe 3
            (stored.bytes > 0).shouldBeTrue()

            val view = store.describe(stored.reference).shouldNotBeNull()
            view.reference shouldBe stored.reference
            view.totalRows shouldBe 3
            view.schema.map { it.name } shouldBe listOf("n", "label", "big")
            view.schema.map { it.type } shouldBe
                listOf(LogicalType.INTEGER, LogicalType.STRING, LogicalType.BIGINTEGER)
            // type-system §3.5: INTEGER is a JSON number; BIGINTEGER is a string, so a JS client
            // cannot silently lose precision on a value past 2^53.
            view.firstPage shouldBe
                listOf(listOf(1, "r1", "1"), listOf(2, "r2", "2"), listOf(3, "r3", "3"))
            view.hasMore shouldBe false
        }

    @Test
    fun `an execution names its own content without the store, and describe and page accept it`() =
        runBlocking<Unit> {
            // What a surface holding only an execution id needs (rest-api §7.2): it never saw the
            // StoredResult, so the reference it reads with is built from the id alone.
            val executionId = UUID.randomUUID()
            val store = store()

            val stored = store.materialize(executionId, rows(1, 4), Dialect.H2, TTL_SECONDS)

            val key = ResultReference.ExecutionSpecific(executionId)
            key.locator shouldBe "dp:result:$executionId"
            key shouldBe stored.reference
            store.describe(key).shouldNotBeNull().totalRows shouldBe 4
            val tail = store.page(key, offset = 2, limit = 2).shouldNotBeNull()
            tail.rows.map { it[0] } shouldBe listOf(3, 4)
            // Total and side-effect free: it answers for an execution that never stored anything,
            // and the absence shows up as a null read rather than as a bad key.
            store.describe(ResultReference.ExecutionSpecific(UUID.randomUUID())).shouldBeNull()
        }

    @Test
    fun `an execution's own header carries exactly the fields the binaries before references read`() =
        runBlocking<Unit> {
            val executionId = UUID.randomUUID()
            store().materialize(executionId, rows(1, 2), Dialect.H2, TTL_SECONDS)

            // That reader refuses a header with a field it does not know, and its cleanup then deletes the content as
            // unreadable: one more name here loses live results on a rollback, and beside an older replica.
            val header = ExecutorJson.mapper.readTree(redis.opsForValue().get("dp:result:$executionId:meta"))
            header.fieldNames().asSequence().toList() shouldContainExactlyInAnyOrder
                listOf(
                    "executionId",
                    "schema",
                    "totalRows",
                    "bytes",
                    "expiresAt",
                    "warnings",
                    "writtenAt",
                    "originalExpiresAt",
                    "ttlSeconds",
                    "profile",
                    "workspaceId",
                    "pipelineName",
                    "bodyHash",
                )
            header["executionId"].asText() shouldBe executionId.toString()
        }

    @Test
    fun `paging is stable because the result is fully materialized first`() =
        runBlocking<Unit> {
            val store = store()
            val stored = store.materialize(UUID.randomUUID(), rows(1, 10), Dialect.H2, TTL_SECONDS)

            val first = store.page(stored.reference, offset = 0, limit = 4).shouldNotBeNull()
            val second = store.page(stored.reference, offset = 4, limit = 4).shouldNotBeNull()
            val tail = store.page(stored.reference, offset = 8, limit = 4).shouldNotBeNull()

            first.rows.map { it[0] } shouldBe listOf(1, 2, 3, 4)
            second.rows.map { it[0] } shouldBe listOf(5, 6, 7, 8)
            tail.rows.map { it[0] } shouldBe listOf(9, 10)
            first.hasMore.shouldBeTrue()
            tail.hasMore shouldBe false
            tail.totalRows shouldBe 10
        }

    @Test
    fun `the inline first page is bounded by page-size-rows`() =
        runBlocking<Unit> {
            val store = store(ResultConfig(pageSizeRows = 3))
            val stored = store.materialize(UUID.randomUUID(), rows(1, 10), Dialect.H2, TTL_SECONDS)

            val view = store.describe(stored.reference).shouldNotBeNull()
            view.firstPage.size shouldBe 3
            view.totalRows shouldBe 10
            view.hasMore.shouldBeTrue()
        }

    @Test
    fun `crossing max-size-bytes aborts the drain and discards the partial result`() =
        runBlocking<Unit> {
            val executionId = UUID.randomUUID()
            val store = store(ResultConfig(maxSizeBytes = 20))

            shouldThrow<DatapipelinesException> {
                store.materialize(executionId, rows(1, 5_000), Dialect.H2, TTL_SECONDS)
            }.code shouldBe PipelineErrorCodes.Result.TOO_LARGE

            // §6.4.2 step 3: the partial result is discarded, so nothing is readable afterwards —
            // and neither key is left behind to occupy memory until its TTL.
            store.describe(ResultReference.ExecutionSpecific(executionId)).shouldBeNull()
            redis.hasKey("dp:result:$executionId:rows") shouldBe false
            redis.hasKey("dp:result:$executionId:meta") shouldBe false
        }

    @Test
    fun `both keys carry the fixed expiry so nothing is stored forever`() =
        runBlocking<Unit> {
            val store = store()
            val stored = store.materialize(UUID.randomUUID(), rows(1, 1_500), Dialect.H2, TTL_SECONDS)

            val rowsTtl = redis.getExpire("${stored.reference.locator}:rows")
            val metaTtl = redis.getExpire("${stored.reference.locator}:meta")

            (rowsTtl in 1..TTL_SECONDS).shouldBeTrue()
            (metaTtl in 1..TTL_SECONDS).shouldBeTrue()
        }

    @Test
    fun `an unknown or expired key reads as absent rather than as an empty result`() {
        val store = store()

        store.describe(ResultReference.ExecutionSpecific(UUID.randomUUID())).shouldBeNull()
        store.page(ResultReference.ExecutionSpecific(UUID.randomUUID()), 0, 10).shouldBeNull()
    }

    @Test
    fun `a surviving header whose rows key is gone reads as absent, never as an empty page (1035 R4)`() =
        runBlocking<Unit> {
            val store = store()
            val stored = store.materialize(UUID.randomUUID(), rows(1, 5), Dialect.H2, TTL_SECONDS)
            store.describe(stored.reference).shouldNotBeNull()

            redis.delete("${stored.reference.locator}:rows") shouldBe true

            redis.hasKey("${stored.reference.locator}:meta") shouldBe true
            store.describe(stored.reference).shouldBeNull()
            store.page(stored.reference, 0, 10).shouldBeNull()
        }

    @Test
    fun `rows lost after the existence probe and before the row read read as absent, never as an empty page (1035 R5)`() =
        runBlocking<Unit> {
            for (lose in listOf(listOf("rows"), listOf("rows", "meta"))) {
                val probed = LoseAfterRowsProbe(requireNotNull(redis.connectionFactory), lose)
                val store = RedisResultStore(probed, ResultConfig())
                val stored = store.materialize(UUID.randomUUID(), rows(1, 5), Dialect.H2, TTL_SECONDS)

                probed.arm("${stored.reference.locator}:rows")
                withClue("describe, losing $lose") { store.describe(stored.reference).shouldBeNull() }
                probed.lost shouldBe lose.size.toLong()

                val again = store.materialize(UUID.randomUUID(), rows(1, 5), Dialect.H2, TTL_SECONDS)
                probed.arm("${again.reference.locator}:rows")
                withClue("page, losing $lose") { store.page(again.reference, 2, 10).shouldBeNull() }
                probed.lost shouldBe lose.size.toLong()
            }
        }

    @Test
    fun `a page beyond the end is still a valid empty page, and an intact result still reads in full (1035 R5)`() =
        runBlocking<Unit> {
            val store = store()
            val stored = store.materialize(UUID.randomUUID(), rows(1, 5), Dialect.H2, TTL_SECONDS)

            val first = store.describe(stored.reference, firstPageRows = 2).shouldNotBeNull()
            first.firstPage.size shouldBe 2
            val tail = store.page(stored.reference, 3, 10).shouldNotBeNull()
            tail.rows.size shouldBe 2
            val beyond = store.page(stored.reference, 5, 10).shouldNotBeNull()
            beyond.rows shouldBe emptyList()
            beyond.totalRows shouldBe 5L
            val farBeyond = store.page(stored.reference, 50, 10).shouldNotBeNull()
            farBeyond.rows shouldBe emptyList()
        }

    @Test
    fun `a legitimate zero-row result has no rows key and still reads as an empty result (1035 R4)`() =
        runBlocking<Unit> {
            val store = store()
            val stored = store.materialize(UUID.randomUUID(), rows(1, 0), Dialect.H2, TTL_SECONDS)

            redis.hasKey("${stored.reference.locator}:rows") shouldBe false
            val view = store.describe(stored.reference).shouldNotBeNull()
            view.totalRows shouldBe 0L
            view.firstPage shouldBe emptyList()
            store.page(stored.reference, 0, 10).shouldNotBeNull().rows shouldBe emptyList()
        }

    @Test
    fun `discard removes both keys`() =
        runBlocking<Unit> {
            val store = store()
            val stored = store.materialize(UUID.randomUUID(), rows(1, 2), Dialect.H2, TTL_SECONDS)

            store.discard(stored.reference)

            store.describe(stored.reference).shouldBeNull()
            redis.hasKey("${stored.reference.locator}:rows") shouldBe false
        }

    @Test
    fun `a second materialize for the same execution replaces rather than appends`() =
        runBlocking<Unit> {
            // A retry that re-ran the caller node must not leave the first attempt's rows in the
            // list — LRANGE would then serve a result that is two runs concatenated.
            val executionId = UUID.randomUUID()
            val store = store()

            store.materialize(executionId, rows(1, 5), Dialect.H2, TTL_SECONDS)
            val second = store.materialize(executionId, rows(1, 2), Dialect.H2, TTL_SECONDS)

            second.totalRows shouldBe 2
            store
                .describe(second.reference)
                .shouldNotBeNull()
                .firstPage.size shouldBe 2
        }

    @Test
    fun `materializeRows stores a result that describe and page read identically to materialize`() =
        runBlocking<Unit> {
            // The shape Task 5's caller-target adapter hands over (design §4.2): a canonical
            // schema plus already-decoded rows from a child's `direct` stream — no ResultSet.
            val executionId = UUID.randomUUID()
            val store = store()
            val schema =
                listOf(
                    ColumnSchema("n", LogicalType.INTEGER),
                    ColumnSchema("label", LogicalType.STRING),
                    ColumnSchema("big", LogicalType.BIGINTEGER),
                )
            val data = (1..5).map { n -> listOf(n, "r$n", n.toLong()) }

            val stored = store.materializeRows(executionId, schema, data.asSequence(), TTL_SECONDS)

            stored.reference.locator shouldBe "dp:result:$executionId"
            stored.totalRows shouldBe 5
            (stored.bytes > 0).shouldBeTrue()

            val view = store.describe(stored.reference).shouldNotBeNull()
            view.reference shouldBe stored.reference
            view.totalRows shouldBe 5
            view.schema.map { it.name } shouldBe listOf("n", "label", "big")
            // Same egress encoding as materialize: INTEGER a JSON number, BIGINTEGER a string.
            view.firstPage shouldBe
                listOf(
                    listOf(1, "r1", "1"),
                    listOf(2, "r2", "2"),
                    listOf(3, "r3", "3"),
                    listOf(4, "r4", "4"),
                    listOf(5, "r5", "5"),
                )

            val tail = store.page(stored.reference, offset = 3, limit = 5).shouldNotBeNull()
            tail.rows shouldBe listOf(listOf(4, "r4", "4"), listOf(5, "r5", "5"))
            tail.totalRows shouldBe 5
            tail.hasMore shouldBe false
        }

    @Test
    fun `materializeRows crossing max-size-bytes discards the partial result`() =
        runBlocking<Unit> {
            val executionId = UUID.randomUUID()
            val store = store(ResultConfig(maxSizeBytes = 20))
            val schema = listOf(ColumnSchema("n", LogicalType.INTEGER))

            shouldThrow<DatapipelinesException> {
                store.materializeRows(executionId, schema, (1..5_000).map { listOf(it) }.asSequence(), TTL_SECONDS)
            }.code shouldBe PipelineErrorCodes.Result.TOO_LARGE

            store.describe(ResultReference.ExecutionSpecific(executionId)).shouldBeNull()
            redis.hasKey("dp:result:$executionId:rows") shouldBe false
            redis.hasKey("dp:result:$executionId:meta") shouldBe false
        }

    @Test
    fun `a missing tail row fails first-page describe, page and verifyComplete as storage unavailable`() =
        runBlocking<Unit> {
            val store = store()
            val stored = store.materialize(UUID.randomUUID(), rows(1, 240), Dialect.H2, TTL_SECONDS)
            redis.opsForList().rightPop("${stored.reference.locator}:rows").shouldNotBeNull()

            shouldThrow<DatapipelinesException> { store.describe(stored.reference, firstPageRows = 50) }
                .code shouldBe PipelineErrorCodes.Result.STORAGE_UNAVAILABLE
            shouldThrow<DatapipelinesException> { store.page(stored.reference, offset = 0, limit = 50) }
                .code shouldBe PipelineErrorCodes.Result.STORAGE_UNAVAILABLE
            shouldThrow<DatapipelinesException> { store.verifyComplete(stored.reference, firstPageRows = 50) }
                .code shouldBe PipelineErrorCodes.Result.STORAGE_UNAVAILABLE
        }

    @Test
    fun `h2 left join over a NOT NULL column with an unmatched null row reads through describe, page and verifyComplete`() =
        runBlocking<Unit> {
            val store = store()
            h2.createStatement().use { stmt ->
                stmt.execute("DROP TABLE IF EXISTS c1_orders")
                stmt.execute("DROP TABLE IF EXISTS c1_customers")
                stmt.execute("CREATE TABLE c1_customers (id INT PRIMARY KEY, name VARCHAR NOT NULL)")
                stmt.execute("CREATE TABLE c1_orders (id INT PRIMARY KEY, c_id INT)")
                stmt.execute("INSERT INTO c1_customers VALUES (1, 'a')")
                stmt.execute("INSERT INTO c1_orders VALUES (1, 1), (2, NULL)")
                val joinSql = "SELECT o.id, c.name FROM c1_orders o LEFT JOIN c1_customers c ON c.id = o.c_id ORDER BY o.id"
                stmt.executeQuery(joinSql).use { rs ->
                    val stored = store.materialize(UUID.randomUUID(), rs, Dialect.H2, TTL_SECONDS)
                    val expected = listOf(listOf(1, "a"), listOf(2, null))
                    val described = store.describe(stored.reference).shouldNotBeNull()
                    described.schema[1].nullable shouldBe false
                    described.firstPage shouldBe expected
                    store.page(stored.reference, offset = 0, limit = 10).shouldNotBeNull().rows shouldBe expected
                    store.verifyComplete(stored.reference).shouldNotBeNull().firstPage shouldBe expected
                }
            }
        }

    @Test
    fun `corrupt json, wrong width and type conflict at row 150 fail while null in non-nullable column succeeds`() =
        runBlocking<Unit> {
            val store = store()
            val schema =
                listOf(
                    ColumnSchema("n", LogicalType.INTEGER, nullable = false),
                    ColumnSchema("label", LogicalType.STRING, nullable = false),
                )
            val badRows =
                mapOf(
                    "corrupt json" to "{bad",
                    "wrong width" to "[1]",
                    "type conflict" to """["not-an-int","first"]""",
                )
            badRows.forEach { (what, payload) ->
                withClue(what) {
                    val stored =
                        store.materializeRows(
                            UUID.randomUUID(),
                            schema,
                            (1..240).map { listOf<Any?>(it, "first") }.asSequence(),
                            TTL_SECONDS,
                        )
                    redis.opsForList().set("${stored.reference.locator}:rows", 150L, payload)

                    val pageErr = shouldThrow<DatapipelinesException> { store.page(stored.reference, offset = 100, limit = 100) }
                    pageErr.code shouldBe PipelineErrorCodes.Result.STORAGE_UNAVAILABLE
                    val verifyErr = shouldThrow<DatapipelinesException> { store.verifyComplete(stored.reference, firstPageRows = 50) }
                    verifyErr.code shouldBe PipelineErrorCodes.Result.STORAGE_UNAVAILABLE
                }
            }

            // Type-system §3.5 rule 6: JSON null is valid in any column regardless of JDBC nullable metadata.
            val nullStored =
                store.materializeRows(
                    UUID.randomUUID(),
                    schema,
                    (1..240).map { listOf<Any?>(it, "first") }.asSequence(),
                    TTL_SECONDS,
                )
            redis.opsForList().set("${nullStored.reference.locator}:rows", 150L, """[null,"first"]""")
            store.page(nullStored.reference, offset = 100, limit = 100).shouldNotBeNull().rows[50] shouldBe listOf(null, "first")
            store.verifyComplete(nullStored.reference, firstPageRows = 50).shouldNotBeNull().totalRows shouldBe 240L
        }

    @Test
    fun `non-finite doubles succeed in approximate DECIMAL and fail in exact DECIMAL, INTEGER and BIGDECIMAL`() =
        runBlocking<Unit> {
            val store = store()
            val approxSchema = listOf(ColumnSchema("f", LogicalType.DECIMAL, precision = 15, scale = null))
            val approx =
                store.materializeRows(
                    UUID.randomUUID(),
                    approxSchema,
                    sequenceOf(listOf(Double.NaN), listOf(Double.POSITIVE_INFINITY), listOf(Double.NEGATIVE_INFINITY)),
                    TTL_SECONDS,
                )
            val nonFiniteExpected = listOf(listOf("NaN"), listOf("Infinity"), listOf("-Infinity"))
            store.describe(approx.reference).shouldNotBeNull().firstPage shouldBe nonFiniteExpected
            store.page(approx.reference, offset = 0, limit = 10).shouldNotBeNull().rows shouldBe nonFiniteExpected
            store.verifyComplete(approx.reference).shouldNotBeNull().firstPage shouldBe nonFiniteExpected

            val rejectColumns =
                listOf(
                    "exact DECIMAL(6,2)" to ColumnSchema("v", LogicalType.DECIMAL, precision = 6, scale = 2),
                    "INTEGER" to ColumnSchema("v", LogicalType.INTEGER),
                    "BIGDECIMAL" to ColumnSchema("v", LogicalType.BIGDECIMAL, precision = 20, scale = 2),
                )
            for ((colLabel, col) in rejectColumns) {
                for (token in listOf("NaN", "Infinity", "-Infinity")) {
                    withClue("$colLabel / $token") {
                        val stored = store.materializeRows(UUID.randomUUID(), listOf(col), sequenceOf(listOf(null)), TTL_SECONDS)
                        redis.opsForList().set("${stored.reference.locator}:rows", 0L, """["$token"]""")
                        shouldThrow<DatapipelinesException> { store.page(stored.reference, offset = 0, limit = 10) }
                            .code shouldBe PipelineErrorCodes.Result.STORAGE_UNAVAILABLE
                        shouldThrow<DatapipelinesException> { store.verifyComplete(stored.reference) }
                            .code shouldBe PipelineErrorCodes.Result.STORAGE_UNAVAILABLE
                    }
                }
            }
        }

    @Test
    fun `a lazy source's read inside hasNext is timed as fetching, not as the page write it follows (R149-3)`() =
        runBlocking<Unit> {
            // A tracker on a fake clock: the producer advances it by one second INSIDE `hasNext()`
            // of the row that follows a full PUSH batch (the store's 500-row page push, its write
            // boundary) — exactly where the composition stream reads its child — so the phase open
            // at that instant is the one that pays for the second. (An earlier draft of this test
            // used 7 rows and never crossed a push: it stayed green with the boundary reversed.)
            var nanos = 0L
            val tracker =
                NodeOperationTracker(
                    nodeId = "caller",
                    attempt = 1,
                    kind = OperationKind.MATERIALIZE,
                    destination = OperationDestination.CALLER,
                    sampleIntervalMs = 60_000,
                    nanoTime = { nanos },
                )
            val phaseAtSlowRead = mutableListOf<OperationPhase?>()
            val observing =
                object : OperationObserver by tracker {
                    @Volatile
                    var last: OperationPhase? = null

                    override fun phase(phase: OperationPhase) {
                        last = phase
                        tracker.enter(phase)
                    }
                }
            val schema = listOf(ColumnSchema("n", LogicalType.INTEGER))
            val pushed = RedisResultStore.PUSH_BATCH_ROWS
            val rows =
                sequence<List<Any?>> {
                    (1..pushed + 3).forEach { n ->
                        if (n == pushed + 1) {
                            // This pull comes right after the first push batch went to Redis.
                            phaseAtSlowRead += observing.last
                            nanos += SLOW_READ_NANOS
                        }
                        yield(listOf(n))
                    }
                }
            val store = store()

            store.materializeRows(UUID.randomUUID(), schema, rows, TTL_SECONDS, observing).totalRows shouldBe (pushed + 3).toLong()

            phaseAtSlowRead shouldBe listOf(OperationPhase.FETCHING)
            val timings = tracker.finish(OperationOutcome.COMPLETED).timingsMs
            (timings.getValue(OperationPhase.FETCHING) >= SLOW_READ_NANOS / NANOS_PER_MILLI).shouldBeTrue()
            ((timings[OperationPhase.WRITING] ?: 0L) < SLOW_READ_NANOS / NANOS_PER_MILLI).shouldBeTrue()
        }

    // ------------------------------------------------------------------ helpers

    private fun store(config: ResultConfig = ResultConfig()) = RedisResultStore(redis, config)

    /**
     * A real template that, once armed with a rows key, lets the real `EXISTS` answer and then removes
     * the result's real keys before the store's next call — the `LRANGE` that reads the rows. It
     * changes only WHEN the storage loss happens, never what Redis answers.
     */
    private class LoseAfterRowsProbe(
        factory: RedisConnectionFactory,
        private val suffixes: List<String>,
    ) : StringRedisTemplate(factory) {
        private val armed = AtomicReference<String?>()

        /** How many keys the last armed loss removed. */
        @Volatile var lost = -1L

        fun arm(rowsKey: String) {
            lost = -1L
            armed.set(rowsKey)
        }

        override fun hasKey(key: String): Boolean {
            val observed = super.hasKey(key)
            // compareAndSet compares by identity: disarm with the armed instance once the key is equal.
            val target = armed.get()
            if (observed && target == key && armed.compareAndSet(target, null)) {
                val base = key.removeSuffix(":rows")
                lost = delete(suffixes.map { "$base:$it" })
            }
            return observed
        }
    }

    /**
     * A real forward-only H2 cursor over `[from, to]`, with one column of each numeric shape.
     *
     * `n` is cast to `INT` deliberately: `SYSTEM_RANGE`'s own `X` is a `BIGINT`, which maps to
     * canonical `BIGINTEGER` and therefore wire-encodes as a **string** (type-system §3.5). Both
     * are worth having — `n` proves a JSON number survives the round trip, `big` proves the BIG\*
     * string rule is applied rather than quietly lost to Jackson's default numeric binding.
     */
    private fun rows(
        from: Int,
        to: Int,
    ): ResultSet =
        h2
            .createStatement(ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)
            .executeQuery(
                """SELECT CAST("X" AS INT) AS n, CONCAT('r', "X") AS label, "X" AS big
                   FROM SYSTEM_RANGE($from, $to) ORDER BY "X"""",
            )

    private companion object {
        const val SLOW_READ_NANOS = 1_000_000_000L
        const val NANOS_PER_MILLI = 1_000_000L
        const val TTL_SECONDS = 300L
    }
}
