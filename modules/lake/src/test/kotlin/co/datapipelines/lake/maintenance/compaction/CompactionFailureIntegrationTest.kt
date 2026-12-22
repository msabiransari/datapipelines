package co.datapipelines.lake.maintenance.compaction

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import co.datapipelines.lake.LakeTestDb
import co.datapipelines.lake.definitions.LakeDefinitionFixtures.body
import co.datapipelines.lake.definitions.LakeDefinitionFixtures.field
import co.datapipelines.lake.definitions.LakeDefinitionFixtures.partition
import co.datapipelines.lake.definitions.LakeDefinitionsHarness
import co.datapipelines.lake.maintenance.MaintenanceErrors
import co.datapipelines.lake.maintenance.MaintenanceInterrupted
import co.datapipelines.lake.maintenance.MaintenanceOutcome
import co.datapipelines.lake.maintenance.MaintenancePart
import co.datapipelines.lake.maintenance.MaintenanceRun
import co.datapipelines.lake.maintenance.MaintenanceRunHooks
import co.datapipelines.lake.maintenance.MaintenanceTable
import co.datapipelines.lake.maintenance.MarkerPart
import co.datapipelines.lake.maintenance.PartFigures
import co.datapipelines.lake.maintenance.compaction.CompactionHarness.Companion.multiset
import co.datapipelines.lake.maintenance.compaction.CompactionHarness.Companion.record
import co.datapipelines.lake.maintenance.compaction.CompactionHarness.Fixture
import co.datapipelines.lake.maintenance.plan.RunHistory
import co.datapipelines.logcapture.capturingLogEvents
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import com.fasterxml.jackson.databind.JsonNode
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeSameInstanceAs
import org.apache.iceberg.DataFile
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.sql.ResultSet
import java.sql.SQLException
import java.time.Instant
import java.util.Random
import java.util.concurrent.atomic.AtomicInteger

/**
 * #1020 — a compaction run that commits a rewrite group and then fails keeps that group's figures on its run row, and
 * the scratch engine's failure is logged once by its safe shape and category. Through 957's worker over Postgres and
 * MinIO, on a table of two partitions, so a run has two groups; the first commits for real and [FaultPort] fails the
 * step a case names. What was committed is read back from the table's own metadata and files, never from the tally.
 */
class CompactionFailureIntegrationTest {
    private val h = CompactionHarness()

    @BeforeEach
    fun clean() = h.reset()

    @AfterEach
    fun close() = h.close()

    @Test
    fun `the second group's COPY fails - the run is failed with the first group's figures, and a retry counts only its own work`() {
        val table = twoGroups("second")
        val before = observe(table)
        val history = history(table)
        val fault = SQLException("IO Error: $RAW", "58030")
        val port = FaultPort(copy = { ordinal -> if (ordinal == 2) throw fault })

        val events = captured { h.run(table, listOf(h.part(port))) }

        h.failures.single() shouldBeSameInstanceAs fault
        failedRow(table, MaintenanceErrors.UNCLASSIFIED, "SQLException")
        val first = committedGroup(table, before)
        released(port)
        engineFailures(events).single().formattedMessage shouldBe
            engineEvent(table, ordinal = 2, inputBytes = first.remaining.bytes(), stage = "copy", "SQLException", "58030", "io")
        withClue("the failed row says committed=true, and the planner reads finished runs only") {
            history(table) shouldBe history
        }

        h.measure()
        val retry = h.run(table, listOf(h.part())).getValue(COMPACTION)
        retry["outcome"].asText() shouldBe MaintenanceOutcome.DONE.wire
        retry["groups"].size() shouldBe 1
        h.lastRun(table).figures shouldBe PartFigures(files = 2, bytes = first.remaining.bytes())
        multiset(h.rows(table)) shouldBe before.rows
        history(table) shouldNotBe history
    }

    @Test
    fun `the second group's file statistics fail while the cursor is read - one COPY warning, the first group's figures kept`() {
        val table = twoGroups("cursor")
        val before = observe(table)
        val fault = SQLException("Invalid Input Error: $RAW")
        val statements = AtomicInteger()
        val real =
            DuckDbTestScratch(LakeDefinitionsHarness.BUCKET, rows = { rows ->
                if (statements.incrementAndGet() == 2) failingCursor(rows, fault) else rows
            })
        val port = FaultPort(real)

        val events = captured { h.run(table, listOf(h.part(port))) }

        h.failures.single() shouldBeSameInstanceAs fault
        val first = committedGroup(table, before)
        released(port)
        engineFailures(events).single().formattedMessage shouldBe
            engineEvent(table, ordinal = 2, inputBytes = first.remaining.bytes(), stage = "copy", "SQLException", "none", "invalid_input")
    }

