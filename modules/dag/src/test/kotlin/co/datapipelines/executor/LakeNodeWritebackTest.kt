package co.datapipelines.executor

import co.datapipelines.datasources.Datasource
import co.datapipelines.events.ExecutionAborted
import co.datapipelines.events.NodeFailed
import co.datapipelines.events.PipelineFailed
import co.datapipelines.events.SseEventType
import co.datapipelines.pipeline.DeliveryRef
import co.datapipelines.pipeline.LakeAppendColumn
import co.datapipelines.pipeline.LakeAppendInput
import co.datapipelines.pipeline.LakeAppendPort
import co.datapipelines.pipeline.LakeAppendSession
import co.datapipelines.pipeline.LakeExecutionInput
import co.datapipelines.pipeline.LakeOrderKey
import co.datapipelines.pipeline.LakePreparedExecution
import co.datapipelines.pipeline.LakeStatementExecution
import co.datapipelines.pipeline.NodeOutput
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineSettings
import co.datapipelines.pipeline.TempdbSettings
import co.datapipelines.pipeline.WriteMode
import co.datapipelines.staging.DuckDbStaging
import co.datapipelines.staging.DuckDbStagingFactory
import co.datapipelines.staging.DuckDbStagingProperties
import co.datapipelines.staging.Staging
import co.datapipelines.staging.StagingFactory
import co.datapipelines.staging.StagingPreparation
import co.datapipelines.staging.StagingScratchLimitException
import co.datapipelines.staging.TrustedStagingInitializer
import co.datapipelines.typesystem.Dialect
import co.datapipelines.typesystem.StagingEngine
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.io.TempDir
import java.lang.reflect.Proxy
import java.nio.file.Path
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Statement
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** Real native materialization: duplicate labels and volatile SQL survive the validation/write scans. */
class LakeNodeWritebackTest {
    @TempDir
    lateinit var scratch: Path

    @Test
    fun `author SQL runs once and both publication scans see the same values`() {
        withNative { context ->
            context.staging.execute("CREATE SEQUENCE counter START 1")
            val output = NodeOutput.Datasource("managed", "ns.orders", WriteMode.APPEND)
            val scans = mutableListOf<List<Long>>()
            val session =
                RecordingSession { input ->
                    repeat(2) {
                        input.scan { rows ->
                            val values = mutableListOf<Long>()
                            while (rows.next()) values += rows.getLong(1)
                            scans += values
                        }
                    }
                    3
                }
            var checkedBudget = false
            LakeNodeWriteback.run(
                ExecutableNode.from(Fixtures.node("append", output = output)),
                output,
                SqlBindTranslator.translate("SELECT nextval('counter') AS id FROM range(3)", emptyMap()),
                context,
                ResolvedQueryTimeout(10, QueryTimeoutSource.APPLICATION),
                Instant.now(),
                session,
            ) { checkedBudget = true }
            checkedBudget shouldBe true
            scans shouldBe listOf(listOf(1L, 2L, 3L), listOf(1L, 2L, 3L))
            context.staging.withQuery("SELECT nextval('counter')") { rows ->
                rows.next()
                rows.getLong(1)
            } shouldBe 4L
        }
    }

    @Test
    fun `original case-ambiguous labels reach the checker before CTAS renames them`() {
        withNative { context ->
            val output = NodeOutput.Datasource("managed", "ns.orders", WriteMode.APPEND)
            val session =
                RecordingSession { input ->
                    requireNotNull(input.originalColumns).map { it.name } shouldBe listOf("id", "ID")
                    input.scan { rows ->
                        rows.next() shouldBe true
                        rows.getInt(1) shouldBe 1
                        rows.getInt(2) shouldBe 2
                    }
                    1
                }
            LakeNodeWriteback.run(
                ExecutableNode.from(Fixtures.node("append", output = output)),
                output,
                SqlBindTranslator.translate("SELECT 1 AS id, 2 AS \"ID\"", emptyMap()),
                context,
                ResolvedQueryTimeout(10, QueryTimeoutSource.APPLICATION),
                Instant.now(),
                session,
            ) { }
        }
    }

    @Test
    fun `O10 - a position outside the relation, a repeated position and five positions are refused before any statement`() {
        val refused =
            listOf(listOf(0), listOf(SIX + 1), listOf(2, 2), listOf(1, 2, 3, 4, 5)).map { positions ->
                positions.map { LakeOrderKey(it) }
            } +
                listOf(listOf(LakeOrderKey(2), LakeOrderKey(2, binaryText = true)), listOf(LakeOrderKey(0, binaryText = true)))
        refused.forEach { orderBy ->
            val statement = WritebackRecordingStatement()
            shouldThrow<IllegalArgumentException> { stableInput(statement).scan(orderBy) { } }
            statement.executed shouldBe emptyList()
        }
    }

    @Test
    fun `O10 - positions reach the text as integers, ascending and nulls first, and no order sends today's text`() {
        val ordered = WritebackRecordingStatement()
        stableInput(ordered).scan(listOf(LakeOrderKey(2), LakeOrderKey(1))) { }
        ordered.executed shouldBe listOf("SELECT * FROM \"dp_append_t\" ORDER BY 2 ASC NULLS FIRST, 1 ASC NULLS FIRST")
        val text = WritebackRecordingStatement()
        stableInput(text).scan(listOf(LakeOrderKey(2), LakeOrderKey(1, binaryText = true))) { }
        text.executed shouldBe listOf("SELECT * FROM \"dp_append_t\" ORDER BY 2 ASC NULLS FIRST, #1 COLLATE \"binary\" ASC NULLS FIRST")
        val plain = WritebackRecordingStatement()
        stableInput(plain).scan { }
        plain.executed shouldBe listOf("SELECT * FROM \"dp_append_t\"")
    }

