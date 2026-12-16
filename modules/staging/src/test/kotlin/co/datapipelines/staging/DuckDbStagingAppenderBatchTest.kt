package co.datapipelines.staging

import co.datapipelines.typesystem.ColumnSchema
import co.datapipelines.typesystem.Dialect
import co.datapipelines.typesystem.LogicalType
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.duckdb.DuckDBConnection
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Statement
import java.util.UUID

/**
 * Multi-chunk appender verification, concurrent-writer MVCC isolation, caller-transaction
 * preservation, rollback-failure safety, and end-to-end lost-row cleanup tests (#1281).
 */
class DuckDbStagingAppenderBatchTest {
    @TempDir
    lateinit var scratch: Path

    @Test
    fun `exact 2048-row chunk boundary stages through both stage and stageRows`() {
        openStaging(insertBatchSize = CHUNK_SIZE).use { staging ->
            SourceDb().use { src ->
                src.exec("CREATE TABLE src_exact (id BIGINT)")
                src.exec("INSERT INTO src_exact SELECT X FROM SYSTEM_RANGE(0, ${CHUNK_SIZE - 1})")
                val fromCursor =
                    runBlocking {
                        staging.stage(
                            src.query("""SELECT id AS "id" FROM src_exact ORDER BY id"""),
                            "stg_exact_chunk",
                            Dialect.H2,
                        )
                    }
                fromCursor.rowsStaged shouldBe CHUNK_SIZE.toLong()
            }
            runBlocking { staging.stats() }.totalRows shouldBe CHUNK_SIZE.toLong()
            readIds(staging, "stg_exact_chunk") shouldBe (0L until CHUNK_SIZE.toLong()).toList()

            val fromRows =
                runBlocking {
                    staging.stageRows("stg_rows_exact", ID_COLUMNS, idRowSequence(CHUNK_SIZE))
                }
            fromRows.rowsStaged shouldBe CHUNK_SIZE.toLong()
            runBlocking { staging.stats() }.totalRows shouldBe (CHUNK_SIZE * 2).toLong()
            readIds(staging, "stg_rows_exact") shouldBe (0L until CHUNK_SIZE.toLong()).toList()
        }
    }

    @Test
    fun `chunk boundary plus one stages 2049 rows in a single batch`() {
        openStaging(insertBatchSize = CHUNK_PLUS_ONE).use { staging ->
            val result = runBlocking { staging.stageRows("stg_2049", ID_COLUMNS, idRowSequence(CHUNK_PLUS_ONE)) }
            result.rowsStaged shouldBe CHUNK_PLUS_ONE.toLong()
            runBlocking { staging.stats() }.totalRows shouldBe CHUNK_PLUS_ONE.toLong()
            readIds(staging, "stg_2049") shouldBe (0L until CHUNK_PLUS_ONE.toLong()).toList()
        }
    }