    @Test
    fun `the first group's COPY fails - nothing committed, zero figures and no compaction figures on the row`() {
        val table = twoGroups("first")
        val before = observe(table)
        val fault = SQLException("HTTP Error: $RAW")
        val port = FaultPort(copy = { throw fault })

        val events = captured { h.run(table, listOf(h.part(port))) }

        h.failures.single() shouldBeSameInstanceAs fault
        nothingKept(table, before)
        released(port)
        fields(engineFailures(events).single()).let {
            it["group_ordinal"] shouldBe "1"
            it["stage"] shouldBe "copy"
        }
    }

    @Test
    fun `the scratch database does not open - one open warning, nothing committed, the reservation released`() {
        val table = twoGroups("open")
        val before = observe(table)
        val fault = SQLException("Catalog Error: $RAW")
        val port = FaultPort(open = { throw fault })

        val events = captured { h.run(table, listOf(h.part(port))) }

        h.failures.single() shouldBeSameInstanceAs fault
        nothingKept(table, before)
        port.real.opened.get() shouldBe 0
        h.reservations
            .single()
            .closes
            .get() shouldBeGreaterThan 0
        fields(engineFailures(events).single()).let {
            it["group_ordinal"] shouldBe "1"
            it["stage"] shouldBe "open"
        }
    }

    @Test
    fun `scratch exhausted after a commit - capacity by scratch with the committed figures, a blocked event and no engine warning`() {
        val table = twoGroups("exhausted")
        val before = observe(table)
        val port = FaultPort(copy = { ordinal -> if (ordinal == 2) throw CompactionScratchExhausted(1, "1.0 GiB/1.0 GiB") })

        val events = captured { h.run(table, listOf(h.part(port))) }

        h.failures.shouldBeEmpty()
        h.lastRun(table).state shouldBe "finished"
        val part = h.lastParts(table).getValue(COMPACTION)
        part["outcome"].asText() shouldBe MaintenanceOutcome.CAPACITY.wire
        part["limit_source"].asText() shouldBe LimitSource.SCRATCH.wire
        part["blocked"].asInt() shouldBe 2
        val first = committedGroup(table, before)
        part["largest_need_bytes"].asLong() shouldBe first.remaining.bytes()
        released(port)
        engineFailures(events).shouldBeEmpty()
        events.count { it.formattedMessage.startsWith("event=lake.maintenance.compaction_blocked ") } shouldBe 1
    }

    @Test
    fun `a deadline and an interrupt inside the COPY are not engine failures, and keep the first group's figures`() {
        val late = twoGroups("late")
        val beforeLate = observe(late)
        val deadline = FaultPort(copy = { ordinal -> if (ordinal == 2) throw CompactionDeadlinePassed() })
        engineFailures(captured { h.run(late, listOf(h.part(deadline))) }).shouldBeEmpty()
        h.lastRun(late).state shouldBe "finished"
        h.lastParts(late).getValue(COMPACTION)["outcome"].asText() shouldBe MaintenanceOutcome.DEADLINE.wire
        committedGroup(late, beforeLate)
        released(deadline)

        h.reservations.clear()
        val stopped = twoGroups("stopped")
        val beforeStopped = observe(stopped)
        val interrupt = FaultPort(copy = { ordinal -> if (ordinal == 2) throw MaintenanceInterrupted() })
        engineFailures(captured { h.run(stopped, listOf(h.part(interrupt))) }).shouldBeEmpty()
        failedRow(stopped, MaintenanceErrors.INTERRUPTED, "MaintenanceInterrupted")
        committedGroup(stopped, beforeStopped)
        released(interrupt)
    }

    @Test
    fun `the second group's commit fails - the first group's figures are kept, and a commit is not the engine's failure`() {
        val table = twoGroups("commit")
        val before = observe(table)
        val fault = IllegalStateException(RAW)
        val writes = AtomicInteger()
        val hooks =
            object : MaintenanceRunHooks {
                override fun beforeWrite(run: MaintenanceRun) {
                    if (writes.incrementAndGet() == 2) throw fault
                }
            }
        val port = FaultPort()

        val events = captured { h.run(table, listOf(h.part(port)), hooks = hooks) }

        h.failures.single() shouldBeSameInstanceAs fault
        failedRow(table, MaintenanceErrors.UNCLASSIFIED, "IllegalStateException")
        committedGroup(table, before)
        released(port)
        engineFailures(events).shouldBeEmpty()
    }