    @Test
    fun `O9 - the engine's spill-limit text becomes the typed exception, thrown by the statement or while rows are read`() {
        withNative { context ->
            val classify = (context.staging as DuckDbStaging)::classifyEngineFailure
            val atExecute = WritebackRecordingStatement(failOnExecute = SQLException(SPILL_LIMIT))
            shouldThrow<StagingScratchLimitException> { stableInput(atExecute, classify).scan(listOf(LakeOrderKey(1))) { } }
                .code shouldBe "pipeline.staging.scratch_limit_exceeded"
            val whileReading = WritebackRecordingStatement(failOnNext = SQLException(SPILL_LIMIT))
            shouldThrow<StagingScratchLimitException> {
                stableInput(whileReading, classify).scan(listOf(LakeOrderKey(1))) { rows -> rows.next() }
            }.cause.shouldBeInstanceOf<SQLException>()
            val other = SQLException("Binder Error: something else")
            val input = stableInput(WritebackRecordingStatement(failOnNext = other), classify)
            shouldThrow<SQLException> { input.scan { it.next() } } shouldBeSameInstanceAs other
        }
    }

    @Test
    fun `an ordered scan on the real staging engine returns the rows in order, nulls first, and the check scan in arrival order`() {
        withNative { context ->
            val output = NodeOutput.Datasource("managed", "ns.orders", WriteMode.APPEND)
            val scans = mutableListOf<List<String>>()
            val session =
                RecordingSession { input ->
                    listOf(emptyList(), listOf(LakeOrderKey(2, binaryText = true), LakeOrderKey(1))).forEach { orderBy ->
                        input.scan(orderBy) { rows ->
                            val values = mutableListOf<String>()
                            while (rows.next()) values += "${rows.getInt(1)}/${rows.getString(2)}"
                            scans += values
                        }
                    }
                    4
                }
            LakeNodeWriteback.run(
                ExecutableNode.from(Fixtures.node("append", output = output)),
                output,
                SqlBindTranslator.translate(
                    "SELECT * FROM (VALUES (2, 'b'), (1, 'b'), (3, NULL), (0, 'a')) t(id, label)",
                    emptyMap(),
                ),
                context,
                ResolvedQueryTimeout(10, QueryTimeoutSource.APPLICATION),
                Instant.now(),
                session,
            ) { }
            scans shouldBe listOf(listOf("2/b", "1/b", "3/null", "0/a"), listOf("3/null", "0/a", "1/b", "2/b"))
        }
    }

    /**
     * Round 2 correction C1, on the production [LakeNodeWriteback.StableInput] and the real staging engine: the author's
     * SQL attaches `COLLATE NOCASE` (JDBC still reports `VARCHAR`); a text key still returns Iceberg's string order
     * (binary, code points), every value unchanged.
     */
    @Test
    fun `C1 - a text key orders a NOCASE-collated column in binary order on the real staging engine, values unchanged`() {
        withNative { context ->
            val output = NodeOutput.Datasource("managed", "ns.orders", WriteMode.APPEND)
            val labels = mutableListOf<String?>()
            val session =
                RecordingSession { input ->
                    input.scan(listOf(LakeOrderKey(2, binaryText = true))) { rows -> while (rows.next()) labels += rows.getString(2) }
                    COLLATED_ORDER.size.toLong()
                }
            LakeNodeWriteback.run(
                ExecutableNode.from(Fixtures.node("append", output = output)),
                output,
                SqlBindTranslator.translate(
                    "SELECT id, label COLLATE NOCASE AS label FROM (VALUES (1, 'b'), (2, 'A'), (3, NULL), (4, 'é'), " +
                        "(5, 'B'), (6, 'a'), (7, 'e'), (8, 'E')) t(id, label)",
                    emptyMap(),
                ),
                context,
                ResolvedQueryTimeout(10, QueryTimeoutSource.APPLICATION),
                Instant.now(),
                session,
            ) { }
            labels shouldBe COLLATED_ORDER
        }
    }

    /**
     * Round 2 Security: the statement gains integers and the contract's fixed text only. Hostile column names and type
     * names in the relation's metadata never reach it, whatever keys are asked for.
     */
    @Test
    fun `C1 - hostile column names and types never reach the ordered statement`() {
        val hostile =
            listOf(
                LakeAppendColumn("\"; DROP TABLE dp_append_t; --", "VARCHAR COLLATE nocase", 0, 0),
                LakeAppendColumn("#1 COLLATE \"nocase\"", "INTEGER); DROP TABLE x; --", 0, 0),
                LakeAppendColumn("') OR 1=1 --", "VARCHAR", 0, 0),
            )
        val statement = WritebackRecordingStatement()
        stableInput(statement, columns = hostile).scan(listOf(LakeOrderKey(1, binaryText = true), LakeOrderKey(3), LakeOrderKey(2))) { }
        statement.executed shouldBe
            listOf("SELECT * FROM \"dp_append_t\" ORDER BY #1 COLLATE \"binary\" ASC NULLS FIRST, 3 ASC NULLS FIRST, 2 ASC NULLS FIRST")
    }

