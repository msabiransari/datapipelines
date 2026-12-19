package co.datapipelines.executor

import co.datapipelines.pipeline.LakeAppendColumn
import co.datapipelines.pipeline.LakeAppendInput
import co.datapipelines.pipeline.LakeAppendSession
import co.datapipelines.pipeline.LakeOrderKey
import co.datapipelines.pipeline.LakeStatementExecution
import co.datapipelines.pipeline.NodeOutput
import co.datapipelines.pipeline.WriteMode
import co.datapipelines.staging.DuckDbStaging
import co.datapipelines.staging.DuckDbStagingFactory
import co.datapipelines.staging.DuckDbStagingProperties
import co.datapipelines.staging.StagingEngineMemoryLimitException
import co.datapipelines.staging.StagingScratchLimitException
import co.datapipelines.typesystem.Dialect
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.comparables.shouldBeLessThanOrEqualTo
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeSameInstanceAs
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.RandomAccessFile
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Statement
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.random.Random

/**
 * #1306: an ordered append scan whose rows are too wide for the engine to sort, on the production
 * [LakeNodeWriteback.StableInput], [SwitchingStatement], cancellation registry and a real [DuckDbStaging].
 *
 * The memory cases let the engine run out of memory for real. The others have the [Spy] refuse the one full-row sort with
 * the engine's own text, so a small relation takes the same path.
 */
class LakeNodeWritebackWideOrderedScanTest {
    @TempDir
    lateinit var scratch: Path

    // ------------------------------------------------------------ order

    /**
     * `metric` is the fourth column but the second key, so a tie-break bound to the key's ordinal would read `label`'s
     * neighbour instead; the column named `RowID` holds duplicates and nulls, so a shadowed `rowid` multiplies rows.
     */
    @Test
    fun `a composite order over wide text, floating zeros and a column named RowID is Iceberg's, row for row`() {
        val rows = compositeRows()
        staging { staging ->
            staging.withConnection { connection ->
                connection.createStatement().use {
                    it.execute(
                        "CREATE TABLE t (\"RowID\" INTEGER, label VARCHAR COLLATE NOCASE, note VARCHAR COLLATE NOCASE, metric DOUBLE)",
                    )
                }
                connection.prepareStatement("INSERT INTO t VALUES (?, ?, ?, ?)").use { insert ->
                    rows.forEach { row ->
                        listOf(row.rowId, row.label, row.note, row.metric).forEachIndexed { i, v -> insert.setObject(i + 1, v) }
                        insert.execute()
                    }
                }
                val columns = columns("RowID" to "INTEGER", "label" to "VARCHAR", "note" to "VARCHAR", "metric" to "DOUBLE")
                val spy = Spy(connection)
                val read = mutableListOf<Row>()
                val order =
                    listOf(
                        LakeOrderKey(2, binaryText = true),
                        LakeOrderKey(4, signedZeroTieBreak = true),
                        LakeOrderKey(3, binaryText = true),
                    )
                Run(staging).scan(spy, columns, order) { cursor ->
                    cursor.metaData.getColumnLabel(1) shouldBe "RowID"
                    cursor.metaData.getColumnName(4) shouldBe "metric"
                    cursor.findColumn("rowid") shouldBe 1
                    while (cursor.next()) {
                        val metric = cursor.getDouble("METRIC").takeUnless { cursor.wasNull() }
                        read += Row(cursor.getObject(1) as Int?, cursor.getString("label"), cursor.getString(3), metric)
                    }
                }
                val expected = rows.sortedWith(icebergOrder)
                val named = expected.filter { it.label == p256 + "a" || it.label == p256 + "z" }
                withClue("composite-key inversion: (P256+\"a\", 2.0) must precede (P256+\"z\", 1.0)") {
                    read.filter { it.label == p256 + "a" || it.label == p256 + "z" }.map { it.label!!.last() to it.metric } shouldBe
                        named.map { it.label!!.last() to it.metric }
                }
                read.size shouldBe rows.size
                read.indices.firstOrNull { read[it] != expected[it] } shouldBe null
                read.map { it.metric?.toRawBits() } shouldBe expected.map { it.metric?.toRawBits() }
                spy.batches().shouldNotBeEmpty()
                orderTables(connection) shouldBe 0
            }
        }
    }

    /** Four threads over three row groups: the positional pairing of keys and rows holds past one scan task. */
    @Test
    fun `the order holds across row groups scanned in parallel`() {
        staging { staging ->
            staging.withConnection { connection ->
                connection.createStatement().use {
                    it.execute(
                        "CREATE TABLE t AS SELECT (i * 7919) % 1000 AS k, 'v' || ((i * 31) % 977) AS s, i FROM range($PARALLEL_ROWS) r(i)",
                    )
                }
                val expected =
                    (0 until PARALLEL_ROWS)
                        .map { Triple((it * 7919) % 1000, "v" + (it * 31) % 977, it) }
                        .sortedWith(compareBy({ it.first }, { it.second }, { it.third }))
                var at = 0
                var wrong = 0
                val columns = columns("k" to "BIGINT", "s" to "VARCHAR", "i" to "BIGINT")
                Run(staging).scan(Spy(connection), columns, listOf(LakeOrderKey(1), LakeOrderKey(2, binaryText = true))) { rows ->
                    while (rows.next()) {
                        val (k, s, i) = expected[at++]
                        if (rows.getLong(1) != k || rows.getString(2) != s || rows.getLong(3) != i) wrong++
                    }
                }
                at.toLong() shouldBe PARALLEL_ROWS
                wrong shouldBe 0
            }
        }
    }