    @Test
    fun `single-batch multi-chunk stages 5000 rows through one appender instance`() {
        val observer = RecordingBatchObserver()
        openStaging(insertBatchSize = SINGLE_MULTI_CHUNK_ROWS).use { staging ->
            val result =
                runBlocking {
                    staging.stageRows("stg_5000", ID_COLUMNS, idRowSequence(SINGLE_MULTI_CHUNK_ROWS), observer)
                }
            result.rowsStaged shouldBe SINGLE_MULTI_CHUNK_ROWS.toLong()
            runBlocking { staging.stats() }.totalRows shouldBe SINGLE_MULTI_CHUNK_ROWS.toLong()
            observer.batches shouldBe listOf(SINGLE_MULTI_CHUNK_ROWS to SINGLE_MULTI_CHUNK_ROWS.toLong())
            readIds(staging, "stg_5000") shouldBe (0L until SINGLE_MULTI_CHUNK_ROWS.toLong()).toList()
            staging.readFromStaging { c -> scalarLong(c, """SELECT count(DISTINCT "id") FROM "stg_5000"""") } shouldBe
                SINGLE_MULTI_CHUNK_ROWS.toLong()
        }
    }

    @Test
    fun `multi-batch accumulation stages 6000 rows across 2500, 2500, and 1000-row batches`() {
        val observer = RecordingBatchObserver()
        openStaging(insertBatchSize = MULTI_BATCH_SIZE).use { staging ->
            val result =
                runBlocking {
                    staging.stageRows("stg_6000", ID_COLUMNS, idRowSequence(MULTI_BATCH_TOTAL_ROWS), observer)
                }
            result.rowsStaged shouldBe MULTI_BATCH_TOTAL_ROWS.toLong()
            runBlocking { staging.stats() }.totalRows shouldBe MULTI_BATCH_TOTAL_ROWS.toLong()
            observer.batches shouldBe
                listOf(
                    MULTI_BATCH_SIZE to MULTI_BATCH_SIZE.toLong(),
                    MULTI_BATCH_SIZE to (MULTI_BATCH_SIZE * 2).toLong(),
                    (MULTI_BATCH_TOTAL_ROWS - MULTI_BATCH_SIZE * 2) to MULTI_BATCH_TOTAL_ROWS.toLong(),
                )
            readIds(staging, "stg_6000") shouldBe (0L until MULTI_BATCH_TOTAL_ROWS.toLong()).toList()
        }
    }

    @Test
    fun `empty source with 2048-row batch size succeeds and leaves an empty table`() {
        openStaging(insertBatchSize = CHUNK_SIZE).use { staging ->
            val result = runBlocking { staging.stageRows("stg_empty", ID_COLUMNS, emptySequence()) }
            result.rowsStaged shouldBe 0L
            val stats = runBlocking { staging.stats() }
            stats.tableCount shouldBe 1
            stats.totalRows shouldBe 0L
            staging.readFromStaging { c -> scalarLong(c, """SELECT count(*) FROM "stg_empty"""") } shouldBe 0L
        }
    }

    @Test
    fun `quote-bearing table name stages a 2048-row multi-chunk batch into one table`() {
        val hostileName = "stg\"; DROP TABLE x; --"
        openStaging(insertBatchSize = CHUNK_SIZE).use { staging ->
            val result = runBlocking { staging.stageRows(hostileName, ID_COLUMNS, idRowSequence(CHUNK_SIZE)) }
            result.rowsStaged shouldBe CHUNK_SIZE.toLong()
            val stats = runBlocking { staging.stats() }
            stats.tableCount shouldBe 1
            stats.totalRows shouldBe CHUNK_SIZE.toLong()
            staging.readFromStaging { c ->
                scalarLong(c, "SELECT count(*) FROM ${StagingIdentifiers.quote(hostileName)}")
            } shouldBe CHUNK_SIZE.toLong()
        }
    }

    @Test
    fun `concurrent second writer insert between counts does not skew appendBatch delta`() {
        openDuckPair("mvcc_ok.duckdb").use { pair ->
            pair.c2.autoCommit shouldBe true
            pair.c1.exec("""CREATE TABLE "t" ("id" BIGINT)""")
            pair.c1.exec("""INSERT INTO "t" VALUES (-1)""")

            val wrapped =
                InterceptingConnection(
                    delegate = pair.c1,
                    targetSql = """SELECT count(*) FROM "t"""",
                    afterFirstCount = { pair.c2.exec("""INSERT INTO "t" VALUES (-2)""") },
                )

            DuckDbStagingSql.appendBatch(wrapped, "t", idBinders("t"), idRows(CHUNK_SIZE))
            wrapped.autoCommit shouldBe true
            scalarLong(pair.c1, """SELECT count(*) FROM "t"""") shouldBe (CHUNK_SIZE + 2).toLong()
            scalarLong(pair.c2, """SELECT count(*) FROM "t"""") shouldBe (CHUNK_SIZE + 2).toLong()
        }
    }

    @Test
    fun `concurrent second writer does not mask a genuine shortfall on the batch connection`() {
        openDuckPair("mvcc_shortfall.duckdb").use { pair ->
            pair.c2.autoCommit shouldBe true
            pair.c1.exec("""CREATE TABLE "t" ("id" BIGINT)""")
            pair.c1.exec("""INSERT INTO "t" VALUES (-1)""")

            val wrapped =
                InterceptingConnection(
                    delegate = pair.c1,
                    targetSql = """SELECT count(*) FROM "t"""",
                    afterFirstCount = { pair.c2.exec("""INSERT INTO "t" VALUES (-3)""") },
                    beforeSecondCount = { pair.c1.exec("""DELETE FROM "t" WHERE "id" = 0""") },
                )

            val thrown =
                shouldThrow<IllegalStateException> {
                    DuckDbStagingSql.appendBatch(wrapped, "t", idBinders("t"), idRows(CHUNK_SIZE))
                }
            thrown.message shouldBe "the DuckDB appender stored ${CHUNK_SIZE - 1} of $CHUNK_SIZE rows into staged table 't'"
            pair.c1.autoCommit shouldBe true
            scalarLong(pair.c1, """SELECT count(*) FROM "t"""") shouldBe 2L
            scalarLong(pair.c2, """SELECT count(*) FROM "t"""") shouldBe 2L
            scalarLong(pair.c2, """SELECT count(*) FROM "t" WHERE "id" = -3""") shouldBe 1L
        }
    }

    @Test
    fun `rollback failure suppresses rollback exception, skips setAutoCommit true, and discards batch on close`() {
        val dbPath = scratch.resolve("rollback_refusal.duckdb")
        val c1 = DriverManager.getConnection("jdbc:duckdb:$dbPath")
        val c2 = c1.unwrap(DuckDBConnection::class.java).duplicate()
        c2.use {
            c1.exec("""CREATE TABLE "t_rb" ("id" BIGINT)""")
            val wrapped =
                InterceptingConnection(
                    delegate = c1,
                    targetSql = """SELECT count(*) FROM "t_rb"""",
                    beforeSecondCount = { c1.exec("""DELETE FROM "t_rb" WHERE "id" = 0""") },
                    rollbackFailure = SQLException("simulated rollback failure"),
                )

            val thrown =
                shouldThrow<IllegalStateException> {
                    DuckDbStagingSql.appendBatch(wrapped, "t_rb", idBinders("t_rb"), idRows(CHUNK_SIZE))
                }
            thrown.message shouldBe "the DuckDB appender stored ${CHUNK_SIZE - 1} of $CHUNK_SIZE rows into staged table 't_rb'"
            thrown.suppressed.map { it.message } shouldContain "simulated rollback failure"
            wrapped.commitsInManualMode shouldBe 0
            wrapped.autoCommitResetsInManualMode shouldBe 0
            c1.autoCommit shouldBe false

            c1.close()
            scalarLong(c2, """SELECT count(*) FROM "t_rb"""") shouldBe 0L
        }
    }

    @Test
    fun `autoCommit reset failure after successful rollback is suppressed without masking primary error`() {
        openDuckPair("reset_failure.duckdb").use { pair ->
            pair.c1.exec("""CREATE TABLE "t_reset" ("id" BIGINT)""")
            val wrapped =
                InterceptingConnection(
                    delegate = pair.c1,
                    targetSql = """SELECT count(*) FROM "t_reset"""",
                    beforeSecondCount = { pair.c1.exec("""DELETE FROM "t_reset" WHERE "id" = 0""") },
                    autoCommitResetFailure = SQLException("simulated autoCommit reset failure"),
                )

            val thrown =
                shouldThrow<IllegalStateException> {
                    DuckDbStagingSql.appendBatch(wrapped, "t_reset", idBinders("t_reset"), idRows(CHUNK_SIZE))
                }
            thrown.message shouldBe "the DuckDB appender stored ${CHUNK_SIZE - 1} of $CHUNK_SIZE rows into staged table 't_reset'"
            thrown.suppressed.map { it.message } shouldContain "simulated autoCommit reset failure"
            scalarLong(pair.c2, """SELECT count(*) FROM "t_reset"""") shouldBe 0L
        }
    }

    @Test
    fun `caller-owned manual transaction is preserved on success and failure`() {
        openDuckPair("manual_tx.duckdb").use { pair ->
            pair.c1.exec("""CREATE TABLE "t_manual" ("id" BIGINT)""")
            pair.c1.exec("""CREATE TABLE "t_manual_fail" ("id" BIGINT)""")

            pair.c1.autoCommit = false
            pair.c1.exec("""INSERT INTO "t_manual" VALUES (-100)""")
            DuckDbStagingSql.appendBatch(pair.c1, "t_manual", idBinders("t_manual"), idRows(CHUNK_SIZE))
            pair.c1.autoCommit shouldBe false
            scalarLong(pair.c2, """SELECT count(*) FROM "t_manual"""") shouldBe 0L
            pair.c1.commit()
            scalarLong(pair.c2, """SELECT count(*) FROM "t_manual"""") shouldBe (CHUNK_SIZE + 1).toLong()

            pair.c1.exec("""INSERT INTO "t_manual_fail" VALUES (-200)""")
            val wrapped =
                InterceptingConnection(
                    delegate = pair.c1,
                    targetSql = """SELECT count(*) FROM "t_manual_fail"""",
                    beforeSecondCount = { pair.c1.exec("""DELETE FROM "t_manual_fail" WHERE "id" = 0""") },
                )
            val thrown =
                shouldThrow<IllegalStateException> {
                    DuckDbStagingSql.appendBatch(wrapped, "t_manual_fail", idBinders("t_manual_fail"), idRows(CHUNK_SIZE))
                }
            thrown.message shouldBe
                "the DuckDB appender stored ${CHUNK_SIZE - 1} of $CHUNK_SIZE rows into staged table 't_manual_fail'"
            pair.c1.autoCommit shouldBe false
            scalarLong(pair.c1, """SELECT count(*) FROM "t_manual_fail" WHERE "id" = -200""") shouldBe 1L
            pair.c1.rollback()
            scalarLong(pair.c1, """SELECT count(*) FROM "t_manual_fail"""") shouldBe 0L
            scalarLong(pair.c2, """SELECT count(*) FROM "t_manual_fail"""") shouldBe 0L
        }
    }

    @Test
    fun `lost row fails end-to-end through stageRows and guardingPartialTable drops the partial table`() {
        val executionId = UUID.randomUUID()
        val props = duckProps(scratch, insertBatchSize = CHUNK_SIZE)
        val files = DuckDbStagingFiles(scratch, executionId)
        val budget = ScratchBudget(props.scratchCapacityBytes)
        val reservation = budget.reserve(executionId, props.defaultReservationBytes)
        val root = DriverManager.getConnection("jdbc:duckdb:${files.database}").unwrap(DuckDBConnection::class.java)
        val pool =
            DuckDbLeasePool(
                executionId = executionId,
                maxConnections = props.maxConnections,
                open = {
                    val realDuplicate = root.duplicate()
                    InterceptingConnection(
                        delegate = realDuplicate,
                        targetSql = """SELECT count(*) FROM "stg_lost"""",
                        beforeSecondCount = { realDuplicate.exec("""DELETE FROM "stg_lost" WHERE "id" = 0""") },
                    )
                },
                finalize = {
                    runCatching { root.close() }
                    files.delete()
                    reservation.release()
                },
            )

        DuckDbStaging(executionId, pool, props, files, reservation).use { staging ->
            val thrown =
                shouldThrow<IllegalStateException> {
                    runBlocking { staging.stageRows("stg_lost", ID_COLUMNS, idRowSequence(CHUNK_SIZE)) }
                }
            thrown.message shouldBe "the DuckDB appender stored ${CHUNK_SIZE - 1} of $CHUNK_SIZE rows into staged table 'stg_lost'"
            val stats = runBlocking { staging.stats() }
            stats.tableCount shouldBe 0
            stats.totalRows shouldBe 0L
        }
    }

    private fun openStaging(insertBatchSize: Int): DuckDbStaging =
        DuckDbStagingFactory(duckProps(scratch, insertBatchSize = insertBatchSize)).open()

    private fun openDuckPair(fileName: String): DuckPair {
        val c1 = DriverManager.getConnection("jdbc:duckdb:${scratch.resolve(fileName)}")
        val c2 = c1.unwrap(DuckDBConnection::class.java).duplicate()
        return DuckPair(c1, c2)
    }

    private fun readIds(
        staging: DuckDbStaging,
        tableName: String,
    ): List<Long> =
        staging.readFromStaging { c ->
            c.createStatement().use { st ->
                st.executeQuery("SELECT \"id\" FROM ${StagingIdentifiers.quote(tableName)} ORDER BY \"id\"").use { rs ->
                    buildList {
                        while (rs.next()) add(rs.getLong(1))
                    }
                }
            }
        }

    private fun idBinders(tableName: String): List<DuckDbValueBinder> = ID_COLUMNS.map { DuckDbValueBinder(tableName, it) }

    private fun idRows(count: Int): List<List<Any?>> = List(count) { listOf<Any?>(it.toLong()) }

    private fun idRowSequence(count: Int): Sequence<List<Any?>> = (0 until count).asSequence().map { listOf<Any?>(it.toLong()) }

    private fun Connection.exec(sql: String) {
        createStatement().use { it.execute(sql) }
    }

    private class DuckPair(
        val c1: Connection,
        val c2: Connection,
    ) : AutoCloseable {
        override fun close() {
            runCatching { c2.close() }
            c1.close()
        }
    }

    private class RecordingBatchObserver : StageObserver {
        val batches = mutableListOf<Pair<Int, Long>>()

        override fun batchWritten(
            rows: Int,
            rowsSoFar: Long,
        ) {
            batches += rows to rowsSoFar
        }
    }

    private class InterceptingConnection(
        private val delegate: Connection,
        private val targetSql: String,
        private val afterFirstCount: () -> Unit = {},
        private val beforeSecondCount: () -> Unit = {},
        private val rollbackFailure: SQLException? = null,
        private val autoCommitResetFailure: SQLException? = null,
    ) : Connection by delegate {
        private var countQueries = 0
        private var enteredManualMode = false
        var commitsInManualMode = 0
            private set
        var autoCommitResetsInManualMode = 0
            private set

        override fun setAutoCommit(autoCommit: Boolean) {
            if (!autoCommit) {
                enteredManualMode = true
                delegate.autoCommit = false
                return
            }
            if (enteredManualMode) {
                autoCommitResetsInManualMode++
                if (autoCommitResetFailure != null) throw autoCommitResetFailure
            }
            delegate.autoCommit = true
        }

        override fun commit() {
            if (enteredManualMode) commitsInManualMode++
            delegate.commit()
        }

        override fun rollback() {
            if (rollbackFailure != null) throw rollbackFailure
            delegate.rollback()
        }

        override fun createStatement(): Statement {
            val realStatement = delegate.createStatement()
            return object : Statement by realStatement {
                override fun executeQuery(sql: String): ResultSet {
                    if (sql != targetSql) return realStatement.executeQuery(sql)
                    countQueries++
                    if (countQueries == 2) beforeSecondCount()
                    val result = realStatement.executeQuery(sql)
                    if (countQueries == 1) afterFirstCount()
                    return result
                }
            }
        }
    }

    private companion object {
        const val CHUNK_SIZE = 2_048
        const val CHUNK_PLUS_ONE = 2_049
        const val SINGLE_MULTI_CHUNK_ROWS = 5_000
        const val MULTI_BATCH_SIZE = 2_500
        const val MULTI_BATCH_TOTAL_ROWS = 6_000
        val ID_COLUMNS = listOf(ColumnSchema("id", LogicalType.BIGINTEGER))
    }
}