    @Test
    fun `early exit mid-scan on multi-chunk streamed relation destroys open result before second scan and next lease`() {
        withNative { context ->
            context.staging.execute("CREATE SEQUENCE counter START 1")
            val output = NodeOutput.Datasource("managed", "ns.orders", WriteMode.APPEND)
            var prefix = emptyList<Long>()
            var drainedCount = 0L
            var lastValue = 0L
            val session =
                RecordingSession { input ->
                    input.scan { rows ->
                        rows.next() shouldBe true
                        val first = rows.getLong(1)
                        rows.next() shouldBe true
                        prefix = listOf(first, rows.getLong(1))
                    }
                    input.scan { rows ->
                        while (rows.next()) {
                            drainedCount++
                            lastValue = rows.getLong(1)
                        }
                    }
                    MULTI_CHUNK_ROWS
                }
            LakeNodeWriteback.run(
                ExecutableNode.from(Fixtures.node("append", output = output)),
                output,
                SqlBindTranslator.translate("SELECT nextval('counter') AS id FROM range($MULTI_CHUNK_ROWS)", emptyMap()),
                context,
                ResolvedQueryTimeout(10, QueryTimeoutSource.APPLICATION),
                Instant.now(),
                session,
            ) { }
            prefix shouldBe listOf(1L, 2L)
            drainedCount shouldBe MULTI_CHUNK_ROWS
            lastValue shouldBe MULTI_CHUNK_ROWS
            context.staging.withQuery("SELECT nextval('counter')") { rows ->
                rows.next() shouldBe true
                rows.getLong(1)
            } shouldBe MULTI_CHUNK_ROWS + 1L
        }
    }

    @Test
    fun `exception mid-scan and failure after getMetaData leave staging clean for subsequent leases`() {
        withNative { context ->
            context.staging.execute("CREATE SEQUENCE counter START 1")
            val output = NodeOutput.Datasource("managed", "ns.orders", WriteMode.APPEND)
            val failingScan =
                RecordingSession { input ->
                    input.scan { rows ->
                        rows.next() shouldBe true
                        rows.getLong(1) shouldBe 1L
                        error("abort mid-scan")
                    }
                    0L
                }
            shouldThrow<IllegalStateException> {
                LakeNodeWriteback.run(
                    ExecutableNode.from(Fixtures.node("append", output = output)),
                    output,
                    SqlBindTranslator.translate("SELECT nextval('counter') AS id FROM range($MULTI_CHUNK_ROWS)", emptyMap()),
                    context,
                    ResolvedQueryTimeout(10, QueryTimeoutSource.APPLICATION),
                    Instant.now(),
                    failingScan,
                ) { }
            }.message shouldBe "abort mid-scan"
            context.staging.withQuery("SELECT nextval('counter')") { rows ->
                rows.next() shouldBe true
                rows.getLong(1)
            } shouldBe MULTI_CHUNK_ROWS + 1L
            shouldThrow<SQLException> {
                LakeNodeWriteback.run(
                    ExecutableNode.from(Fixtures.node("append", output = output)),
                    output,
                    SqlBindTranslator.translate("SELECT CASE WHEN i = 2 THEN 1 // 0 ELSE i END AS id FROM range(4) t(i)", emptyMap()),
                    context,
                    ResolvedQueryTimeout(10, QueryTimeoutSource.APPLICATION),
                    Instant.now(),
                    RecordingSession { 0L },
                ) { }
            }
            context.staging.withConnection { conn ->
                conn.autoCommit shouldBe true
                conn.createStatement().use { st ->
                    st.executeQuery("SELECT 42").use { rs ->
                        rs.next() shouldBe true
                        rs.getInt(1) shouldBe 42
                    }
                }
            }
        }
    }

    @Test
    fun `node timeout stops a waiting managed append before grace release and preserves writeback phase`() =
        runBlocking<Unit> {
            val leaseHeld = AtomicBoolean(true)
            val releaseLease = CountDownLatch(1)
            val session = BusyWaitSession(leaseHeld, releaseLease)
            val factory = DuckDbStagingFactory(DuckDbStagingProperties(scratch, MIB * 64, 2, MIB * 256))
            managedHarness(
                factory = factory,
                session = session,
                cancellations =
                    observedStop {
                        leaseHeld.set(false)
                        releaseLease.countDown()
                    },
                config =
                    ExecutorConfig(
                        nodeTimeoutSeconds = SHORT_DEADLINE_SECONDS,
                        executionTimeoutSeconds = LONG_BUDGET_SECONDS,
                        cancelGraceSeconds = GRACE_SECONDS,
                        cancelPollIntervalSeconds = LONG_BUDGET_SECONDS,
                    ),
            ).use { h ->
                val failed = shouldThrow<PipelineExecutionFailed> { h.executor.execute(managedRequest()) }
                failed.errorCode shouldBe PipelineErrorCodes.Node.TIMEOUT
                failed.errorDetails["timeout_seconds"] shouldBe SHORT_DEADLINE_SECONDS
                failed.errorDetails["phase"] shouldBe "writeback"
                ((failed.errorDetails["elapsed_ms"] as Long) >= MIN_TIMEOUT_ELAPSED_MS) shouldBe true
                val nodeFailed = h.emitter.firstOf<NodeFailed>()
                nodeFailed.error.code shouldBe PipelineErrorCodes.Node.TIMEOUT
                nodeFailed.error.details["phase"] shouldBe "writeback"
                nodeFailed.error.details["timeout_seconds"] shouldBe SHORT_DEADLINE_SECONDS
                val pipelineFailed = h.emitter.firstOf<PipelineFailed>()
                pipelineFailed.error.code shouldBe PipelineErrorCodes.Node.TIMEOUT
                pipelineFailed.error.details["phase"] shouldBe "writeback"
                h.emitter.count(SseEventType.EXECUTION_ABORTED) shouldBe 0
                session.published.get() shouldBe 0
                session.failure shouldBe PipelineErrorCodes.Node.TIMEOUT
                session.sawAbort.get() shouldBe false
            }
            factory.budget.reservedBytes shouldBe 0L
        }

