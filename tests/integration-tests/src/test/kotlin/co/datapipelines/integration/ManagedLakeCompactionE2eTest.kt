package co.datapipelines.integration

import ch.qos.logback.classic.Logger
import co.datapipelines.DatapipelinesApplication
import co.datapipelines.integration.E2eSession.asSession
import co.datapipelines.logcapture.capturingLogEvents
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.fail
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.ApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import software.amazon.awssdk.core.sync.RequestBody
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.sql.ResultSet
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.math.ceil

/**
 * #969 C13, C14 through the production adapter, C16 (a)'s object-store read and D9: the production beans (the staging
 * factory and its budget, the web adapter over a trusted scratch database, 957's worker and its parts, 959's planner)
 * with MinIO, real Parquet appended by deliveries, and the real DuckDB engine. No test opens a JDBC connection of its
 * own to the lake (the one `jdbc:duckdb:` connection writes a delivery's input file, as the 968 suite does).
 *
 * Two copies are made by reflection (this module compiles against app only), each from the production bean's own
 * fields with ONE field replaced: the planner's queue records instead of enqueueing (the scheduler must not run the
 * worker beside the test), and the worker's scratch is the production `MaintenanceScratch` bean behind an observer
 * that counts the reservations and registers each one's release callback. Every other collaborator is the bean's.
 *
 * Settings: the production profile admits compaction all day and calls a partition due at two small files; the
 * compaction factor is 1 (C13 (b): a sort that spills cannot fit a reservation of its own input bytes); the assumed
 * rate is 1 GB a second, so time never limits a group here (time is G5's and C14a's).
 *
 * C14 stored (round 2, the lander's R2): (a) and (b) run through the worker and the compaction part, reading the stored
 * `parts_json` entry. The worker is copied with its job timeout, and the compaction part with its port behind an
 * observer that delegates to the production adapter and with a larger factor (so only the deadline, never the scratch,
 * can stop its COPY); its table uses the `development` profile with 64 KiB row groups. #1264: every rewrite is DuckDB's
 * `COPY … RETURN_STATS`, so the timing runs time a whole COPY (the stored one aborts after it, before publication) and the
 * deadline runs prove the COPY started before the deadline and was stopped inside the statement; the direct adapter
 * cases write to a fresh test-owned destination under the table's `data/`, left uncommitted for the remover.
 *
 * #1319: the adapter's timing COPY calibrates itself, so a fast runner still leaves room for a deadline at the statement
 * timeout's one-second grain, and its deadline run must show the statement executing before the deadline, no result
 * handed over, and the adapter's own event naming the statement's timeout.
 */