    @Test
    fun `an empty relation is consumed once, with no batch`() {
        staging { staging ->
            staging.withConnection { connection ->
                connection.createStatement().use { it.execute("CREATE TABLE t (\"RowID\" INTEGER, amount DECIMAL(10, 2))") }
                val spy = Spy(connection)
                var consumed = 0
                val cols = columns("RowID" to "INTEGER", "amount" to "DECIMAL")
                Run(staging).scan(spy, cols, listOf(LakeOrderKey(1))) { cursor ->
                    consumed++
                    cursor.metaData.columnCount shouldBe 2
                    cursor.metaData.getColumnLabel(1) shouldBe "RowID"
                    cursor.metaData.getColumnName(2) shouldBe "amount"
                    cursor.metaData.getColumnTypeName(2) shouldBe "DECIMAL(10,2)"
                    cursor.metaData.getPrecision(2) shouldBe 10
                    cursor.metaData.getScale(2) shouldBe 2
                    cursor.findColumn("rowid") shouldBe 1
                    cursor.next() shouldBe false
                    cursor.isClosed shouldBe true
                }
                consumed shouldBe 1
                spy.batches().shouldBeEmpty()
                orderTables(connection) shouldBe 0
            }
        }
    }

    @Test
    fun `an empty fallback cursor classifies driver errors and honors cancellation at the consumer boundary`() {
        emptyCursorSpillClassifiedAtConsumerBoundary(scratch)
        emptyCursorPreLatchedCancellation(scratch)
        emptyCursorInFlightCancellation(scratch)
    }

    // ------------------------------------------------------------ memory

    @Test
    fun `1,024 rows of 100,000 bytes sharing 99,995 of them are ordered within 256 MiB`() = sharedPrefix(1_024, MIB * 256)

    @Test
    fun `8,192 rows of 100,000 bytes sharing 99,995 of them are ordered within 1 GiB`() = sharedPrefix(8_192, MIB * 1024)

    private fun sharedPrefix(
        rows: Int,
        memory: Long,
    ) = staging(memory) { staging ->
        val prefix = text(SEED, 99_995)
        staging.withConnection { connection ->
            load(connection, rows, "(range * 7919) % $rows AS k, ? || lpad(((range * 7919) % $rows)::VARCHAR, 5, '0') AS s", prefix)
            val seen =
                wideScan(staging, connection, LakeOrderKey(2, binaryText = true)) { i, k, s ->
                    withClue("out-of-order inversion at row $i of the shared-prefix text key") { k shouldBe i }
                    (s.length == 100_000 && s.startsWith(prefix) && s.endsWith(i.toString().padStart(5, '0'))) shouldBe true
                }
            seen.rows shouldBe rows
            seen.batchRows.max() shouldBeLessThanOrEqualTo 83L
        }
    }

    @Test
    fun `8,192 rows of mixed widths are ordered within 1 GiB`() =
        staging(MIB * 1024) { staging ->
            val rows = 8_192
            val source = text(SEED, 202_000)
            val widths = listOf(16, 60_000, 150_000, 200_000)
            staging.withConnection { connection ->
                val width = "[${widths.joinToString()}][(range % 4 + 1)::BIGINT]"
                load(connection, rows, "($rows - 1 - range) AS k, substr(?, (range % 1999 + 1)::BIGINT, $width) AS s", source)
                val seen =
                    wideScan(staging, connection, LakeOrderKey(1)) { i, k, s ->
                        k shouldBe i
                        val arrival = rows - 1 - i
                        (s == source.substring(arrival % 1999, arrival % 1999 + widths[arrival % 4])) shouldBe true
                    }
                seen.rows shouldBe rows
                seen.batchRows.max() shouldBeLessThanOrEqualTo BATCH_BYTES / 200_000
            }
        }

    @Test
    fun `one 12 MiB row among 1,024 wide ones makes every batch one row and keeps order and payloads`() =
        staging(MIB * 256) { staging ->
            val rows = 1_025
            val big = 500
            val source = text(SEED, 102_000)
            staging.withConnection { connection ->
                val payload =
                    "CASE WHEN range = $big THEN repeat('0123456789abcdef', ${OVERSIZE / 16}) ELSE substr(?, range + 1, 100000) END"
                load(connection, rows, "($rows - 1 - range) AS k, $payload AS s", source)
                val seen =
                    wideScan(staging, connection, LakeOrderKey(1)) { i, k, s ->
                        k shouldBe i
                        val arrival = rows - 1 - i
                        val expected =
                            if (arrival ==
                                big
                            ) {
                                "0123456789abcdef".repeat(OVERSIZE / 16)
                            } else {
                                source.substring(arrival, arrival + 100_000)
                            }
                        (s == expected) shouldBe true
                    }
                seen.rows shouldBe rows
                seen.batchRows shouldBe List(rows) { 1L }
            }
        }

    private class Seen(
        val rows: Int,
        val batchRows: List<Long>,
    )