    @TestFactory
    fun `execution timeout stops a waiting managed append before grace release`() =
        (1..(System.getenv("DP1021_STOP_REPEATS")?.toInt() ?: 1)).map { attempt ->
            dynamicTest("execution timeout stops a waiting managed append before grace release [$attempt]") {
                assertExecutionTimeout()
            }
        }

    @Test
    fun `execution sweep stops a waiting managed append before the node cancels its body`() {
        assertExecutionTimeout(SweepFirstOrder())
    }

    private fun assertExecutionTimeout(sweepFirst: SweepFirstOrder? = null) =
        runBlocking<Unit> {
            val leaseHeld = AtomicBoolean(true)
            val releaseLease = CountDownLatch(1)
            val session = BusyWaitSession(leaseHeld, releaseLease, sweepFirst)
            val factory = DuckDbStagingFactory(DuckDbStagingProperties(scratch, MIB * 64, 2, MIB * 256))
            managedHarness(
                factory = factory,
                session = session,
                cancellations =
                    observedStop(sweepFirst) {
                        leaseHeld.set(false)
                        releaseLease.countDown()
                    },
                config =
                    ExecutorConfig(
                        nodeTimeoutSeconds = LONG_BUDGET_SECONDS,
                        executionTimeoutSeconds = SHORT_DEADLINE_SECONDS,
                        cancelGraceSeconds = GRACE_SECONDS,
                        cancelPollIntervalSeconds = LONG_BUDGET_SECONDS,
                    ),
            ).use { h ->
                val timeout = shouldThrow<PipelineTimeoutException> { h.executor.execute(managedRequest()) }
                timeout.code shouldBe PipelineErrorCodes.Execution.TIMEOUT
                (timeout.elapsedMs >= MIN_TIMEOUT_ELAPSED_MS) shouldBe true
                val pipelineFailed = h.emitter.firstOf<PipelineFailed>()
                pipelineFailed.error.code shouldBe PipelineErrorCodes.Execution.TIMEOUT
                ((pipelineFailed.error.details["elapsed_ms"] as Long) >= MIN_TIMEOUT_ELAPSED_MS) shouldBe true
                h.emitter.count(SseEventType.NODE_FAILED) shouldBe 0
                h.emitter.count(SseEventType.EXECUTION_ABORTED) shouldBe 0
                sweepFirst?.assertForced(session)
                session.published.get() shouldBe 0
                session.failure shouldBe null
                session.sawAbort.get() shouldBe false
            }
            factory.budget.reservedBytes shouldBe 0L
        }

    @Test
    fun `explicit cancellation through the registry stops a waiting managed append with its abort reason`() =
        runBlocking<Unit> {
            val leaseHeld = AtomicBoolean(true)
            val session = BusyWaitSession(leaseHeld)
            val factory = DuckDbStagingFactory(DuckDbStagingProperties(scratch, MIB * 64, 2, MIB * 256))
            managedHarness(
                factory = factory,
                session = session,
                config =
                    ExecutorConfig(
                        nodeTimeoutSeconds = LONG_BUDGET_SECONDS,
                        executionTimeoutSeconds = LONG_BUDGET_SECONDS,
                        cancelGraceSeconds = GRACE_SECONDS,
                        cancelPollIntervalSeconds = LONG_BUDGET_SECONDS,
                    ),
            ).use { h ->
                val executionId = UUID.randomUUID()
                val run =
                    async(Dispatchers.Default) {
                        shouldThrow<ExecutionAbortedException> {
                            h.executor.execute(managedRequest().copy(executionId = executionId))
                        }
                    }
                session.entered.await(WAIT_SECONDS, TimeUnit.SECONDS) shouldBe true
                val registeredDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
                while (h.cancellations.registeredFor(executionId) == 0 && System.nanoTime() < registeredDeadline) {
                    Thread.sleep(POLL_MS)
                }
                (h.cancellations.registeredFor(executionId) >= 1) shouldBe true
                val aborted =
                    run {
                        h.cancellations.cancel(executionId, AbortReason.CANCELLED) shouldBe true
                        leaseHeld.set(false)
                        run.await()
                    }
                aborted.reason shouldBe AbortReason.CANCELLED
                val event = h.emitter.allOf<ExecutionAborted>().single()
                event.reason shouldBe AbortReason.CANCELLED
                h.emitter.count(SseEventType.PIPELINE_FAILED) shouldBe 0
                h.emitter.count(SseEventType.NODE_FAILED) shouldBe 0
                session.published.get() shouldBe 0
                session.failure shouldBe null
                session.sawAbort.get() shouldBe true
            }
            factory.budget.reservedBytes shouldBe 0L
        }

