package co.datapipelines.datasources

import co.datapipelines.datasources.pooling.ConnectionPoolManager
import co.datapipelines.datasources.pooling.HikariConnectionPool
import co.datapipelines.datasources.pooling.LakeViewInit
import co.datapipelines.datasources.pooling.ManagedLakeGeneration
import co.datapipelines.typesystem.Dialect
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.comparables.shouldBeBetween
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.longs.shouldBeLessThanOrEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertAll
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * #1252 — how the pinned DuckDB retries a store that answers 429 or 503, measured through a real managed pool and
 * compared with the throttle model in [LakeHttpBounds].
 *
 * Every [Scenario] has its own pool (so its own engine and host quota), its own loopback server and port, and its own
 * object keys. It reads a healthy key first, then arms the server: the ONE range request that carries row group 1 of
 * `amount` for the scenario's key gets the scripted statuses, and every other request is served normally. The request
 * is named by method, key and byte interval; the footer, the other column chunks and the pool's build are not counted.
 *
 * The scenarios run at the same time and mostly sleep inside the engine, so the class takes about as long as its
 * longest one (seven waits, at most 68.5 s) instead of their sum. Each prints its trace as `THROTTLE_TRACE` lines:
 * status and monotonic times only, never a header, a signed URL or a body.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ManagedLakeRetryBudgetIntegrationTest {
    private lateinit var fixture: Fixture
    private lateinit var workers: ExecutorService
    private val servers = CopyOnWriteArrayList<ScriptedS3Server>()
    private lateinit var runs: Map<Scenario, Future<Receipt>>

    @BeforeAll
    fun startEveryScenario() {
        fixture = Fixture.generate()
        workers = Executors.newFixedThreadPool(SCENARIOS.size) { task -> Thread(task, "test-throttle").apply { isDaemon = true } }
        runs = SCENARIOS.associateWith { scenario -> workers.submit<Receipt> { run(scenario) } }
    }

    /** A scenario still running here is one whose test failed on its time limit: closing its server ends its query. */
    @AfterAll
    fun releaseEverything() {
        servers.forEach { it.close() }
        workers.shutdown()
        withClue("every scenario closed its pool") { workers.awaitTermination(RUN_LIMIT_SECONDS, TimeUnit.SECONDS) shouldBe true }
    }

    @Test
    fun `the borrowed connection carries the shipped retry settings, the pinned core and the managed lockdown`() {
        SCENARIOS.forEach { scenario ->
            val seen = receipt(scenario).engine
            withClue(scenario.name) {
                seen.settings shouldBe
                    mapOf(
                        "http_timeout" to LakeHttpBounds.HTTP_TIMEOUT_SECONDS.toDouble(),
                        "http_retries" to LakeHttpBounds.HTTP_RETRIES.toDouble(),
                        "http_retry_wait_ms" to LakeHttpBounds.HTTP_RETRY_WAIT_MS.toDouble(),
                        "http_retry_backoff" to LakeHttpBounds.HTTP_RETRY_BACKOFF.toDouble(),
                        // The engine's own default: a throttled retry has no longer base wait than an ordinary one.
                        "http_retry_throttled_wait_ms" to 0.0,
                    )
                seen.quotaRefusesThrottled shouldBe "true"
                seen.core shouldBe "v${DuckDbVersion.CURRENT.core}"
                seen.unlock shouldContain "locked"
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [429, 503])
    fun `a store that keeps throttling is asked as often, and for as long, as the throttle model says`(status: Int) {
        val receipt = receipt(persistent(status))
        withClue(receipt.trace()) {
            receipt.answer.shouldBeNull()
            receipt.error.shouldNotBeNull() shouldContain "HTTP $status"
            receipt.statuses.distinct() shouldBe listOf(status)
            // The model's count first: an ordinary failure's three attempts are not this request's eight.
            receipt.attempts.size.toLong() shouldBe LakeHttpBounds.throttleAttempts()
            receipt.attempts shouldHaveSize THROTTLED_ATTEMPTS
            // The model's sleep budgets against the schedule written out here, seven steps and seven capped waits.
            assertAll(
                { LakeHttpBounds.throttleSleepsMillis() shouldBe BASE_WAITS_MS.sum() },
                { LakeHttpBounds.throttleSleepsMillis(retryAfter = true) shouldBe BASE_WAITS_MS.size * CAP_MS },
            )
            receipt.assertEveryGapInItsWindow()
            val slept = receipt.gapsMillis.sum()
            slept shouldBeLessThanOrEqual LakeHttpBounds.throttleSleepsMillis() + BASE_WAITS_MS.size * ALLOWANCE_MS
            // The ordinary sleep budget cannot explain the trace, whatever the scheduling allowance hides.
            slept shouldBeGreaterThan LakeHttpBounds.retrySleepsMillis() + BASE_WAITS_MS.size * ALLOWANCE_MS
            receipt.elapsedMillis shouldBeLessThan LakeHttpBounds.throttledRequestMillis()
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [429, 503])
    fun `seven throttles then an answer on attempt eight return the exact column values`(status: Int) {
        val receipt = receipt(seventhRetryAnswers(status))
        withClue(receipt.trace()) {
            receipt.statuses shouldBe List(THROTTLED_ATTEMPTS - 1) { status } + PARTIAL_CONTENT
            receipt.error.shouldBeNull()
            receipt.answer shouldBe fixture.answer
            receipt.assertEveryGapInItsWindow()
        }
    }

    @Test
    fun `an ordinary 500 stops after three attempts`() {
        val receipt = receipt(ORDINARY)
        withClue(receipt.trace()) {
            receipt.statuses shouldBe List(LakeHttpBounds.HTTP_RETRIES + 1) { SERVER_ERROR }
            receipt.statuses shouldHaveSize ORDINARY_ATTEMPTS
            receipt.error.shouldNotBeNull() shouldContain "HTTP $SERVER_ERROR"
            receipt.assertEveryGapInItsWindow()
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [429, 503])
    fun `ordinary and throttled retries consume one counter, in either order`(status: Int) {
        val errorsFirst = receipt(errorsThenThrottles(status))
        val throttlesFirst = receipt(throttlesThenError(status))
        assertAll(
            {
                withClue(errorsFirst.trace()) {
                    errorsFirst.statuses shouldBe List(2) { SERVER_ERROR } + List(THROTTLED_ATTEMPTS - 2) { status }
                    errorsFirst.error.shouldNotBeNull() shouldContain "HTTP $status"
                    errorsFirst.assertEveryGapInItsWindow()
                }
            },
            {
                withClue(throttlesFirst.trace()) {
                    throttlesFirst.statuses shouldBe listOf(status, status, SERVER_ERROR)
                    throttlesFirst.error.shouldNotBeNull() shouldContain "HTTP $SERVER_ERROR"
                    throttlesFirst.assertEveryGapInItsWindow()
                }
            },
        )
    }

    @ParameterizedTest
    @ValueSource(ints = [429, 503])
    fun `Retry-After is a floor under the first wait, and the engine caps it at 20 seconds`(status: Int) {
        val floor = receipt(retryAfter(status, FLOOR_SECONDS))
        val capped = receipt(retryAfter(status, OVER_CAP_SECONDS))
        assertAll(
            {
                withClue(floor.trace()) {
                    floor.assertOneThrottleThenTheAnswer(status)
                    // An ignored header would have waited at most the first base wait.
                    BASE_WAITS_MS.first() + ALLOWANCE_MS shouldBeLessThan FLOOR_SECONDS * MILLIS - CLOCK_SKEW_MS
                    floor.gapsMillis.single().shouldBeBetween(FLOOR_SECONDS * MILLIS - CLOCK_SKEW_MS, FLOOR_SECONDS * MILLIS + ALLOWANCE_MS)
                }
            },
            {
                withClue(capped.trace()) {
                    capped.assertOneThrottleThenTheAnswer(status)
                    // Neither ignored (at most 0.1 s) nor unclamped (30 s).
                    CAP_MS + ALLOWANCE_MS shouldBeLessThan OVER_CAP_SECONDS * MILLIS - CLOCK_SKEW_MS
                    capped.gapsMillis.single().shouldBeBetween(CAP_MS - CLOCK_SKEW_MS, CAP_MS + ALLOWANCE_MS)
                }
            },
        )
    }

    private fun Receipt.assertOneThrottleThenTheAnswer(status: Int) {
        statuses shouldBe listOf(status, PARTIAL_CONTENT)
        error.shouldBeNull()
        answer shouldBe fixture.answer
    }

    /**
     * Each wait against the engine's jitter window: from 0 after an ordinary error and from half the base after a
     * throttle, up to the base. The upper end carries [ALLOWANCE_MS]; the lower end only the clock's [CLOCK_SKEW_MS].
     */
    private fun Receipt.assertEveryGapInItsWindow() {
        gapsMillis.forEachIndexed { index, gap ->
            val base = BASE_WAITS_MS[index]
            val least = if (statuses[index] == SERVER_ERROR) 0L else base / 2
            withClue("wait ${index + 1} of $gapsMillis") { gap.shouldBeBetween(least - CLOCK_SKEW_MS, base + ALLOWANCE_MS) }
        }
    }

    // ------------------ one scenario

    private fun receipt(scenario: Scenario): Receipt = runs.getValue(scenario).get(RUN_LIMIT_SECONDS, TimeUnit.SECONDS)

    private fun run(scenario: Scenario): Receipt =
        ScriptedS3Server(fixture).also { servers += it }.use { server ->
            val noTables = LakeViewPlan(emptyList(), emptyList(), emptyList())
            val init = LakeViewInit(LAKE, noTables, LakeViewOutcomeRecorder.NONE, ManagedLakeGeneration(LAKE, emptyList()))
            ConnectionPoolManager.buildHikariPool(managed(server.endpoint), lakeViews = init).use { pool ->
                pool.leaseConnection().use { connection ->
                    val engine = EngineFacts.read(connection, (pool as HikariConnectionPool).poolConnectionOf(connection))
                    withClue("${scenario.name}: the healthy read") { read(connection, "healthy-${scenario.name}") shouldBe fixture.answer }
                    contest(scenario, server, connection, engine)
                }
            }
        }

    /** Arms [server] for [scenario]'s own key, reads that key once and says what happened. */
    private fun contest(
        scenario: Scenario,
        server: ScriptedS3Server,
        connection: Connection,
        engine: EngineFacts,
    ): Receipt {
        server.arm("/$BUCKET/${scenario.name}.parquet", scenario)
        val started = System.nanoTime()
        val outcome = runCatching { read(connection, scenario.name) }
        val elapsed = (System.nanoTime() - started) / NANOS_PER_MILLI
        val failure = outcome.exceptionOrNull()
        if (failure != null && failure !is SQLException) throw failure
        val receipt = Receipt(scenario, engine, server.attempts(), outcome.getOrNull(), failure?.message, elapsed)
        println(receipt.trace())
        withClue("${scenario.name}: the armed range was requested") { receipt.attempts.isNotEmpty() shouldBe true }
        return receipt
    }

    private fun read(
        connection: Connection,
        key: String,
    ): Answer =
        connection.createStatement().use { statement ->
            statement.executeQuery("$ANSWER_SQL FROM read_parquet('s3://$BUCKET/$key.parquet')").use { Answer.of(it) }
        }

    private fun managed(endpoint: String) =
        Datasource(
            name = LAKE,
            displayName = "Managed lake",
            description = "The server's managed lake.",
            dialect = Dialect.LAKE,
            jdbcUrl = "jdbc:duckdb::memory:",
            username = "throttle-test",
            credentialKind = CredentialKind.PASSWORD,
            secret = "throttle-test-only",
            properties =
                DatasourceProperties(
                    dialect =
                        mapOf(
                            "catalog.kind" to "s3",
                            MANAGED_DIALECT_KEY to "true",
                            "region" to "us-east-1",
                            "endpoint" to endpoint,
                            "url_style" to "path",
                            "memory_limit" to "512MB",
                        ),
                ),
            isReadonly = true,
        )

    /** The statuses the armed request gets: [first] in order, then [rest] for as long as the engine asks. */
    private data class Scenario(
        val name: String,
        val first: List<Int>,
        val rest: Int,
        val retryAfterSeconds: Long? = null,
    ) {
        fun status(attempt: Int): Int = first.getOrElse(attempt - 1) { rest }
    }

    /** One send of the armed request; the times are monotonic, from the server's start. */
    private data class Attempt(
        val status: Int,
        val arrivedNanos: Long,
        val completedNanos: Long,
    )

    private data class Answer(
        val rows: Long,
        val distinct: Long,
        val sum: Long,
        val largest: Long,
    ) {
        companion object {
            fun of(rs: java.sql.ResultSet): Answer {
                rs.next() shouldBe true
                return Answer(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4))
            }
        }
    }

    /** What the borrowed connection's engine says about itself, read before any object is. */
    private data class EngineFacts(
        val settings: Map<String, Double>,
        val quotaRefusesThrottled: String,
        val core: String,
        val unlock: String,
    ) {
        companion object {
            private val RETRY_SETTINGS =
                listOf("http_timeout", "http_retries", "http_retry_wait_ms", "http_retry_backoff", "http_retry_throttled_wait_ms")

            /** [driver] is the pool's own connection under [leased]: `PRAGMA version` is asked of the engine itself. */
            fun read(
                leased: Connection,
                driver: Connection,
            ) = EngineFacts(
                settings = RETRY_SETTINGS.associateWith { text(leased, "SELECT current_setting('$it')").toDouble() },
                quotaRefusesThrottled = text(leased, "SELECT current_setting('http_retry_quota_throttled')"),
                core = text(driver, "PRAGMA version"),
                unlock =
                    runCatching { leased.createStatement().use { it.execute("SET http_retries = 30") } }
                        .exceptionOrNull()
                        ?.message
                        .orEmpty(),
            )

            private fun text(
                connection: Connection,
                sql: String,
            ): String =
                connection.createStatement().use { statement ->
                    statement.executeQuery(sql).use { rs ->
                        rs.next() shouldBe true
                        rs.getString(1)
                    }
                }
        }
    }

    private class Receipt(
        val scenario: Scenario,
        val engine: EngineFacts,
        val attempts: List<Attempt>,
        val answer: Answer?,
        val error: String?,
        val elapsedMillis: Long,
    ) {
        val statuses: List<Int> = attempts.map { it.status }

        /** From the end of one response to the arrival of the next attempt: the engine's sleep, without service time. */
        val gapsMillis: List<Long> = attempts.zipWithNext { sent, next -> (next.arrivedNanos - sent.completedNanos) / NANOS_PER_MILLI }

        fun trace(): String {
            val outcome = if (answer != null) "answered" else "failed: ${error?.lineSequence()?.first()}"
            val lines =
                attempts.mapIndexed { index, attempt ->
                    "THROTTLE_TRACE case=${scenario.name} attempt=${index + 1} status=${attempt.status} " +
                        "arrived_ms=${attempt.arrivedNanos / NANOS_PER_MILLI} " +
                        "service_us=${(attempt.completedNanos - attempt.arrivedNanos) / NANOS_PER_MICRO} " +
                        "wait_before_ms=${gapsMillis.getOrNull(index - 1) ?: "-"}"
                }
            val summary =
                "THROTTLE_TRACE case=${scenario.name} jdbc=${DuckDbVersion.CURRENT.jdbc} core=${engine.core} " +
                    "attempts=${attempts.size} waits_ms=${gapsMillis.sum()} elapsed_ms=$elapsedMillis outcome=\"$outcome\""
            return (lines + summary).joinToString("\n")
        }
    }

    // ------------------ the object and the store

    /** One generated Parquet object, its [answer], and an offset inside the column chunk the scenarios contest. */
    private class Fixture(
        val bytes: ByteArray,
        val answer: Answer,
        val contestedOffset: Long,
    ) {
        companion object {
            /**
             * Two row groups with an incompressible column between the read one's chunks, so the footer and each `amount`
             * chunk are separate range requests (a small object is fetched whole, in one).
             */
            fun generate(): Fixture {
                val directory = Files.createTempDirectory("throttle-fixture")
                try {
                    return write(directory.resolve("object.parquet"))
                } finally {
                    directory.toFile().deleteRecursively()
                }
            }

            private fun write(file: Path): Fixture =
                DriverManager.getConnection("jdbc:duckdb:").use { connection ->
                    connection.createStatement().use { statement ->
                        statement.execute(
                            "COPY (SELECT i::BIGINT AS id, hash(i)::VARCHAR AS pad, (i * $AMOUNT_STEP)::BIGINT AS amount " +
                                "FROM range($ROWS) t(i)) TO '$file' (FORMAT PARQUET, ROW_GROUP_SIZE ${ROWS / 2})",
                        )
                        val offset =
                            statement
                                .executeQuery(
                                    "SELECT data_page_offset FROM parquet_metadata('$file') " +
                                        "WHERE row_group_id = 1 AND path_in_schema = 'amount'",
                                ).use { rs ->
                                    rs.next() shouldBe true
                                    rs.getLong(1)
                                }
                        // Derived from the generator, not read back through the engine under test.
                        val answer = Answer(ROWS, ROWS, AMOUNT_STEP * ROWS * (ROWS - 1) / 2, AMOUNT_STEP * (ROWS - 1))
                        Fixture(Files.readAllBytes(file), answer, offset)
                    }
                }
        }
    }

    /**
     * A loopback object store in the shape of [CountingParquetServer] (HEAD, then `Range` GETs) that serves the same
     * object under every key. Once [arm]ed for a key, the range request covering the contested offset answers from the
     * script; the first such interval is remembered, and only repeats of exactly that request count.
     */
    private class ScriptedS3Server(
        private val fixture: Fixture,
    ) : AutoCloseable {
        private val threads = Executors.newCachedThreadPool { task -> Thread(task, "test-throttle-store").apply { isDaemon = true } }
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        private val started = System.nanoTime()
        private val recorded = mutableListOf<Attempt>()
        private var armed: Pair<String, Scenario>? = null
        private var contested: LongRange? = null
        private var sends = 0

        val endpoint: String get() = "127.0.0.1:${server.address.port}"

        init {
            server.executor = threads
            server.createContext("/") { exchange ->
                try {
                    serve(exchange)
                } finally {
                    exchange.close()
                }
            }
            server.start()
        }

        @Synchronized
        fun arm(
            path: String,
            scenario: Scenario,
        ) {
            armed = path to scenario
        }

        /** Every counted send, once each has its completion time: the engine can return before the last one is recorded. */
        fun attempts(): List<Attempt> {
            val deadline = System.nanoTime() + SETTLE_LIMIT_MS * NANOS_PER_MILLI
            while (!settled() && System.nanoTime() < deadline) Thread.sleep(SETTLE_POLL_MS)
            withClue("every counted send was completed") { settled() shouldBe true }
            return synchronized(this) { recorded.sortedBy { it.arrivedNanos } }
        }

        @Synchronized
        private fun settled(): Boolean = recorded.size == sends

        private fun serve(exchange: HttpExchange) {
            val arrived = System.nanoTime() - started
            val requested = exchange.requestHeaders.getFirst("Range")?.let { range(it) }
            val scripted = requested?.takeIf { exchange.requestMethod == "GET" }?.let { scriptFor(exchange.requestURI.path, it) }
            val status =
                when {
                    scripted != null && scripted.first != OK -> throttle(exchange, scripted.first, scripted.second.retryAfterSeconds)
                    else -> serveObject(exchange, requested)
                }
            if (scripted != null) record(Attempt(status, arrived, System.nanoTime() - started))
        }

        /** The status scripted for this send, or null when it is not the armed request. */
        @Synchronized
        private fun scriptFor(
            path: String,
            requested: LongRange,
        ): Pair<Int, Scenario>? {
            val scenario = armed?.takeIf { it.first == path }?.second ?: return null
            if (contested == null && fixture.contestedOffset in requested) contested = requested
            if (requested != contested) return null
            sends += 1
            return scenario.status(sends) to scenario
        }

        @Synchronized
        private fun record(attempt: Attempt) {
            recorded += attempt
        }

        private fun throttle(
            exchange: HttpExchange,
            status: Int,
            retryAfterSeconds: Long?,
        ): Int {
            retryAfterSeconds?.let { exchange.responseHeaders.add("Retry-After", it.toString()) }
            exchange.sendResponseHeaders(status, -1)
            return status
        }

        private fun serveObject(
            exchange: HttpExchange,
            requested: LongRange?,
        ): Int {
            val bytes = fixture.bytes
            exchange.responseHeaders.add("Accept-Ranges", "bytes")
            exchange.responseHeaders.add("Last-Modified", "Tue, 01 Jan 2030 00:00:00 GMT")
            exchange.responseHeaders.add("ETag", "\"fixture\"")
            if (exchange.requestMethod == "HEAD") {
                exchange.responseHeaders.add("Content-Length", bytes.size.toString())
                exchange.sendResponseHeaders(OK, -1)
                return OK
            }
            val interval = requested ?: 0L..bytes.lastIndex.toLong()
            val status = if (requested == null) OK else PARTIAL_CONTENT
            if (requested != null) {
                exchange.responseHeaders.add("Content-Range", "bytes ${interval.first}-${interval.last}/${bytes.size}")
            }
            val length = (interval.last - interval.first + 1).toInt()
            exchange.sendResponseHeaders(status, length.toLong())
            exchange.responseBody.write(bytes, interval.first.toInt(), length)
            return status
        }

        /** `bytes=a-b` (inclusive), `bytes=a-` and `bytes=-n`. */
        private fun range(header: String): LongRange {
            val last = fixture.bytes.lastIndex.toLong()
            val (from, to) = header.removePrefix("bytes=").split("-", limit = 2)
            return when {
                from.isEmpty() -> (last + 1 - to.toLong()).coerceAtLeast(0)..last
                to.isEmpty() -> from.toLong()..last
                else -> from.toLong()..to.toLong().coerceAtMost(last)
            }
        }

        override fun close() {
            server.stop(0)
            threads.shutdownNow()
        }
    }

    private companion object {
        const val LAKE = "lake"
        const val BUCKET = "throttle-it"
        const val OK = 200
        const val PARTIAL_CONTENT = 206
        const val SERVER_ERROR = 500
        const val ROWS = 200_000L
        const val AMOUNT_STEP = 7L
        const val ANSWER_SQL = "SELECT count(amount), count(DISTINCT amount), sum(amount)::BIGINT, max(amount)"
        const val NANOS_PER_MILLI = 1_000_000L
        const val NANOS_PER_MICRO = 1_000L
        const val MILLIS = 1_000L

        /** Longer than the longest scenario's modelled sleeps with every allowance, 68.5 s + 7 × 1.5 s. */
        const val RUN_LIMIT_SECONDS = 180L

        const val THROTTLED_ATTEMPTS = 8
        const val ORDINARY_ATTEMPTS = 3

        /** The engine's base waits at the shipped 100 ms and factor 4, written out: independent of [LakeHttpBounds]. */
        val BASE_WAITS_MS = listOf(100L, 400L, 1_600L, 6_400L, 20_000L, 20_000L, 20_000L)
        const val CAP_MS = 20_000L

        /**
         * Scheduling and loopback time one wait may show above the engine's sleep, fixed before the runs: an ignored
         * 2 s header (at most 0.1 s) and an unclamped 30 s one both stay clear of the window by at least 0.3 s.
         */
        const val ALLOWANCE_MS = 1_500L

        /** The response's end is read after the client may already have it, so a wait can look this much shorter. */
        const val CLOCK_SKEW_MS = 50L

        const val SETTLE_LIMIT_MS = 10_000L
        const val SETTLE_POLL_MS = 5L

        const val FLOOR_SECONDS = 2L
        const val OVER_CAP_SECONDS = 30L

        val ORDINARY = Scenario("ordinary-500", emptyList(), rest = SERVER_ERROR)

        fun persistent(status: Int) = Scenario("persistent-$status", emptyList(), rest = status)

        fun seventhRetryAnswers(status: Int) = Scenario("seven-$status-then-answer", List(THROTTLED_ATTEMPTS - 1) { status }, rest = OK)

        fun errorsThenThrottles(status: Int) = Scenario("two-500-then-$status", listOf(SERVER_ERROR, SERVER_ERROR), rest = status)

        fun throttlesThenError(status: Int) = Scenario("two-$status-then-500", listOf(status, status), rest = SERVER_ERROR)

        fun retryAfter(
            status: Int,
            seconds: Long,
        ) = Scenario("retry-after-$seconds-$status", listOf(status), rest = OK, retryAfterSeconds = seconds)

        val SCENARIOS: List<Scenario> =
            listOf(ORDINARY) +
                listOf(429, 503).flatMap { status ->
                    listOf(
                        persistent(status),
                        seventhRetryAnswers(status),
                        errorsThenThrottles(status),
                        throttlesThenError(status),
                        retryAfter(status, FLOOR_SECONDS),
                        retryAfter(status, OVER_CAP_SECONDS),
                    )
                }
    }
}