    /**
     * The relation `t (k, s)` really exhausts the engine's memory on a full-row sort, and the production input reads it
     * in order all the same: one statement live at a time, the engine inside its limit, nothing left behind.
     */
    private suspend fun wideScan(
        staging: DuckDbStaging,
        connection: Connection,
        key: LakeOrderKey,
        check: (Int, Int, String) -> Unit,
    ): Seen {
        shouldThrow<StagingEngineMemoryLimitException> {
            try {
                val order = LakeAppendInput.orderByClause(listOf(key), 2)
                connection.createStatement().use { st -> st.executeQuery("SELECT * FROM t$order").use { it.next() } }
            } catch (e: SQLException) {
                throw staging.classifyEngineFailure(e)
            }
        }
        val spy = Spy(connection, refuseFullSort = false)
        var rows = 0
        var peak = 0L
        Run(staging).scan(spy, columns("k" to "BIGINT", "s" to "VARCHAR"), listOf(key)) { cursor ->
            while (cursor.next()) {
                check(rows, cursor.getInt(1), cursor.getString(2))
                if (rows++ % 256 == 0) peak = maxOf(peak, runBlocking { staging.stats().memoryUsedBytes })
            }
        }
        val limit = if (staging.reservationBytes == MIB * 256 * FACTOR) MIB * 256 else MIB * 1024
        peak shouldBeLessThanOrEqualTo limit
        spy.mostLive.get() shouldBe 1
        orderTables(connection) shouldBe 0
        return Seen(rows, spy.batches().map { it.second - it.first })
    }

    // ------------------------------------------------------------ scratch

    @Test
    fun `a file past the reservation fails the scan before it returns, through the production lane and its one lease`() {
        staging(MIB * 256, reservation = MIB * 160) { staging ->
            val source = text(SEED, 102_000)
            var published = false
            var left = -1
            val context = context(staging)
            val session =
                session { input ->
                    // A second lease grows a table beside the staged one; that lease's own check is not what is tested.
                    runCatching {
                        runBlocking {
                            staging.withConnection { connection ->
                                connection.createStatement().use {
                                    it.execute("CREATE TABLE ballast AS SELECT $RANDOM_TEXT AS b FROM range(1500000) r(i)")
                                    it.execute("CHECKPOINT")
                                }
                            }
                        }
                    }.exceptionOrNull()?.let { (it is StagingScratchLimitException) shouldBe true }
                    staging.diskBytes() shouldBeGreaterThan staging.reservationBytes
                    input.scan(listOf(LakeOrderKey(1))) { while (it.next()) left = 0 }
                    published = true
                    1
                }
            val output = NodeOutput.Datasource("managed", "ns.orders", WriteMode.APPEND)
            val sql = "SELECT (1023 - i) AS k, substr('$source', i + 1, 100000) AS s FROM range(1024) r(i)"
            val failure =
                shouldThrow<StagingScratchLimitException> {
                    LakeNodeWriteback.run(
                        ExecutableNode.from(Fixtures.node("append", output = output)),
                        output,
                        SqlBindTranslator.translate(sql, emptyMap()),
                        context,
                        ResolvedQueryTimeout(TIMEOUT_SECONDS, QueryTimeoutSource.APPLICATION),
                        Instant.now(),
                        session,
                    ) { }
                }
            failure.code shouldBe SCRATCH_CODE
            failure.engineReading shouldBe null
            withClue("no row reached the consumer and the session never got past the scan") {
                left shouldBe -1
                published shouldBe false
            }
        }
    }

    @Test
    fun `a file past the reservation is refused at the checkpoint with no spill, and the lease holds no order table`() {
        staging(MIB * 64, reservation = MIB * 32) { staging ->
            runCatching {
                staging.withConnection { connection ->
                    smallTable(connection, 1_000)
                    connection.createStatement().use {
                        it.execute("CREATE TABLE ballast AS SELECT $RANDOM_TEXT AS b FROM range(400000) r(i)")
                        it.execute("CHECKPOINT")
                    }
                    val spy = Spy(connection)
                    var consumed = 0
                    shouldThrow<StagingScratchLimitException> {
                        Run(staging).scan(spy, SMALL, listOf(LakeOrderKey(2, binaryText = true))) { consumed++ }
                    }.code shouldBe SCRATCH_CODE
                    consumed shouldBe 0
                    orderTables(connection) shouldBe 0
                    spy.drops() shouldBe 4
                }
            }.exceptionOrNull().let {
                withClue("the lease's own check, after the assertions above: $it") {
                    (it is StagingScratchLimitException) shouldBe
                        true
                }
            }
        }
    }

    @Test
    fun `a scratch overrun after creating a text-refinement rank table is refused before the next drop clears it`() {
        listOf<Pair<String, (String) -> Boolean>>(
            "first-window rank" to { "CREATE TEMP TABLE \"dp_ord_nx_" in it && "substr(__dp_p.c2, 1," in it },
            "later-window marks" to { "CREATE TEMP TABLE \"dp_ord_mk_" in it },
            "later-window rank" to { "CREATE TEMP TABLE \"dp_ord_nx_" in it && "substr(__dp_p.c2, 257," in it },
            "post-refinement projection" to { "CREATE TEMP TABLE \"dp_ord_nx_" in it && "SELECT seq, grp, rid FROM temp.main." in it },
        ).forEach { (where, triggers) ->
            staging(MIB * 64, reservation = MIB * 32) { staging ->
                val spillFile = scratch.resolve("exec_${staging.executionId}.tmp/transient-rank-spill.bin")
                try {
                    staging.withConnection { connection ->
                        smallTable(connection, 10, width = 300)
                        val spy = Spy(connection)
                        var triggered = false
                        var consumed = 0
                        spy.afterExecute = { sql ->
                            if (triggers(sql)) {
                                triggered = true
                                Files.createDirectories(spillFile.parent)
                                RandomAccessFile(spillFile.toFile(), "rw").use { it.setLength(staging.reservationBytes + MIB) }
                            } else if (sql.startsWith("DROP TABLE ")) {
                                Files.deleteIfExists(spillFile)
                            }
                        }
                        withClue(where) {
                            val failure =
                                shouldThrow<StagingScratchLimitException> {
                                    Run(staging).scan(spy, SMALL, listOf(LakeOrderKey(2, binaryText = true))) { consumed++ }
                                }
                            triggered shouldBe true
                            failure.code shouldBe SCRATCH_CODE
                            failure.engineReading shouldBe null
                            consumed shouldBe 0
                            orderTables(connection) shouldBe 0
                            spy.drops() shouldBe 4
                        }
                    }
                    usable(staging)
                } finally {
                    Files.deleteIfExists(spillFile)
                }
            }
        }
    }