    @Test
    fun `non-abort sibling failure unwinds a waiting managed append without manufacturing an explicit abort`() =
        runBlocking<Unit> {
            val session = BusyWaitSession(AtomicBoolean(true))
            val factory = DuckDbStagingFactory(DuckDbStagingProperties(scratch, MIB * 64, 2, MIB * 256))
            siblingFailureHarness(factory, session).use { h ->
                val failed = shouldThrow<PipelineExecutionFailed> { h.executor.execute(siblingFailureRequest()) }
                failed.failedNodeId shouldBe "sibling"
                h.emitter.count(SseEventType.EXECUTION_ABORTED) shouldBe 0
                session.published.get() shouldBe 0
                session.sawAbort.get() shouldBe false
            }
            factory.budget.reservedBytes shouldBe 0L
        }

    @Test
    fun `node deadline before holder registration prevents session append and publication`() =
        runBlocking<Unit> {
            val leaseHeld = AtomicBoolean(false)
            val session = BusyWaitSession(leaseHeld)
            val baseFactory = DuckDbStagingFactory(DuckDbStagingProperties(scratch, MIB * 64, 2, MIB * 256))
            val pauseBeforeRegister = CountDownLatch(1)
            val releaseBeforeRegister = CountDownLatch(1)
            val factory = GatedSecondAppendConnectionFactory(baseFactory, pauseBeforeRegister, releaseBeforeRegister)
            managedHarness(
                factory = factory,
                session = session,
                cancellations = observedStop { releaseBeforeRegister.countDown() },
                config =
                    ExecutorConfig(
                        nodeTimeoutSeconds = SHORT_DEADLINE_SECONDS,
                        executionTimeoutSeconds = LONG_BUDGET_SECONDS,
                        cancelGraceSeconds = GRACE_SECONDS,
                        cancelPollIntervalSeconds = LONG_BUDGET_SECONDS,
                    ),
            ).use { h ->
                val failed = shouldThrow<PipelineExecutionFailed> { h.executor.execute(managedRequest()) }
                pauseBeforeRegister.count shouldBe 0L
                failed.errorCode shouldBe PipelineErrorCodes.Node.TIMEOUT
                failed.errorDetails["phase"] shouldBe "writeback"
                session.enteredCount.get() shouldBe 0
                session.published.get() shouldBe 0
            }
            baseFactory.budget.reservedBytes shouldBe 0L
        }

    @Test
    fun `SwitchingStatement latches targeted stop, ignores other-node reissue and keeps cleanup available`() {
        val allowStop = AtomicBoolean(false)
        val activeCancelled = AtomicInteger()
        val connection =
            proxy(Connection::class.java) { name, _ ->
                when (name) {
                    "isClosed" -> {
                        false
                    }

                    "createStatement" -> {
                        proxy(Statement::class.java) { stmtName, _ ->
                            when (stmtName) {
                                "cancel" -> activeCancelled.incrementAndGet().let { null }
                                "isClosed" -> false
                                else -> null
                            }
                        }
                    }

                    else -> {
                        null
                    }
                }
            }
        val holder = SwitchingStatement(connection, 10) { allowStop.get() }
        // A registry reissue for another node (targetedStop = false) must neither latch stop nor reject fresh work.
        holder.cancel()
        holder.isStopped shouldBe false
        val live = holder.fresh()
        holder.cancel()
        activeCancelled.get() shouldBe 0
        holder.isStopped shouldBe false
        // Targeted stop cancels the active statement, latches stop, and rejects subsequent fresh() calls while keeping cleanup().
        allowStop.set(true)
        holder.cancel()
        holder.isStopped shouldBe true
        activeCancelled.get() shouldBe 1
        shouldThrow<CancellationException> { holder.fresh() }
        (holder.cleanup() != null) shouldBe true
        live.close()
    }