    @Test
    fun `only the close fails, after both groups committed - the close failure ends the run, both groups kept`() {
        val table = twoGroups("close")
        val before = observe(table)
        val fault = SQLException("IO Error: $RAW")
        val port = FaultPort(close = { throw fault })

        val events = captured { h.run(table, listOf(h.part(port))) }

        h.failures.single() shouldBeSameInstanceAs fault
        fault.suppressed.toList().shouldBeEmpty()
        failedRow(table, MaintenanceErrors.UNCLASSIFIED, "SQLException")
        h.load(table).snapshots().count() shouldBe before.snapshots + 2
        val part = h.lastParts(table).getValue(COMPACTION)
        part["committed"].asBoolean() shouldBe true
        part["groups"].size() shouldBe 2
        h.lastRun(table).figures shouldBe PartFigures(files = 4, bytes = before.files.bytes())
        multiset(h.rows(table)) shouldBe before.rows
        released(port)
        engineFailures(events).shouldBeEmpty()
    }

    @Test
    fun `the COPY fails and then the close - the COPY's failure leaves with the close failure suppressed, its code on the row`() {
        val table = twoGroups("both")
        val before = observe(table)
        val primary = DatapipelinesException(PipelineErrorCodes.Staging.MEMORY_LIMIT_EXCEEDED, RAW)
        val closing = SQLException("IO Error: $RAW")
        val port = FaultPort(copy = { ordinal -> if (ordinal == 2) throw primary }, close = { throw closing })

        val events = captured { h.run(table, listOf(h.part(port))) }

        h.failures.single() shouldBeSameInstanceAs primary
        primary.suppressed.single() shouldBeSameInstanceAs closing
        failedRow(table, PipelineErrorCodes.Staging.MEMORY_LIMIT_EXCEEDED, "DatapipelinesException")
        committedGroup(table, before)
        released(port)
        fields(engineFailures(events).single())["engine_category"] shouldBe "out_of_memory"
    }

    @Test
    fun `a finished part leaves no snapshot behind, and a later part's failure carries no figures`() {
        val table = twoGroups("later")
        var kept: Any? = "not asked"
        val part = h.part()
        val fault = IllegalStateException(RAW)
        val later =
            MarkerPart("later", CompactionPart.ORDER + 1, before = { run ->
                kept = run.failureSnapshot(part)
                throw fault
            })

        val parts = h.run(table, listOf<MaintenancePart>(part, later))

        kept shouldBe null
        h.failures.single() shouldBeSameInstanceAs fault
        parts.getValue(COMPACTION)["outcome"].asText() shouldBe MaintenanceOutcome.DONE.wire
        parts.getValue(COMPACTION)["groups"].size() shouldBe 2
        plainFailure(parts.getValue("later"))
        h.lastRun(table).figures.files shouldBe 4
    }

    @Test
    fun `each engine failure is one safe warning - category, class and SQL state, never the text, from the open and from the COPY`() {
        val table = twoGroups("words")
        val runs = AtomicInteger()
        CASES.forEach { case ->
            listOf("open", "copy").forEach { stage ->
                val fault = case.failure()
                val port =
                    FakePort { at ->
                        if (at == stage) throw fault
                    }
                withClue("$stage: ${case.name}") {
                    val events = captured { h.run(table, listOf(h.part(port))) }
                    h.failures.single() shouldBeSameInstanceAs fault
                    val event = engineFailures(events).single()
                    event.level shouldBe Level.WARN
                    event.throwableProxy shouldBe null
                    val inputBytes = fields(event).getValue("input_bytes").toLong()
                    event.formattedMessage shouldBe
                        engineEvent(table, 1, inputBytes, stage, fault.javaClass.simpleName, case.sqlState, case.category)
                    noRawText(table, events)
                }
                runs.incrementAndGet()
            }
        }
        runs.get() shouldBe CASES.size * 2
        withClue("the categories the cases cover") { CASES.map { it.category }.toSet() shouldHaveSize ALL_CATEGORIES }
    }

    // --- what a run left --------------------------------------------------------------------------------------------------

