package co.datapipelines.lake.append

import co.datapipelines.lake.LakeMinio
import co.datapipelines.lake.LakeTestDuckDb
import co.datapipelines.lake.profiles.LakeProfile
import co.datapipelines.pipeline.LakeAppendInput
import org.apache.iceberg.Table
import java.nio.ByteBuffer
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * The lake tests' [AppendScratchPort] (#1265 R5): a plain in-memory DuckDB (the module's test runtime carries the
 * driver) set up as the web adapter's writer database is — ONE thread, insertion order preserved, UTC, the lake's one
 * secret `dp_lake` for this JVM's MinIO, and literal-name mode NEVER set (D-R2.1, TEMPORARY
 * (duckdb/duckdb-httpfs#560, #1271)): the open reads `s3_url_compatibility_mode` back and refuses unless it is `false`.
 * It runs the lake's DDL and `COPY` and hands the live `RETURN_STATS` cursor to the lake's decoder exactly as the web
 * adapter does; rows arrive through JDBC prepared inserts in feed order (the production appender is staging's
 * `TrustedScratchAppender`, proven in its own test and the ordered E2E).
 *
 * Seams for tests: [feedRow] returns the ordinal a fed row is stored under, after the writer counted it, or `null` to
 * drop it (G5 and the per-partition negative cases); [beforeCopy] runs before every `COPY` (a cancellation between
 * partitions). Every call is recorded. Named without the `Test` suffix so `verifyTestsExecuted` counts only real test
 * classes.
 */
internal class DuckDbTestAppendScratch(
    private val feedRow: (ordinal: Int, values: List<Any?>) -> Int? = { ordinal, _ -> ordinal },
    private val beforeCopy: (sql: String) -> Unit = {},
) : AppendScratchPort {
    val opened = AtomicInteger()
    val closed = AtomicInteger()
    val staged = CopyOnWriteArrayList<String>()
    val copies = CopyOnWriteArrayList<String>()
    val clears = AtomicInteger()

    override fun open(
        reservation: AutoCloseable,
        deadline: Instant,
    ): AppendScratchSession {
        opened.incrementAndGet()
        return Session(reservation)
    }

    /** A session over no reservation, for writer tests that own the session themselves. */
    fun session(): AppendScratchSession = open(AutoCloseable {}, Instant.now().plusSeconds(DEADLINE_SECONDS))

    private fun database(): LakeTestDuckDb =
        LakeTestDuckDb.open { connection ->
            val storage = LakeMinio.storage(bucket = "unused", create = false)
            connection.createStatement().use { st ->
                st.execute("SET TimeZone = 'UTC'")
                st.execute("SET threads = 1")
                st.execute("SET preserve_insertion_order = true")
                st.execute("INSTALL httpfs")
                st.execute("LOAD httpfs")
                // Test-only credentials of this JVM's MinIO; production binds them through LakeStagingStorage.
                st.execute(
                    "CREATE SECRET dp_lake (TYPE s3, KEY_ID '${quote(storage.accessKey)}', SECRET '${quote(storage.secretKey)}', " +
                        "REGION '${quote(storage.region)}', ENDPOINT '${quote(storage.endpoint.removePrefix("http://"))}', " +
                        "URL_STYLE 'path', USE_SSL false)",
                )
                // TEMPORARY (duckdb/duckdb-httpfs#560, #1271): literal-name mode stays off on the writer database.
                st.executeQuery("SELECT current_setting('s3_url_compatibility_mode')").use { rs ->
                    check(rs.next() && !rs.getBoolean(1)) { "the writer database has literal-name mode on" }
                }
            }
        }

    private inner class Session(
        private val reservation: AutoCloseable,
    ) : AppendScratchSession {
        private val state = Any()
        private var database: LakeTestDuckDb? = null
        private var inFlight = 0
        private var closing = false
        private val connection: Connection get() = (database ?: database().also { database = it }).connection

        override fun stage(
            createSql: String,
            feed: ((Int, List<Any?>) -> Unit) -> Unit,
        ) = withOperation {
            staged += createSql
            val c = connection
            c.createStatement().use { it.execute(createSql) }
            val columns =
                c.createStatement().use { st ->
                    st.executeQuery("SELECT * FROM staged_append LIMIT 0").use { it.metaData.columnCount }
                }
            val insert = "INSERT INTO staged_append VALUES (" + List(columns) { "?" }.joinToString(", ") + ")"
            c.prepareStatement(insert).use { ps ->
                var pending = 0
                feed { ordinal, values ->
                    val storedAs = feedRow(ordinal, values)
                    if (storedAs != null) {
                        ps.setInt(1, storedAs)
                        values.forEachIndexed { i, value -> bind(ps, i + 2, value) }
                        ps.addBatch()
                        if (++pending == BATCH) {
                            ps.executeBatch()
                            pending = 0
                        }
                    }
                }
                if (pending > 0) ps.executeBatch()
            }
        }

        override fun copy(
            sql: String,
            consume: (ResultSet) -> Unit,
        ) = withOperation {
            beforeCopy(sql)
            copies += sql
            connection.createStatement().use { st -> st.executeQuery(sql).use(consume) }
        }

        override fun clear() =
            withOperation(clearing = true) {
                clears.incrementAndGet()
                database?.connection?.createStatement()?.use { it.execute("DROP TABLE IF EXISTS staged_append") }
            }

        override fun close() {
            val finalize =
                synchronized(state) {
                    if (closing) return
                    closing = true
                    inFlight == 0
                }
            if (finalize) finishClose()
        }

        private inline fun withOperation(
            clearing: Boolean = false,
            body: () -> Unit,
        ) {
            synchronized(state) {
                if (closing && clearing) return
                check(!closing) { "the test append writer is closed" }
                inFlight++
            }
            try {
                body()
                synchronized(state) {
                    check(!closing || clearing) { "the test append writer is closed" }
                }
            } finally {
                val finalize =
                    synchronized(state) {
                        inFlight--
                        closing && inFlight == 0
                    }
                if (finalize) finishClose()
            }
        }

        private fun finishClose() {
            closed.incrementAndGet()
            try {
                database?.close()
            } finally {
                reservation.close()
            }
        }
    }

    private fun bind(
        ps: PreparedStatement,
        index: Int,
        value: Any?,
    ) {
        when (value) {
            is ByteBuffer -> ps.setBytes(index, ByteArray(value.remaining()).also { value.duplicate().get(it) })
            else -> ps.setObject(index, value)
        }
    }

    private fun quote(text: String?): String = requireNotNull(text).replace("'", "''")

    private companion object {
        const val BATCH = 1000
        const val DEADLINE_SECONDS = 300L
    }
}

/**
 * The writer tests' call: one [DuckDbTestAppendScratch] session opened for this write and closed after it (the
 * production writer never opens or closes a session; its caller does).
 */
@Suppress("LongParameterList")
internal fun ParquetAppendWriter.write(
    table: Table,
    input: LakeAppendInput,
    operationId: UUID,
    maxOpenPartitions: Int,
    profile: LakeProfile,
    checkActive: () -> Unit,
): WrittenAppend = DuckDbTestAppendScratch().session().use { write(table, input, operationId, maxOpenPartitions, profile, it, checkActive) }