    @Test
    fun `SwitchingStatement closes cancel-fresh race and wakes then disarms parked waiter`() {
        val createdClosed = AtomicInteger()
        val raced = AtomicBoolean(true)
        lateinit var holder: SwitchingStatement
        val racingConnection =
            proxy(Connection::class.java) { name, _ ->
                when (name) {
                    "isClosed" -> {
                        false
                    }

                    "createStatement" -> {
                        if (raced.getAndSet(false)) holder.cancel()
                        proxy(Statement::class.java) { stmtName, _ ->
                            if (stmtName == "close") createdClosed.incrementAndGet()
                            null
                        }
                    }

                    else -> {
                        null
                    }
                }
            }
        holder = SwitchingStatement(racingConnection, 10) { true }
        shouldThrow<CancellationException> { holder.fresh() }
        createdClosed.get() shouldBe 1

        val idleConnection = proxy(Connection::class.java) { name, _ -> if (name == "isClosed") false else null }
        val parked = SwitchingStatement(idleConnection, 10) { true }
        val armed = CountDownLatch(1)
        val caughtInterrupt = AtomicBoolean(false)
        val interruptedAfterReturn = AtomicReference<Boolean>()
        val worker =
            thread(isDaemon = true, name = "switching-waiter-1021") {
                parked.withWaiter {
                    armed.countDown()
                    try {
                        Thread.sleep(TimeUnit.SECONDS.toMillis(WAIT_SECONDS))
                    } catch (_: InterruptedException) {
                        caughtInterrupt.set(true)
                    }
                }
                val beforeSecondCancel = Thread.currentThread().isInterrupted
                parked.cancel()
                interruptedAfterReturn.set(beforeSecondCancel || Thread.currentThread().isInterrupted)
            }
        armed.await(WAIT_SECONDS, TimeUnit.SECONDS) shouldBe true
        Thread.sleep(POLL_MS)
        parked.cancel()
        worker.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS))
        caughtInterrupt.get() shouldBe true
        interruptedAfterReturn.get() shouldBe false
    }

    private fun stableInput(
        statement: Statement,
        classify: (SQLException) -> Exception = { it },
        columns: List<LakeAppendColumn> = (1..SIX).map { LakeAppendColumn("c$it", "INTEGER", 0, 0) },
    ) = LakeNodeWriteback.StableInput(
        statement,
        "\"dp_append_t\"",
        columns,
        {},
        classify,
    ) { action -> action() }

    private fun withNative(block: suspend (NodeExecutionContext) -> Unit) {
        val id = UUID.randomUUID()
        val factory = DuckDbStagingFactory(DuckDbStagingProperties(scratch, MIB * 64, 2, MIB * 256))
        factory.create(id, StagingEngine.DUCKDB).use { staging ->
            val context =
                NodeExecutionContext(
                    id,
                    staging,
                    InMemoryCancellationRegistry().register(id),
                    RunContext.of(emptyMap()),
                    WarningSink(),
                    resultTtlSeconds = 300,
                    renderBudgetChars = 100_000,
                    stagingMaxMemoryMb = 64,
                    tempdbDialect = Dialect.DUCKDB,
                    userId = UUID.randomUUID(),
                    rootExecutionId = id,
                    workspaceId = UUID.randomUUID(),
                )
            runBlocking { block(context) }
        }
        factory.budget.reservedBytes shouldBe 0L
    }

    private companion object {
        const val SIX = 6
        const val MULTI_CHUNK_ROWS = 10_000L

        /** Iceberg's string order (code points): upper case before lower case, `é` (U+00E9) after `e`; nulls first. */
        val COLLATED_ORDER = listOf(null, "A", "B", "E", "a", "b", "e", "é")
        const val SPILL_LIMIT =
            "Out of Memory Error: failed to offload data block of size 256.0 KiB (1.0 MiB/1.0 MiB used). " +
                "This limit was set by the 'max_temp_directory_size' setting."

        const val MIB = 1_048_576L
        const val SHORT_DEADLINE_SECONDS = 1L
        const val LONG_BUDGET_SECONDS = 60L
        const val GRACE_SECONDS = 4L
        const val WAIT_SECONDS = 15L
        const val MIN_TIMEOUT_ELAPSED_MS = 850L
        const val POLL_MS = 25L
    }
}

private const val FIXTURE_MIB = 1_048_576L
private const val FIXTURE_WAIT_SECONDS = 15L
private const val FIXTURE_POLL_MS = 25L
private const val FIXTURE_LONG_BUDGET_SECONDS = 60L
private const val FIXTURE_GRACE_SECONDS = 4L

private fun managedRegistry() =
    FakeDatasourceRegistry(mapOf("managed" to Datasource("managed", "Managed", dialect = Dialect.LAKE, jdbcUrl = "jdbc:duckdb:")))

private fun managedRequest(): ExecuteRequest {
    val land = Fixtures.node("land", output = NodeOutput.Tempdb("staged")).copy(delivery = DeliveryRef("orders", "batch-1021"))
    val append =
        Fixtures.node("append", output = NodeOutput.Datasource("managed", "ns.orders", WriteMode.APPEND), dependsOn = listOf("land"))
    return Fixtures.request(
        Fixtures.pipeline(listOf(land, append), settings = PipelineSettings(tempdb = TempdbSettings(engine = StagingEngine.DUCKDB))),
    )
}

private fun managedHarness(
    factory: StagingFactory,
    session: BusyWaitSession,
    config: ExecutorConfig,
    cancellations: InMemoryCancellationRegistry = InMemoryCancellationRegistry(),
): ExecutorHarness {
    val templates = mockk<co.datapipelines.templates.TemplateEngine>()
    every { templates.render(any(), any(), any(), any()) } answers {
        when (firstArg<co.datapipelines.pipeline.TemplateRef>().id) {
            "land" -> "SELECT * FROM delivery"
            "append" -> "SELECT * FROM staged"
            else -> error("Unknown template")
        }
    }
    return ExecutorHarness(
        templateEngine = templates,
        registry = managedRegistry(),
        config = config,
        cancellations = cancellations,
        stagingFactory = factory,
        lakeAppendPort = ManagedPort(session),
    )
}