    /** The table before a run, read from its own metadata and files. */
    private class Before(
        val snapshots: Int,
        val files: List<DataFile>,
        val rows: List<String>,
    )

    private class Committed(
        val remaining: List<DataFile>,
    )

    private fun observe(table: MaintenanceTable) =
        Before(h.load(table).snapshots().count(), h.files(table), multiset(h.rows(table))).also { it.files shouldHaveSize 4 }

    /**
     * Exactly one group was committed since [before], and the run row and its part entry carry that group and nothing
     * else: every expected figure is computed from the files the table's current snapshot holds.
     */
    private fun committedGroup(
        table: MaintenanceTable,
        before: Before,
    ): Committed {
        val after = h.files(table)
        val old = before.files.map { it.location() }.toSet()
        val (remaining, outputs) = after.partition { it.location() in old }
        val kept = remaining.map { it.location() }.toSet()
        val inputs = before.files.filter { it.location() !in kept }
        h.load(table).snapshots().count() shouldBe before.snapshots + 1
        inputs shouldHaveSize 2
        inputs.map { it.partition().get(0, Any::class.java).toString() }.toSet() shouldHaveSize 1
        remaining.map { it.location() } shouldContainExactlyInAnyOrder (old - inputs.map { it.location() }.toSet())
        remaining shouldHaveSize 2
        multiset(h.rows(table)) shouldBe before.rows

        val figures = PartFigures(files = 2, bytes = inputs.bytes())
        h.lastRun(table).figures shouldBe figures
        val part = h.lastParts(table).getValue(COMPACTION)
        part["files"].asLong() shouldBe figures.files
        part["bytes"].asLong() shouldBe figures.bytes
        part["attempted"].asBoolean() shouldBe true
        part["committed"].asBoolean() shouldBe true
        val group = part["groups"].single()
        group["input_files"].asInt() shouldBe 2
        group["input_bytes"].asLong() shouldBe inputs.bytes()
        group["output_files"].asInt() shouldBe outputs.size
        group["output_bytes"].asLong() shouldBe outputs.bytes()
        group["rows"].asLong() shouldBe inputs.sumOf { it.recordCount() }
        return Committed(remaining)
    }

    private fun nothingKept(
        table: MaintenanceTable,
        before: Before,
    ) {
        failedRow(table, MaintenanceErrors.UNCLASSIFIED, "SQLException")
        h.load(table).snapshots().count() shouldBe before.snapshots
        h.files(table).map { it.location() } shouldContainExactlyInAnyOrder before.files.map { it.location() }
        h.lastRun(table).figures shouldBe PartFigures.NONE
        plainFailure(h.lastParts(table).getValue(COMPACTION))
    }

    /** A failed part's entry with nothing committed: zero figures and none of compaction's own keys. */
    private fun plainFailure(part: JsonNode) {
        part["outcome"].asText() shouldBe MaintenanceOutcome.FAILED.wire
        part["attempted"].asBoolean() shouldBe true
        part["files"].asLong() shouldBe 0
        part["bytes"].asLong() shouldBe 0
        DETAIL_KEYS.filter { part.has(it) }.shouldBeEmpty()
    }

    private fun failedRow(
        table: MaintenanceTable,
        code: String,
        message: String,
    ) {
        val row = h.lastRun(table)
        row.state shouldBe "failed"
        row.errorCode shouldBe code
        row.errorMessage shouldBe message
        val part = h.lastParts(table).getValue(COMPACTION)
        part["outcome"].asText() shouldBe MaintenanceOutcome.FAILED.wire
        part["error_code"].asText() shouldBe code
        noRawText(table, emptyList())
    }

    /** One database opened and closed once, the run's one reservation released, no lease left. */
    private fun released(port: FaultPort) {
        port.real.opened.get() shouldBe 1
        port.real.closed.get() shouldBe 1
        h.reservations
            .single()
            .closes
            .get() shouldBeGreaterThan 0
        h.m.leaseRows() shouldBe 0
    }

    private fun history(table: MaintenanceTable): RunHistory =
        h.plan.repository
            .decisionInputs()
            .single { it.tableId == table.id }
            .history