    @Test
    fun `a spill past the engine's limit while ordering is the scratch refusal, and the next lease works`() {
        staging(MIB * 48, reservation = MIB * 24) { staging ->
            staging.withConnection { connection ->
                connection.createStatement().use {
                    it.execute(
                        "CREATE TABLE t AS SELECT i AS k, repeat(chr((65 + i % 3)::INTEGER), 250) || (i % 50) AS s FROM range(600000) r(i)",
                    )
                    it.execute("CHECKPOINT")
                }
                val failure =
                    shouldThrow<StagingScratchLimitException> {
                        Run(staging).scan(Spy(connection), SMALL, listOf(LakeOrderKey(2, binaryText = true))) { }
                    }
                failure.code shouldBe SCRATCH_CODE
                (failure.cause is SQLException) shouldBe true
                orderTables(connection) shouldBe 0
            }
            usable(staging)
        }
    }

    // ------------------------------------------------------------ cancellation, early exits, cleanup

    @Test
    fun `a cancel during a later batch's fetch reaches that batch's statement`() =
        cancelled(LakeOrderKey(1), width = 5 * MIB.toInt()) { " ord >= 2 " in it }

    @Test
    fun `a cancel during the second refinement pass reaches that pass's statement`() =
        cancelled(LakeOrderKey(2, binaryText = true), width = 300) { "substr(__dp_p.c2, 257," in it }

    private fun cancelled(
        key: LakeOrderKey,
        width: Int,
        blocks: (String) -> Boolean,
    ) = staging { staging ->
        staging.withConnection { connection ->
            smallTable(connection, 5, width)
            val spy = Spy(connection)
            val entered = CountDownLatch(1)
            spy.beforeExecute = { sql ->
                if (blocks(sql)) {
                    entered.countDown()
                    if (spy.cancelled.await(CANCEL_WAIT_SECONDS, TimeUnit.SECONDS)) throw SQLException("INTERRUPT Error: Interrupted!")
                }
            }
            val run = Run(staging)
            val canceller =
                thread {
                    entered.await(CANCEL_WAIT_SECONDS, TimeUnit.SECONDS) shouldBe true
                    run.registry.registeredFor(staging.executionId) shouldBe 1
                    run.registry.cancel(staging.executionId, AbortReason.CANCELLED) shouldBe true
                }
            val failure =
                shouldThrow<ExecutionAbortedException> {
                    run.scan(spy, SMALL, listOf(key)) { while (it.next()) it.getInt(1) }
                }
            canceller.join()
            withClue("the live driver statement was cancelled") { spy.cancels.get() shouldBeGreaterThan 0 }
            failure.reason shouldBe AbortReason.CANCELLED
            run.registry.registeredFor(staging.executionId) shouldBe 0
            spy.drops() shouldBe 4
            orderTables(connection) shouldBe 0
        }
        usable(staging)
    }

    @Test
    fun `a consumer that stops early or throws leaves the lease clean`() {
        staging { staging ->
            staging.withConnection { connection ->
                smallTable(connection, 1_000)
                val spy = Spy(connection)
                var read = 0
                Run(staging).scan(spy, SMALL, listOf(LakeOrderKey(1))) { rows -> repeat(5) { if (rows.next()) read++ } }
                read shouldBe 5
                spy.batches().size shouldBe 1
                orderTables(connection) shouldBe 0
                val boom =
                    shouldThrow<IllegalStateException> {
                        Run(staging).scan(Spy(connection), SMALL, listOf(LakeOrderKey(1))) { rows ->
                            repeat(300) { rows.next() }
                            error("boom")
                        }
                    }
                boom.message shouldBe "boom"
                boom.suppressed.toList().shouldBeEmpty()
                orderTables(connection) shouldBe 0
            }
            usable(staging)
        }
    }

    @Test
    fun `a failed cleanup fails a scan that succeeded and rides on one that did not`() {
        staging { staging ->
            staging.withConnection { connection ->
                smallTable(connection, 10)
                val refused = SQLException("Catalog Error: drop refused")
                val spy = Spy(connection)
                spy.beforeExecute = { if (it.startsWith(DROP)) throw refused }
                shouldThrow<SQLException> {
                    Run(staging).scan(spy, SMALL, listOf(LakeOrderKey(1))) { while (it.next()) it.getInt(1) }
                } shouldBeSameInstanceAs refused
                val primary =
                    shouldThrow<IllegalStateException> { Run(staging).scan(spy, SMALL, listOf(LakeOrderKey(1))) { error("boom") } }
                primary.message shouldBe "boom"
                primary.suppressed.single() shouldBeSameInstanceAs refused
            }
        }
    }