/** Releases the competing lease after the real registry delivers the executor's stop, inside its grace wait. */
private fun observedStop(
    sweepFirst: SweepFirstOrder? = null,
    onStop: () -> Unit,
): InMemoryCancellationRegistry {
    val registry = spyk(InMemoryCancellationRegistry())
    every { registry.register(any()) } answers {
        val handle = callOriginal()
        object : CancellationHandle by handle {
            override fun cancelStatements(nodeId: String): Int = handle.cancelStatements(nodeId).also { if (nodeId == "append") onStop() }

            override fun cancelStatements() {
                sweepFirst?.beforeSweep(handle)
                handle.cancelStatements()
                sweepFirst?.afterSweep(handle)
                onStop()
            }
        }
    }
    return registry
}

private fun siblingFailureHarness(
    factory: DuckDbStagingFactory,
    session: BusyWaitSession,
): ExecutorHarness {
    val gatedTemplates = mockk<co.datapipelines.templates.TemplateEngine>()
    every { gatedTemplates.render(any(), any(), any(), any()) } answers {
        when (firstArg<co.datapipelines.pipeline.TemplateRef>().id) {
            "land" -> {
                "SELECT * FROM delivery"
            }

            "append" -> {
                "SELECT * FROM staged"
            }

            "sibling" -> {
                check(session.entered.await(FIXTURE_WAIT_SECONDS, TimeUnit.SECONDS))
                "SELECT error('sibling failure 1021') AS id"
            }

            else -> {
                error("Unknown template")
            }
        }
    }
    return ExecutorHarness(
        templateEngine = gatedTemplates,
        registry = managedRegistry(),
        config =
            ExecutorConfig(
                maxParallelNodes = 4,
                nodeTimeoutSeconds = FIXTURE_LONG_BUDGET_SECONDS,
                executionTimeoutSeconds = FIXTURE_LONG_BUDGET_SECONDS,
                cancelGraceSeconds = FIXTURE_GRACE_SECONDS,
                cancelPollIntervalSeconds = FIXTURE_LONG_BUDGET_SECONDS,
            ),
        stagingFactory = factory,
        lakeAppendPort = ManagedPort(session),
    )
}

private fun siblingFailureRequest(): ExecuteRequest {
    val land = Fixtures.node("land", output = NodeOutput.Tempdb("staged")).copy(delivery = DeliveryRef("orders", "batch-sibling"))
    val append =
        Fixtures.node("append", output = NodeOutput.Datasource("managed", "ns.orders", WriteMode.APPEND), dependsOn = listOf("land"))
    val sibling = Fixtures.node("sibling", output = NodeOutput.Tempdb("other"), dependsOn = listOf("land"))
    return Fixtures.request(
        Fixtures.pipeline(
            listOf(land, append, sibling),
            settings = PipelineSettings(tempdb = TempdbSettings(engine = StagingEngine.DUCKDB)),
        ),
    )
}

/** A JDK proxy of [type] answering by method name; `close` and unknown methods do nothing. */
@Suppress("UNCHECKED_CAST")
private fun <T> proxy(
    type: Class<T>,
    answer: (String, Array<out Any?>?) -> Any?,
): T = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args -> answer(method.name, args) } as T

/** A statement that records every query text and returns an empty cursor, or fails where it is told to. */
private class WritebackRecordingStatement(
    private val failOnExecute: SQLException? = null,
    private val failOnNext: SQLException? = null,
) : Statement by proxy(Statement::class.java, { _, _ -> null }) {
    val executed = mutableListOf<String>()

    override fun executeQuery(sql: String): ResultSet {
        executed += sql
        failOnExecute?.let { throw it }
        return proxy(ResultSet::class.java) { name, _ ->
            when (name) {
                "next" -> if (failOnNext != null) throw failOnNext else false
                else -> null
            }
        }
    }
}

private class RecordingSession(
    private val publish: (LakeAppendInput) -> Long,
) : LakeAppendSession {
    override val datasourceName = "managed"
    override val deadline: Instant = Instant.now().plusSeconds(60)

    override fun initialize(
        connection: Connection,
        statements: LakeStatementExecution,
    ) = Unit

    override fun readCompleted() = Unit

    override fun append(
        target: NodeOutput.Datasource,
        input: LakeAppendInput,
        checkActive: () -> Unit,
    ): Long {
        checkActive()
        return publish(input)
    }

    override fun failed(code: String?) = Unit

    override fun close() = Unit
}

private class ManagedPort(
    private val session: BusyWaitSession,
) : LakeAppendPort {
    override val datasourceName = "managed"

    override fun <T : AutoCloseable> prepare(
        execution: LakeExecutionInput,
        delivery: DeliveryRef,
        context: Map<String, Any?>,
        reserve: (Long) -> T?,
    ): LakePreparedExecution<T> = LakePreparedExecution(requireNotNull(reserve(FIXTURE_MIB * 128)), session)
}