    /** Neither [events] nor the run row nor the audit trail carries any of the failure's own text. */
    private fun noRawText(
        table: MaintenanceTable,
        events: List<ILoggingEvent>,
    ) {
        val stored =
            LakeTestDb.jdbc.queryForList(
                "SELECT row_to_json(r)::text FROM lake_maintenance_runs r WHERE table_id = ?",
                String::class.java,
                table.id,
            )
        stored.size shouldBeGreaterThan 0
        val logged = events.flatMap { event -> listOf(event.formattedMessage) + event.argumentArray.orEmpty().map(Any?::toString) }
        val audited =
            h.m.audit.events
                .map(Any::toString)
        (stored + logged + audited).forEach { text -> SENTINELS.forEach { text shouldNotContain it } }
        events.mapNotNull { it.throwableProxy?.message }.forEach { text -> SENTINELS.forEach { text shouldNotContain it } }
    }

    // --- the log ----------------------------------------------------------------------------------------------------------

    /** Every event of the JVM's root logger while [block] runs. */
    private fun captured(block: () -> Unit): List<ILoggingEvent> =
        capturingLogEvents(LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger, block = block)

    private fun engineFailures(events: List<ILoggingEvent>) = events.filter { it.formattedMessage.startsWith("$ENGINE_FAILED ") }

    private fun fields(event: ILoggingEvent): Map<String, String> =
        event.formattedMessage.split(' ').associate { it.substringBefore('=') to it.substringAfter('=') }

    @Suppress("LongParameterList")
    private fun engineEvent(
        table: MaintenanceTable,
        ordinal: Int,
        inputBytes: Long,
        stage: String,
        cause: String,
        sqlState: String,
        category: String,
    ): String {
        val row = h.lastRun(table)
        return "$ENGINE_FAILED run_id=${row.id} table_id=${table.id} group_ordinal=$ordinal input_bytes=$inputBytes " +
            "grant_bytes=${row.scratchReservedBytes} stage=$stage cause=$cause sql_state=$sqlState engine_category=$category"
    }

    // --- fixtures ---------------------------------------------------------------------------------------------------------

    /** A table of two identity partitions with two small unsorted files each, measured: one run rewrites two groups. */
    private fun twoGroups(name: String): MaintenanceTable {
        val table = h.table(name, TWO_REGIONS)
        val schema = h.load(table).schema()
        val random = Random(name.hashCode().toLong())

        fun file(
            region: String,
            rows: Int,
        ) = Fixture(
            List(rows) { record(schema, "k${random.nextInt()}", region, CompactionHarness.noise(random, PAD)) },
            sorted = false,
        )
        // Different sizes, so one group's figures can never pass for the other's.
        h.append(table, file("eu", ROWS), file("eu", ROWS + 1), file("us", ROWS * 2), file("us", ROWS * 2 + 1))
        h.measure()
        return table
    }

    private fun failingCursor(
        rows: ResultSet,
        fault: SQLException,
    ): ResultSet =
        object : ResultSet by rows {
            override fun next(): Boolean = throw fault
        }

    private fun List<DataFile>.bytes(): Long = sumOf { it.fileSizeInBytes() }

    /** The tests' real DuckDB with a step that fails: [copy] sees the statement's one-based ordinal, [close] runs after the real one. */
    private class FaultPort(
        val real: DuckDbTestScratch = DuckDbTestScratch(LakeDefinitionsHarness.BUCKET),
        private val open: () -> Unit = {},
        private val copy: (Int) -> Unit = {},
        private val close: () -> Unit = {},
    ) : CompactionScratchPort {
        private val statements = AtomicInteger()

        override fun open(
            reservation: AutoCloseable,
            deadline: Instant,
            outputScope: String,
        ): CompactionScratchSession {
            open()
            val session = real.open(reservation, deadline, outputScope)
            return object : CompactionScratchSession by session {
                override fun copy(
                    sql: String,
                    files: List<String>,
                    consume: (ResultSet) -> Unit,
                ): Long {
                    copy(statements.incrementAndGet())
                    return session.copy(sql, files, consume)
                }

                override fun close() {
                    session.close()
                    this@FaultPort.close()
                }
            }
        }
    }

    /** A port with no engine behind it: [step] is called with the stage and always throws in the `COPY`. */
    private class FakePort(
        private val step: (String) -> Unit,
    ) : CompactionScratchPort {
        override fun open(
            reservation: AutoCloseable,
            deadline: Instant,
            outputScope: String,
        ): CompactionScratchSession {
            step("open")
            return object : CompactionScratchSession {
                override fun copy(
                    sql: String,
                    files: List<String>,
                    consume: (ResultSet) -> Unit,
                ): Long {
                    step("copy")
                    error("the case names no failure")
                }

                override fun diskBytes(): Long = 0

                override fun close() = reservation.close()
            }
        }
    }