    // ------------------------------------------------------------ failures, and what reaches the SQL

    @Test
    fun `a spill limit during setup, sizing or a later batch is classified once and never restarts the consumer`() {
        listOf<Pair<String, (String) -> Boolean>>(
            "setup" to { it.startsWith("CREATE TEMP TABLE") },
            "sizing" to { "strlen" in it },
            "batch 1 open" to { "ord >= 256 " in it },
        ).forEach { (where, fails) ->
            withSmallTable { staging, spy ->
                spy.beforeExecute = { if (fails(it)) throw SQLException(SPILL_LIMIT) }
                var consumed = 0
                withClue(where) {
                    shouldThrow<StagingScratchLimitException> {
                        Run(staging).scan(spy, SMALL, listOf(LakeOrderKey(1))) {
                            consumed++
                            while (it.next()) it.getInt(1)
                        }
                    }.code shouldBe SCRATCH_CODE
                    consumed shouldBe if (where.startsWith("batch")) 1 else 0
                }
            }
        }
        withSmallTable { staging, spy ->
            spy.beforeNext = { if ("ord >= 256 " in it) throw SQLException(SPILL_LIMIT) }
            var consumed = 0
            shouldThrow<StagingScratchLimitException> {
                Run(staging).scan(spy, SMALL, listOf(LakeOrderKey(1))) {
                    consumed++
                    while (it.next()) it.getInt(1)
                }
            }.code shouldBe SCRATCH_CODE
            consumed shouldBe 1
        }
    }

    @Test
    fun `another engine error leaves unchanged, and a memory failure inside the batched scan is final`() {
        withSmallTable { staging, spy ->
            val other = SQLException("Binder Error: something else")
            spy.beforeExecute = { if (it.startsWith("CREATE TEMP TABLE")) throw other }
            shouldThrow<SQLException> { Run(staging).scan(spy, SMALL, listOf(LakeOrderKey(1))) { } } shouldBeSameInstanceAs other
        }
        withSmallTable { staging, spy ->
            spy.beforeExecute = { if ("strlen" in it) throw SQLException(MEMORY_LIMIT) }
            shouldThrow<StagingEngineMemoryLimitException> { Run(staging).scan(spy, SMALL, listOf(LakeOrderKey(1))) { } }
            spy.sql.count { it.startsWith("SELECT * FROM") } shouldBe 1
        }
    }

    @Test
    fun `a memory failure after the cursor opened, or on an unordered scan, is never retried`() {
        withSmallTable(refuseFullSort = false) { staging, spy ->
            spy.beforeNext = { throw SQLException(MEMORY_LIMIT) }
            var consumed = 0
            shouldThrow<StagingEngineMemoryLimitException> {
                Run(staging).scan(spy, SMALL, listOf(LakeOrderKey(1))) {
                    consumed++
                    it.next()
                }
            }
            consumed shouldBe 1
            spy.sql.size shouldBe 1
        }
        withSmallTable(refuseFullSort = false) { staging, spy ->
            spy.beforeExecute = { throw SQLException(MEMORY_LIMIT) }
            shouldThrow<StagingEngineMemoryLimitException> { Run(staging).scan(spy, SMALL, emptyList()) { } }
            spy.sql.size shouldBe 1
        }
    }

    @Test
    fun `an ordered scan the engine can sort runs its one statement and nothing else`() {
        withSmallTable(refuseFullSort = false) { staging, spy ->
            var rows = 0
            Run(staging).scan(spy, SMALL, listOf(LakeOrderKey(1))) { while (it.next()) rows++ }
            rows shouldBe SMALL_ROWS
            spy.sql shouldBe listOf("SELECT * FROM t ORDER BY 1 ASC NULLS FIRST")
        }
    }

    @Test
    fun `C1 - hostile column names and types never reach any statement of the batched scan`() {
        val names = listOf("\"; DROP TABLE dp_append_t; --", "#1 COLLATE \"nocase\"", "') OR 1=1 --")
        val types = listOf("VARCHAR COLLATE evil", "INTEGER); DROP TABLE x; --", "VARCHAR")
        staging { staging ->
            staging.withConnection { connection ->
                val quoted = names.map { SqlIdentifiers.quote(it) }
                connection.createStatement().use {
                    it.execute("CREATE TABLE t (${quoted[0]} VARCHAR, ${quoted[1]} INTEGER, ${quoted[2]} VARCHAR)")
                    it.execute("INSERT INTO t VALUES ('b', 1, 'x'), ('a', 2, 'y'), ('a', 1, 'z')")
                }
                val spy = Spy(connection)
                val read = mutableListOf<String>()
                val hostile = names.zip(types) { name, type -> LakeAppendColumn(name, type, 0, 0) }
                Run(staging).scan(spy, hostile, listOf(LakeOrderKey(1, binaryText = true), LakeOrderKey(2))) { rows ->
                    (1..3).map { rows.metaData.getColumnLabel(it) } shouldBe names
                    while (rows.next()) read += rows.getString(names[2])
                }
                read shouldBe listOf("z", "y", "x")
                spy.sql.size shouldBeGreaterThan 10
                (names + types.take(2) + listOf("evil", "nocase", "OR 1=1", "dp_append_t", "); DROP")).forEach { text ->
                    withClue(text) { spy.sql.filter { text.lowercase() in it.lowercase() }.shouldBeEmpty() }
                }
            }
        }
    }