private class BusyWaitSession(
    private val leaseHeld: AtomicBoolean,
    private val releaseLease: CountDownLatch? = null,
    private val sweepFirst: SweepFirstOrder? = null,
) : LakeAppendSession {
    override val datasourceName: String
        get() {
            // After append entry, the executor reads the name to classify the node as it unwinds.
            if (entered.count == 0L) sweepFirst?.holdNode()
            return "managed"
        }

    override val deadline: Instant = Instant.now().plusSeconds(60)
    val entered = CountDownLatch(1)
    val enteredCount = AtomicInteger()
    val published = AtomicInteger()
    val sawAbort = AtomicBoolean(false)
    var failure: String? = null

    override fun initialize(
        connection: Connection,
        statements: LakeStatementExecution,
    ) {
        connection.createStatement().use { statement ->
            statements.execute(statement) {
                statement.execute("CREATE TABLE delivery AS SELECT * FROM (VALUES (1::BIGINT), (2::BIGINT)) t(id)")
            }
        }
    }

    override fun readCompleted() = Unit

    override fun append(
        target: NodeOutput.Datasource,
        input: LakeAppendInput,
        checkActive: () -> Unit,
    ): Long {
        enteredCount.incrementAndGet()
        entered.countDown()
        try {
            if (sweepFirst != null) {
                sweepFirst.awaitSweepAndRelease(requireNotNull(releaseLease))
            } else if (releaseLease != null) {
                try {
                    check(releaseLease.await(FIXTURE_WAIT_SECONDS, TimeUnit.SECONDS))
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    checkActive()
                    throw interrupted
                }
            }
            while (true) {
                checkActive()
                if (!leaseHeld.get()) break
                try {
                    Thread.sleep(FIXTURE_POLL_MS)
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    checkActive()
                    throw interrupted
                }
            }
            checkActive()
            published.incrementAndGet()
            return 2L
        } catch (abort: ExecutionAbortedException) {
            sawAbort.set(true)
            throw abort
        } finally {
            sweepFirst?.waiterDecided?.countDown()
        }
    }

    override fun failed(code: String?) {
        failure = code
    }

    override fun close() = Unit
}

/** Parks the node's cancellation path until the registered waiter decides after the execution-wide sweep. */
private class SweepFirstOrder {
    private val nodeHeld = CountDownLatch(1)
    private val sweepDelivered = CountDownLatch(1)
    val waiterDecided = CountDownLatch(1)
    private val nodeReleased = CountDownLatch(1)
    private val waiterSawSweep = AtomicBoolean(false)
    private val registeredAtSweep = AtomicInteger()
    private val abortReasonAtSweep = AtomicReference<AbortReason?>()

    fun holdNode() {
        nodeHeld.countDown()
        check(waiterDecided.await(FIXTURE_WAIT_SECONDS, TimeUnit.SECONDS)) { "Waiter did not decide while the node was held" }
        nodeReleased.countDown()
    }

    fun beforeSweep(handle: CancellationHandle) {
        check(nodeHeld.await(FIXTURE_WAIT_SECONDS, TimeUnit.SECONDS)) { "Node never reached its cancellation hold" }
        registeredAtSweep.set(handle.registeredStatements("append"))
    }

    fun afterSweep(handle: CancellationHandle) {
        abortReasonAtSweep.set(handle.abortReason)
        sweepDelivered.countDown()
    }

    fun awaitSweepAndRelease(releaseLease: CountDownLatch) {
        // The real holder can interrupt this thread before the sweep returns. Defer the activity
        // check until the competing lease is released, then preserve the wake for that check.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(FIXTURE_WAIT_SECONDS)
        var wakeup: InterruptedException? = null
        try {
            while (true) {
                try {
                    check(releaseLease.await(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) { "Sweep never released the lease" }
                    break
                } catch (interrupted: InterruptedException) {
                    check(System.nanoTime() < deadline) { "Sweep kept interrupting the waiter without releasing the lease" }
                    wakeup = interrupted
                }
            }
            check(sweepDelivered.count == 0L) { "Lease released before the execution sweep" }
            waiterSawSweep.set(true)
        } finally {
            if (wakeup != null) Thread.currentThread().interrupt()
        }
    }

    fun assertForced(session: BusyWaitSession) {
        session.entered.count shouldBe 0L
        (registeredAtSweep.get() >= 1) shouldBe true
        nodeHeld.count shouldBe 0L
        waiterSawSweep.get() shouldBe true
        waiterDecided.count shouldBe 0L
        nodeReleased.count shouldBe 0L
        abortReasonAtSweep.get() shouldBe null
    }
}

/** Pauses on the managed append's second staging connection lease (after materialization, before holder registration). */
private class GatedSecondAppendConnectionFactory(
    private val delegate: DuckDbStagingFactory,
    private val enteredGap: CountDownLatch,
    private val releaseGap: CountDownLatch,
) : StagingFactory {
    override fun create(
        executionId: UUID,
        engine: StagingEngine,
    ): Staging = delegate.create(executionId, engine)

    override fun prepareDelivery(
        executionId: UUID,
        reservationBytes: Long,
    ): StagingPreparation {
        val base = delegate.prepareDelivery(executionId, reservationBytes)
        return object : StagingPreparation by base {
            override fun open(initializer: TrustedStagingInitializer): Staging =
                GatedStaging(base.open(initializer), enteredGap, releaseGap)
        }
    }
}

private class GatedStaging(
    private val delegate: Staging,
    private val enteredGap: CountDownLatch,
    private val releaseGap: CountDownLatch,
) : Staging by delegate {
    private val connections = AtomicInteger()

    override suspend fun <T> withConnection(block: suspend (Connection) -> T): T {
        // 1: land CTAS, 2: append metadata+CTAS, 3: append SwitchingStatement lease (after materialization, before registration).
        if (connections.incrementAndGet() == 3) {
            enteredGap.countDown()
            check(releaseGap.await(FIXTURE_WAIT_SECONDS, TimeUnit.SECONDS))
        }
        return delegate.withConnection(block)
    }
}
