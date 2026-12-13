package co.datapipelines.executor

import co.datapipelines.datasources.IdentityStatementScope
import co.datapipelines.events.SseEventType
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.ColumnSchema
import co.datapipelines.typesystem.LogicalType
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * [ExecutionRepository] and [ExecutionEventRepository] against a real Postgres running the
 * **shipped** migrations (metadata-db §4.6/§4.7).
 *
 * The migrations are executed off disk rather than through Flyway: domain modules carry no Flyway
 * dependency (module-structure §3.1 rule 2), the same discipline the sibling
 * `AuthRepositoriesIntegrationTest` and `PipelineRepositoryIntegrationTest` follow. Running the
 * real DDL is the point — the JSONB casts, the composite FK to `pipeline_versions`, the status
 * CHECK constraint, the `(execution_id, event_id)` UNIQUE and the V3 lineage columns are all
 * things only Postgres enforces.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ExecutionRepositoriesIntegrationTest {
    private lateinit var jdbc: NamedParameterJdbcTemplate
    private lateinit var executions: ExecutionRepository
    private lateinit var events: ExecutionEventRepository
    private lateinit var userId: UUID
    private lateinit var pipelineId: UUID

    /** Binds the JDBC template to the module's shared, already-migrated container. */
    @BeforeAll
    fun connect() {
        jdbc = NamedParameterJdbcTemplate(dataSource())
    }

    @BeforeEach
    fun setUp() {
        executions = ExecutionRepository(jdbc)
        events = ExecutionEventRepository(jdbc)
        // The CASCADE also reaches workspaces (created_by), so the V4-seeded `default`
        // workspace is re-seeded after every truncate.
        SharedPostgres.ownerJdbc.execute("TRUNCATE users CASCADE")
        jdbc.jdbcTemplate.execute(
            "INSERT INTO workspaces (id, name, display_name)" +
                " VALUES ('defa0000-0000-0000-0000-000000000001', 'default', 'Default')",
        )
        userId = insertUser()
        pipelineId = insertPipelineWithVersion(userId)
    }

    @Test
    fun `create inserts a RUNNING row and findById reads every column back`() {
        val record = running()

        executions.create(record)

        val found = executions.findById(WORKSPACE_ID, record.executionId).shouldNotBeNull()
        found.pipelineId shouldBe pipelineId
        found.pipelineVersion shouldBe 1
        found.status shouldBe ExecutionStatus.RUNNING
        found.executedBy shouldBe userId
        found.triggeredVia shouldBe ExecutionTrigger.REST
        found.correlationId shouldBe record.correlationId
        found.completedAt.shouldBeNull()
        found.nodeStatsJson.shouldBeNull()
        // The JSONB round trip is exact — `parameters_json::TEXT` is what the mapper reads.
        found.parametersJson shouldBe """{"start_date": "2026-01-01"}"""
    }

    @Test
    fun `complete writes the single terminal update, including the result history columns`() {
        val record = running()
        executions.create(record)
        val completedAt = Instant.now().truncatedTo(ChronoUnit.MILLIS)

        val updated =
            executions.complete(
                executionId = record.executionId,
                status = ExecutionStatus.SUCCESS,
                completedAt = completedAt,
                durationMs = 1_234,
                nodeStatsJson = NODE_STATS_JSON,
                resultRowCount = 4_500,
                resultSizeBytes = 800_000,
            )

        updated.shouldBeTrue()
        val found = executions.findById(WORKSPACE_ID, record.executionId).shouldNotBeNull()
        found.status shouldBe ExecutionStatus.SUCCESS
        found.durationMs shouldBe 1_234
        found.resultRowCount shouldBe 4_500
        found.resultSizeBytes shouldBe 800_000
        found.nodeStatsJson.shouldNotBeNull()
        found.completedAt.shouldNotBeNull()
    }

    @Test
    fun `the terminal update replaces parameters_json with the resolved Context, and omitting it keeps the old value`() {
        // 072 §0.5. The column's name is historical (metadata-db §4.6): the row is INSERTED with
        // the request's parameter object and the terminal update replaces it with what the nodes
        // actually saw — org config, platform keys, parameters, and every calculator output.
        // Without this, a completed execution cannot answer "which fiscal quarter did this run
        // report on?": the caller's parameters do not contain it.
        val record = running()
        executions.create(record)

        executions.complete(
            executionId = record.executionId,
            status = ExecutionStatus.SUCCESS,
            completedAt = Instant.now(),
            durationMs = 10,
            nodeStatsJson = NODE_STATS_JSON,
            contextJson = RESOLVED_CONTEXT_JSON,
        )

        val found = executions.findById(WORKSPACE_ID, record.executionId).shouldNotBeNull()
        found.parametersJson shouldContain "run_fiscal_quarter"
        found.parametersJson shouldContain "org_fiscal_start_date"

        // A caller that supplies no snapshot must not blank the column — the COALESCE is what
        // keeps every pre-072 completion path (and the abort path with an empty Context) intact.
        val second = running()
        executions.create(second)
        executions.complete(second.executionId, ExecutionStatus.ABORTED, Instant.now(), 5, NODE_STATS_JSON)
        executions.findById(WORKSPACE_ID, second.executionId).shouldNotBeNull().parametersJson shouldBe PARAMETERS_JSON
    }

    @Test
    fun `identity history insert provisional update and terminal update each protect their actual JDBC bind`() {
        val marker = "IDENTITY-HISTORY-ROW-aa2"
        val observed = mutableListOf<Boolean>()
        val source =
            CountingDataSource(dataSource()) { value ->
                if (value is String &&
                    marker in value
                ) {
                    observed += IdentityStatementScope.strict
                }
            }
        val repository = ExecutionRepository(NamedParameterJdbcTemplate(source))
        val record = running().copy(parametersJson = """{"viewer":"$marker"}""")

        repository.create(record, protectIdentity = true)
        repository.findById(WORKSPACE_ID, record.executionId)?.parametersJson shouldBe """{"viewer": "$marker"}"""
        observed.toList() shouldBe listOf(true)

        val provisional = """{"viewer":"$marker","step":"provisional"}"""
        repository.completeProvisionally(record.executionId, NODE_STATS_JSON, provisional, protectIdentity = true) shouldBe true
        repository.findById(WORKSPACE_ID, record.executionId)?.parametersJson shouldContain "\"step\": \"provisional\""
        observed.toList() shouldBe listOf(true, true)

        val terminal = """{"viewer":"$marker","step":"terminal"}"""
        repository.complete(
            record.executionId,
            ExecutionStatus.SUCCESS,
            Instant.now(),
            5,
            NODE_STATS_JSON,
            contextJson = terminal,
            protectIdentity = true,
        ) shouldBe true
        repository.findById(WORKSPACE_ID, record.executionId)?.parametersJson shouldContain "\"step\": \"terminal\""
        observed.toList() shouldBe listOf(true, true, true)

        repository.create(record.copy(executionId = UUID.randomUUID()))
        observed.toList() shouldBe listOf(true, true, true, false)
    }

    @Test
    fun `recordResult fills only the result history columns, after complete`() {
        // The P7 path: web's surfaces complete the row on the terminal event (no result
        // size known) and fill these two columns once execute() returns the resultRef.
        val record = running()
        executions.create(record)
        executions.complete(
            executionId = record.executionId,
            status = ExecutionStatus.SUCCESS,
            completedAt = Instant.now().truncatedTo(ChronoUnit.MILLIS),
            durationMs = 42,
            nodeStatsJson = NODE_STATS_JSON,
        )

        executions.recordResult(record.executionId, 2, 1_024).shouldBeTrue()

        val found = executions.findById(WORKSPACE_ID, record.executionId).shouldNotBeNull()
        found.resultRowCount shouldBe 2
        found.resultSizeBytes shouldBe 1_024
        // Nothing else moved: status and timings are the terminal update's values.
        found.status shouldBe ExecutionStatus.SUCCESS
        found.durationMs shouldBe 42
        executions.recordResult(UUID.randomUUID(), 1, 1) shouldBe false
    }

    /**
     * #905 — the two writes are dispatched separately, so `recordResult` can land BEFORE the terminal
     * update (the update deferred behind a late RUNNING insert, #325). A terminal update that passes no
     * result values must keep what was recorded; one that passes values still writes them.
     */
    @Test
    fun `a terminal update without result values keeps a result recorded before it, and one with values writes them`() {
        val record = running()
        executions.create(record)
        val schema = listOf(ColumnSchema("month", LogicalType.DATE, nullable = false))
        executions.recordResult(record.executionId, 2, 1_024, schema).shouldBeTrue()
        val schemaBefore =
            executions
                .findById(WORKSPACE_ID, record.executionId)
                .shouldNotBeNull()
                .resultSchemaJson
                .shouldNotBeNull()

        executions
            .complete(
                executionId = record.executionId,
                status = ExecutionStatus.SUCCESS,
                completedAt = Instant.now().truncatedTo(ChronoUnit.MILLIS),
                durationMs = 42,
                nodeStatsJson = NODE_STATS_JSON,
            ).shouldBeTrue()

        val kept = executions.findById(WORKSPACE_ID, record.executionId).shouldNotBeNull()
        kept.status shouldBe ExecutionStatus.SUCCESS
        kept.durationMs shouldBe 42
        kept.completedAt.shouldNotBeNull()
        kept.resultRowCount shouldBe 2
        kept.resultSizeBytes shouldBe 1_024
        kept.resultSchemaJson shouldBe schemaBefore

        executions
            .complete(
                executionId = record.executionId,
                status = ExecutionStatus.SUCCESS,
                completedAt = Instant.now().truncatedTo(ChronoUnit.MILLIS),
                durationMs = 43,
                nodeStatsJson = NODE_STATS_JSON,
                resultRowCount = 7,
                resultSizeBytes = 70,
            ).shouldBeTrue()

        val written = executions.findById(WORKSPACE_ID, record.executionId).shouldNotBeNull()
        written.resultRowCount shouldBe 7
        written.resultSizeBytes shouldBe 70
    }

    /**
     * #328 A — the D2 record: the stored result's schema rides `recordResult` and reads back
     * as the `{name, type, nullable}` array, element by element. DECIMAL carries precision (the
     * §7.1 rule); a null `nullable` is recorded as JSON's absence and read back as absent —
     * "unknown admits" is the READER's rule (pipeline-contract §3.3.1), the record stores the truth.
     */
    @Test
    fun `recordResult records the result schema as the D2 array, element by element`() {
        val record = running()
        executions.create(record)
        val schema =
            listOf(
                ColumnSchema("month", LogicalType.DATE, nullable = false),
                ColumnSchema("amount", LogicalType.DECIMAL, precision = 12, scale = 2, nullable = true),
                ColumnSchema("note", LogicalType.STRING, nullable = null),
            )
        executions.complete(record.executionId, ExecutionStatus.SUCCESS, Instant.now(), 5, NODE_STATS_JSON)
        executions.recordResult(record.executionId, 3, 2_048, schema).shouldBeTrue()

        val found = executions.findById(WORKSPACE_ID, record.executionId).shouldNotBeNull()
        val stored = ExecutorJson.mapper.readTree(found.resultSchemaJson.shouldNotBeNull())
        stored.size() shouldBe 3
        stored[0].get("name").asText() shouldBe "month"
        stored[0].get("type").asText() shouldBe "DATE"
        stored[0].get("nullable").asBoolean() shouldBe false
        stored[1].get("name").asText() shouldBe "amount"
        stored[1].get("type").asText() shouldBe "DECIMAL"
        stored[1].get("precision").asInt() shouldBe 12
        stored[2].get("name").asText() shouldBe "note"
        stored[2].get("type").asText() shouldBe "STRING"
        stored[2].has("nullable") shouldBe false
        // The history siblings ride the same write, unchanged.
        found.resultRowCount shouldBe 3
        found.resultSizeBytes shouldBe 2_048
    }

    /** #328 A — past a record bound the schema is recorded as NULL (never truncated, never fatal). */
    @Test
    fun `a schema past the record bounds records nothing, and the row still updates`() {
        val record = running()
        executions.create(record)
        val longName = "c".repeat(129)
        val oversize = (1..257).map { ColumnSchema("col_$it", LogicalType.INTEGER, nullable = true) }

        executions.complete(record.executionId, ExecutionStatus.SUCCESS, Instant.now(), 5, NODE_STATS_JSON)
        executions
            .recordResult(record.executionId, 1, 16, listOf(ColumnSchema(longName, LogicalType.STRING, nullable = true)))
            .shouldBeTrue()
        executions
            .findById(WORKSPACE_ID, record.executionId)
            .shouldNotBeNull()
            .resultSchemaJson
            .shouldBeNull()

        executions.recordResult(record.executionId, 1, 16, oversize).shouldBeTrue()
        executions
            .findById(WORKSPACE_ID, record.executionId)
            .shouldNotBeNull()
            .resultSchemaJson
            .shouldBeNull()

        // A whitespace-only name is a record the reader would refuse: recorded as NULL instead.
        executions
            .recordResult(record.executionId, 1, 16, listOf(ColumnSchema(" ", LogicalType.STRING, nullable = true)))
            .shouldBeTrue()
        executions
            .findById(WORKSPACE_ID, record.executionId)
            .shouldNotBeNull()
            .resultSchemaJson
            .shouldBeNull()

        // At the bounds exactly — 256 columns, one named to the limit — the record lands.
        val atBounds =
            (1..255).map { ColumnSchema("c$it", LogicalType.INTEGER, nullable = true) } +
                ColumnSchema("n".repeat(128), LogicalType.STRING, nullable = true)
        executions.recordResult(record.executionId, 1, 16, atBounds).shouldBeTrue()
        executions
            .findById(WORKSPACE_ID, record.executionId)
            .shouldNotBeNull()
            .resultSchemaJson
            .shouldNotBeNull()
    }

    @Test
    fun `a failed execution records its node and error envelope, and a zero-caller run records no result`() {
        val record = running()
        executions.create(record)

        executions.complete(
            executionId = record.executionId,
            status = ExecutionStatus.FAILED,
            completedAt = Instant.now(),
            durationMs = 60,
            nodeStatsJson = NODE_STATS_JSON,
            failedNodeId = "final_report",
            errorJson = """{"code": "pipeline.node.query_execution_failed"}""",
        )

        val found = executions.findById(WORKSPACE_ID, record.executionId).shouldNotBeNull()
        found.status shouldBe ExecutionStatus.FAILED
        found.failedNodeId shouldBe "final_report"
        found.errorJson.shouldNotBeNull()
        // NULL, not 0: "no caller node" is not "a result of zero rows" (metadata-db §4.6).
        found.resultRowCount.shouldBeNull()
        found.resultSizeBytes.shouldBeNull()
    }

    @Test
    fun `a root record persists its own execution id as root, with null parent lineage`() {
        // V3 backfill contract (metadata-db §4.6): root_execution_id is NOT NULL and equals the
        // execution's own id for roots — family queries never special-case NULL.
        val record = running().also(executions::create)

        val found = executions.findById(WORKSPACE_ID, record.executionId).shouldNotBeNull()
        found.rootExecutionId shouldBe record.executionId
        found.parentExecutionId.shouldBeNull()
        found.parentNodeId.shouldBeNull()
    }

    @Test
    fun `a child execution records its lineage and reads it back`() {
        val parent = running().also(executions::create)
        val child =
            running()
                .copy(
                    triggeredVia = ExecutionTrigger.PIPELINE,
                    parentExecutionId = parent.executionId,
                    parentNodeId = "revenue",
                    rootExecutionId = parent.executionId,
                ).also(executions::create)

        val found = executions.findById(WORKSPACE_ID, child.executionId).shouldNotBeNull()
        found.triggeredVia shouldBe ExecutionTrigger.PIPELINE
        found.parentExecutionId shouldBe parent.executionId
        found.parentNodeId shouldBe "revenue"
        found.rootExecutionId shouldBe parent.executionId
    }

    @Test
    fun `findByRoot returns the whole family, newest first, and nothing outside it`() {
        val root = running().also(executions::create)
        Thread.sleep(SPACING_MS)
        val child =
            running()
                .copy(
                    triggeredVia = ExecutionTrigger.PIPELINE,
                    parentExecutionId = root.executionId,
                    parentNodeId = "revenue",
                    rootExecutionId = root.executionId,
                ).also(executions::create)
        val unrelated = running().also(executions::create)

        executions.findByRoot(WORKSPACE_ID, root.executionId).map { it.executionId } shouldContainExactly
            listOf(child.executionId, root.executionId)
        // A standalone execution is a family of one.
        executions.findByRoot(WORKSPACE_ID, unrelated.executionId).map { it.executionId } shouldContainExactly
            listOf(unrelated.executionId)
    }

    @Test
    fun `completing an unknown execution reports false rather than throwing`() {
        executions.complete(
            executionId = UUID.randomUUID(),
            status = ExecutionStatus.SUCCESS,
            completedAt = Instant.now(),
            durationMs = 1,
            nodeStatsJson = NODE_STATS_JSON,
        ) shouldBe false
    }

    @Test
    fun `listings are newest-first and scoped to their pipeline or user`() {
        val other = insertPipelineWithVersion(userId)
        val a = running().also(executions::create)
        Thread.sleep(SPACING_MS)
        val b = running().also(executions::create)
        val elsewhere = running().copy(executionId = UUID.randomUUID(), pipelineId = other).also(executions::create)

        executions.findByPipeline(WORKSPACE_ID, pipelineId).map { it.executionId } shouldContainExactly listOf(b.executionId, a.executionId)
        executions.findByPipeline(WORKSPACE_ID, other).map { it.executionId } shouldContainExactly listOf(elsewhere.executionId)
        executions.findByUser(WORKSPACE_ID, userId).size shouldBe 3
        executions.findByUser(WORKSPACE_ID, UUID.randomUUID()).size shouldBe 0
        executions.findByPipeline(WORKSPACE_ID, pipelineId, limit = 1).size shouldBe 1
    }

    @Test
    fun `the admin listing crosses users, stays newest-first, and still filters by pipeline`() {
        // rest-api §10.1 with an `admin` principal (auth §7.6): not "my executions", *all* of them.
        val otherUser = insertUser()
        val otherPipeline = insertPipelineWithVersion(otherUser)
        val mine = running().also(executions::create)
        Thread.sleep(SPACING_MS)
        val theirs =
            running()
                .copy(executionId = UUID.randomUUID(), pipelineId = otherPipeline, executedBy = otherUser)
                .also(executions::create)

        val all = executions.findAll(WORKSPACE_ID)

        // Newest first, and the user-scoped listing sees only half of what admin sees.
        all.map { it.executionId } shouldContainExactly listOf(theirs.executionId, mine.executionId)
        executions.findByUser(WORKSPACE_ID, userId).map { it.executionId } shouldContainExactly listOf(mine.executionId)
        executions.findAll(WORKSPACE_ID, pipelineId = otherPipeline).map { it.executionId } shouldContainExactly
            listOf(theirs.executionId)
        // Pagination is over the same newest-first order, so page 2 resumes where page 1 stopped.
        executions.findAll(WORKSPACE_ID, limit = 1).map { it.executionId } shouldContainExactly listOf(theirs.executionId)
        executions.findAll(WORKSPACE_ID, limit = 1, offset = 1).map { it.executionId } shouldContainExactly listOf(mine.executionId)
    }

    @Test
    fun `the crash sweep flips only stale RUNNING rows`() {
        // metadata-db §8.3: RUNNING rows whose instance died. Not a cancellation — nothing is
        // running any more, so there is no statement to cancel and no execution_aborted event.
        val stale = running().copy(startedAt = Instant.now().minus(2, ChronoUnit.HOURS)).also(executions::create)
        val fresh = running().also(executions::create)
        val finished = running().also(executions::create)
        executions.complete(finished.executionId, ExecutionStatus.SUCCESS, Instant.now(), 5, NODE_STATS_JSON)

        // No heartbeats anywhere in this case, so the AGE backstop is the only condition that can
        // fire — which is exactly the pre-V21 shape this assertion has always been about, and the
        // one a rolling upgrade leaves behind.
        val swept = executions.sweepStaleRunning(Instant.now().minus(1, ChronoUnit.HOURS), Instant.now().minus(45, ChronoUnit.SECONDS))

        swept shouldBe 1
        val sweptRow = executions.findById(WORKSPACE_ID, stale.executionId).shouldNotBeNull()
        sweptRow.status shouldBe ExecutionStatus.ABORTED
        // F1: a swept row is shaped like every other terminal row — `completed_at` AND a duration.
        sweptRow.completedAt.shouldNotBeNull()
        (sweptRow.durationMs.shouldNotBeNull() > 0).shouldBeTrue()
        // F2: the envelope is written by the repository, so there is exactly one spelling of it.
        sweptRow.errorJson.shouldNotBeNull() shouldContain PipelineErrorCodes.Execution.INSTANCE_LOST

        executions.findById(WORKSPACE_ID, fresh.executionId).shouldNotBeNull().status shouldBe ExecutionStatus.RUNNING
        executions.findById(WORKSPACE_ID, finished.executionId).shouldNotBeNull().status shouldBe ExecutionStatus.SUCCESS
    }

    /**
     * 108 §D: the heartbeat is what reaps a dead instance's row in under a minute, and the
     * sixty-minute age condition survives only for rows that carry no heartbeat at all.
     *
     * All three cases in one test on purpose — the claim is about which rows the ONE predicate
     * selects, and splitting it into three would let each pass while the predicate as a whole
     * selects the wrong set.
     */
    @Test
    fun `the sweep reaps a stale heartbeat, spares a fresh one, and still reaps an unstamped row`() {
        val staleBeat = running().also(executions::create)
        val freshBeat = running().also(executions::create)
        // Never stamped, and old: the pre-V21 instance's row, reaped by the age backstop alone.
        val unstamped = running().copy(startedAt = Instant.now().minus(2, ChronoUnit.HOURS)).also(executions::create)
        // Never stamped, and YOUNG: a row an instance wrote a second ago and has not beaten for
        // yet. Reaping this is the failure mode that costs data, so it is asserted explicitly.
        val youngUnstamped = running().also(executions::create)

        stampHeartbeat(staleBeat.executionId, Instant.now().minus(90, ChronoUnit.SECONDS))
        executions.heartbeat(freshBeat.executionId) shouldBe true

        val swept =
            executions.sweepStaleRunning(
                olderThan = Instant.now().minus(1, ChronoUnit.HOURS),
                heartbeatOlderThan = Instant.now().minus(45, ChronoUnit.SECONDS),
            )

        swept shouldBe 2
        executions.findById(WORKSPACE_ID, staleBeat.executionId).shouldNotBeNull().status shouldBe ExecutionStatus.ABORTED
        executions.findById(WORKSPACE_ID, unstamped.executionId).shouldNotBeNull().status shouldBe ExecutionStatus.ABORTED
        executions.findById(WORKSPACE_ID, freshBeat.executionId).shouldNotBeNull().status shouldBe ExecutionStatus.RUNNING
        executions.findById(WORKSPACE_ID, youngUnstamped.executionId).shouldNotBeNull().status shouldBe ExecutionStatus.RUNNING
    }

    /**
     * 108 §D: a live progress write lands on a RUNNING row and is REFUSED by a terminal one.
     *
     * The refusal is the half that matters. Progress is written from a throttled ticker, so a
     * write can be in flight when the execution finishes; without the `status = 'RUNNING'` guard
     * it would overwrite the final stats with a snapshot that still says a node is running — a
     * corrupted terminal record produced by an observability feature.
     */
    @Test
    fun `progress writes land on a RUNNING row and are refused by a terminal one`() {
        val live = running().also(executions::create)
        val done = running().also(executions::create)
        executions.complete(done.executionId, ExecutionStatus.SUCCESS, Instant.now(), 5, NODE_STATS_JSON)

        val progressJson = """[{"node_id":"n1","status":"RUNNING","rows_out":42}]"""
        executions.recordProgress(live.executionId, progressJson) shouldBe true
        executions.recordProgress(done.executionId, progressJson) shouldBe false
        executions.heartbeat(done.executionId) shouldBe false

        // jsonb round-trips as jsonb, so the assertion is on the values, not on the byte layout.
        val liveStats =
            executions
                .findById(WORKSPACE_ID, live.executionId)
                .shouldNotBeNull()
                .nodeStatsJson
                .shouldNotBeNull()
        liveStats shouldContain "RUNNING"
        liveStats shouldContain "42"
        // The finished row still carries what IT wrote — node "a", from the terminal write — and
        // nothing of the progress row. The guard, stated as the thing that would otherwise be lost.
        val doneStats =
            executions
                .findById(WORKSPACE_ID, done.executionId)
                .shouldNotBeNull()
                .nodeStatsJson
                .shouldNotBeNull()
        doneStats shouldContain "SUCCESS"
        doneStats.contains("RUNNING") shouldBe false
    }

    /** Backdates a heartbeat — the only way to test a stale one without waiting for it. */
    private fun stampHeartbeat(
        executionId: UUID,
        at: Instant,
    ) {
        jdbc.update(
            "UPDATE pipeline_executions SET heartbeat_at = :at WHERE execution_id = :id",
            mapOf("at" to java.sql.Timestamp.from(at), "id" to executionId),
        )
    }

    // -------------------------------------------------------------- events

    @Test
    fun `events append in sequence and replay in order`() {
        val execution = running().also(executions::create)

        events.append(execution.executionId, 1, SseEventType.EXECUTION_STARTED, Instant.now(), """{"a":1}""")
        events.append(execution.executionId, 2, SseEventType.NODE_STARTED, Instant.now(), """{"a":2}""")
        events.append(execution.executionId, 3, SseEventType.PIPELINE_COMPLETED, Instant.now(), """{"a":3}""")

        val replayed = events.findByExecution(execution.executionId)
        replayed.map { it.eventId } shouldContainExactly listOf(1, 2, 3)
        replayed.map { it.eventType } shouldContainExactly
            listOf("execution_started", "node_started", "pipeline_completed")
        events.lastEventId(execution.executionId) shouldBe 3
        events.lastEventId(UUID.randomUUID()) shouldBe 0
    }

    @Test
    fun `a repeated sequence number is refused rather than silently dropped`() {
        // A duplicate (execution_id, event_id) means the emitter lost count. Swallowing it would
        // hide that while corrupting replay, so the UNIQUE violation is allowed to escape.
        val execution = running().also(executions::create)
        events.append(execution.executionId, 1, SseEventType.EXECUTION_STARTED, Instant.now(), "{}")

        shouldThrow<DuplicateKeyException> {
            events.append(execution.executionId, 1, SseEventType.NODE_STARTED, Instant.now(), "{}")
        }
    }

    // ------------------------------------------------------- batched appends (#266)

    @Test
    fun `appendAll writes a 500-row batch as ONE JDBC batch statement`() {
        // #266 B.2: the group commit's whole point — N rows, one round trip. Counted at the JDBC
        // boundary: one executeBatch, no per-row execute. Red if appendAll loops append().
        val execution = running().also(executions::create)
        val counting = CountingDataSource(dataSource())
        val batched = ExecutionEventRepository(NamedParameterJdbcTemplate(counting))

        batched.appendAll(rows(execution.executionId, 1..BATCH))

        counting.executeBatches shouldBe 1
        counting.singleExecutes shouldBe 0
        events.findByExecution(execution.executionId).map { it.eventId } shouldBe (1..BATCH).toList()
    }

    @Test
    fun `appendAll is one transaction - a refused row commits none of its batch`() {
        // Row 500 points at an execution with no RUNNING row (the FK refuses it), and the 499 before
        // it roll back with it. Red without appendAll's explicit transaction: in autocommit mode
        // PgJDBC commits a batch in ~256-statement chunks, and 255 rows were left behind (measured).
        // All-or-nothing is what makes the writer's retry-as-singles exact, and one commit per batch
        // is what the group commit is for.
        val execution = running().also(executions::create)
        val orphan = UUID.randomUUID()
        val batch = rows(execution.executionId, 1 until BATCH) + rows(orphan, 1..1)

        shouldThrow<DataIntegrityViolationException> { events.appendAll(batch) }

        events.findByExecution(execution.executionId).shouldBeEmpty()
    }

    @Test
    fun `appendAll dedups a re-sent identical row - the retry of an indeterminate commit is harmless`() {
        val execution = running().also(executions::create)
        val batch = rows(execution.executionId, 1..3, at = Instant.now())
        events.appendAll(batch)

        events.appendAll(batch)
        events.appendAll(batch.subList(1, 2))

        events.findByExecution(execution.executionId).map { it.eventId } shouldContainExactly listOf(1, 2, 3)
    }

    @Test
    fun `direct batch and duplicate comparison bind the authorized event under protection`() {
        val execution = running().also(executions::create)
        val marker = "IDENTITY-HISTORY-EVENT-cc6"
        val json = """{"parameters":{"viewer":"$marker"}}"""
        val scopes = mutableListOf<Boolean>()
        val source = CountingDataSource(dataSource()) { value -> if (value == json) scopes += IdentityStatementScope.strict }
        val repository = ExecutionEventRepository(NamedParameterJdbcTemplate(source))
        val row = ExecutionEventRecord(execution.executionId, 1, "execution_started", Instant.EPOCH, json, protectIdentity = true)

        repository.append(row)
        scopes.toList() shouldBe listOf(true)
        repository.findByExecution(execution.executionId).single().payloadJson shouldBe """{"parameters": {"viewer": "$marker"}}"""

        val batch = listOf(row.copy(eventId = 2, eventType = "node_started", payloadJson = "{}", protectIdentity = false), row)
        repository.appendAll(batch)
        // The first bind is the INSERT attempt, the second is storedAs comparing the duplicate's JSON.
        scopes.toList() shouldBe listOf(true, true, true)
        repository.findByExecution(execution.executionId).map { it.eventId } shouldBe listOf(1, 2)
        repository.append(row.copy(eventId = 3, protectIdentity = false))
        scopes.toList() shouldBe listOf(true, true, true, false)
    }

    @Test
    fun `appendAll still refuses a DIFFERENT row with a taken sequence number - the pin above holds for batches`() {
        // Dedup is decided by identical CONTENT: a re-sent row is a no-op, a second event claiming
        // the same (execution_id, event_id) is the emitter losing count and is refused exactly as
        // append() refuses it — and, the batch being one transaction, the rows around it roll back
        // with it (the writer's singles retry then commits them and isolates this one as poison).
        val execution = running().also(executions::create)
        events.appendAll(rows(execution.executionId, 1..1, type = "execution_started"))
        val clash = rows(execution.executionId, 1..1, type = "node_started")

        shouldThrow<DuplicateKeyException> {
            events.appendAll(
                rows(execution.executionId, 2..2) + clash + rows(execution.executionId, 3..3),
            )
        }

        val stored = events.findByExecution(execution.executionId)
        stored.map { it.eventId } shouldContainExactly listOf(1)
        stored.single().eventType shouldBe "execution_started"
        // …and one at a time, exactly as the writer retries it: the others land, the clash alone is refused.
        events.appendAll(rows(execution.executionId, 2..2))
        shouldThrow<DuplicateKeyException> { events.appendAll(clash) }
        events.appendAll(rows(execution.executionId, 3..3))
        events.findByExecution(execution.executionId).map { it.eventId } shouldContainExactly listOf(1, 2, 3)
    }

    private fun rows(
        executionId: UUID,
        ids: IntRange,
        type: String = "node_started",
        at: Instant = Instant.parse("2026-09-28T12:00:00.123456Z"),
    ): List<ExecutionEventRecord> = ids.map { ExecutionEventRecord(executionId, it, type, at, """{"n":$it}""") }

    /**
     * A DataSource that counts what reaches the driver: executeBatch calls vs per-statement
     * executes. A java.lang.reflect.Proxy on the Connection and its PreparedStatements — no
     * library, and nothing about the statements is changed.
     */
    private class CountingDataSource(
        private val target: javax.sql.DataSource,
        private val observeBind: (Any?) -> Unit = {},
    ) : org.springframework.jdbc.datasource.DelegatingDataSource(target) {
        var executeBatches = 0
        var singleExecutes = 0

        override fun getConnection(): java.sql.Connection = wrap(target.connection)

        private fun wrap(connection: java.sql.Connection): java.sql.Connection =
            java.lang.reflect.Proxy.newProxyInstance(javaClass.classLoader, arrayOf(java.sql.Connection::class.java)) { _, method, args ->
                val result = method.invoke(connection, *(args ?: emptyArray()))
                if (result is java.sql.PreparedStatement) statement(result) else result
            } as java.sql.Connection

        private fun statement(ps: java.sql.PreparedStatement): java.sql.PreparedStatement =
            java.lang.reflect.Proxy.newProxyInstance(
                javaClass.classLoader,
                arrayOf(java.sql.PreparedStatement::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "executeBatch", "executeLargeBatch" -> executeBatches++
                    "execute", "executeUpdate", "executeLargeUpdate" -> singleExecutes++
                    "setString", "setObject" -> observeBind(args?.getOrNull(1))
                }
                method.invoke(ps, *(args ?: emptyArray()))
            } as java.sql.PreparedStatement
    }

    @Test
    fun `retention is decided per completed execution, never per event`() {
        // F3: deleting on the EVENT's own timestamp opened a front-gap — a long-running execution
        // lost its early events and kept its late ones, so a replay began mid-stream with no
        // execution_started and no way to distinguish that from a real gap.
        val old = running().also(executions::create)
        events.append(old.executionId, 1, SseEventType.EXECUTION_STARTED, Instant.now().minus(10, ChronoUnit.DAYS), "{}")
        events.append(old.executionId, 2, SseEventType.PIPELINE_COMPLETED, Instant.now().minus(9, ChronoUnit.DAYS), "{}")
        executions.complete(old.executionId, ExecutionStatus.SUCCESS, Instant.now().minus(9, ChronoUnit.DAYS), 5, NODE_STATS_JSON)

        // Same age of early event, but the execution never completed: it keeps everything.
        val stuck = running().also(executions::create)
        events.append(stuck.executionId, 1, SseEventType.EXECUTION_STARTED, Instant.now().minus(10, ChronoUnit.DAYS), "{}")
        events.append(stuck.executionId, 2, SseEventType.NODE_STARTED, Instant.now(), "{}")

        // Completed recently: nothing of its is old enough to go.
        val recent = running().also(executions::create)
        events.append(recent.executionId, 1, SseEventType.EXECUTION_STARTED, Instant.now().minus(10, ChronoUnit.DAYS), "{}")
        executions.complete(recent.executionId, ExecutionStatus.SUCCESS, Instant.now(), 5, NODE_STATS_JSON)

        events.deleteOlderThan(Instant.now().minus(7, ChronoUnit.DAYS)) shouldBe 2

        events.findByExecution(old.executionId).shouldBeEmpty()
        events.findByExecution(stuck.executionId).map { it.eventId } shouldContainExactly listOf(1, 2)
        events.findByExecution(recent.executionId).map { it.eventId } shouldContainExactly listOf(1)
    }

    // ------------------------------------------------------------- fixtures

    private fun running(): ExecutionRecord =
        ExecutionRecord(
            executionId = UUID.randomUUID(),
            pipelineId = pipelineId,
            pipelineVersion = 1,
            status = ExecutionStatus.RUNNING,
            parametersJson = PARAMETERS_JSON,
            executedBy = userId,
            triggeredVia = ExecutionTrigger.REST,
            correlationId = UUID.randomUUID(),
        )

    private fun insertUser(): UUID =
        UUID.randomUUID().also { id ->
            jdbc.update(
                """
                INSERT INTO users (id, email, display_name, provider, provider_subject)
                VALUES (:id, :email, 'Test User', 'google', :sub)
                """.trimIndent(),
                mapOf("id" to id, "email" to "u$id@example.com", "sub" to "sub-$id"),
            )
        }

    private fun insertPipelineWithVersion(owner: UUID): UUID =
        UUID.randomUUID().also { id ->
            jdbc.update(
                """
                INSERT INTO pipelines (id, name, display_name, owner_id, current_version, workspace_id)
                VALUES (:id, :name, 'Test Pipeline', :owner, 1, 'defa0000-0000-0000-0000-000000000001')
                """.trimIndent(),
                mapOf("id" to id, "name" to "p_${id.toString().replace("-", "")}", "owner" to owner),
            )
            jdbc.update(
                """
                -- Seed row carries V6's lifecycle columns (035): body_hash NOT NULL since the
                -- version-lifecycle migration; the executor suite does not exercise hashing.
                INSERT INTO pipeline_versions (pipeline_id, version, body_json, body_hash, status, created_by, released_by, released_at)
                VALUES (:id, 1, CAST('{}' AS jsonb), 'seed-hash', 'RELEASED', :owner, :owner, NOW())
                """.trimIndent(),
                mapOf("id" to id, "owner" to owner),
            )
        }

    private fun dataSource(): DriverManagerDataSource = SharedPostgres.dataSource()

    private companion object {
        // The V4-seeded `default` workspace re-seeded in setUp — the row every fixture's
        // pipeline belongs to, so every workspace-scoped read resolves through it.
        val WORKSPACE_ID: UUID = UUID.fromString("defa0000-0000-0000-0000-000000000001")
        const val SPACING_MS = 5L
        const val BATCH = 500
        const val NODE_STATS_JSON = """[{"node_id":"a","status":"SUCCESS"}]"""

        /** What the row is INSERTED with: the request's parameter object, as the caller sent it. */
        const val PARAMETERS_JSON = """{"start_date": "2026-01-01"}"""

        /** What the terminal update replaces it with (072 §0.5): every tier the nodes saw. */
        const val RESOLVED_CONTEXT_JSON =
            """{"org_fiscal_start_date":"09-15","current_date":"2026-08-14","start_date":"2026-01-01","run_fiscal_quarter":4}"""
    }
}