    // ------------------------------------------------------------ harness

    private fun staging(
        memory: Long = MIB * 256,
        reservation: Long = memory * FACTOR,
        block: suspend (DuckDbStaging) -> Unit,
    ) = withStaging(scratch, memory, reservation, block)

    private fun withSmallTable(
        refuseFullSort: Boolean = true,
        block: (DuckDbStaging, Spy) -> Unit,
    ) = staging { staging ->
        staging.withConnection { connection ->
            smallTable(connection, SMALL_ROWS)
            block(staging, Spy(connection, refuseFullSort))
            orderTables(connection) shouldBe 0
        }
    }
}

private data class Row(
    val rowId: Int?,
    val label: String?,
    val note: String?,
    val metric: Double?,
)

/** Code-point order: UTF-8's unsigned byte order. */
private val CODE_POINTS = Comparator<String> { a, b -> java.util.Arrays.compareUnsigned(a.toByteArray(), b.toByteArray()) }

/** Iceberg's order over (label, metric, note): nulls first, text by code points, `-0.0` before `+0.0`, `NaN` last. */
private val icebergOrder: Comparator<Row> =
    compareBy<Row, String?>(nullsFirst(CODE_POINTS)) { it.label }
        .thenBy(nullsFirst(Comparator<Double> { a, b -> a.compareTo(b) })) { it.metric }
        .thenBy(nullsFirst(CODE_POINTS)) { it.note }

private val p256 = text(2, 256)

/** Every label with every metric and note, shuffled, beside the pair whose second key disagrees with its first. */
private fun compositeRows(): List<Row> {
    val p64 = text(1, 64)
    val p4352 = text(3, 4_352)
    val named = listOf(Row(11, p256 + "z", "x", 1.0), Row(11, p256 + "a", "x", 2.0), Row(null, p256, "x", 1.0))
    val labels =
        listOf(null, "", "B", "a", "A", "b", p64, p64 + "b", p64 + "B", p256, p256 + "\u0000", p256 + "a", p256 + "z") +
            listOf(p256.dropLast(1) + "é", p256 + "é", p256 + "\uFFFD", p256 + "𐐷", p4352 + "b", p4352 + "a", p4352)
    val metrics = listOf(null, -0.0, 0.0, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY, Double.NaN, -1.5, 2.0)
    val notes = listOf(null, "x", "X", p256 + "n", p256 + "N", p256 + "n\u0000")
    val rowIds = listOf(11, 11, null, 7)
    var n = 0
    val crossed =
        labels.flatMap { l -> metrics.flatMap { m -> notes.flatMap { t -> List(2) { Row(rowIds[n++ % rowIds.size], l, t, m) } } } }
    return named + crossed.shuffled(Random(SEED))
}

private fun emptyCursorSpillClassifiedAtConsumerBoundary(scratch: Path) =
    withStaging(scratch) { staging ->
        val cols = columns("RowID" to "INTEGER", "amount" to "DECIMAL")
        val order = listOf(LakeOrderKey(1))
        staging.withConnection { connection ->
            connection.createStatement().use { it.execute("CREATE TABLE t (\"RowID\" INTEGER, amount DECIMAL(10, 2))") }
            val spy = Spy(connection)
            spy.beforeNext = { if ("WHERE FALSE" in it) throw SQLException(SPILL_LIMIT) }
            var consumed = 0
            var seenAtConsumer: StagingScratchLimitException? = null
            var seenCursor: ResultSet? = null
            val thrown =
                shouldThrow<StagingScratchLimitException> {
                    Run(staging).scan(spy, cols, order) { cursor ->
                        consumed++
                        seenCursor = cursor
                        cursor.metaData.getColumnLabel(1) shouldBe "RowID"
                        cursor.metaData.getPrecision(2) shouldBe 10
                        val err = shouldThrow<StagingScratchLimitException> { cursor.next() }
                        seenAtConsumer = err
                        throw err
                    }
                }
            consumed shouldBe 1
            thrown shouldBeSameInstanceAs seenAtConsumer
            thrown.code shouldBe SCRATCH_CODE
            requireNotNull(seenCursor).isClosed shouldBe true
            spy.batches().shouldBeEmpty()
            spy.drops() shouldBe 4
            orderTables(connection) shouldBe 0
        }
        usable(staging)
    }

private fun emptyCursorPreLatchedCancellation(scratch: Path) =
    withStaging(scratch) { staging ->
        val cols = columns("RowID" to "INTEGER", "amount" to "DECIMAL")
        val order = listOf(LakeOrderKey(1))
        staging.withConnection { connection ->
            connection.createStatement().use { it.execute("CREATE TABLE t (\"RowID\" INTEGER, amount DECIMAL(10, 2))") }
            val spy = Spy(connection)
            val run = Run(staging)
            var consumed = 0
            val failure =
                shouldThrow<ExecutionAbortedException> {
                    run.scan(spy, cols, order) { cursor ->
                        consumed++
                        run.registry.cancel(staging.executionId, AbortReason.CANCELLED) shouldBe true
                        val err = shouldThrow<ExecutionAbortedException> { cursor.next() }
                        err.reason shouldBe AbortReason.CANCELLED
                        throw err
                    }
                }
            failure.reason shouldBe AbortReason.CANCELLED
            consumed shouldBe 1
            run.registry.registeredFor(staging.executionId) shouldBe 0
            spy.drops() shouldBe 4
            orderTables(connection) shouldBe 0
        }
        usable(staging)
    }

