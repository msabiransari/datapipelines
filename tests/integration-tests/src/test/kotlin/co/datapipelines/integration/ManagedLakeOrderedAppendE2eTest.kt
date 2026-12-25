package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.integration.E2eSession.asSession
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.withClue
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import software.amazon.awssdk.core.sync.RequestBody
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.Properties
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Function

/**
 * #968 (dp-lake design record §11a call 37, row M14): appends through the production runtime, native staging, the
 * fenced catalog and S3, to tables with sort columns. Each test has its own table, so neither sees the other's files or
 * revisions in any method order (round 2 correction C2).
 *
 * O11 (`orders_o11`, sorted by `k`, then `label`, then `id`): the committed files, read back with Iceberg's own Parquet
 * reader and `SortOrderComparators` (reached by reflection at run time: this module compiles against app only), carry
 * the table's order id and are in its order. The author's SQL attaches `COLLATE NOCASE` to the string sort column
 * `label` (mixed-case values inside every tie of `k`; JDBC still reports `VARCHAR`), so the production scan must order
 * it in Iceberg's string order whatever its collation (round 2 correction C1).
 *
 * O9 (`orders_o9`, sorted by `k`, then `id`): the staging keys are set so a delivery's scratch reservation
 * (`max-delivery-bytes` 8 MB × `staging-expansion-factor` 4 = 32 MiB, DuckDB's `max_temp_directory_size`) holds the
 * landed and materialized relations (about 9 MB on disk: the payload is one of 150 repeated strings, so it stores
 * small) but not the sort's spill of 1,000,000 rows of
 * 240-character payloads (measured on the pinned driver at the same 128 MB memory limit: past 30 MiB of spill). The
 * ordered append fails with `pipeline.staging.scratch_limit_exceeded`, nothing is committed, the ledger row is FAILED in
 * phase `publish` with that code. The control is the same delivery to the same table with both sort columns left out
 * (its template selects `payload` only), so its write scan has no `ORDER BY`; leaving out `k` alone would still order
 * by `id` (#968 D2). Under the same reservation it publishes, so the sort is what did not fit. Both sort columns are
 * optional in this table for that reason. (A keyless control table cannot be created any more: brief 935 requires
 * sort columns on every new table.)
 *
 * #1265 (the append writer: the shared DuckDB `COPY` from the delivery's append writer database, through the production
 * `TrustedAppendScratch`): O11's `label` chunks are dictionary encoded and each carries a bloom filter; F971 (`floats_971`,
 * sorted by the floating `approx`, then `id`) receives `+0.0` and `-0.0` alternating by id through the real staging
 * and publication path, and comes back in Iceberg's order (every `-0.0` before every `+0.0`) with every sign bit kept.
 */