@SpringBootTest(classes = [DatapipelinesApplication::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Suppress("LargeClass") // One booted application, catalog and store serve the production compaction cases.
class ManagedLakeCompactionE2eTest {
    @LocalServerPort private var port = 0

    @Autowired private lateinit var jdbc: JdbcTemplate

    @Autowired private lateinit var context: ApplicationContext
    private val runtime get() = ManagedLakeRuntimeAccess(context)
    private val json = ObjectMapper()

    @BeforeAll
    @Suppress("LongMethod") // one linear seed
    fun seed() {
        E2eClean.beforeSeeding()
        runtime.restoreStartupSeeds()
        jdbc.update("INSERT INTO workspaces (id, name, display_name) VALUES (?, ?, 'Lane 969')", WORKSPACE, WORKSPACE_NAME)
        listOf(ADMIN to "super_admin", AUTHOR to "author").forEach { (id, role) ->
            jdbc.update(
                SharedE2e.withHumanDirectory(
                    "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) " +
                        "VALUES (?, ?, ?, 'test', ?, TRUE, ?)",
                ),
                id,
                "$role@lane969.test",
                role,
                id.toString(),
                id == ADMIN,
            )
            if (id != ADMIN) {
                jdbc.update("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES (?, ?, ?)", WORKSPACE, id, role)
            }
        }
        val created =
            given()
                .port(port)
                .asSession(jwt(ADMIN))
                .contentType(ContentType.JSON)
                .body(
                    json.writeValueAsString(
                        mapOf(
                            "name" to LAKE,
                            "display_name" to "Lane 969",
                            "dialect" to "LAKE",
                            "jdbc_url" to "jdbc:duckdb::memory:",
                            "readonly" to true,
                            "credential" to
                                mapOf("kind" to "password", "username" to SharedE2e.MINIO_USER, "secret" to SharedE2e.MINIO_PASSWORD),
                            "properties" to
                                mapOf(
                                    "dialect" to
                                        mapOf(
                                            "catalog.kind" to "s3",
                                            "region" to "us-east-1",
                                            "endpoint" to SharedE2e.minioEndpoint,
                                            "url_style" to "path",
                                        ),
                                ),
                        ),
                    ),
                ).post("/api/v1/datasources")
                .then()
                .extract()
                .response()
        withClue("datasource creation code=${created.jsonPath().getString("error.code")}") { created.statusCode() shouldBe 201 }
        TABLES.forEach { (table, body) -> createTable(table, body) }
        val profiled =
            jdbc.update(
                "UPDATE lake_profiles SET values_json = jsonb_set(jsonb_set(values_json, '{maintenance,window}', '\"00:00-00:00\"'), " +
                    "'{maintenance,compact_min_small_files}', '2'), updated_at = clock_timestamp() WHERE name = 'production'",
            )
        profiled shouldBe 1
    }

    @AfterAll
    fun closeDiscovery() {
        oidc.close()
    }

    @Test
    fun `C13 a and d - two groups commit through one reservation and one database, then nothing due never opens one`() {
        val pipeline = createPipeline(TWO_GROUPS)
        repeat(2) { n -> deliver(pipeline, twoRegions(start = n * TWO_GROUPS_ROWS, rows = TWO_GROUPS_ROWS)) }
        val before = revisions(TWO_GROUPS)
        val rows = rowCount(TWO_GROUPS)
        val beforeKeys = liveDataKeys(TWO_GROUPS)
        beforeKeys shouldHaveSize 4
        measure() shouldContain tableId(TWO_GROUPS).toString()

        val run = compact(TWO_GROUPS)

        run.state shouldBe "finished"
        val part = run.part
        withClue("the part: $part") { part.path("outcome").asText() shouldBe "done" }
        val groups = part.path("groups")
        groups.size() shouldBe 2
        revisions(TWO_GROUPS) shouldBe before + 2
        rowCount(TWO_GROUPS) shouldBe rows
        run.reservations shouldBe 1
        run.releases shouldBe 1
        run.databasesSeen shouldHaveSize 1
        withClue("the budget held the declaration while the part ran, and its start after") {
            run.declared shouldBeGreaterThan 0L
            run.peakReserved shouldBe run.startReserved + run.declared
            run.endReserved shouldBe run.startReserved
        }
        run.leftInScratch.shouldBeEmpty()
        // A.3 on the compacted objects in S3: `region` (an identity partition, one value per file) is a dictionary chunk
        // with a bloom filter and field id 2; no chunk breaks the footer rule; at least one eligible dictionary chunk.
        val compacted = liveDataKeys(TWO_GROUPS)
        compacted shouldHaveSize 2
        compacted.none { it in beforeKeys } shouldBe true
        val chunks = compacted.flatMap(::footerChunks)
        println("case=c13a_footers ${chunks.joinToString(" ")}")
        val region = chunks.filter { it.column == "region" }
        region.size shouldBeGreaterThan 0
        region.forEach { chunk ->
            withClue("$chunk") {
                chunk.dictionary shouldBe true
                chunk.bloom shouldBe true
                chunk.fieldId shouldBe 2
            }
        }
        chunks.mapNotNull(FooterChunk::violation).shouldBeEmpty()
        chunks.count { it.eligible && it.dictionary } shouldBeGreaterThan 0
        chunks.map { it.codec }.toSet() shouldBe setOf("ZSTD")
        groups.forEach { group ->
            println(
                "case=d9 table=$TWO_GROUPS input_files=${group["input_files"]} input_bytes=${group["input_bytes"]} " +
                    "output_files=${group["output_files"]} output_bytes=${group["output_bytes"]} rows=${group["rows"]} " +
                    "read_write_seconds=${group["read_write_seconds"]} lease_seconds=${group["lease_seconds"]} " +
                    "scratch_peak_bytes=${group["scratch_peak_bytes"]} grant_bytes=${run.declared}",
            )
        }

        // (d): the stored measurement still says due, the table no longer is; the run reserves, admits and opens nothing.
        val again = compact(TWO_GROUPS)
        again.reservations shouldBe 1
        again.releases shouldBe 1
        again.databasesSeen.shouldBeEmpty()
        again.endReserved shouldBe again.startReserved
        revisions(TWO_GROUPS) shouldBe before + 2
        withClue("the part: ${again.part}") { again.part.path("outcome").asText() shouldNotBe "done" }
    }

    @Test
    fun `C13e - a literal star in a committed input key leaves the neighboring object out of compaction`(
        @TempDir scratch: Path,
    ) {
        val pipeline = createPipeline(LITERAL_KEY)
        repeat(2) { batch ->
            val first = batch * 2
            deliver(
                pipeline,
                "SELECT i::BIGINT AS id, 'a*' AS region, (3-i)::INTEGER AS k, 'payload' AS payload FROM range($first, ${first + 2}) t(i)",
            )
        }
        val source = seedStarredInputKey(LITERAL_KEY)
        source shouldContain "*"
        val liveBefore = liveDataKeys(LITERAL_KEY)
        liveBefore shouldHaveSize 2
        liveBefore shouldContain source
        liveBefore.count { "*" in it } shouldBe 1
        val decoy = source.replace("*", "b")
        ("*" in decoy) shouldBe false
        (decoy in liveBefore) shouldBe false
        val original =
            SharedE2e.s3Client().use { client ->
                client.copyObject {
                    it
                        .sourceBucket(BUCKET)
                        .sourceKey(source)
                        .destinationBucket(BUCKET)
                        .destinationKey(decoy)
                }
                client.getObjectAsBytes { it.bucket(BUCKET).key(decoy) }.asByteArray().toList()
            }
        val before = snapshot(LITERAL_KEY)
        measure() shouldContain tableId(LITERAL_KEY).toString()

        // Four rows need more than one input-sized grant just to open DuckDB's scratch file.
        var mismatch: String? = null
        val worker =
            deadlineWorker(PortObserver(PortMode.PASS), factor = LITERAL_SCRATCH_FACTOR, timeout = AMPLE) { failure ->
                if (failure.javaClass.name == ROW_COUNT_MISMATCH) mismatch = failure.toString()
            }
        val run = compact(LITERAL_KEY, worker)

        withClue("the part: ${run.part}${mismatch?.let { "\n$it" }.orEmpty()}") {
            run.part.path("outcome").asText() shouldBe "done"
        }
        run.state shouldBe "finished"
        snapshot(LITERAL_KEY) shouldNotBe before
        rowCount(LITERAL_KEY) shouldBe 4L
        val liveAfter = liveDataKeys(LITERAL_KEY)
        liveAfter.isNotEmpty() shouldBe true
        liveAfter.none { it in liveBefore } shouldBe true
        val rows = liveAfter.flatMapIndexed { index, key -> readLiteralRows(key, scratch.resolve("$index.parquet")) }
        rows.groupingBy { it }.eachCount() shouldBe (0..3).associate { listOf(it.toLong(), "a*", 3 - it, "payload") to 1 }
        SharedE2e.s3Client().use { client ->
            client.getObjectAsBytes { it.bucket(BUCKET).key(decoy) }.asByteArray().toList() shouldBe original
        }
    }

    private fun readLiteralRows(
        key: String,
        file: Path,
    ): List<List<Any>> {
        SharedE2e.s3Client().use { client -> client.getObject({ it.bucket(BUCKET).key(key) }, file) }
        return DriverManager.getConnection("jdbc:duckdb:").use { connection ->
            connection.prepareStatement("SELECT id, region, k, payload FROM read_parquet(?)").use { statement ->
                statement.setString(1, file.toString())
                statement.executeQuery().use { rows ->
                    buildList { while (rows.next()) add(listOf(rows.getLong(1), rows.getString(2), rows.getInt(3), rows.getString(4))) }
                }
            }
        }
    }

    @Test
    fun `C13 b - a reservation too small for the sort is capacity by scratch, nothing committed, the scratch released`() {
        val pipeline = createPipeline(SPILLS)
        repeat(SPILLS_DELIVERIES) { n -> deliver(pipeline, spilling(start = n * SPILLS_ROWS, rows = SPILLS_ROWS)) }
        val before = revisions(SPILLS)
        val inputBytes = dataBytes(SPILLS)
        measure() shouldContain tableId(SPILLS).toString()
        val port = PortObserver(PortMode.PASS)

        val (run, events) = compactLogged(SPILLS, observedWorker(port))

        withClue("the part: ${run.part}") {
            run.part.path("outcome").asText() shouldBe "capacity"
            run.part.path("limit_source").asText() shouldBe "scratch"
            run.part.path("committed").asBoolean() shouldBe false
        }
        revisions(SPILLS) shouldBe before
        run.databasesSeen shouldHaveSize 1
        run.leftInScratch.shouldBeEmpty()
        run.releases shouldBe 1
        run.endReserved shouldBe run.startReserved
        // #1020: the driver itself said the sort outgrew its temporary space (a reading, not the disk's size), and the typed
        // exception, the blocked event and the run row name the same grant and the group's own input.
        port.failure shouldBe SCRATCH_EXHAUSTED
        port.exhaustedWithReading shouldBe true
        port.exhaustedGrant shouldBe run.declared
        run.part.path("largest_need_bytes").asLong() shouldBe inputBytes
        val blocked = eventFields(events.single { it.startsWith("$BLOCKED_EVENT ") })
        blocked["grant_bytes"] shouldBe run.declared.toString()
        blocked["limit_source"] shouldBe "scratch"
        blocked["largest_need_bytes"] shouldBe inputBytes.toString()
        events.filter { it.startsWith(ENGINE_FAILED_EVENT) }.shouldBeEmpty()
        println("case=c13b grant_bytes=${run.declared} input_bytes=$inputBytes part=${run.part}")
    }

    @Test
    fun `C13 c - an input file gone from the bucket fails the part and the run, not capacity, the same cleanup`() {
        val pipeline = createPipeline(MISSING)
        repeat(2) { n -> deliver(pipeline, twoRegions(start = n * MISSING_ROWS, rows = MISSING_ROWS)) }
        val before = revisions(MISSING)
        val snapshot = snapshot(MISSING)
        measure() shouldContain tableId(MISSING).toString()
        val victim = dataKeys(MISSING).first()
        SharedE2e.s3Client().use { client -> client.deleteObject { it.bucket(BUCKET).key(victim) } }

        val (run, events) = compactLogged(MISSING)

        run.state shouldBe "failed"
        withClue("the part: ${run.part}") { run.part.path("outcome").asText() shouldBe "failed" }
        revisions(MISSING) shouldBe before
        snapshot(MISSING) shouldBe snapshot
        run.leftInScratch.shouldBeEmpty()
        run.releases shouldBe 1
        run.endReserved shouldBe run.startReserved
        // #1020: one safe line for the engine's failure; neither the bucket nor the lost key is in it.
        val failed = events.single { it.startsWith("$ENGINE_FAILED_EVENT ") }
        println("case=c13c $failed")
        eventFields(failed).let {
            it["stage"] shouldBe "copy"
            it["group_ordinal"] shouldBe "1"
            it["grant_bytes"] shouldBe run.declared.toString()
        }
        listOf(BUCKET, victim, victim.substringAfterLast('/'), "s3://").forEach { text -> failed shouldNotContain text }
    }

    @Test
    fun `C14 a and b and C16 a through the adapter - a COPY timed whole, a deadline inside it, and one passed at the open`() {
        val pipeline = createPipeline(TIMING)
        repeat(2) { n -> deliver(pipeline, narrowRows(start = n * TIMING_ROWS, rows = TIMING_ROWS)) }
        val statement = statementOf(TIMING)
        val files = dataKeys(TIMING).map { "s3://$BUCKET/$it" }
        files shouldHaveSize 2
        val revisions = revisions(TIMING)
        val (inputs, timed) = calibratedTimingCopy(statement, files)
        withClue("the whole COPY must outlast twice the statement timeout's one-second grain") {
            timed.copyMillis shouldBeGreaterThan MIN_COPY_MILLIS
        }

        // (a) the time to the COPY and a quarter of the COPY left: the statement starts before the deadline and the driver
        // stops it inside the statement; the adapter's clock, not the message, says deadline.
        val stopped = adapterCopy(TIMING, statement, inputs, Instant.now().plusMillis(timed.entryMillis + timed.copyMillis / 4))
        withClue("(a): ${stopped.failure}") {
            stopped.failure shouldBe DEADLINE_PASSED
            stopped.failedInCopy shouldBe true
            seen(stopped.copyAt).isBefore(stopped.deadline) shouldBe true
            seen(stopped.failedAt).isBefore(stopped.deadline) shouldBe false
            stopped.records shouldBe 0L
        }
        adapterCleanedUp(stopped)
        withClue("(a): the statement was never seen executing before the deadline") {
            seen(stopped.executingAt).isBefore(stopped.deadline) shouldBe true
        }
        withClue("(a): the COPY returned its result before the failure") { stopped.resultHandedOver shouldBe false }
        withClue("(a): the adapter's deadline event for this call does not name a statement timeout: ${stopped.deadlineEvents}") {
            timedOutInside(stopped.deadlineEvents, stopped.deadline) shouldBe true
        }
        val copyAt = seen(stopped.copyAt)
        println(
            "case=c14_adapter_a left_at_copy_ms=${Duration.between(copyAt, stopped.deadline).toMillis()} " +
                "failure_after_copy_ms=${Duration.between(copyAt, seen(stopped.failedAt)).toMillis()} " +
                "statement_seen_after_copy_ms=${Duration.between(copyAt, seen(stopped.executingAt)).toMillis()}",
        )

        // (b) already passed at the open: no COPY starts.
        val late = adapterCopy(TIMING, statement, inputs, Instant.now().minusSeconds(1))
        withClue("(b): ${late.failure}") {
            late.failure shouldBe DEADLINE_PASSED
            late.copyAt shouldBe null
            late.executingAt shouldBe null
            late.resultHandedOver shouldBe false
            late.records shouldBe 0L
        }
        adapterCleanedUp(late)
        revisions(TIMING) shouldBe revisions
    }

    /**
     * One whole COPY of [files], the same small, narrow files listed thousands of times: the statement reads every entry from
     * the object store, sorts and writes them, long enough to place a deadline inside it at the timeout's one-second grain.
     * A runner that finishes it below [TARGET_COPY_MILLIS] gets a longer list ([calibrationStep]). Each attempt has ample
     * time, writes to its own fresh destination, and must be correct and cleaned up whatever it took. Answers the accepted
     * list and its COPY; a sample below the target is never returned.
     */
    private fun calibratedTimingCopy(
        statement: Any,
        files: List<String>,
    ): Pair<List<String>, AdapterCopy> {
        var attempt = 1
        var repeats = TIMING_REPEATS
        while (true) {
            val inputs = List(repeats) { files }.flatten()
            val timed = adapterCopy(TIMING, statement, inputs, Instant.now().plus(AMPLE))
            wholeTimingCopy(timed, TIMING_ROWS * files.size * repeats)
            println(
                "case=c14_timing attempt=$attempt repeats=$repeats records=${timed.records} outputs=${timed.outputs} " +
                    "entry_millis=${timed.entryMillis} copy_millis=${timed.copyMillis} files=${inputs.size}",
            )
            when (val step = calibrationStep(attempt, repeats, timed.copyMillis)) {
                CalibrationStep.Accept -> {
                    return inputs to timed
                }

                CalibrationStep.Exhausted -> {
                    fail(
                        "c14_timing calibration exhausted: attempt=$attempt repeats=$repeats copy_millis=${timed.copyMillis} " +
                            "target=$TARGET_COPY_MILLIS grant=$ADAPTER_GRANT",
                    )
                }

                is CalibrationStep.Retry -> {
                    repeats = step.repeats
                }
            }
            attempt++
        }
    }

    /**
     * C16 (a): the trusted database read every listed `s3://` key through the configured secret, and the returned file
     * statistics count every row of every listed entry. Also the controls of C14 (a)'s observations: a whole COPY is seen
     * executing (a renamed driver frame goes red here) and hands its result over.
     */
    private fun wholeTimingCopy(
        timed: AdapterCopy,
        rows: Long,
    ) {
        withClue("the timing COPY: ${timed.failure}") { timed.failure shouldBe null }
        timed.records shouldBe rows
        timed.outputs shouldBeGreaterThan 0
        adapterCleanedUp(timed)
        withClue("the watch did not see the whole COPY executing") { timed.executingAt shouldNotBe null }
        withClue("the whole COPY did not hand its result to the consumer") { timed.resultHandedOver shouldBe true }
    }

    private fun adapterCleanedUp(copy: AdapterCopy) {
        copy.releases shouldBe 1
        copy.leftInScratch.shouldBeEmpty()
        copy.endReserved shouldBe copy.startReserved
    }

    @Test
    fun `C14 calibration - a timed COPY is accepted at the target, retried with a longer list below it, and stops at its limits`() {
        assertSoftly {
            listOf(
                Triple(1, 15_000, 4_500L) to CalibrationStep.Accept,
                Triple(3, 30_000, 4_500L) to CalibrationStep.Accept, // the target wins at both limits
                Triple(1, 2_000, 1_103L) to CalibrationStep.Retry(10_200),
                Triple(1, 15_000, 4_499L) to CalibrationStep.Retry(18_755),
                Triple(1, 29_999, 4_499L) to CalibrationStep.Retry(30_000), // clamped
                Triple(1, 15_000, 0L) to CalibrationStep.Retry(30_000), // no division by zero
                Triple(2, 30_000, 3_000L) to CalibrationStep.Exhausted, // below the target at the ceiling
                Triple(3, 20_000, 3_000L) to CalibrationStep.Exhausted, // below the target on the last attempt
            ).forEach { (sample, expected) ->
                val (attempt, repeats, copyMillis) = sample
                withClue("attempt=$attempt repeats=$repeats copy_millis=$copyMillis") {
                    calibrationStep(attempt, repeats, copyMillis) shouldBe expected
                }
            }
        }
    }

    @Test
    fun `C14 deadline event - only one event of this deadline naming the statement timeout counts as a timeout inside`() {
        val deadline = Instant.parse("2026-12-18T10:15:30.123456Z")

        fun event(
            cause: String,
            at: Instant = deadline,
        ) = "$DEADLINE_EVENT deadline=$at cause=$cause sql_state=none"
        assertSoftly {
            listOf(
                listOf(event("SQLTimeoutException")) to true,
                listOf(event("StagingScratchLimitException")) to false,
                listOf(event("SQLException")) to false,
                listOf(event("SQLTimeoutException", at = deadline.plusMillis(1))) to false,
                emptyList<String>() to false,
                List(2) { event("SQLTimeoutException") } to false,
            ).forEach { (events, expected) ->
                withClue("events=$events") { timedOutInside(events, deadline) shouldBe expected }
            }
        }
    }

    @Test
    fun `C14 a and b stored - through the worker and the part, a sort stopped before its first row, a deadline passed at the open`() {
        // The table's own profile: `development` with the smallest row group, so the sort's input is read in many small
        // ranges before its first row (more time per row with no more spill); compaction-wise the same as `production`.
        // Its values are put back after the test: no other table of this class uses it.
        val development =
            jdbc.queryForObject("SELECT values_json::text FROM lake_profiles WHERE name = 'development'", String::class.java)
        try {
            storedDeadlineCases(development)
        } finally {
            jdbc.update(
                "UPDATE lake_profiles SET values_json = ?::jsonb, updated_at = clock_timestamp() WHERE name = 'development'",
                development,
            )
        }
    }

    private fun storedDeadlineCases(development: String?) {
        requireNotNull(development) { "the development profile is seeded" }
        val assigned =
            jdbc.update(
                "UPDATE lake_profiles SET values_json = jsonb_set(jsonb_set(values_json, '{write,row_group_bytes}', ?::jsonb), " +
                    "'{maintenance,compact_min_small_files}', '2'), updated_at = clock_timestamp() WHERE name = 'development'",
                MIN_ROW_GROUP_BYTES.toString(),
            ) +
                jdbc.update(
                    "UPDATE lake_tables_managed SET profile_id = (SELECT id FROM lake_profiles WHERE name = 'development'), " +
                        "profile_assigned_at = clock_timestamp() WHERE id = ?",
                    tableId(DEADLINE),
                )
        assigned shouldBe 2
        val pipeline = createPipeline(DEADLINE)
        repeat(DEADLINE_DELIVERIES) { n -> deliver(pipeline, scrambledKeys(start = n * DEADLINE_ROWS, rows = DEADLINE_ROWS)) }
        val before = revisions(DEADLINE)
        val inputBytes = dataBytes(DEADLINE)
        measure() shouldContain tableId(DEADLINE).toString()
        // The part's settings with the largest factor whose declaration fits the ceiling: the whole sort's spill then fits
        // the grant, so only the deadline can stop it (the production factor 1 is C13 (b)'s scratch case).
        val factor = (ceilingBytes() / inputBytes).toInt()
        withClue("the ceiling ${ceilingBytes()} must cover the input $inputBytes at least twice") { factor shouldBeGreaterThan 1 }

        val committed = Committed(snapshot(DEADLINE), rowCount(DEADLINE), liveFiles(DEADLINE))
        val (toCopy, inCopy) = timedCopy(factor, inputBytes)
        revisions(DEADLINE) shouldBe before

        // (a) a run whose deadline falls a quarter of the timed COPY after the statement starts: the COPY starts before the
        // deadline, the driver stops it inside the statement, and the adapter's clock (not the message) makes it the
        // part's deadline.
        val quarter = inCopy.dividedBy(4)
        val copying = PortObserver(PortMode.PASS)
        val stopped = compact(DEADLINE, deadlineWorker(copying, factor, toCopy.plus(quarter)))
        withClue("(a): ${stopped.part} ${copying.failure}") {
            storedDeadline(stopped, committed)
            seen(copying.copyAt).isBefore(copying.deadline) shouldBe true
            copying.copyEndAt shouldBe null
            seen(copying.failedAt).isBefore(copying.deadline) shouldBe false
            copying.statistics.get() shouldBe 0L
            Duration.between(seen(copying.copyAt), seen(copying.deadline)) shouldBeLessThan inCopy
            copying.failure shouldBe DEADLINE_PASSED
        }
        println(
            "case=c14_stored_a left_at_copy_ms=${Duration.between(seen(copying.copyAt), seen(copying.deadline)).toMillis()} " +
                "failure_after_copy_ms=${Duration.between(seen(copying.copyAt), seen(copying.failedAt)).toMillis()} part=${stopped.part}",
        )
        revisions(DEADLINE) shouldBe before

        // (b) the deadline has passed when the part opens its database: the open waits past it, then goes to the adapter.
        val late = PortObserver(PortMode.OPEN_AFTER_DEADLINE)
        val refused = compact(DEADLINE, deadlineWorker(late, factor, toCopy.plus(quarter)))
        withClue("(b): ${refused.part} ${late.failure}") {
            storedDeadline(refused, committed)
            seen(late.openAt).isBefore(late.deadline) shouldBe true
            late.copyAt shouldBe null
            late.failure shouldBe DEADLINE_PASSED
        }
        println("case=c14_stored_b part=${refused.part}")
        revisions(DEADLINE) shouldBe before
    }

    /**
     * The deadline table's COPY timed with ample time, through the same worker, part and adapter: the COPY runs to its end
     * and the port then aborts before publication (the run fails, nothing commits, its outputs stay uncommitted for the
     * remover), so the table stays due (#994). Answers the time from admission to the COPY's entry and inside it.
     */
    private fun timedCopy(
        factor: Int,
        inputBytes: Long,
    ): Pair<Duration, Duration> {
        val timing = PortObserver(PortMode.CALIBRATE)
        val timed = compact(DEADLINE, deadlineWorker(timing, factor, AMPLE))
        withClue("the timing run: ${timed.part} ${timing.failure}") {
            timed.state shouldBe "failed"
            timing.failure shouldBe StoppedBeforePublication::class.java.name
            timing.statistics.get() shouldBeGreaterThan 0L
        }
        val admittedAt = seen(timing.deadline).minus(AMPLE)
        val toCopy = Duration.between(admittedAt, seen(timing.copyAt))
        val inCopy = Duration.between(seen(timing.copyAt), seen(timing.copyEndAt))
        val toOpen = Duration.between(admittedAt, seen(timing.openAt))
        println(
            "case=c14_stored_timing input_bytes=$inputBytes factor=$factor to_open_ms=${toOpen.toMillis()} " +
                "to_copy_ms=${toCopy.toMillis()} copy_ms=${inCopy.toMillis()} statistics_rows=${timing.statistics.get()}",
        )
        withClue("the whole COPY must outlast twice the statement timeout's one-second grain") {
            inCopy.toMillis() shouldBeGreaterThan MIN_COPY_MILLIS
        }
        return toCopy to inCopy
    }

    private fun seen(at: Instant?): Instant = requireNotNull(at) { "the port observer did not see this step" }

    /** What the deadline table had committed before the timed runs: its snapshot, rows and live data files. */
    private data class Committed(
        val snapshot: Long,
        val rows: Long,
        val liveFiles: Long,
    )

    /**
     * C14's stored assertions: `deadline`, `committed` false and an integer `left_for_fresh_run` (the table's live inputs)
     * at the entry's top level; the snapshot and rows unchanged; one reservation released, no scratch left.
     */
    private fun storedDeadline(
        run: ObservedRun,
        committed: Committed,
    ) {
        run.state shouldBe "finished"
        run.part.path("outcome").asText() shouldBe "deadline"
        run.part.path("attempted").asBoolean() shouldBe true
        run.part.has("committed") shouldBe true
        run.part.path("committed").asBoolean() shouldBe false
        run.part.path("left_for_fresh_run").isIntegralNumber shouldBe true
        run.part.path("left_for_fresh_run").asLong() shouldBe committed.liveFiles
        Committed(snapshot(DEADLINE), rowCount(DEADLINE), liveFiles(DEADLINE)) shouldBe committed
        run.reservations shouldBe 1
        run.releases shouldBe 1
        run.endReserved shouldBe run.startReserved
        run.leftInScratch.shouldBeEmpty()
    }

    /**
     * The production worker with ONE run's changes: the observed scratch, the job timeout [timeout], and its parts with
     * the production compaction part copied twice by field — its port behind [port] (which delegates to the production
     * adapter) and its settings with scratch factor [factor]. Every other part and collaborator is the bean's.
     */
    private fun deadlineWorker(
        port: PortObserver,
        factor: Int,
        timeout: Duration,
        partFailure: ((Throwable) -> Unit)? = null,
    ): (Any) -> Any =
        { scratch ->
            val compaction = bean(PART)
            val settings = copyOf(field(compaction, "settings"), "scratchFactor" to factor)
            val part = copyOf(copyOf(compaction, "scratch" to port.proxy()), "settings" to settings)
            val observed = if (partFailure == null) part else observePartFailure(part, partFailure)
            val parts = (field(bean(WORKER), "parts") as List<*>).map { if (it === compaction) observed else it }
            copyOf(copyOf(copyOf(bean(WORKER), "scratch" to scratch), "parts" to parts), "jobTimeout" to timeout)
        }

    /** The production worker with only the compaction part's port behind [port]: the bean's own factor, grant and job timeout. */
    private fun observedWorker(port: PortObserver): (Any) -> Any =
        { scratch ->
            val compaction = bean(PART)
            val observed = copyOf(compaction, "scratch" to port.proxy())
            val parts = (field(bean(WORKER), "parts") as List<*>).map { if (it === compaction) observed else it }
            copyOf(copyOf(bean(WORKER), "scratch" to scratch), "parts" to parts)
        }

    /** [compact] with the compaction part's own log lines. */
    private fun compactLogged(
        table: String,
        workerWith: (Any) -> Any = { scratch -> copyOf(bean(WORKER), "scratch" to scratch) },
    ): Pair<ObservedRun, List<String>> {
        lateinit var run: ObservedRun
        val events = capturingLogEvents(LoggerFactory.getLogger(PART) as Logger) { run = compact(table, workerWith) }
        return run to events.map { it.formattedMessage }
    }

    /** The `name=value` fields of a one-line [event] whose values hold no space. */
    private fun eventFields(event: String): Map<String, String> =
        event.split(' ').associate { it.substringBefore('=') to it.substringAfter('=') }

    /** Preserve the worker's failure handling while letting C13e include the row-count diagnostic in its assertion. */
    private fun observePartFailure(
        part: Any,
        record: (Throwable) -> Unit,
    ): Any {
        val partType = type("co.datapipelines.lake.maintenance.MaintenancePart")
        return Proxy.newProxyInstance(partType.classLoader, arrayOf(partType)) { proxy, method, args ->
            when (method.name) {
                "equals" -> {
                    proxy === args.single()
                }

                "hashCode" -> {
                    System.identityHashCode(proxy)
                }

                else -> {
                    try {
                        method.invoke(part, *(args ?: emptyArray()))
                    } catch (
                        @Suppress("SwallowedException") failure: InvocationTargetException,
                    ) {
                        if (method.name == "run") record(failure.targetException)
                        throw failure.targetException
                    }
                }
            }
        }
    }

    // --- the production beans, observed -------------------------------------------------------------------------------

    /** One worker run of [table] with the observing scratch; samples the budget and the scratch directory meanwhile. */
    private fun compact(
        table: String,
        workerWith: (Any) -> Any = { scratch -> copyOf(bean(WORKER), "scratch" to scratch) },
    ): ObservedRun {
        val observer = ScratchObserver()
        val worker = workerWith(observer.proxy())
        val start = budgetReserved()
        val peak = AtomicLong(start)
        val seen = ConcurrentHashMap.newKeySet<String>()
        val running = AtomicBoolean(true)
        val sampler =
            thread(name = "c13-sampler") {
                while (running.get()) {
                    peak.accumulateAndGet(budgetReserved()) { a, b -> maxOf(a, b) }
                    observer.ids.forEach { id -> scratchFiles(id).forEach { seen += it } }
                    Thread.sleep(SAMPLE_MILLIS)
                }
            }
        try {
            invoke(worker, "run", tableId(table).toString())
        } finally {
            running.set(false)
            sampler.join()
        }
        val row =
            jdbc.queryForMap(
                "SELECT state, scratch_reserved_bytes, parts_json::text AS parts FROM lake_maintenance_runs WHERE table_id = ? " +
                    "ORDER BY started_at DESC, id DESC LIMIT 1",
                tableId(table),
            )
        val parts = json.readTree(row["parts"] as String)
        return ObservedRun(
            state = row["state"] as String,
            part = parts.find { it["name"].asText() == "compaction" } ?: json.createObjectNode(),
            declared = (row["scratch_reserved_bytes"] as Number).toLong(),
            startReserved = start,
            peakReserved = peak.get(),
            endReserved = budgetReserved(),
            reservations = observer.ids.size,
            releases = observer.releases.get(),
            databasesSeen = seen.filter { it.endsWith(".duckdb") },
            leftInScratch = observer.ids.flatMap(::scratchFiles),
        )
    }

    /**
     * The adapter alone: one reservation from the production bean, the port bean's session, one `COPY` of [files] built by
     * the lake's own functions into a fresh test-owned destination under [table]'s `data/` (never committed; the remover
     * deletes it). Records when the COPY was entered and how long it ran, apart from the time to reach it, and observes
     * when its statement was seen executing, whether it handed its result over, and the adapter's deadline events.
     */
    private fun adapterCopy(
        table: String,
        statement: Any,
        files: List<String>,
        deadline: Instant,
    ): AdapterCopy {
        val operationId = UUID.randomUUID()
        val location = metadata(table)["location"].asText()
        val copy = parquetCopy(table, statement, location, operationId)
        val scope = invoke(type(PARQUET_COPY).getField("Companion").get(null), "outputScope", location, operationId)
        val observer = ScratchObserver()
        val start = budgetReserved()
        val began = System.nanoTime()
        val reservation = invoke(observer.proxy(), "reserve", ADAPTER_GRANT) as? AutoCloseable ?: error("the budget refused $ADAPTER_GRANT")
        val records = AtomicLong()
        val outputs = AtomicInteger()
        val handedOver = AtomicBoolean()
        val consume: (ResultSet) -> Unit = { cursor ->
            handedOver.set(true)
            (invoke(copy, "returnedFiles", cursor) as List<*>).forEach { file ->
                outputs.incrementAndGet()
                records.addAndGet(invoke(requireNotNull(file), "getRecordCount") as Long)
            }
        }
        val timing = CopyTiming()
        val watch = StatementWatch(Thread.currentThread())
        var failure: String? = null
        val logged =
            capturingLogEvents(LoggerFactory.getLogger(ADAPTER_LOGGER) as Logger) {
                failure =
                    try {
                        val session = invoke(bean(PORT), "open", reservation, deadline, scope)
                        watchedCopy(session, timing, watch, began) {
                            invoke(session, "copy", invoke(copy, "getSql"), files, consume)
                        }
                        null
                    } catch (thrown: Exception) {
                        timing.failedAt = Instant.now()
                        println("case=adapter_copy failure=${thrown.javaClass.name} records=${records.get()} message=${thrown.message}")
                        thrown.javaClass.name
                    } finally {
                        reservation.close()
                    }
            }
        return AdapterCopy(
            records = records.get(),
            outputs = outputs.get(),
            entryMillis = timing.entryMillis,
            copyMillis = timing.copyMillis,
            deadline = deadline,
            copyAt = timing.copyAt,
            failedAt = timing.failedAt,
            failedInCopy = timing.copyAt != null && timing.copyMillis < 0,
            executingAt = watch.executingAt,
            resultHandedOver = handedOver.get(),
            deadlineEvents = logged.map { it.formattedMessage }.filter { it.startsWith(DEADLINE_EVENT) },
            failure = failure,
            releases = observer.releases.get(),
            startReserved = start,
            endReserved = budgetReserved(),
            leftInScratch = observer.ids.flatMap(::scratchFiles),
        )
    }

    /**
     * Runs [copy] in an opened [session], timed and watched, and closes the session. Only that close releases an opened
     * database and its grant, so nothing before it may skip it.
     */
    private fun watchedCopy(
        session: Any,
        timing: CopyTiming,
        watch: StatementWatch,
        began: Long,
        copy: () -> Unit,
    ) {
        try {
            timing.enter(began)
            watch.start()
            copy()
            timing.leave()
        } finally {
            try {
                watch.stop()
            } finally {
                invoke(session, "close")
            }
        }
    }

    /** When an adapter COPY was entered, how long reaching it and running it took (milliseconds; -1 when not seen). */
    private class CopyTiming {
        var copyAt: Instant? = null
        var failedAt: Instant? = null
        var entryMillis = -1L
        var copyMillis = -1L
        private var entered = 0L

        fun enter(began: Long) {
            entered = System.nanoTime()
            entryMillis = (entered - began) / NANOS_PER_MILLI
            copyAt = Instant.now()
        }

        fun leave() {
            copyMillis = (System.nanoTime() - entered) / NANOS_PER_MILLI
        }
    }

    /**
     * Polls [caller]'s stack for the driver's execute frame and keeps the first instant it was there (null: never seen). It
     * only observes: [stop] sets a flag and joins nothing, and the daemon thread ends by itself within one poll. The instant
     * is read after the stack, so it is never earlier than the sight it records.
     */
    private class StatementWatch(
        private val caller: Thread,
    ) {
        @Volatile var executingAt: Instant? = null
            private set
        private val running = AtomicBoolean(true)

        fun start() {
            thread(isDaemon = true, name = "c14-statement-watch") {
                while (running.get() && executingAt == null) {
                    if (caller.stackTrace.any { it.className == DRIVER_STATEMENT && it.methodName.startsWith("execute") }) {
                        executingAt = Instant.now()
                    }
                    Thread.sleep(SAMPLE_MILLIS)
                }
            }
        }

        fun stop() = running.set(false)
    }

    /** [table]'s `COPY` for [statement], built by the lake's own function at the table's profile and [operationId]. */
    private fun parquetCopy(
        table: String,
        statement: Any,
        location: String,
        operationId: UUID,
    ): Any {
        val values =
            jdbc.queryForObject(
                "SELECT p.values_json::text FROM lake_profiles p JOIN lake_tables_managed t ON t.profile_id = p.id WHERE t.id = ?",
                String::class.java,
                tableId(table),
            )
        val profile = invoke(type(PROFILE_DOCUMENT).getField("INSTANCE").get(null), "parse", values)
        val companion = type(PARQUET_COPY).getField("Companion").get(null)
        return invoke(
            companion,
            "of",
            invoke(statement, "getSql"),
            invoke(statement, "getSchema"),
            location,
            profile,
            operationId,
            0L,
        )
    }

    /** The production `MaintenanceScratch` bean behind a proxy that records each reservation and counts its releases. */
    private inner class ScratchObserver {
        val ids = CopyOnWriteArrayList<String>()
        val releases = AtomicInteger()
        private val scratch = bean(SCRATCH)

        fun proxy(): Any =
            Proxy.newProxyInstance(type(SCRATCH).classLoader, arrayOf(type(SCRATCH))) { _, method, args ->
                val answer = unwrapped { method.invoke(scratch, *(args ?: emptyArray())) }
                if (method.name == "reserve" && answer != null) {
                    ids += invoke(answer, "getExecutionId").toString()
                    val counted: () -> Unit = { releases.incrementAndGet() }
                    invoke(answer, "afterRelease", counted)
                }
                answer
            }
    }

    /** What [PortObserver] does around the production adapter. */
    private enum class PortMode {
        /** Passes everything through and records it. */
        PASS,

        /** The timing run: the COPY runs to its end, then the port throws [StoppedBeforePublication] before any commit. */
        CALIBRATE,

        /** Holds the open until the run's deadline has passed on the system clock, then hands it to the adapter. */
        OPEN_AFTER_DEADLINE,
    }

    private class StoppedBeforePublication : RuntimeException("the timing run stops after its COPY, before publication")

    /**
     * The compaction part's port: the production adapter bean behind a proxy that records, on the system clock the
     * adapter decides with, when the part opened, entered the COPY and left it, the deadline it handed over, the file
     * statistics rows the COPY returned, and the class of the failure that left the open or the COPY. Of a typed scratch
     * exhaustion it keeps the grant and whether the engine gave a reading, never the reading (#1020).
     */
    private inner class PortObserver(
        private val mode: PortMode,
    ) {
        @Volatile var deadline: Instant? = null

        @Volatile var openAt: Instant? = null

        @Volatile var copyAt: Instant? = null

        @Volatile var copyEndAt: Instant? = null

        @Volatile var failedAt: Instant? = null

        @Volatile var failure: String? = null

        @Volatile var exhaustedGrant: Long? = null

        @Volatile var exhaustedWithReading: Boolean? = null
        val statistics = AtomicLong()
        private val adapter = bean(PORT)

        fun proxy(): Any =
            Proxy.newProxyInstance(type(PORT).classLoader, arrayOf(type(PORT))) { _, method, args ->
                if (method.name != "open") return@newProxyInstance unwrapped { method.invoke(adapter, *(args ?: emptyArray())) }
                check(args.size == 3) { "the compaction port requires a reservation, deadline and output scope" }
                val until = args[1] as Instant
                deadline = until
                openAt = Instant.now()
                if (mode == PortMode.OPEN_AFTER_DEADLINE) {
                    while (!Instant.now().isAfter(until)) Thread.sleep(SAMPLE_MILLIS)
                }
                session(observed { method.invoke(adapter, *args) })
            }

        private fun session(real: Any): Any =
            Proxy.newProxyInstance(type(SESSION).classLoader, arrayOf(type(SESSION))) { _, method, args ->
                if (method.name == "copy") {
                    copyAt = Instant.now()
                    @Suppress("UNCHECKED_CAST")
                    val consume = args[2] as (ResultSet) -> Unit
                    val counted: (ResultSet) -> Unit = { cursor -> consume(counting(cursor)) }
                    observed {
                        val peak = method.invoke(real, args[0], args[1], counted)
                        copyEndAt = Instant.now()
                        if (mode == PortMode.CALIBRATE) throw StoppedBeforePublication()
                        peak
                    }
                } else {
                    unwrapped { method.invoke(real, *(args ?: emptyArray())) }
                }
            }

        private fun counting(cursor: ResultSet): ResultSet =
            Proxy.newProxyInstance(ResultSet::class.java.classLoader, arrayOf(ResultSet::class.java)) { _, method, args ->
                val answer = unwrapped { method.invoke(cursor, *(args ?: emptyArray())) }
                if (method.name == "next" && answer == true) statistics.incrementAndGet()
                answer
            } as ResultSet

        private fun <T> observed(call: () -> T): T =
            try {
                unwrapped(call)
            } catch (thrown: Exception) {
                failedAt = Instant.now()
                failure = thrown.javaClass.name
                if (thrown.javaClass.name == SCRATCH_EXHAUSTED) {
                    exhaustedGrant = invoke(thrown, "getGrantBytes") as Long
                    exhaustedWithReading = invoke(thrown, "getEngineReading") is String
                }
                throw thrown
            }
    }

    /** 959's planner with a recording queue: measures and decides as in production; answers the keys it would enqueue. */
    private fun measure(): List<String> {
        val keys = CopyOnWriteArrayList<String>()
        val queueType = type("co.datapipelines.scheduler.SystemJobQueue")
        val queue =
            Proxy.newProxyInstance(queueType.classLoader, arrayOf(queueType)) { _, method, args ->
                when (method.name) {
                    "enqueueIfAbsent" -> keys.add(args[1] as String)
                    "move" -> false
                    else -> null
                }
            }
        val supplier: () -> Any = { queue }
        invoke(copyOf(bean(PLANNER), "queue" to supplier), "run")
        return keys
    }

    /** D6's statement for [table]'s current schema and order, built by the lake's own function. */
    private fun statementOf(table: String): Any {
        val location = metadataLocation(table)
        val text = SharedE2e.s3Client().use { client -> client.getObjectAsBytes { it.bucket(BUCKET).key(keyOf(location)) }.asUtf8String() }
        val metadata =
            type("org.apache.iceberg.TableMetadataParser")
                .methods
                .single { it.name == "fromJson" && it.parameterTypes.contentEquals(arrayOf(String::class.java, String::class.java)) }
                .invoke(null, location, text)
        val schema = invoke(metadata, "schema")
        val order = invoke(metadata, "sortOrder")
        val companion = type(STATEMENT).getField("Companion").get(null)
        return invoke(companion, "of", schema, order)
    }

    /** The table's data objects in the bucket (keys, not URIs), oldest first: everything under its location's `data/`. */
    private fun dataKeys(table: String): List<String> {
        val location = keyOf(metadata(table)["location"].asText()).trimEnd('/')
        return SharedE2e.s3Client().use { client ->
            client
                .listObjectsV2Paginator { it.bucket(BUCKET).prefix("$location/data/") }
                .contents()
                .filter { it.key().endsWith(".parquet") }
                .sortedBy { it.lastModified() }
                .map { it.key() }
        }
    }

    /** The bytes of the table's data objects in the bucket. */
    private fun dataBytes(table: String): Long {
        val location = keyOf(metadata(table)["location"].asText()).trimEnd('/')
        return SharedE2e.s3Client().use { client ->
            client
                .listObjectsV2Paginator { it.bucket(BUCKET).prefix("$location/data/") }
                .contents()
                .filter { it.key().endsWith(".parquet") }
                .sumOf { it.size() }
        }
    }

    /** Only the data objects referenced by the table's current Iceberg snapshot. */
    private fun liveDataKeys(table: String): List<String> {
        val io = invoke(bean(CATALOGS), "metadataFileIo") as AutoCloseable
        return io.use {
            val ops =
                type("org.apache.iceberg.StaticTableOperations")
                    .getConstructor(String::class.java, type("org.apache.iceberg.io.FileIO"))
                    .newInstance(metadataLocation(table), io)
            val handle =
                type("org.apache.iceberg.BaseTable")
                    .getConstructor(type("org.apache.iceberg.TableOperations"), String::class.java)
                    .newInstance(ops, "$NAMESPACE.$table")
            liveDataFiles(handle).map(::dataFileKey)
        }
    }

    private fun liveDataFiles(
        table: Any,
        includeColumnStats: Boolean = false,
    ): List<Any> {
        val scanType = type("org.apache.iceberg.Scan")
        val scan = type(ICEBERG_TABLE).getMethod("newScan").invoke(table)
        val fileScan = if (includeColumnStats) scanType.getMethod("includeColumnStats").invoke(scan) else scan
        val tasks = scanType.getMethod("planFiles").invoke(fileScan) as AutoCloseable
        return tasks.use {
            val file = type("org.apache.iceberg.ContentScanTask").getMethod("file")
            (tasks as Iterable<*>).map { file.invoke(requireNotNull(it)) }
        }
    }

    private fun dataFileKey(file: Any): String = keyOf(type("org.apache.iceberg.ContentFile").getMethod("location").invoke(file) as String)

    /** Give one delivered file a legacy literal-star key through the same catalog fence as compaction. */
    private fun seedStarredInputKey(table: String): String {
        val leases = bean(LEASES)
        val operationId = UUID.randomUUID()
        val tableKind = type("co.datapipelines.lake.LeaseKind").enumConstants.single { (it as Enum<*>).name == "TABLE" }
        val outcome =
            invoke(leases, "acquire", tableKind, "$NAMESPACE.$table", operationId, SEED_LEASE_TTL, Instant.now().plus(AMPLE), "c13e-seed")
        outcome.javaClass.simpleName shouldBe "Acquired"
        try {
            val session = invoke(bean(CATALOGS), "open", invoke(outcome, "getLease")) as AutoCloseable
            return session.use { relocateStarredInput(invoke(session, "loadTable", NAMESPACE, table)) }
        } finally {
            invoke(leases, "release", operationId)
        }
    }

    private fun relocateStarredInput(table: Any): String {
        val tableType = type(ICEBERG_TABLE)
        val location = tableType.getMethod("location").invoke(table) as String
        val snapshot = tableType.getMethod("currentSnapshot").invoke(table)
        val snapshotId = type("org.apache.iceberg.Snapshot").getMethod("snapshotId").invoke(snapshot) as Long
        val source = liveDataFiles(table, includeColumnStats = true).first()
        val starredKey = "${keyOf(location).trimEnd('/')}/data/region=a*/00000-0-legacy-star.parquet"
        // Keep the original bytes in S3, as compaction does. The rewrite removes the original key from the live snapshot.
        SharedE2e.s3Client().use { client ->
            client.copyObject {
                it
                    .sourceBucket(BUCKET)
                    .sourceKey(dataFileKey(source))
                    .destinationBucket(BUCKET)
                    .destinationKey(starredKey)
            }
        }
        val spec = tableType.getMethod("spec").invoke(table)
        val relocated = relocatedDataFile(spec, source, "s3://$BUCKET/$starredKey")
        val rewrite = tableType.getMethod("newRewrite").invoke(table)
        val rewriteType = type("org.apache.iceberg.RewriteFiles")
        rewriteType.getMethod("validateFromSnapshot", Long::class.javaPrimitiveType).invoke(rewrite, snapshotId)
        rewriteType.getMethod("rewriteFiles", Set::class.java, Set::class.java).invoke(rewrite, setOf(source), setOf(relocated))
        unwrapped { type("org.apache.iceberg.PendingUpdate").getMethod("commit").invoke(rewrite) }
        return starredKey
    }

    private fun relocatedDataFile(
        spec: Any,
        source: Any,
        uri: String,
    ): Any {
        val builder = type("org.apache.iceberg.DataFiles").getMethod("builder", type("org.apache.iceberg.PartitionSpec")).invoke(null, spec)
        val builderType = type("org.apache.iceberg.DataFiles\$Builder")
        builderType.getMethod("copy", type("org.apache.iceberg.DataFile")).invoke(builder, source)
        builderType.getMethod("withPath", String::class.java).invoke(builder, uri)
        return builderType.getMethod("build").invoke(builder)
    }

    /** One Parquet object's column chunks, read from the footer bytes with parquet-format's own reader (by reflection). */
    private fun footerChunks(key: String): List<FooterChunk> {
        val bytes = SharedE2e.s3Client().use { client -> client.getObjectAsBytes { it.bucket(BUCKET).key(key) }.asByteArray() }
        val length = ByteBuffer.wrap(bytes, bytes.size - FOOTER_TRAILER, Int.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN).int
        val footer =
            type("org.apache.parquet.format.Util")
                .getMethod("readFileMetaData", InputStream::class.java)
                .invoke(null, ByteArrayInputStream(bytes, bytes.size - FOOTER_TRAILER - length, length))
        val ids =
            (public(footer, "schema") as List<*>)
                .map(::requireNotNull)
                .filter { invoke(it, "isSetField_id") == true }
                .associate { public(it, "name") as String to public(it, "field_id") as Int }
        return (public(footer, "row_groups") as List<*>).flatMap { group ->
            (public(requireNotNull(group), "columns") as List<*>).map { column ->
                val meta = public(requireNotNull(column), "meta_data")
                val name = (public(meta, "path_in_schema") as List<*>).joinToString(".")
                val encodings = (public(meta, "encodings") as List<*>).map(Any?::toString)
                FooterChunk(
                    column = name,
                    physical = public(meta, "type").toString(),
                    dictionary = encodings.any { it == "RLE_DICTIONARY" || it == "PLAIN_DICTIONARY" },
                    bloom = invoke(meta, "isSetBloom_filter_offset") == true,
                    fieldId = ids[name],
                    codec = public(meta, "codec").toString(),
                )
            }
        }
    }

    private fun public(
        receiver: Any,
        name: String,
    ): Any = requireNotNull(receiver.javaClass.getField(name).get(receiver)) { "footer field $name is unset" }

    /** The table's current snapshot id. */
    private fun snapshot(table: String): Long = metadata(table)["current-snapshot-id"].asLong()

    /** The live data files the table's current snapshot counts (never the uncommitted objects a timing run left). */
    private fun liveFiles(table: String): Long {
        val metadata = metadata(table)
        val current = metadata["current-snapshot-id"].asLong()
        return metadata["snapshots"].single { it["snapshot-id"].asLong() == current }["summary"]["total-data-files"].asLong()
    }

    /** The most one run may declare (the production part's settings: `scratch-bytes` minus one delivery's reservation). */
    private fun ceilingBytes(): Long = invoke(field(bean(PART), "settings"), "getDeclarationCeilingBytes") as Long

    private fun field(
        receiver: Any,
        name: String,
    ): Any =
        receiver.javaClass
            .getDeclaredField(name)
            .also { it.isAccessible = true }
            .get(receiver)

    private fun keyOf(uri: String): String = uri.removePrefix("s3://$BUCKET/")

    private fun budgetReserved(): Long = invoke(invoke(duckDbFactory(), "getBudget"), "getReservedBytes") as Long

    private fun scratchFiles(executionId: String): List<String> {
        val dir = invoke(invoke(duckDbFactory(), "getProperties"), "getScratchDir") as Path
        return Files.list(dir).use { stream -> stream.map { it.fileName.toString() }.filter { it.contains(executionId) }.toList() }
    }

    private fun duckDbFactory(): Any {
        val factory = context.getBean(type("co.datapipelines.staging.StagingFactory"))
        return if (factory.javaClass.name.endsWith("EngineDispatchingStagingFactory")) invoke(factory, "getDuckDb") else factory
    }

    // --- fixtures --------------------------------------------------------------------------------------------------------

    private fun createTable(
        table: String,
        body: String,
    ) {
        val definitions = context.getBean(type("co.datapipelines.lake.definitions.LakeDefinitionService"))
        val surface = type("co.datapipelines.pipeline.WriteSurface").enumConstants.single { (it as Enum<*>).name == "SESSION" }
        val draft = invoke(definitions, "createDraft", NAMESPACE, table, body, ADMIN, surface)
        invoke(definitions, "release", invoke(draft, "getTableId"), invoke(draft, "getVersion"), ADMIN, surface, null)
    }

    private fun createPipeline(table: String): String {
        val suffix = UUID.randomUUID().toString().replace("-", "")
        listOf("land" to "SELECT * FROM delivery", "append" to "SELECT * FROM staged").forEach { (node, sql) ->
            given()
                .port(port)
                .asSession(jwt(ADMIN))
                .contentType(ContentType.JSON)
                .body(
                    json.writeValueAsString(
                        mapOf(
                            "id" to "$WORKSPACE_NAME/${node}_$suffix.sql",
                            "dialect" to "DUCKDB",
                            "display_name" to node,
                            "description" to "Lane 969 compaction inputs",
                            "imports" to emptyList<String>(),
                            "body" to sql,
                        ),
                    ),
                ).post("/api/v1/templates")
                .then()
                .statusCode(201)
        }
        return given()
            .port(port)
            .asSession(jwt(ADMIN))
            .contentType(ContentType.JSON)
            .body(
                """
                {"schema_version":1,"name":"$WORKSPACE_NAME/run_$suffix","display_name":"Lane 969","description":"Lane 969 inputs",
                 "settings":{"tempdb":{"engine":"DUCKDB"}},"parameters":{"batch_id":{"type":"STRING","required":true}},
                 "nodes":[{"id":"land","description":"Read the immutable delivery","type":"DQL","source":"tempdb",
                   "delivery":{"feed":"orders","id":"${'$'}batch_id"},"template":{"id":"$WORKSPACE_NAME/land_$suffix.sql","version":1},
                   "output":{"target":"tempdb","table":"staged"},"depends_on":[]},
                  {"id":"append","description":"Append one file per partition","type":"DQL","source":"tempdb",
                   "template":{"id":"$WORKSPACE_NAME/append_$suffix.sql","version":1},
                   "output":{"target":"datasource","datasource":"$LAKE","table":"$NAMESPACE.$table","mode":"append"},
                   "depends_on":["land"]}]}
                """.trimIndent(),
            ).post("/api/v1/pipelines")
            .then()
            .statusCode(201)
            .extract()
            .jsonPath()
            .getString("data.id")
    }

    /** Writes [select]'s rows as one Parquet delivery, executes [pipeline] on it and requires it published. */
    private fun deliver(
        pipeline: String,
        select: String,
    ) {
        val batch = "batch_" + UUID.randomUUID().toString()
        val dir = Files.createTempDirectory("lane969")
        val file = dir.resolve("input.parquet")
        try {
            DriverManager.getConnection("jdbc:duckdb:").use { connection ->
                connection.createStatement().use { it.execute("COPY ($select) TO '$file' (FORMAT parquet, COMPRESSION zstd)") }
            }
            SharedE2e.s3Client().use { client ->
                client.putObject({ it.bucket(BUCKET).key("landing/orders/$batch/input.parquet") }, RequestBody.fromFile(file))
                client.putObject({ it.bucket(BUCKET).key("landing/orders/$batch/_done") }, RequestBody.empty())
            }
        } finally {
            Files.deleteIfExists(file)
            Files.deleteIfExists(dir)
        }
        val events = E2eSse.parseEvents(execute(pipeline, batch), json)
        withClue("delivery $batch: ${events.filter { it.first == "node_failed" }}") {
            events.any { it.first == "pipeline_completed" } shouldBe true
        }
    }

    private fun execute(
        id: String,
        batch: String,
    ): String {
        val request =
            HttpRequest
                .newBuilder(URI.create("http://localhost:$port/api/v1/pipelines/$id/execute"))
                .timeout(Duration.ofSeconds(EXECUTE_TIMEOUT_SECONDS))
                .header("Cookie", E2eSession.cookieHeader(jwt(AUTHOR)))
                .header(E2eSession.CSRF_HEADER, E2eSession.CSRF_TOKEN)
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(mapOf("parameters" to mapOf("batch_id" to batch)))))
                .build()
        val response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString())
        response.statusCode() shouldBe 200
        return response.body()
    }

    private fun tableId(table: String): UUID =
        requireNotNull(
            jdbc.queryForObject(
                "SELECT t.id FROM lake_tables_managed t JOIN lake_namespaces n ON n.id = t.namespace_id WHERE n.name = ? AND t.name = ?",
                UUID::class.java,
                NAMESPACE,
                table,
            ),
        )

    private fun revisions(table: String): Int =
        requireNotNull(
            jdbc.queryForObject(
                "SELECT count(*) FROM lake_table_revisions WHERE namespace = ? AND table_name = ?",
                Int::class.java,
                NAMESPACE,
                table,
            ),
        )

    /** The table's current metadata file as JSON. */
    private fun metadata(table: String): JsonNode =
        json.readTree(
            SharedE2e.s3Client().use { client ->
                client.getObjectAsBytes { it.bucket(BUCKET).key(keyOf(metadataLocation(table))) }.asUtf8String()
            },
        )

    /** The table's rows as its committed manifests count them, read from the current metadata's snapshot summary. */
    private fun rowCount(table: String): Long {
        val metadata = metadata(table)
        val current = metadata["current-snapshot-id"].asLong()
        val snapshot = metadata["snapshots"].single { it["snapshot-id"].asLong() == current }
        return snapshot["summary"]["total-records"].asLong()
    }

    private fun metadataLocation(table: String): String =
        requireNotNull(
            jdbc.queryForObject(
                "SELECT metadata_location FROM iceberg_tables WHERE table_namespace = ? AND table_name = ?",
                String::class.java,
                NAMESPACE,
                table,
            ),
        ) { "the catalog has no metadata location for $NAMESPACE.$table" }

    private fun jwt(user: UUID): String =
        if (user == ADMIN) {
            E2eSession.jwt(SECRET, user.toString(), "super_admin@lane969.test", WORKSPACE_NAME)
        } else {
            E2eSession.jwt(SECRET, user.toString(), "author@lane969.test", WORKSPACE_NAME)
        }

    // --- reflection ------------------------------------------------------------------------------------------------------

    private fun bean(name: String): Any = context.getBean(type(name))

    /**
     * A new instance of [original]'s class built from its own fields, [replaced] by name. Each parameter of the
     * primary constructor (the widest one without Kotlin's default-argument marker) takes the first unused instance
     * field of exactly its type, in declaration order: a Kotlin class declares its constructor properties first, in
     * parameter order. The replaced field must be one of those picked.
     */
    private fun copyOf(
        original: Any,
        replaced: Pair<String, Any>,
    ): Any {
        val type = original.javaClass
        val constructor =
            type.constructors
                .filter { it.parameterTypes.none { p -> p.name.endsWith("DefaultConstructorMarker") } }
                .maxBy { it.parameterCount }
        val unused =
            type.declaredFields
                .filter {
                    !java.lang.reflect.Modifier
                        .isStatic(it.modifiers)
                }.toMutableList()
        val picked =
            constructor.parameterTypes.map { parameter ->
                unused.first { it.type == parameter }.also { unused.remove(it) }
            }
        check(
            picked.any { it.name == replaced.first },
        ) { "${type.name}: no constructor field ${replaced.first} in ${picked.map { it.name }}" }
        val arguments =
            picked.map { field ->
                if (field.name == replaced.first) {
                    replaced.second
                } else {
                    field.isAccessible = true
                    field.get(original)
                }
            }
        return constructor.newInstance(*arguments.toTypedArray())
    }

    /** One column chunk of a compacted object's footer, and design record A.3's rule for it. */
    private data class FooterChunk(
        val column: String,
        val physical: String,
        val dictionary: Boolean,
        val bloom: Boolean,
        val fieldId: Int?,
        val codec: String,
    ) {
        val eligible: Boolean get() = physical != "BOOLEAN" && physical != "FIXED_LEN_BYTE_ARRAY"

        fun violation(): String? =
            when {
                !eligible && bloom -> "filter on an ineligible chunk: $this"
                eligible && dictionary && !bloom -> "no filter on an eligible dictionary chunk: $this"
                else -> null
            }
    }

    private data class ObservedRun(
        val state: String,
        val part: JsonNode,
        val declared: Long,
        val startReserved: Long,
        val peakReserved: Long,
        val endReserved: Long,
        val reservations: Int,
        val releases: Int,
        val databasesSeen: List<String>,
        val leftInScratch: List<String>,
    )

    /** What [calibrationStep] says to do with a timed COPY. */
    private sealed interface CalibrationStep {
        data object Accept : CalibrationStep

        data object Exhausted : CalibrationStep

        data class Retry(
            val repeats: Int,
        ) : CalibrationStep
    }

    private data class AdapterCopy(
        val records: Long,
        val outputs: Int,
        val entryMillis: Long,
        val copyMillis: Long,
        val deadline: Instant,
        val copyAt: Instant?,
        val failedAt: Instant?,
        val failedInCopy: Boolean,
        val executingAt: Instant?,
        val resultHandedOver: Boolean,
        val deadlineEvents: List<String>,
        val failure: String?,
        val releases: Int,
        val startReserved: Long,
        val endReserved: Long,
        val leftInScratch: List<String>,
    )

    companion object {
        private val SECRET = E2eSession.newSecret()
        private val oidc = OidcDiscoveryStub()
        private val WORKSPACE = UUID.randomUUID()
        private val ADMIN = UUID.randomUUID()
        private val AUTHOR = UUID.randomUUID()
        private const val WORKSPACE_NAME = "lane969"
        private const val NAMESPACE = "lane969"
        private const val LAKE = "lake969e2e"
        private const val BUCKET = "dp969-compaction-e2e"
        private const val TWO_GROUPS = "two_groups"
        private const val SPILLS = "spills"
        private const val MISSING = "missing"
        private const val TIMING = "timing"
        private const val DEADLINE = "deadline_sort"
        private const val LITERAL_KEY = "literal_key"
        private const val LITERAL_SCRATCH_FACTOR = 512
        private val SEED_LEASE_TTL: Duration = Duration.ofSeconds(60)
        private const val DEADLINE_DELIVERIES = 8
        private const val DEADLINE_ROWS = 8_000_000L
        private const val MIN_ROW_GROUP_BYTES = 64 * 1024L
        private val AMPLE: Duration = Duration.ofMinutes(10)

        /**
         * #1319: the adapter timing COPY's list, two files of [TIMING_ROWS] rows each listed [TIMING_REPEATS] times at first
         * and [MAX_TIMING_REPEATS] at most. Many small entries make the COPY long, not many rows: the 128 MiB engine fails
         * at 120,000,000 rows whatever the scratch grant, and the ceiling is 90,000,000. Measured 2026-12-18 on the
         * workstation: 8.0 to 9.1 s at the start, 16.9 to 17.7 s at the ceiling.
         */
        private const val TIMING_REPEATS = 15_000
        private const val MAX_TIMING_REPEATS = 30_000
        private const val TIMING_ROWS = 1_500L
        private const val TARGET_COPY_MILLIS = 4_500L
        private const val MAX_CALIBRATION_ATTEMPTS = 3
        private const val CALIBRATION_HEADROOM = 1.25
        private const val TWO_GROUPS_ROWS = 100_000L

        /**
         * #1270: four deliveries of 200,000 rows, so the compaction still sorts 800,000 rows while each delivery's own
         * ordered append stays clear of the 128 MB staging memory limit. Measured on DuckDB 2.0.1.0 with the staging
         * settings (4 threads, 128 MiB of temp): the append's ordered scan of 400,000 rows of this shape failed 5 of 5
         * at 112 MB and passed at 128 MB, a margin the append's write buffers sometimes used up on CI; 200,000 rows
         * passed 5 of 5 at 64 MB. The floor itself is #993's.
         */
        private const val SPILLS_DELIVERIES = 4
        private const val SPILLS_ROWS = 200_000L
        private const val MISSING_ROWS = 1_000L
        private const val ADAPTER_GRANT = 950L shl 20
        private const val MIN_COPY_MILLIS = 2_000L
        private const val FOOTER_TRAILER = 8
        private const val SAMPLE_MILLIS = 5L
        private const val NANOS_PER_MILLI = 1_000_000L
        private const val EXECUTE_TIMEOUT_SECONDS = 180L
        private const val CATALOGS = "co.datapipelines.lake.LakeCatalogs"
        private const val LEASES = "co.datapipelines.lake.LakeLeases"
        private const val ICEBERG_TABLE = "org.apache.iceberg.Table"
        private const val WORKER = "co.datapipelines.lake.maintenance.MaintenanceWorker"
        private const val PLANNER = "co.datapipelines.lake.maintenance.plan.MaintenancePlanner"
        private const val SCRATCH = "co.datapipelines.lake.maintenance.MaintenanceScratch"
        private const val PORT = "co.datapipelines.lake.maintenance.compaction.CompactionScratchPort"
        private const val SESSION = "co.datapipelines.lake.maintenance.compaction.CompactionScratchSession"
        private const val PART = "co.datapipelines.lake.maintenance.compaction.CompactionPart"
        private const val STATEMENT = "co.datapipelines.lake.maintenance.compaction.CompactionStatement"
        private const val PARQUET_COPY = "co.datapipelines.lake.parquet.DuckDbParquetCopy"
        private const val PROFILE_DOCUMENT = "co.datapipelines.lake.profiles.LakeProfileDocument"
        private const val ADAPTER_LOGGER = "co.datapipelines.web.config.TrustedCompactionScratch"
        private const val DEADLINE_EVENT = "event=lake.maintenance.compaction_deadline"
        private const val BLOCKED_EVENT = "event=lake.maintenance.compaction_blocked"
        private const val ENGINE_FAILED_EVENT = "event=lake.maintenance.compaction_engine_failed"
        private const val SCRATCH_EXHAUSTED = "co.datapipelines.lake.maintenance.compaction.CompactionScratchExhausted"
        private const val DRIVER_STATEMENT = "org.duckdb.DuckDBPreparedStatement"
        private const val DEADLINE_PASSED = "co.datapipelines.lake.maintenance.compaction.CompactionDeadlinePassed"
        private const val ROW_COUNT_MISMATCH = "co.datapipelines.lake.maintenance.compaction.CompactionRowCountMismatch"

        /** Two regions (an identity partition), keys in scrambled order, 64-character hexadecimal payloads. */
        private const val TWO_GROUPS_FIELDS =
            """{"fields":[{"id":1,"name":"id","type":"BIGINTEGER"},{"id":2,"name":"region","type":"STRING"},""" +
                """{"id":3,"name":"k","type":"INTEGER"},{"id":4,"name":"payload","type":"STRING"}],""" +
                """"partition":[{"field_id":2,"transform":"identity"}],"sort_field_ids":[3,1]}"""

        /** O9's shape (#968): one distinct key per row and 240-character payloads that compress well and sort large. */
        private const val SPILLS_FIELDS =
            """{"fields":[{"id":1,"name":"id","type":"BIGINTEGER"},{"id":2,"name":"k","type":"INTEGER"},""" +
                """{"id":3,"name":"payload","type":"STRING"}],"sort_field_ids":[2,1]}"""

        /** One partition, so its one group holds the removed file and nothing of the run commits. */
        private val TABLES
            get() =
                listOf(
                    TWO_GROUPS to TWO_GROUPS_FIELDS,
                    SPILLS to SPILLS_FIELDS,
                    MISSING to MISSING_FIELDS,
                    TIMING to DEADLINE_FIELDS,
                    DEADLINE to DEADLINE_FIELDS,
                    LITERAL_KEY to TWO_GROUPS_FIELDS,
                )

        private const val MISSING_FIELDS =
            """{"fields":[{"id":1,"name":"id","type":"BIGINTEGER"},{"id":2,"name":"region","type":"STRING"},""" +
                """{"id":3,"name":"k","type":"INTEGER"},{"id":4,"name":"payload","type":"STRING"}],"sort_field_ids":[3,1]}"""

        private fun twoRegions(
            start: Long,
            rows: Long,
        ): String =
            "SELECT i::BIGINT AS id, CASE WHEN i % 2 = 0 THEN 'eu' ELSE 'us' END AS region, ((i * 7919) % 1009)::INTEGER AS k, " +
                "md5(i::VARCHAR) || md5((i * 31)::VARCHAR) AS payload FROM range($start, ${start + rows}) t(i)"

        /** A single BIGINT lets the repeated TIMING inputs spill and write within this suite's 128 MiB scratch engine. */
        private fun narrowRows(
            start: Long,
            rows: Long,
        ): String = "SELECT i::BIGINT AS k FROM range($start, ${start + rows}) t(i)"

        /**
         * The stored deadline case's table: one integer column, its sort key. The engine's sort costs about the same per
         * row whatever the row's width (measured: 4,500,000 rows of a 48-character key reached the first row in 0.42 s),
         * while the deliveries that build the table cost per column, so the narrowest row gives the most sort per second
         * of fixture.
         */
        private const val DEADLINE_FIELDS = """{"fields":[{"id":1,"name":"k","type":"BIGINTEGER"}],"sort_field_ids":[1]}"""

        private fun scrambledKeys(
            start: Long,
            rows: Long,
        ): String = "SELECT ((i * 7919) % 1000003)::BIGINT AS k FROM range($start, ${start + rows}) t(i)"

        private fun spilling(
            start: Long,
            rows: Long,
        ): String =
            "SELECT i::BIGINT AS id, (hash(i) % 1000000)::INTEGER AS k, repeat(chr((65 + i % 3)::INTEGER), 240) || " +
                "(i % 50)::VARCHAR AS payload FROM range($start, ${start + rows}) t(i)"

        /** Accept at the target; below it, stop on the last attempt or at the ceiling, else retry with a strictly longer list. */
        private fun calibrationStep(
            attempt: Int,
            repeats: Int,
            copyMillis: Long,
        ): CalibrationStep {
            if (copyMillis >= TARGET_COPY_MILLIS) return CalibrationStep.Accept
            if (attempt >= MAX_CALIBRATION_ATTEMPTS || repeats >= MAX_TIMING_REPEATS) return CalibrationStep.Exhausted
            val scaled = ceil(repeats * TARGET_COPY_MILLIS * CALIBRATION_HEADROOM / maxOf(copyMillis, 1L)).toLong()
            return CalibrationStep.Retry(minOf(MAX_TIMING_REPEATS.toLong(), maxOf(repeats + 1L, scaled)).toInt())
        }

        /**
         * Whether the adapter logged exactly one deadline event for [deadline] and the failure it converted was the statement's
         * timeout: after the deadline it turns any failure into the same exception, so only its event tells them apart.
         */
        private fun timedOutInside(
            events: List<String>,
            deadline: Instant,
        ): Boolean {
            val own = events.filter { it.startsWith("$DEADLINE_EVENT deadline=$deadline ") }
            return own.size == 1 && " cause=SQLTimeoutException " in own.single()
        }

        private fun type(name: String): Class<*> = Class.forName(name)

        private fun <T> unwrapped(call: () -> T): T =
            try {
                call()
            } catch (
                @Suppress("SwallowedException") failure: InvocationTargetException, // the reflected call's own throw is its cause
            ) {
                throw failure.targetException
            }

        /** Calls the public method [name] of [receiver] whose parameters accept [arguments]; a null or void answer is Unit. */
        private fun invoke(
            receiver: Any,
            name: String,
            vararg arguments: Any?,
        ): Any =
            unwrapped {
                receiver.javaClass.methods
                    .filter { it.name == name && !it.isBridge && it.parameterCount == arguments.size }
                    .single { method ->
                        method.parameterTypes.indices.all { i ->
                            arguments[i]?.let {
                                method.parameterTypes[i]
                                    .kotlin.javaObjectType
                                    .isInstance(it)
                            }
                                ?: true
                        }
                    }.also { it.isAccessible = true }
                    .invoke(receiver, *arguments) ?: Unit
            }

        @JvmStatic
        @DynamicPropertySource
        fun properties(registry: DynamicPropertyRegistry) {
            ManagedLakeDeliveryProperties.register(registry, SECRET, oidc.issuer, LAKE, BUCKET)
            // Each delivery reserves 32 MB x 4 = 128 MiB: the 200,000-row inputs of the spilling table sort in their own
            // delivery. The budget holds that and the adapter's 950 MiB reservation (C14 through the adapter), never at
            // the same time; 2 GB lets the stored C14 case's run declare enough for its whole sort to spill (only the
            // deadline may stop it there).
            registry.add("datapipelines.lake.admission.max-delivery-bytes") { "32MB" }
            registry.add("datapipelines.lake.admission.staging-expansion-factor") { "4" }
            registry.add("datapipelines.lake.admission.staging-memory-limit") { "128MB" }
            registry.add("datapipelines.lake.admission.scratch-bytes") { "2GB" }
            registry.add("datapipelines.lake.maintenance.compaction-scratch-factor") { "1" }
            registry.add("datapipelines.lake.maintenance.compaction-bytes-per-second") { "1GB" }
            // The production planner runs at start and then a day later: only the test's measurements decide.
            registry.add("datapipelines.lake.maintenance.plan-interval") { "PT24H" }
        }
    }
}