private fun emptyCursorInFlightCancellation(scratch: Path) =
    withStaging(scratch) { staging ->
        val cols = columns("RowID" to "INTEGER", "amount" to "DECIMAL")
        val order = listOf(LakeOrderKey(1))
        staging.withConnection { connection ->
            connection.createStatement().use { it.execute("CREATE TABLE t (\"RowID\" INTEGER, amount DECIMAL(10, 2))") }
            val spy = Spy(connection)
            val entered = CountDownLatch(1)
            spy.beforeNext = { sql ->
                if ("WHERE FALSE" in sql) {
                    entered.countDown()
                    if (spy.cancelled.await(CANCEL_WAIT_SECONDS, TimeUnit.SECONDS)) throw SQLException("INTERRUPT Error: Interrupted!")
                }
            }
            val run = Run(staging)
            var consumed = 0
            val canceller =
                thread {
                    entered.await(CANCEL_WAIT_SECONDS, TimeUnit.SECONDS) shouldBe true
                    run.registry.registeredFor(staging.executionId) shouldBe 1
                    run.registry.cancel(staging.executionId, AbortReason.CANCELLED) shouldBe true
                }
            val failure =
                shouldThrow<ExecutionAbortedException> {
                    run.scan(spy, cols, order) {
                        consumed++
                        it.next()
                    }
                }
            canceller.join()
            failure.reason shouldBe AbortReason.CANCELLED
            consumed shouldBe 1
            withClue("the live empty-cursor driver statement was cancelled") { spy.cancels.get() shouldBeGreaterThan 0 }
            run.registry.registeredFor(staging.executionId) shouldBe 0
            spy.drops() shouldBe 4
            orderTables(connection) shouldBe 0
        }
        usable(staging)
    }

private fun withStaging(
    scratch: Path,
    memory: Long = MIB * 256,
    reservation: Long = memory * FACTOR,
    block: suspend (DuckDbStaging) -> Unit,
) {
    val factory = DuckDbStagingFactory(DuckDbStagingProperties(scratch, memory, FACTOR.toInt(), MIB * 1024 * 20))
    (factory.create(UUID.randomUUID(), reservation) as DuckDbStaging).use { runBlocking { block(it) } }
    factory.budget.reservedBytes shouldBe 0L
}

/** The production input over one connection: its statement holder, the registry and the scratch check. */
private class Run(
    private val staging: DuckDbStaging,
) {
    val registry = InMemoryCancellationRegistry()

    fun scan(
        spy: Spy,
        columns: List<LakeAppendColumn>,
        orderBy: List<LakeOrderKey>,
        consume: (ResultSet) -> Unit,
    ) {
        val handle = registry.register(staging.executionId)
        runBlocking {
            val job = coroutineContext.job
            SwitchingStatement(spy.connection, TIMEOUT_SECONDS).use { holder ->
                handle.withStatement(NODE, holder) {
                    val input =
                        LakeNodeWriteback.StableInput(
                            holder,
                            "t",
                            columns,
                            { handle.abortReason?.let { throw ExecutionAbortedException(it) } },
                            staging::classifyEngineFailure,
                            LakeNodeWriteback.scratchCheck(staging),
                        ) { action -> runBlocking(job) { handle.whileExecuting(NODE, holder, action) } }
                    input.scan(orderBy, consume)
                }
            }
            handle.registeredStatements(NODE) shouldBe 0
        }
    }
}

/** A real connection whose statements are recorded and can be made to fail or block at a chosen text. */
private class Spy(
    private val real: Connection,
    private val refuseFullSort: Boolean = true,
) {
    val sql = CopyOnWriteArrayList<String>()
    val cancels = AtomicInteger()
    val cancelled = CountDownLatch(1)
    private val live = AtomicInteger()
    val mostLive = AtomicInteger()
    var beforeExecute: (String) -> Unit = {}
    var afterExecute: (String) -> Unit = {}
    var beforeNext: (String) -> Unit = {}

    val connection: Connection =
        proxy(Connection::class.java) { method, args ->
            if (method.name == "createStatement") statement(real.createStatement()) else invoke(method, real, args)
        }

    fun batches(): List<Pair<Long, Long>> =
        sql.mapNotNull { text -> BATCH.find(text)?.let { it.groupValues[1].toLong() to it.groupValues[2].toLong() } }

    fun drops(): Int = sql.count { it.startsWith(DROP) }

    private fun statement(delegate: Statement): Statement {
        mostLive.accumulateAndGet(live.incrementAndGet(), ::maxOf)
        var open = true
        return proxy(Statement::class.java) { method, args ->
            when {
                method.name.startsWith("execute") -> {
                    val text = args[0] as String
                    sql += text
                    if (refuseFullSort && text.startsWith("SELECT * FROM t ORDER BY")) throw SQLException(MEMORY_LIMIT)
                    beforeExecute(text)
                    val result = invoke(method, delegate, args)
                    afterExecute(text)
                    if (result is ResultSet) rows(text, result) else result
                }

                method.name == "cancel" -> {
                    cancels.incrementAndGet()
                    cancelled.countDown()
                    invoke(method, delegate, args)
                }

                else -> {
                    if (method.name == "close" && open) {
                        open = false
                        live.decrementAndGet()
                    }
                    invoke(method, delegate, args)
                }
            }
        }
    }

    private fun rows(
        text: String,
        delegate: ResultSet,
    ): ResultSet =
        proxy(ResultSet::class.java) { method, args ->
            if (method.name == "next") beforeNext(text)
            invoke(method, delegate, args)
        }
}