@SpringBootTest(classes = [DatapipelinesApplication::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(ManagedLakeOrderedAppendE2eTest.PublicationFetchFixture::class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ManagedLakeOrderedAppendE2eTest {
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
        jdbc.update("INSERT INTO workspaces (id, name, display_name) VALUES (?, ?, 'Lane 968')", WORKSPACE, WORKSPACE_NAME)
        listOf(ADMIN to "super_admin", AUTHOR to "author").forEach { (id, role) ->
            jdbc.update(
                SharedE2e.withHumanDirectory(
                    "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) " +
                        "VALUES (?, ?, ?, 'test', ?, TRUE, ?)",
                ),
                id,
                "$role@lane968.test",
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
                            "display_name" to "Lane 968",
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
        createTables()
        verifyContextSettings()
    }

    private fun createTables() {
        val tables =
            mapOf(
                O11_TABLE to O11_FIELDS,
                O9_TABLE to O9_FIELDS,
                FETCH_TABLE to O11_FIELDS,
                F971_TABLE to F971_FIELDS,
                WAIT_TABLE to O11_FIELDS,
                REFUSAL_TABLE to O11_FIELDS,
                REUSE_TABLE to O11_FIELDS,
                EXPIRY_TABLE to O11_FIELDS,
            )
        tables.forEach { (table, fields) -> Reflect.createSortedTable(context, ADMIN, table, fields) }
    }

    private fun verifyContextSettings() {
        withClue("O9's reservation keys override the shared fixture's") {
            listOf("max-delivery-bytes", "staging-expansion-factor", "staging-memory-limit").map {
                context.environment.getProperty("datapipelines.lake.admission.$it")
            } shouldBe listOf("8MB", "4", "128MB")
            context.environment.getProperty("datapipelines.lake.admission.scratch-bytes") shouldBe "512MB"
        }
        withClue("#1021 effective timing budgets") {
            val lakeProperties = "co.datapipelines.lake.LakeProperties"
            val admission = call(lakeProperties, context.getBean(type(lakeProperties)), "getAdmission")
            val admissionType = admission.javaClass.name
            (call(admissionType, admission, "getLeaseWaitSeconds") as Number).toLong() shouldBe 60L
            call(admissionType, admission, "getJobTimeout") shouldBe jobTimeout
            val executorConfig = context.getBean(type("co.datapipelines.executor.ExecutorConfig"))
            call("co.datapipelines.executor.ExecutorConfig", executorConfig, "getNodeTimeoutSeconds") shouldBe SHIPPED_NODE_TIMEOUT_SECONDS
            call("co.datapipelines.executor.ExecutorConfig", executorConfig, "getExecutionTimeoutSeconds") shouldBe
                executionTimeoutSeconds
        }
    }

    @AfterAll
    fun closeDiscovery() {
        oidc.close()
    }

    @Test
    fun `O11 - a delivery through the production runtime commits files stamped with the table's order and in it`() {
        val pipeline = createPipeline("SELECT id, k, label COLLATE NOCASE AS label, payload FROM staged", O11_TABLE)
        val batch = putDelivery(O11_ROWS, label = MIXED_CASE_LABELS)
        val events = execute(pipeline, batch)
        withClue(events) { events.contains("pipeline_completed") shouldBe true }
        state(batch) shouldBe "PUBLISHED"
        val committed = IcebergOracle().committed(metadataLocation(O11_TABLE), O11_TABLE)
        println("case=o11 order_id=${committed.orderId} files=${committed.files.map { it.sortOrderId to it.rows }}")
        committed.orderId shouldBeGreaterThan 0
        committed.files.size shouldBeGreaterThan 0
        committed.files.sumOf { it.rows } shouldBe O11_ROWS
        committed.files.forEach { file ->
            withClue("${file.location} stamp") { file.sortOrderId shouldBe committed.orderId }
            withClue("${file.location} order (first rows ${file.firstKeys})") { file.inversions shouldBe 0 }
        }
        withClue("nulls first: a file starts with a null k (${committed.files.map { it.firstKeys }})") {
            committed.files.any { it.firstKeys.firstOrNull() == null && it.rows > 0 } shouldBe true
        }
        committed.files.forEach { file ->
            val labels = labelChunks(file.location)
            println("case=o11_labels file=${file.location.substringAfterLast('/')} chunks=$labels")
            withClue("${file.location}: a label chunk") { labels.isNotEmpty() shouldBe true }
            labels.forEach { chunk ->
                withClue("${file.location}: $chunk") {
                    chunk.dictionary shouldBe true
                    chunk.bloom shouldBe true
                }
            }
        }
    }

    @Test
    fun `F971 - floating zeros alternating by id publish in Iceberg's order with their signs`() {
        val pipeline = createPipeline("SELECT id, approx FROM staged", F971_TABLE)
        val batch = putFloats(F971_ROWS)
        val events = execute(pipeline, batch)
        withClue(events) { events.contains("pipeline_completed") shouldBe true }
        state(batch) shouldBe "PUBLISHED"
        val oracle = IcebergOracle()
        val committed = oracle.committed(metadataLocation(F971_TABLE), F971_TABLE, firstKey = "approx")
        committed.files.sumOf { it.rows } shouldBe F971_ROWS
        committed.files.forEach { file ->
            withClue("${file.location} stamp") { file.sortOrderId shouldBe committed.orderId }
            withClue("${file.location} order") { file.inversions shouldBe 0 }
        }
        val values = oracle.column(metadataLocation(F971_TABLE), F971_TABLE, "approx").map { it as Double }
        val bits = values.map(java.lang.Double::doubleToRawLongBits)
        withClue("signs kept: half negative zeros, half positive zeros") {
            bits.count { it == NEGATIVE_ZERO_BITS } shouldBe (F971_ROWS / 2).toInt()
            bits.count { it == 0L } shouldBe (F971_ROWS / 2).toInt()
        }
        withClue("Iceberg's order in the one ordered stream: every -0.0 before every +0.0") {
            committed.files.size shouldBe 1
            bits.lastIndexOf(NEGATIVE_ZERO_BITS) shouldBe (F971_ROWS / 2 - 1).toInt()
        }
    }

    /** A delivery of `(id, approx)`: `+0.0` for an even id, `-0.0` for an odd one, written by DuckDB at test time. */
    private fun putFloats(rows: Long): String {
        val batch = "batch_" + UUID.randomUUID().toString()
        val dir = Files.createTempDirectory("lane1265")
        val file = dir.resolve("input.parquet")
        try {
            DriverManager.getConnection("jdbc:duckdb:").use { connection ->
                connection.createStatement().use { statement ->
                    statement.execute(
                        "COPY (SELECT i::BIGINT AS id, CASE WHEN i % 2 = 0 THEN '0.0'::DOUBLE ELSE '-0.0'::DOUBLE END AS approx " +
                            "FROM range($rows) t(i)) TO '$file' (FORMAT parquet, COMPRESSION zstd)",
                    )
                }
            }
            SharedE2e.s3Client().use { client ->
                client.putObject({ it.bucket(BUCKET).key("landing/orders/$batch/input.parquet") }, RequestBody.fromFile(file))
                client.putObject({ it.bucket(BUCKET).key("landing/orders/$batch/_done") }, RequestBody.empty())
            }
        } finally {
            Files.deleteIfExists(file)
            Files.deleteIfExists(dir)
        }
        return batch
    }

    /** One column chunk of `label`: whether it is dictionary encoded and has a bloom filter. */
    private data class LabelChunk(
        val rowGroup: Long,
        val encodings: String,
        val dictionary: Boolean,
        val bloom: Boolean,
    )

    /** `label`'s chunks in the committed object at [location], from DuckDB's `parquet_metadata` of a local copy. */
    private fun labelChunks(location: String): List<LabelChunk> {
        val dir = Files.createTempDirectory("lane1265")
        val file = dir.resolve("data.parquet")
        try {
            SharedE2e.s3Client().use { client ->
                client.getObject({ it.bucket(BUCKET).key(location.removePrefix("s3://$BUCKET/")) }, file)
            }
            return labelChunks(file)
        } finally {
            Files.deleteIfExists(file)
            Files.deleteIfExists(dir)
        }
    }

    /** `label`'s chunks in the local Parquet [file]. */
    private fun labelChunks(file: Path): List<LabelChunk> {
        val sql =
            "SELECT row_group_id, encodings::VARCHAR, dictionary_page_offset IS NOT NULL, bloom_filter_offset IS NOT NULL " +
                "FROM parquet_metadata('$file') WHERE path_in_schema = 'label' ORDER BY row_group_id"
        return DriverManager.getConnection("jdbc:duckdb:").use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(sql).use { rows -> generateSequence { if (rows.next()) labelChunk(rows) else null }.toList() }
            }
        }
    }

    private fun labelChunk(rows: ResultSet): LabelChunk {
        val encodings = rows.getString(2)
        return LabelChunk(rows.getLong(1), encodings, rows.getBoolean(3) && encodings.contains("DICTIONARY"), rows.getBoolean(4))
    }

    @Test
    fun `O9 - a sort that outgrows the scratch reservation fails with the staging code, the unsorted control publishes`() {
        val before = revisions(O9_TABLE)
        val control = createPipeline("SELECT payload FROM staged", O9_TABLE)
        val controlBatch = putDelivery(O9_ROWS, O9_WIDTH, SPREAD_KEYS)
        val controlEvents = E2eSse.parseEvents(execute(control, controlBatch), json)
        withClue("the same rows with no sort, same reservation: ${controlEvents.filter { it.first == "node_failed" }}") {
            controlEvents.any { it.first == "pipeline_completed" } shouldBe true
        }
        state(controlBatch) shouldBe "PUBLISHED"
        val revisions = revisions(O9_TABLE)
        revisions shouldBe before + 1
        println("case=o9_control ledger=PUBLISHED rows=$O9_ROWS")

        val sorted = createPipeline("SELECT * FROM staged", O9_TABLE)
        val batch = putDelivery(O9_ROWS, O9_WIDTH, SPREAD_KEYS)
        val location = metadataLocation(O9_TABLE)
        val events = E2eSse.parseEvents(execute(sorted, batch), json)
        val failed = events.single { it.first == "node_failed" }.second
        println("case=o9 node_failed=$failed ledger=${ledger(batch)}")
        failed.path("node_id").asText() shouldBe "append"
        withClue("the ledger row") { ledger(batch) shouldBe Triple("FAILED", "publish", SCRATCH_LIMIT_EXCEEDED) }
        withClue("the caller's code") { failed.path("error").path("code").asText() shouldBe SCRATCH_LIMIT_EXCEEDED }
        revisions(O9_TABLE) shouldBe revisions
        metadataLocation(O9_TABLE) shouldBe location
    }

    @Test
    fun `a later driver fetch failure fails publication and preserves the visible snapshot`() {
        val pipeline = createPipeline("SELECT id, k, label, payload FROM staged", FETCH_TABLE)
        val baseline = putDelivery(O11_ROWS, label = MIXED_CASE_LABELS)
        execute(pipeline, baseline) shouldContain "pipeline_completed"
        state(baseline) shouldBe "PUBLISHED"
        val oracle = IcebergOracle()
        val before = oracle.visible(metadataLocation(FETCH_TABLE), FETCH_TABLE)
        before.second.size shouldBe O11_ROWS.toInt()

        val batch = putDelivery(O11_ROWS, label = MIXED_CASE_LABELS)
        PublicationFetchFixture.arm()
        val events = E2eSse.parseEvents(execute(pipeline, batch), json)
        val failed = events.single { it.first == "node_failed" }.second
        failed.path("node_id").asText() shouldBe "append"
        failed.path("error").path("code").asText() shouldBe "lake.append.failed"
        val (deliveryState, phase) = ledger(batch)
        deliveryState shouldBe "FAILED"
        phase shouldBe "publish"
        PublicationFetchFixture.rowsRead() shouldBeGreaterThan 0
        PublicationFetchFixture.fetchMessage().orEmpty() shouldContain "publication fixture fetch failed"
        oracle.visible(metadataLocation(FETCH_TABLE), FETCH_TABLE) shouldBe before
    }

    @Test
    fun `1021 - a second admitted delivery waits past 60 s for the table lease and both publish once`() {
        val pipeline = createPipeline("SELECT id, k, label, payload FROM staged", WAIT_TABLE)
        val batch1 = putDelivery(WAIT_FIRST_ROWS, label = MIXED_CASE_LABELS)
        val batch2 = putDelivery(WAIT_SECOND_ROWS, label = MIXED_CASE_LABELS)
        val revisionsBefore = revisions(WAIT_TABLE)
        PublicationFetchFixture.armPauseAtScanEntry(WAIT_TABLE)
        try {
            val first = CompletableFuture.supplyAsync { execute(pipeline, batch1) }
            withClue("first writer paused at scan entry under its real TABLE lease") {
                PublicationFetchFixture.awaitFirstPaused(PAUSE_WAIT_SECONDS) shouldBe true
            }
            val (op1, initialExpiresAt) = tableLease(WAIT_TABLE)
            val second = CompletableFuture.supplyAsync { execute(pipeline, batch2) }
            withClue("second admitted delivery reached append and entered busy poll") {
                PublicationFetchFixture.awaitWaiterEntered(PAUSE_WAIT_SECONDS)
            }
            state(batch2) shouldBe "RECEIVED"
            val waitStarted = Instant.now()
            val holdUntil = waitStarted.plusSeconds(PAST_OLD_WAIT_SECONDS)
            while (Instant.now().isBefore(holdUntil)) {
                tableLease(WAIT_TABLE).first shouldBe op1
                Thread.sleep(POLL_CHECK_MS)
            }
            val waitedSeconds = Duration.between(waitStarted, Instant.now()).seconds
            val (stillHolder, renewedExpiresAt) = tableLease(WAIT_TABLE)
            stillHolder shouldBe op1
            withClue("real heartbeat renewed the first writer's TABLE lease while waiting ($initialExpiresAt -> $renewedExpiresAt)") {
                renewedExpiresAt.isAfter(initialExpiresAt) shouldBe true
            }
            PublicationFetchFixture.releasePaused()
            val firstEvents = E2eSse.parseEvents(first.get(EXECUTE_TIMEOUT_SECONDS, TimeUnit.SECONDS), json)
            val secondEvents = E2eSse.parseEvents(second.get(EXECUTE_TIMEOUT_SECONDS, TimeUnit.SECONDS), json)
            withClue("first=$firstEvents") { firstEvents.any { it.first == "pipeline_completed" } shouldBe true }
            withClue("second=$secondEvents") { secondEvents.any { it.first == "pipeline_completed" } shouldBe true }
            state(batch1) shouldBe "PUBLISHED"
            state(batch2) shouldBe "PUBLISHED"
            val row1 = deliveryRow(batch1)
            val row2 = deliveryRow(batch2)
            row1.operationId shouldBe op1
            (row1.operationId != row2.operationId) shouldBe true
            (row1.metadataLocation != row2.metadataLocation) shouldBe true
            revisions(WAIT_TABLE) shouldBe revisionsBefore + 2
            val oracle = IcebergOracle()
            val snapshots = oracle.snapshotOperations(metadataLocation(WAIT_TABLE), WAIT_TABLE)
            snapshots.contains(row1.operationId.toString()) shouldBe true
            snapshots.contains(row2.operationId.toString()) shouldBe true
            val combinedRows = WAIT_FIRST_ROWS + WAIT_SECOND_ROWS
            oracle.visible(metadataLocation(WAIT_TABLE), WAIT_TABLE).second.size shouldBe combinedRows.toInt()
            println("case=1021_wait_past_60s waited_s=$waitedSeconds revisions=${revisions(WAIT_TABLE)} rows=$combinedRows")
        } finally {
            PublicationFetchFixture.disarmPause()
        }
    }

    @Test
    fun `1021 - node timeout and explicit DELETE stop waiting deliveries and free slot and scratch`() {
        val normalPipeline = createPipeline("SELECT id, k, label, payload FROM staged", REFUSAL_TABLE)
        val shortNodePipeline =
            createPipeline("SELECT id, k, label, payload FROM staged", REFUSAL_TABLE, appendTimeoutSeconds = SHORT_NODE_TIMEOUT_SECONDS)
        val reusePipeline = createPipeline("SELECT id, k, label, payload FROM staged", REUSE_TABLE)
        val holderBatch = putDelivery(REFUSAL_HOLDER_ROWS, label = MIXED_CASE_LABELS)
        val revisionsBefore = revisions(REFUSAL_TABLE)
        val reuseRevisionsBefore = revisions(REUSE_TABLE)
        PublicationFetchFixture.armPauseAtScanEntry(REFUSAL_TABLE)
        try {
            val holder = CompletableFuture.supplyAsync { execute(normalPipeline, holderBatch) }
            PublicationFetchFixture.awaitFirstPaused(PAUSE_WAIT_SECONDS) shouldBe true
            val (holderOp, _) = tableLease(REFUSAL_TABLE)
            val holderScratch = scratchReserved()
            verifyShortNodeTimeoutRefusal(shortNodePipeline, holderOp, revisionsBefore)
            awaitScratch(holderScratch)
            verifyExplicitDeleteRefusal(normalPipeline, holderOp, revisionsBefore)
            awaitScratch(holderScratch)
            val reuseBatch = putDelivery(REUSE_ROWS, label = MIXED_CASE_LABELS)
            E2eSse.parseEvents(execute(reusePipeline, reuseBatch), json).any { it.first == "pipeline_completed" } shouldBe true
            state(reuseBatch) shouldBe "PUBLISHED"
            revisions(REUSE_TABLE) shouldBe reuseRevisionsBefore + 1
            PublicationFetchFixture.releasePaused()
            val holderEvents = E2eSse.parseEvents(holder.get(EXECUTE_TIMEOUT_SECONDS, TimeUnit.SECONDS), json)
            holderEvents.any { it.first == "pipeline_completed" } shouldBe true
            state(holderBatch) shouldBe "PUBLISHED"
            revisions(REFUSAL_TABLE) shouldBe revisionsBefore + 1
            IcebergOracle().visible(metadataLocation(REFUSAL_TABLE), REFUSAL_TABLE).second.size shouldBe REFUSAL_HOLDER_ROWS.toInt()
        } finally {
            PublicationFetchFixture.disarmPause()
        }
    }

    private fun verifyShortNodeTimeoutRefusal(
        shortNodePipeline: String,
        holderOp: UUID,
        revisionsBefore: Int,
    ) {
        val timeoutBatch = putDelivery(REFUSAL_WAITER_ROWS, label = MIXED_CASE_LABELS)
        PublicationFetchFixture.resetWaiterEntered()
        val pending = CompletableFuture.supplyAsync { execute(shortNodePipeline, timeoutBatch) }
        PublicationFetchFixture.awaitWaiterEntered(PAUSE_WAIT_SECONDS)
        val timeoutEvents = E2eSse.parseEvents(pending.get(EXECUTE_TIMEOUT_SECONDS, TimeUnit.SECONDS), json)
        val nodeFailed = timeoutEvents.single { it.first == "node_failed" }.second
        nodeFailed.path("node_id").asText() shouldBe "append"
        nodeFailed.path("error").path("code").asText() shouldBe "pipeline.node.timeout"
        val details = nodeFailed.path("error").path("details")
        details.path("timeout_seconds").asInt() shouldBe SHORT_NODE_TIMEOUT_SECONDS
        details.path("phase").asText() shouldBe "writeback"
        (details.path("elapsed_ms").asLong() >= SHORT_NODE_MIN_ELAPSED_MS) shouldBe true
        ledger(timeoutBatch) shouldBe Triple("FAILED", "validation", "pipeline.node.timeout")
        tableLease(REFUSAL_TABLE).first shouldBe holderOp
        revisions(REFUSAL_TABLE) shouldBe revisionsBefore
    }

    private fun verifyExplicitDeleteRefusal(
        normalPipeline: String,
        holderOp: UUID,
        revisionsBefore: Int,
    ) {
        val cancelBatch = putDelivery(REFUSAL_WAITER_ROWS, label = MIXED_CASE_LABELS)
        PublicationFetchFixture.resetWaiterEntered()
        val cancelled = CompletableFuture.supplyAsync { execute(normalPipeline, cancelBatch) }
        PublicationFetchFixture.awaitWaiterEntered(PAUSE_WAIT_SECONDS)
        val cancelExecId = deliveryRow(cancelBatch).executionId
        given()
            .port(port)
            .asSession(jwt(AUTHOR))
            .delete("/api/v1/executions/$cancelExecId")
            .then()
            .statusCode(204)
        val cancelEvents = E2eSse.parseEvents(cancelled.get(EXECUTE_TIMEOUT_SECONDS, TimeUnit.SECONDS), json)
        cancelEvents
            .single { it.first == "execution_aborted" }
            .second
            .path("reason")
            .asText() shouldBe "cancelled"
        cancelEvents.none { it.first == "pipeline_failed" || it.first == "node_failed" } shouldBe true
        ledger(cancelBatch) shouldBe Triple("FAILED", "validation", null)
        tableLease(REFUSAL_TABLE).first shouldBe holderOp
        revisions(REFUSAL_TABLE) shouldBe revisionsBefore
    }

    @Test
    fun `1021 - a catalog contender proves admitted and execution expiry cleanup in isolated runs`() = ExpiryFixture().verify()

    private inner class ExpiryFixture {
        fun verify() {
            val pipeline = createPipeline("SELECT id, k, label, payload FROM staged", EXPIRY_TABLE)
            val seed = putDelivery(REFUSAL_HOLDER_ROWS, label = MIXED_CASE_LABELS)
            E2eSse.parseEvents(execute(pipeline, seed), json).any { it.first == "pipeline_completed" } shouldBe true
            val batch = putDelivery(REFUSAL_WAITER_ROWS, label = MIXED_CASE_LABELS)
            val baseline = tableState(EXPIRY_TABLE)
            val scratchBefore = scratchReserved()
            val holder = UUID.randomUUID()
            val leasesType = "co.datapipelines.lake.LakeLeases"
            val leases = context.getBean(type(leasesType))
            val kind = type("co.datapipelines.lake.LeaseKind").getField("TABLE").get(null)
            val ttl = Duration.ofMinutes(5)
            val deadline = call(leasesType, leases, "catalogNowPlus", ttl)
            val acquired = call(leasesType, leases, "acquire", kind, "$NAMESPACE.$EXPIRY_TABLE", holder, ttl, deadline, "test")
            acquired.javaClass.simpleName shouldBe "Acquired"
            PublicationFetchFixture.armWaiter(EXPIRY_TABLE)
            try {
                val pending = CompletableFuture.supplyAsync { execute(pipeline, batch) }
                val admittedDeadline = PublicationFetchFixture.awaitWaiterEntered(PAUSE_WAIT_SECONDS)
                val waiter = deliveryRow(batch).operationId
                state(batch) shouldBe "RECEIVED"
                tableLease(EXPIRY_TABLE).first shouldBe holder
                (scratchReserved() > scratchBefore) shouldBe true
                if (expiryProfile == ExpiryProfile.CONTROL) call(leasesType, leases, "release", holder)
                val events = E2eSse.parseEvents(pending.get(EXECUTE_TIMEOUT_SECONDS, TimeUnit.SECONDS), json)
                if (expiryProfile == ExpiryProfile.CONTROL) {
                    events.any { it.first == "pipeline_completed" } shouldBe true
                    ledger(batch) shouldBe Triple("PUBLISHED", null, null)
                    revisions(EXPIRY_TABLE) shouldBe baseline.revisions + 1
                    IcebergOracle()
                        .snapshotOperations(
                            metadataLocation(EXPIRY_TABLE),
                            EXPIRY_TABLE,
                        ).count { it == waiter.toString() } shouldBe
                        1
                } else {
                    verifyExpiryEvents(events, admittedDeadline, batch)
                    tableLease(EXPIRY_TABLE).first shouldBe holder
                    call(leasesType, leases, "release", holder)
                    tableState(EXPIRY_TABLE) shouldBe baseline
                    deliveryRow(batch).metadataLocation shouldBe null
                }
                awaitScratch(scratchBefore)
            } finally {
                PublicationFetchFixture.disarmPause()
                call(leasesType, leases, "release", holder)
            }
        }

        private fun verifyExpiryEvents(
            events: List<Pair<String, JsonNode>>,
            admittedDeadline: Instant,
            batch: String,
        ) {
            val terminal = events.single { it.first == "pipeline_failed" }.second.path("error")
            val details = terminal.path("details")
            when (expiryProfile) {
                ExpiryProfile.JOB -> {
                    terminal.path("code").asText() shouldBe "lake.table.busy"
                    details.path("table_lease").asText() shouldBe "$NAMESPACE.$EXPIRY_TABLE"
                    details.path("admitted_deadline").asText() shouldBe admittedDeadline.toString()
                    ledger(batch) shouldBe Triple("FAILED", "validation", "lake.table.busy")
                }

                ExpiryProfile.EXECUTION -> {
                    terminal.path("code").asText() shouldBe "pipeline.execution.timeout"
                    (details.path("elapsed_ms").asLong() >= Duration.ofSeconds(executionTimeoutSeconds).toMillis()) shouldBe true
                    events.none { it.first == "node_failed" } shouldBe true
                    ledger(batch) shouldBe Triple("FAILED", "validation", null)
                }

                ExpiryProfile.CONTROL -> {
                    error("Expected a short-job or short-execution profile")
                }
            }
            events.none { it.first == "execution_aborted" || it.first == "pipeline_completed" } shouldBe true
            println("case=1021_expiry profile=$expiryProfile code=${terminal.path("code")} details=$details ledger=${ledger(batch)}")
        }
    }

    private data class TableState(
        val revisions: Int,
        val metadata: String,
        val snapshots: List<String?>,
        val rows: List<List<Any?>>,
    )

    private fun tableState(table: String): TableState {
        val metadata = metadataLocation(table)
        val oracle = IcebergOracle()
        return TableState(revisions(table), metadata, oracle.snapshotOperations(metadata, table), oracle.visible(metadata, table).second)
    }

    private fun scratchReserved(): Long {
        val factoryType = "co.datapipelines.staging.StagingFactory"
        val factory = context.getBean(type(factoryType))
        val duck = call("co.datapipelines.staging.EngineDispatchingStagingFactory", factory, "getDuckDb")
        val budget = call("co.datapipelines.staging.DuckDbStagingFactory", duck, "getBudget")
        return call("co.datapipelines.staging.ScratchBudget", budget, "getReservedBytes") as Long
    }

    private fun awaitScratch(expected: Long) {
        val expires = Instant.now().plusSeconds(PAUSE_WAIT_SECONDS)
        while (scratchReserved() != expected && Instant.now().isBefore(expires)) {
            Thread.sleep(POLL_CHECK_MS)
        }
        scratchReserved() shouldBe expected
    }

    private enum class ExpiryProfile {
        CONTROL,
        JOB,
        EXECUTION,
    }

    /** Swaps only the ordered publication cursor for a real DuckDB stream that fails during fetch, or pauses scan entry. */
    class PublicationFetchFixture : BeanPostProcessor {
        override fun postProcessAfterInitialization(
            bean: Any,
            beanName: String,
        ): Any =
            if (beanName == "lakeAppendPort") {
                proxyOf(type("co.datapipelines.pipeline.LakeAppendPort")) { method, args ->
                    val result = invoke(method, bean, args)
                    when {
                        method.name == "prepare" && armed.compareAndSet(true, false) -> wrapPrepared(requireNotNull(result))
                        method.name == "prepare" && pauseTable.get() != null -> wrapPausedPrepared(requireNotNull(result))
                        else -> result
                    }
                }
            } else {
                bean
            }

        private fun wrapPrepared(prepared: Any): Any {
            val reservation = prepared.javaClass.getMethod("getReservation").invoke(prepared)
            val session = prepared.javaClass.getMethod("getSession").invoke(prepared)
            val contract = type("co.datapipelines.pipeline.LakeAppendSession")
            val replacement =
                proxyOf(contract) { method, args ->
                    if (method.name == "append") args[1] = wrapInput(requireNotNull(args[1]))
                    invoke(method, session, args)
                }
            return prepared.javaClass.getMethod("copy", AutoCloseable::class.java, contract).invoke(prepared, reservation, replacement)
        }

        private fun wrapPausedPrepared(prepared: Any): Any {
            val reservation = prepared.javaClass.getMethod("getReservation").invoke(prepared)
            val session = prepared.javaClass.getMethod("getSession").invoke(prepared)
            val contract = type("co.datapipelines.pipeline.LakeAppendSession")
            val replacement =
                proxyOf(contract) { method, args ->
                    if (method.name == "append") {
                        val targetTable = args[0]?.let { it.javaClass.getMethod("getTable").invoke(it) as String }.orEmpty()
                        val watched = pauseTable.get()
                        if (watched != null && targetTable.endsWith(".$watched")) {
                            if (pauseFirstScan.compareAndSet(true, false)) {
                                args[1] = wrapPauseInput(requireNotNull(args[1]))
                            } else {
                                observeBusyPoll(session, args)
                            }
                        }
                    }
                    invoke(method, session, args)
                }
            return prepared.javaClass.getMethod("copy", AutoCloseable::class.java, contract).invoke(prepared, reservation, replacement)
        }

        private fun observeBusyPoll(
            session: Any,
            args: Array<Any?>,
        ) {
            val deadline = call("co.datapipelines.pipeline.LakeAppendSession", session, "getDeadline") as Instant

            @Suppress("UNCHECKED_CAST")
            val checkActive = args[2] as () -> Unit
            var checks = 0
            args[2] = {
                checkActive()
                // With the competing lease held, the second check follows the first Busy outcome.
                if (++checks == 2) {
                    waiterDeadline.set(deadline)
                    waiterEntered.get()?.countDown()
                }
            }
        }

        private fun wrapPauseInput(input: Any): Any {
            val pausedOnce = AtomicBoolean(false)
            return proxyOf(type("co.datapipelines.pipeline.LakeAppendInput")) { method, args ->
                if (method.name == "scan" && pausedOnce.compareAndSet(false, true)) {
                    firstPaused.get()?.countDown()
                    val released = releaseFirst.get()?.await(PAUSE_TIMEOUT_SECONDS, TimeUnit.SECONDS) == true
                    check(released) { "test never released paused scan entry" }
                }
                invoke(method, input, args)
            }
        }

        private fun wrapInput(input: Any): Any =
            proxyOf(type("co.datapipelines.pipeline.LakeAppendInput")) { method, args ->
                if (method.name == "scan" && (args[0] as List<*>).isNotEmpty()) {
                    @Suppress("UNCHECKED_CAST")
                    fetch(args[1] as (ResultSet) -> Unit)
                } else {
                    invoke(method, input, args)
                }
            }

        private fun fetch(consume: (ResultSet) -> Unit) {
            val properties = Properties().apply { setProperty("jdbc_stream_results", "true") }
            DriverManager.getConnection("jdbc:duckdb:", properties).use { connection ->
                connection.createStatement().use { it.execute("SET max_streaming_buffer_size = '32KB'") }
                connection.createStatement().use { statement ->
                    statement.executeQuery(FETCH_SQL).use { rows ->
                        val counted =
                            proxyOf(ResultSet::class.java) { method, args ->
                                if (method.name == "next") next(rows) else invoke(method, rows, args)
                            }
                        consume(counted as ResultSet)
                    }
                }
            }
        }

        private fun next(rows: ResultSet): Boolean =
            try {
                rows.next().also { if (it) read.incrementAndGet() }
            } catch (e: SQLException) {
                failure.set(e.message)
                throw e
            }

        private fun proxyOf(
            contract: Class<*>,
            handler: (Method, Array<Any?>) -> Any?,
        ): Any =
            Proxy.newProxyInstance(contract.classLoader, arrayOf(contract)) { _, method, args ->
                handler(method, Array(args?.size ?: 0) { args?.get(it) })
            }

        private fun invoke(
            method: Method,
            target: Any,
            arguments: Array<Any?>,
        ): Any? =
            try {
                method.invoke(target, *arguments)
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }

        companion object {
            private val armed = AtomicBoolean()
            private val read = AtomicLong()
            private val failure = AtomicReference<String?>()
            private val pauseTable = AtomicReference<String?>()
            private val pauseFirstScan = AtomicBoolean()
            private val firstPaused = AtomicReference<CountDownLatch?>()
            private val releaseFirst = AtomicReference<CountDownLatch?>()
            private val waiterEntered = AtomicReference<CountDownLatch?>()
            private val waiterDeadline = AtomicReference<Instant?>()
            private const val PAUSE_TIMEOUT_SECONDS = 180L
            private const val FETCH_SQL =
                "SELECT CASE WHEN i < 16000 THEN i ELSE error('publication fixture fetch failed') END AS id, " +
                    "i::INTEGER AS k, 'value' AS label, 'payload' AS payload FROM range(20000) t(i)"

            fun arm() {
                read.set(0)
                failure.set(null)
                armed.set(true)
            }

            fun armPauseAtScanEntry(table: String) {
                firstPaused.set(CountDownLatch(1))
                releaseFirst.set(CountDownLatch(1))
                armWaiter(table)
                pauseFirstScan.set(true)
            }

            fun awaitFirstPaused(seconds: Long): Boolean = firstPaused.get()?.await(seconds, TimeUnit.SECONDS) == true

            fun armWaiter(table: String) {
                resetWaiterEntered()
                pauseFirstScan.set(false)
                pauseTable.set(table)
            }

            fun resetWaiterEntered() {
                waiterDeadline.set(null)
                waiterEntered.set(CountDownLatch(1))
            }

            fun awaitWaiterEntered(seconds: Long): Instant {
                check(waiterEntered.get()?.await(seconds, TimeUnit.SECONDS) == true) { "contender never reached the next lease poll" }
                return requireNotNull(waiterDeadline.get())
            }

            fun releasePaused() {
                releaseFirst.get()?.countDown()
            }

            fun disarmPause() {
                releaseFirst.get()?.countDown()
                pauseTable.set(null)
                pauseFirstScan.set(false)
            }

            fun rowsRead(): Int = Math.toIntExact(read.get())

            fun fetchMessage(): String? = failure.get()
        }
    }

    private fun createPipeline(
        appendSql: String,
        table: String,
        appendTimeoutSeconds: Int? = null,
    ): String {
        val suffix = UUID.randomUUID().toString().replace("-", "")
        listOf("land" to "SELECT * FROM delivery", "append" to appendSql).forEach { (node, sql) ->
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
                            "description" to "Lane 968 ordered appends",
                            "imports" to emptyList<String>(),
                            "body" to sql,
                        ),
                    ),
                ).post("/api/v1/templates")
                .then()
                .statusCode(201)
        }
        val appendSettings = appendTimeoutSeconds?.let { """"settings":{"timeout_seconds":$it},""" }.orEmpty()
        return given()
            .port(port)
            .asSession(jwt(ADMIN))
            .contentType(ContentType.JSON)
            .body(
                """
                {"schema_version":1,"name":"$WORKSPACE_NAME/run_$suffix","display_name":"Lane 968","description":"Lane 968 ordered appends",
                 "settings":{"tempdb":{"engine":"DUCKDB"}},"parameters":{"batch_id":{"type":"STRING","required":true}},
                 "nodes":[{"id":"land","description":"Read the immutable delivery","type":"DQL","source":"tempdb",
                   "delivery":{"feed":"orders","id":"${'$'}batch_id"},"template":{"id":"$WORKSPACE_NAME/land_$suffix.sql","version":1},
                   "output":{"target":"tempdb","table":"staged"},"depends_on":[]},
                  {"id":"append","description":"Publish in the table's order","type":"DQL","source":"tempdb",
                   "template":{"id":"$WORKSPACE_NAME/append_$suffix.sql","version":1},$appendSettings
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

    /**
     * A Parquet delivery written by DuckDB (on the test runtime through app) at test time: `k` is the SQL expression
     * [keys] over the row number `i`; `payload` is one of 150 strings of [width] characters; `label`, when [label] is
     * given, is that SQL expression over `i`. Nothing is kept in the repository.
     */
    private fun putDelivery(
        rows: Long,
        width: Int = 8,
        keys: String = SCRAMBLED_KEYS,
        label: String? = null,
    ): String {
        val batch = "batch_" + UUID.randomUUID().toString()
        val dir = Files.createTempDirectory("lane968")
        val file = dir.resolve("input.parquet")
        try {
            DriverManager.getConnection("jdbc:duckdb:").use { connection ->
                connection.createStatement().use { statement ->
                    statement.execute(
                        "COPY (SELECT i::BIGINT AS id, $keys AS k, " + (label?.let { "$it AS label, " } ?: "") +
                            "repeat(chr((65 + i % 3)::INTEGER), $width) || (i % 50)::VARCHAR AS payload FROM range($rows) t(i)) " +
                            "TO '$file' (FORMAT parquet, COMPRESSION zstd)",
                    )
                }
            }
            SharedE2e.s3Client().use { client ->
                client.putObject({ it.bucket(BUCKET).key("landing/orders/$batch/input.parquet") }, RequestBody.fromFile(file))
                client.putObject({ it.bucket(BUCKET).key("landing/orders/$batch/_done") }, RequestBody.empty())
            }
        } finally {
            Files.deleteIfExists(file)
            Files.deleteIfExists(dir)
        }
        return batch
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

    private fun state(batch: String): String? =
        jdbc.queryForList("SELECT state FROM lake_deliveries WHERE delivery_id = ?", String::class.java, batch).singleOrNull()

    private fun ledger(batch: String): Triple<String?, String?, String?> =
        jdbc
            .query(
                "SELECT state, failure_phase, failure_code FROM lake_deliveries WHERE delivery_id = ?",
                { rs, _ -> Triple(rs.getString(1), rs.getString(2), rs.getString(3)) },
                batch,
            ).single()

    private data class DeliveryRow(
        val operationId: UUID,
        val executionId: UUID,
        val metadataLocation: String?,
    )

    private fun deliveryRow(batch: String): DeliveryRow =
        jdbc
            .query(
                "SELECT operation_id, execution_id, metadata_location_after FROM lake_deliveries WHERE delivery_id = ?",
                { rs, _ -> DeliveryRow(rs.getObject(1, UUID::class.java), rs.getObject(2, UUID::class.java), rs.getString(3)) },
                batch,
            ).single()

    private fun tableLease(table: String): Pair<UUID, Instant> =
        jdbc
            .query(
                "SELECT operation_id, expires_at FROM lake_leases WHERE kind = 'table' AND name = ?",
                { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getObject(2, Timestamp::class.java).toInstant() },
                "$NAMESPACE.$table",
            ).single()

    private fun revisions(table: String): Int =
        requireNotNull(
            jdbc.queryForObject(
                "SELECT count(*) FROM lake_table_revisions WHERE namespace = ? AND table_name = ?",
                Int::class.java,
                NAMESPACE,
                table,
            ),
        )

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
            E2eSession.jwt(SECRET, user.toString(), "super_admin@lane968.test", WORKSPACE_NAME)
        } else {
            E2eSession.jwt(SECRET, user.toString(), "author@lane968.test", WORKSPACE_NAME)
        }

    /** One committed data file as Iceberg reads it: its stamp, its row count, comparator inversions, its first keys. */
    private data class CommittedFile(
        val location: String,
        val sortOrderId: Int,
        val rows: Long,
        val inversions: Int,
        val firstKeys: List<Any?>,
    )

    private data class Committed(
        val orderId: Int,
        val files: List<CommittedFile>,
    )

    /**
     * Iceberg's own reader and comparator (the oracle of the brief's section B), reached by reflection: this module may
     * compile against app only (module-structure §4.2), and app carries Iceberg at run time. Each method is looked up on
     * the public type that declares it, so an implementation class's visibility never matters.
     */
    private class IcebergOracle {
        private val io: Any =
            Class.forName("org.apache.iceberg.aws.s3.S3FileIO").getConstructor().newInstance().also { io ->
                call(
                    "org.apache.iceberg.io.FileIO",
                    io,
                    "initialize",
                    mapOf(
                        "s3.endpoint" to "http://${SharedE2e.minioEndpoint}",
                        "s3.path-style-access" to "true",
                        "s3.access-key-id" to SharedE2e.MINIO_USER,
                        "s3.secret-access-key" to SharedE2e.MINIO_PASSWORD,
                        "client.region" to "us-east-1",
                        "http-client.type" to "urlconnection",
                    ),
                )
            }

        @Suppress("UNCHECKED_CAST")
        fun committed(
            metadataLocation: String,
            tableName: String,
            firstKey: String = "k",
        ): Committed {
            val table = loadTable(metadataLocation, tableName)
            val schema = call(TABLE, table, "schema")
            val order = call(TABLE, table, "sortOrder")
            val orderId = call("org.apache.iceberg.SortOrder", order, "orderId") as Int
            val comparator = staticCall("org.apache.iceberg.SortOrderComparators", "forSchema", schema, order) as Comparator<Any?>
            val struct = call("org.apache.iceberg.Schema", schema, "asStruct")
            val tasks = call("org.apache.iceberg.Scan", call(TABLE, table, "newScan"), "planFiles") as Iterable<Any?>
            val files =
                tasks.map { task ->
                    val file = call("org.apache.iceberg.ContentScanTask", task, "file")
                    val location = call(CONTENT_FILE, file, "location") as String
                    val records = read(schema, location)
                    val left = wrapper(struct)
                    val right = wrapper(struct)
                    val inversions =
                        records.zipWithNext().count { (a, b) ->
                            comparator.compare(wrap(left, a), wrap(right, b)) > 0
                        }
                    CommittedFile(
                        location,
                        call(CONTENT_FILE, file, "sortOrderId") as Int,
                        records.size.toLong(),
                        inversions,
                        records.take(FIRST_KEYS).map { type(RECORD).getMethod("getField", String::class.java).invoke(it, firstKey) },
                    )
                }
            (tasks as AutoCloseable).close()
            return Committed(orderId, files)
        }

        private fun loadTable(
            metadataLocation: String,
            tableName: String,
        ): Any {
            val ops =
                Class
                    .forName("org.apache.iceberg.StaticTableOperations")
                    .getConstructor(String::class.java, type("org.apache.iceberg.io.FileIO"))
                    .newInstance(metadataLocation, io)
            return Class
                .forName("org.apache.iceberg.BaseTable")
                .getConstructor(type("org.apache.iceberg.TableOperations"), String::class.java)
                .newInstance(ops, "$NAMESPACE.$tableName")
        }

        /** [column]'s values over every committed file, in each file's order, files in scan order. */
        @Suppress("UNCHECKED_CAST")
        fun column(
            metadataLocation: String,
            tableName: String,
            column: String,
        ): List<Any?> {
            val table = loadTable(metadataLocation, tableName)
            val schema = call(TABLE, table, "schema")
            val tasks = call("org.apache.iceberg.Scan", call(TABLE, table, "newScan"), "planFiles") as Iterable<Any?>
            val get = type(RECORD).getMethod("getField", String::class.java)
            return try {
                tasks.flatMap { task ->
                    val file = call("org.apache.iceberg.ContentScanTask", task, "file")
                    read(schema, call(CONTENT_FILE, file, "location") as String).map { get.invoke(it, column) }
                }
            } finally {
                (tasks as AutoCloseable).close()
            }
        }

        @Suppress("UNCHECKED_CAST")
        fun visible(
            metadataLocation: String,
            tableName: String,
        ): Pair<Long, List<List<Any?>>> {
            val table = loadTable(metadataLocation, tableName)
            val snapshot = call(TABLE, table, "currentSnapshot")
            val id = call("org.apache.iceberg.Snapshot", snapshot, "snapshotId") as Long
            val schema = call(TABLE, table, "schema")
            val tasks = call("org.apache.iceberg.Scan", call(TABLE, table, "newScan"), "planFiles") as Iterable<Any?>
            val get = type(RECORD).getMethod("getField", String::class.java)
            val rows =
                try {
                    tasks.flatMap { task ->
                        val file = call("org.apache.iceberg.ContentScanTask", task, "file")
                        val location = call(CONTENT_FILE, file, "location") as String
                        read(schema, location).map { row -> listOf("id", "k", "label", "payload").map { get.invoke(row, it) } }
                    }
                } finally {
                    (tasks as AutoCloseable).close()
                }
            return id to rows.sortedBy { it.first() as Long }
        }

        @Suppress("UNCHECKED_CAST")
        fun snapshotOperations(
            metadataLocation: String,
            tableName: String,
        ): List<String?> {
            val table = loadTable(metadataLocation, tableName)
            val snapshots = call(TABLE, table, "snapshots") as Iterable<Any>
            return snapshots.map { snap ->
                val summary = call("org.apache.iceberg.Snapshot", snap, "summary") as Map<String, String>
                summary["dp.operation.id"]
            }
        }

        @Suppress("UNCHECKED_CAST")
        private fun read(
            schema: Any,
            location: String,
        ): List<Any> {
            val input = call("org.apache.iceberg.io.FileIO", io, "newInputFile", location)
            val builder =
                type("org.apache.iceberg.parquet.Parquet")
                    .getMethod("read", type("org.apache.iceberg.io.InputFile"))
                    .invoke(null, input)
            val builderType = type("org.apache.iceberg.parquet.Parquet\$ReadBuilder")
            builderType.getMethod("project", type("org.apache.iceberg.Schema")).invoke(builder, schema)
            val buildReader =
                type("org.apache.iceberg.data.parquet.GenericParquetReaders")
                    .getMethod("buildReader", type("org.apache.iceberg.Schema"), type("org.apache.parquet.schema.MessageType"))
            builderType
                .getMethod("createReaderFunc", Function::class.java)
                .invoke(builder, Function<Any, Any> { fileSchema -> buildReader.invoke(null, schema, fileSchema) })
            val records = builderType.getMethod("build").invoke(builder) as Iterable<Any>
            return try {
                records.map { call(RECORD, it, "copy") }
            } finally {
                (records as AutoCloseable).close()
            }
        }

        private fun wrapper(struct: Any): Any =
            type("org.apache.iceberg.data.InternalRecordWrapper")
                .getConstructor(type("org.apache.iceberg.types.Types\$StructType"))
                .newInstance(struct)

        private fun wrap(
            wrapper: Any,
            record: Any,
        ): Any =
            type("org.apache.iceberg.data.InternalRecordWrapper")
                .getMethod("wrap", type("org.apache.iceberg.StructLike"))
                .invoke(wrapper, record)
    }

    /** Runtime access to the definition service (as [ManagedLakeRuntimeAccess] does): one sorted table per test. */
    private object Reflect {
        fun createSortedTable(
            context: ApplicationContext,
            actor: UUID,
            table: String,
            body: String,
        ) {
            val definitions = context.getBean(Class.forName("co.datapipelines.lake.definitions.LakeDefinitionService"))
            val surface =
                Class.forName("co.datapipelines.pipeline.WriteSurface").enumConstants.single { (it as Enum<*>).name == "SESSION" }
            val draft =
                invoke(
                    definitions,
                    "createDraft",
                    NAMESPACE,
                    table,
                    body,
                    actor,
                    surface,
                )
            invoke(definitions, "release", invoke(draft, "getTableId"), invoke(draft, "getVersion"), actor, surface, null)
        }

        private fun invoke(
            receiver: Any,
            name: String,
            vararg arguments: Any?,
        ): Any =
            try {
                receiver.javaClass.methods
                    .single { it.name == name && it.parameterCount == arguments.size }
                    .invoke(receiver, *arguments) ?: Unit
            } catch (failure: InvocationTargetException) {
                throw failure.targetException
            }
    }

    companion object {
        private val SECRET = E2eSession.newSecret()
        private val oidc = OidcDiscoveryStub()
        private val WORKSPACE = UUID.randomUUID()
        private val ADMIN = UUID.randomUUID()
        private val AUTHOR = UUID.randomUUID()
        private const val WORKSPACE_NAME = "lane968"
        private const val NAMESPACE = "lane968"
        private const val LAKE = "lake968e2e"
        private const val BUCKET = "dp968-ordered-e2e"
        private const val SCRATCH_LIMIT_EXCEEDED = "pipeline.staging.scratch_limit_exceeded"
        private const val O11_ROWS = 5_000L
        private const val O9_ROWS = 1_000_000L
        private const val O9_WIDTH = 240
        private const val O11_TABLE = "orders_o11"
        private const val O9_TABLE = "orders_o9"
        private const val FETCH_TABLE = "orders_later_fetch"
        private const val WAIT_TABLE = "orders_wait_1021"
        private const val REFUSAL_TABLE = "orders_refusal_1021"
        private const val REUSE_TABLE = "orders_reuse_1021"
        private const val EXPIRY_TABLE = "orders_expiry_1021"
        private const val F971_TABLE = "floats_971"
        private const val F971_ROWS = 4_000L
        private const val WAIT_FIRST_ROWS = 40L
        private const val WAIT_SECOND_ROWS = 50L
        private const val REFUSAL_HOLDER_ROWS = 30L
        private const val REFUSAL_WAITER_ROWS = 25L
        private const val REUSE_ROWS = 20L
        private const val SHIPPED_NODE_TIMEOUT_SECONDS = 300L
        private const val SHIPPED_EXECUTION_TIMEOUT_SECONDS = 600L
        private const val SHORT_NODE_TIMEOUT_SECONDS = 5
        private const val SHORT_NODE_MIN_ELAPSED_MS = 5_000L
        private const val PAUSE_WAIT_SECONDS = 60L
        private const val PAST_OLD_WAIT_SECONDS = 63L
        private const val POLL_CHECK_MS = 250L
        private const val NEGATIVE_ZERO_BITS = Long.MIN_VALUE

        /** #971's table: sorted by the floating `approx` (a DECIMAL without precision), then `id`. */
        private const val F971_FIELDS =
            """{"fields":[{"id":1,"name":"id","type":"BIGINTEGER"},{"id":2,"name":"approx","type":"DECIMAL"}],"sort_field_ids":[2,1]}"""

        /** O11's table: sorted by `k`, then the string `label`, then `id`; every sort column optional. */
        private const val O11_FIELDS =
            """{"fields":[{"id":1,"name":"id","type":"BIGINTEGER"},{"id":2,"name":"k","type":"INTEGER"},""" +
                """{"id":3,"name":"label","type":"STRING"},{"id":4,"name":"payload","type":"STRING"}],"sort_field_ids":[2,3,1]}"""

        /** O9's table: sorted by `k`, then `id`, both optional (its control leaves both out). */
        private const val O9_FIELDS =
            """{"fields":[{"id":1,"name":"id","type":"BIGINTEGER"},{"id":2,"name":"k","type":"INTEGER"},""" +
                """{"id":3,"name":"payload","type":"STRING"}],"sort_field_ids":[2,1]}"""

        /**
         * Mixed-case labels whose binary (Iceberg) order `A < B < E < a < b < e` differs from `NOCASE`'s, scattered
         * inside every tie of `k`, null every thirteenth row.
         */
        private const val MIXED_CASE_LABELS = "CASE WHEN i % 13 = 0 THEN NULL ELSE ['a', 'B', 'A', 'b', 'e', 'E'][(i * 31) % 6 + 1] END"

        /** 101 repeated values in scrambled arrival order, null every ninth row: ties and nulls first are both visible. */
        private const val SCRAMBLED_KEYS = "CASE WHEN i % 9 = 0 THEN NULL ELSE ((i * 7919) % 101)::INTEGER END"

        /** The expression of the local spill measurement (lane evidence, D7): about one distinct key per row. */
        private const val SPREAD_KEYS = "(hash(i) % 1000000)::INTEGER"
        private const val EXECUTE_TIMEOUT_SECONDS = 240L
        private const val SHORT_EXPIRY_SECONDS = 12L
        private val expiryProfile = System.getenv("DP1021_EXPIRY_PROFILE")?.let(ExpiryProfile::valueOf) ?: ExpiryProfile.CONTROL
        private val jobTimeout =
            if (expiryProfile == ExpiryProfile.JOB) Duration.ofSeconds(SHORT_EXPIRY_SECONDS) else Duration.ofHours(2)
        private val executionTimeoutSeconds =
            if (expiryProfile == ExpiryProfile.EXECUTION) SHORT_EXPIRY_SECONDS else SHIPPED_EXECUTION_TIMEOUT_SECONDS
        private const val FIRST_KEYS = 3
        private const val TABLE = "org.apache.iceberg.Table"
        private const val CONTENT_FILE = "org.apache.iceberg.ContentFile"
        private const val RECORD = "org.apache.iceberg.data.Record"

        private fun type(name: String): Class<*> = Class.forName(name)

        private fun call(
            declaring: String,
            receiver: Any?,
            name: String,
            vararg arguments: Any?,
        ): Any =
            try {
                type(declaring)
                    .methods
                    .filter { it.name == name && !it.isBridge && accepts(it.parameterTypes, arguments) }
                    .let { candidates ->
                        candidates.singleOrNull() ?: error("$declaring.$name: ${candidates.size} overloads accept ${arguments.toList()}")
                    }.invoke(receiver, *arguments) ?: Unit
            } catch (failure: InvocationTargetException) {
                throw failure.targetException
            }

        /** An overload accepts the arguments when each one is an instance of its parameter's type (a null: any reference type). */
        private fun accepts(
            parameters: Array<Class<*>>,
            arguments: Array<out Any?>,
        ): Boolean =
            parameters.size == arguments.size &&
                parameters.indices.all { i -> arguments[i]?.let { parameters[i].isInstance(it) } ?: !parameters[i].isPrimitive }

        private fun staticCall(
            declaring: String,
            name: String,
            vararg arguments: Any?,
        ): Any = call(declaring, null, name, *arguments)

        @JvmStatic
        @DynamicPropertySource
        fun properties(registry: DynamicPropertyRegistry) {
            ManagedLakeDeliveryProperties.register(registry, SECRET, oidc.issuer, LAKE, BUCKET)
            // #1021: restore shipped lease-wait-seconds (60 s) and job-timeout (2 h) on this existing guarded context.
            registry.add("datapipelines.lake.admission.lease-wait-seconds") { "60" }
            registry.add("datapipelines.lake.admission.job-timeout") { jobTimeout.toString() }
            if (expiryProfile == ExpiryProfile.EXECUTION) {
                registry.add("datapipelines.executor.execution-timeout-seconds") { executionTimeoutSeconds }
            }
            // O9's reservation: 8 MB x 4 = 32 MiB of scratch for each delivery; 128 MB of engine memory so the sort
            // spills rather than failing on the memory limit (measured: at 64 MB the sort cannot spill at all).
            registry.add("datapipelines.lake.admission.max-delivery-bytes") { "8MB" }
            registry.add("datapipelines.lake.admission.staging-expansion-factor") { "4" }
            registry.add("datapipelines.lake.admission.staging-memory-limit") { "128MB" }
            // The machine's scratch budget must hold one default reservation, memory limit x factor (LakeRules, record
            // §15); the delivery's own reservation is still max-delivery-bytes x factor (DeliveryAdmission).
            registry.add("datapipelines.lake.admission.scratch-bytes") { "512MB" }
        }
    }
}