    /** One engine failure and the safe words its event carries. */
    private class Case(
        val name: String,
        val category: String,
        val sqlState: String = "none",
        val failure: () -> Exception,
    )

    private companion object {
        const val COMPACTION = "compaction"
        const val ENGINE_FAILED = "event=lake.maintenance.compaction_engine_failed"
        const val ROWS = 40
        const val PAD = 1024
        val DETAIL_KEYS =
            listOf("committed", "left_for_fresh_run", "blocked", "groups", "largest_need_bytes", "limit_bytes", "limit_source")

        /** What an engine's text can carry: a location, a control character, a value. None of it may leave the exception. */
        const val RAW = "s3://sentinel-bucket/t/data/k.parquet\r\n\u0000\u001b[31m row=sentinel-value"
        val SENTINELS = listOf("sentinel", "s3://", "\u0000", "\u001b", "\r")
        const val PENDING = "Invalid Input Error: Attempting to execute an unsuccessful or closed pending query result Error: "

        /** The brief's twelve engine words, `internal`, `creation_failed` and `unknown`. */
        const val ALL_CATEGORIES = 15

        val TWO_REGIONS: String =
            body(
                listOf(field(1, "k", "STRING"), field(2, "region", "STRING"), field(3, "pad", "BINARY")),
                partition = listOf(partition(2, "identity")),
            )

        private fun sql(
            name: String,
            category: String,
            message: String?,
        ) = Case(name, category) { SQLException(message) }

        /** Every engine error name the event's word table lists. */
        private val NAMED =
            listOf(
                "Out of Memory" to "out_of_memory",
                "IO" to "io",
                "HTTP" to "http",
                "Invalid Input" to "invalid_input",
                "Catalog" to "catalog",
                "Binder" to "binder",
                "Parser" to "parser",
                "Conversion" to "conversion",
                "Serialization" to "serialization",
                "TransactionContext" to "transaction",
                "Permission" to "permission",
                "INTERRUPT" to "interrupt",
                "Internal" to "internal",
                "FATAL" to "internal",
            ).map { (name, category) -> sql(name, category, "$name Error: $RAW") }

        private val MESSAGES =
            listOf(
                sql("behind the pending-result prefix", "out_of_memory", "${PENDING}Out of Memory Error: $RAW"),
                sql("the prefix is stripped once", "invalid_input", "$PENDING${PENDING}IO Error: $RAW"),
                sql("an unlisted error behind the prefix", "unknown", "$PENDING$RAW"),
                sql("a known name mid-string", "unknown", "$RAW IO Error: $RAW"),
                sql("a known name after a space", "unknown", " IO Error: $RAW"),
                sql("a known name without its colon", "unknown", "IO Error $RAW"),
                sql("another case", "unknown", "io error: $RAW"),
                sql("no message", "unknown", null),
            )

        private val SHAPES =
            listOf(
                Case("a valid SQL state", "io", "08006") { SQLException("IO Error: $RAW", "08006") },
                Case("a malformed SQL state", "io", "invalid") { SQLException("IO Error: $RAW", "s3://sentinel\r\n") },
                Case("staging memory", "out_of_memory") { DatapipelinesException(PipelineErrorCodes.Staging.MEMORY_LIMIT_EXCEEDED, RAW) },
                Case("staging creation", "creation_failed", "58030") {
                    DatapipelinesException(PipelineErrorCodes.Staging.CREATION_FAILED, RAW, cause = SQLException("IO Error: $RAW", "58030"))
                },
                Case("another staging code reads its SQL cause", "io") {
                    DatapipelinesException(PipelineErrorCodes.Staging.CLEANUP_FAILED, RAW, cause = SQLException("IO Error: $RAW"))
                },
                Case(
                    "a wrapper's immediate SQL cause",
                    "http",
                ) { IllegalStateException("IO Error: $RAW", SQLException("HTTP Error: $RAW")) },
                Case("a deeper SQL cause", "unknown", "08006") {
                    IllegalStateException(RAW, IllegalStateException(RAW, SQLException("IO Error: $RAW", "08006")))
                },
                Case("the SQL failure's own words before its cause's", "unknown") { SQLException(RAW, SQLException("IO Error: $RAW")) },
                Case("no SQL failure at all", "unknown") { IllegalStateException("IO Error: $RAW") },
            )

        val CASES: List<Case> = NAMED + MESSAGES + SHAPES
    }
}