/** `t (k, s)` in descending key order; the texts share everything but their last characters. */
private fun smallTable(
    connection: Connection,
    rows: Int,
    width: Int = 300,
) = connection.createStatement().use {
    it.execute("CREATE TABLE t AS SELECT ($rows - i)::INTEGER AS k, repeat('x', $width) || ($rows - i) AS s FROM range($rows) r(i)")
}

/** `t` from `SELECT [select] FROM range([rows])`, its one parameter bound to [text], a few rows at a time. */
private fun load(
    connection: Connection,
    rows: Int,
    select: String,
    text: String,
) {
    connection.createStatement().use { it.execute("CREATE TABLE t (k BIGINT, s VARCHAR)") }
    connection.prepareStatement("INSERT INTO t SELECT $select FROM range(?, ?)").use { insert ->
        for (from in 0 until rows step LOAD_ROWS) {
            insert.setString(1, text)
            insert.setLong(2, from.toLong())
            insert.setLong(3, minOf(rows, from + LOAD_ROWS).toLong())
            insert.execute()
        }
    }
    connection.createStatement().use { it.execute("CHECKPOINT") }
}

private fun orderTables(connection: Connection): Int =
    connection.createStatement().use { statement ->
        statement.executeQuery("SELECT count(*) FROM duckdb_tables() WHERE temporary AND table_name LIKE 'dp_ord_%'").use {
            it.next()
            it.getInt(1)
        }
    }

private suspend fun usable(staging: DuckDbStaging) {
    staging.withQuery("SELECT 42") { rows ->
        rows.next()
        rows.getInt(1)
    } shouldBe 42
}

private fun context(staging: DuckDbStaging): NodeExecutionContext =
    NodeExecutionContext(
        staging.executionId,
        staging,
        InMemoryCancellationRegistry().register(staging.executionId),
        RunContext.of(emptyMap()),
        WarningSink(),
        resultTtlSeconds = 300,
        renderBudgetChars = 100_000,
        stagingMaxMemoryMb = 256,
        tempdbDialect = Dialect.DUCKDB,
        userId = UUID.randomUUID(),
        rootExecutionId = staging.executionId,
        workspaceId = UUID.randomUUID(),
    )

private fun session(publish: (LakeAppendInput) -> Long): LakeAppendSession =
    object : LakeAppendSession {
        override val datasourceName = "managed"
        override val deadline: Instant = Instant.now().plusSeconds(300)

        override fun initialize(
            connection: Connection,
            statements: LakeStatementExecution,
        ) = Unit

        override fun readCompleted() = Unit

        override fun append(
            target: NodeOutput.Datasource,
            input: LakeAppendInput,
            checkActive: () -> Unit,
        ): Long = publish(input)

        override fun failed(code: String?) = Unit

        override fun close() = Unit
    }

private const val MIB = 1_048_576L
private const val FACTOR = 10L
private const val SEED = 1306L
private const val NODE = "append"
private const val TIMEOUT_SECONDS = 120
private const val CANCEL_WAIT_SECONDS = 15L
private const val PARALLEL_ROWS = 250_000L
private const val SMALL_ROWS = 600
private const val LOAD_ROWS = 128
private const val OVERSIZE = 12_582_912
private const val BATCH_BYTES = 8 * MIB
private const val SCRATCH_CODE = "pipeline.staging.scratch_limit_exceeded"
private const val DROP = "DROP TABLE IF EXISTS temp.main.\"dp_ord_"

/** 320 characters the engine cannot compress away, different in every row. */
private const val RANDOM_TEXT =
    "md5(i::VARCHAR) || md5('a' || i) || md5('b' || i) || md5('c' || i) || md5('d' || i) || " +
        "md5('e' || i) || md5('f' || i) || md5('g' || i) || md5('h' || i) || md5('j' || i)"
private const val MEMORY_LIMIT = "Out of Memory Error: could not allocate block of size 256.0 KiB (1023.8 MiB/1.0 GiB used)"
private const val SPILL_LIMIT =
    "Out of Memory Error: failed to offload data block of size 256.0 KiB (1.0 MiB/1.0 MiB used). " +
        "This limit was set by the 'max_temp_directory_size' setting."
private val BATCH = Regex("""WHERE ord >= (\d+) AND ord < (\d+)\)""")
private val SMALL = columns("k" to "INTEGER", "s" to "VARCHAR")

private fun columns(vararg columns: Pair<String, String>) = columns.map { (name, type) -> LakeAppendColumn(name, type, 0, 0) }

/** Lower-case text that never repeats: the engine stores it about as large as it is. */
private fun text(
    seed: Long,
    length: Int,
): String = Random(seed).let { random -> String(CharArray(length) { 'a' + random.nextInt(26) }) }

private fun <T> proxy(
    type: Class<T>,
    answer: (Method, Array<Any?>) -> Any?,
): T = type.cast(Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args -> answer(method, args ?: emptyArray()) })

private fun invoke(
    method: Method,
    target: Any,
    args: Array<Any?>,
): Any? =
    try {
        method.invoke(target, *args)
    } catch (e: InvocationTargetException) {
        throw e.targetException
    }
