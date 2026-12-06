package co.datapipelines.datasources

import co.datapipelines.datasources.pooling.ConnectionPool
import co.datapipelines.persistence.FailureShape
import co.datapipelines.typesystem.Dialect
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.SqlTypeValue
import org.springframework.jdbc.core.StatementCreatorUtils
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The lease the parameter engine's selector runner reads through (parameter-engine record §2.5,
 * P31) — a sibling of [ConnectionLease.lease] for a caller that may have to ABANDON its statement.
 *
 * [ConnectionLease.lease] is block-shaped: the connection lives exactly as long as the block, and
 * the block's thread is the only one that can end it. The selector runner runs each statement on a
 * worker thread and awaits it under the evaluate's deadline; when the deadline fires, the AWAITING
 * side must be able to stop the statement and make sure its connection never serves another
 * borrower, without waiting for a driver that may not listen. So [open] hands back a
 * [LeasedStatement] — the prepared statement on its leased connection — whose [LeasedStatement.abandon]
 * is that discard handle, callable from any thread.
 *
 * The same discipline as [SqlProbe], in the same order:
 *
 *  1. **The gate first.** [SqlStatementClassifier] admits exactly one `SELECT`/`WITH` before
 *     anything is leased — datasources.md §7D's read-only gate; a refusal is
 *     [SqlProbeRefusalException] and nothing ran.
 *  2. **One transaction, one database** ([ConnectionLease.refuseInsideMetadataTransaction]).
 *  3. **The lease**, translated exactly like [ConnectionLease.lease]: a refused or failed lease is
 *     [DatasourceUnreachableException].
 *  4. **The statement**: `queryTimeout` = the datasource's `query_timeout_seconds`, clamped to the
 *     caller's ceiling (the record's §6.2 — `selector-query-timeout-seconds`); `maxRows` and
 *     `fetchSize` = the caller's row budget; the positional values bound through Spring's
 *     [StatementCreatorUtils], the binder every other statement path here uses — except an [IdentityBind], set as
 *     text directly so the binder's TRACE line never prints it (#1135 r3 F3).
 *
 * #1135 r4 F3: a statement that binds an [IdentityBind] runs every JDBC call — prepare, bind, execute, close, abandon —
 * inside [IdentityStatementScope], so the application's log boundary refuses the driver's and the pool's own diagnostics
 * for its duration; and on H2 it is refused before it binds when the database writes a driver trace
 * ([refuseTracedIdentity]), because H2 writes that trace to its own file or standard output, past every logger.
 *
 * [LeasedStatement.query] then classifies a failure the way the probe does: a connection-family
 * `SQLException` is [DatasourceUnreachableException], a statement timeout
 * [SqlProbeTimeoutException], anything else the database said [SqlProbeExecutionException].
 * [ConnectionLease.lease] and [SqlProbe] are untouched: every other caller keeps its block.
 */
class ReadOnlyStatementLease(
    private val registry: DatasourceRegistry,
) {
    /**
     * Gates [sql], leases a connection for [datasource] (already visibility-gated by the caller),
     * and prepares [sql] with [bindValues] bound positionally, at most [maxRows] rows, and a
     * statement timeout of the datasource's own `query_timeout_seconds` clamped to
     * [timeoutCeilingSeconds]. The caller owns the answer: [LeasedStatement.close] on every path, or
     * [LeasedStatement.abandon] when it will not wait for it.
     *
     * @throws SqlProbeRefusalException the SQL is not a single read-only `SELECT`/`WITH` — nothing leased.
     * @throws DatasourceUnreachableException the pool could not hand out a connection.
     * @throws SqlProbeExecutionException the database refused to prepare the statement.
     */
    fun open(
        datasource: Datasource,
        sql: String,
        bindValues: List<Any?>,
        maxRows: Int,
        timeoutCeilingSeconds: Int,
    ): LeasedStatement {
        require(maxRows > 0) { "maxRows must be positive, was $maxRows" }
        require(timeoutCeilingSeconds > 0) { "timeoutCeilingSeconds must be positive, was $timeoutCeilingSeconds" }
        val statementText = SqlStatementClassifier.classify(sql, datasource.dialect)
        ConnectionLease.refuseInsideMetadataTransaction(datasource.name)
        val identity = bindValues.any { it is IdentityBind }
        val (pool, connection) = lease(datasource)
        return IdentityStatementScope.around(identity) {
            try {
                if (identity && datasource.dialect == Dialect.H2) refuseTracedIdentity(datasource, connection)
                val statement = prepare(connection, statementText, datasource, bindValues, maxRows, timeoutCeilingSeconds)
                LeasedStatement(datasource.name, pool, connection, statement, identity)
            } catch (e: SQLException) {
                runCatching { connection.close() }.onFailure { e.addSuppressed(it) }
                if (e.isConnectionFailure()) ConnectionLease.unreachable(datasource.name, e)
                throw SqlProbeExecutionException(datasource.name, e)
            }
        }
    }

    @Suppress("LongParameterList") // open()'s own inputs, handed down unchanged
    private fun prepare(
        connection: Connection,
        statementText: String,
        datasource: Datasource,
        bindValues: List<Any?>,
        maxRows: Int,
        timeoutCeilingSeconds: Int,
    ): PreparedStatement {
        val statement = connection.prepareStatement(statementText)
        try {
            statement.queryTimeout = effectiveTimeoutSeconds(datasource, timeoutCeilingSeconds)
            statement.fetchSize = maxRows
            statement.maxRows = maxRows
            bindValues.forEachIndexed { index, value -> bind(statement, index + 1, value) }
        } catch (e: SQLException) {
            // #336 D2: the statement's close refusal is secondary evidence on the primary
            // setup failure — never discarded, never replacing it.
            runCatching { statement.close() }.onFailure { e.addSuppressed(it) }
            throw e
        }
        return statement
    }

    /**
     * #1135 r4 F3 — H2 writes its driver trace itself, past every logger: `TRACE_LEVEL_SYSTEM_OUT` to standard output,
     * `TRACE_LEVEL_FILE` to a persistent database's `.trace.db` file (an in-memory database has no trace file). At its
     * debug level the trace carries every bound value; at its error level — the FILE default, 1 — it carries each error's
     * text, and a conversion error quotes the value it could not convert. No log boundary can withhold an identity there,
     * so an identity-bearing statement is refused before anything is prepared or bound, with SQLState `0A000` (a feature
     * this database's configuration cannot support), unless the database writes no trace: in memory or
     * `TRACE_LEVEL_FILE=0`, and `TRACE_LEVEL_SYSTEM_OUT` 0 (its default).
     *
     * The levels are not readable over SQL on H2 2.3 (`INFORMATION_SCHEMA.SETTINGS` lists neither) and are not persistent:
     * they are what the registered URL sets when the pool's admin bootstrap opens the database
     * ([co.datapipelines.datasources.pooling.H2InProcessPool]; a restricted session cannot set them — H2 refuses the `SET`
     * with 90040, through the URL or a `properties.jdbc` key alike), so they are read from [Datasource.jdbcUrl]. Whether the
     * database is persistent is read from `DATABASE_PATH()` on the leased connection; a connection that cannot answer
     * counts as persistent.
     */
    private fun refuseTracedIdentity(
        datasource: Datasource,
        connection: Connection,
    ) {
        val levels = H2TraceLevels.of(datasource.jdbcUrl)
        val persistent =
            runCatching {
                connection.createStatement().use { statement ->
                    statement.executeQuery(H2_PATH_QUERY).use { rows -> !rows.next() || rows.getString(1) != null }
                }
            }.getOrDefault(true)
        if (levels.systemOut == 0 && (!persistent || levels.file == 0)) return
        LOG.warn("event=datasource.identity_statement_refused reason=driver_trace dialect=H2 datasource={}", datasource.name)
        throw SQLException(H2_TRACED_MESSAGE, TRACED_SQL_STATE)
    }

    /**
     * One positional value. An [IdentityBind] is set as text directly (#1135 r3 F3): the JDBC call Spring's binder makes
     * for a String at `TYPE_UNKNOWN`, without the binder's TRACE line that prints the value; everything else rides
     * [StatementCreatorUtils] as before.
     */
    private fun bind(
        statement: PreparedStatement,
        position: Int,
        value: Any?,
    ) {
        if (value is IdentityBind) {
            statement.setString(position, value.value)
        } else {
            StatementCreatorUtils.setParameterValue(statement, position, SqlTypeValue.TYPE_UNKNOWN, jdbcForm(value))
        }
    }

    /** The pool and one connection from it — a pool that cannot be built or leased from is unreachable, as in [ConnectionLease.lease]. */
    @Suppress("TooGenericExceptionCaught") // ConnectionLease.lease's two families, for the same reasons
    private fun lease(datasource: Datasource): Pair<ConnectionPool, Connection> =
        try {
            val pool = registry.poolFor(datasource)
            pool to pool.leaseConnection()
        } catch (e: SQLException) {
            ConnectionLease.unreachable(datasource.name, e)
        } catch (e: RuntimeException) {
            ConnectionLease.unreachable(datasource.name, e)
        }

    companion object {
        private val LOG = LoggerFactory.getLogger(ReadOnlyStatementLease::class.java)

        /** The database's path: null for an in-memory database, which writes no trace file. */
        private const val H2_PATH_QUERY = "SELECT DATABASE_PATH()"

        /** Feature not supported: the database's configuration, not the statement or the caller, is what refuses. */
        const val TRACED_SQL_STATE = "0A000"

        private const val H2_TRACED_MESSAGE =
            "This H2 database writes a driver trace (a persistent database without TRACE_LEVEL_FILE=0, or " +
                "TRACE_LEVEL_SYSTEM_OUT), so a statement that binds the end user's id is not run on it."

        /**
         * The statement timeout: the datasource's own `query_timeout_seconds` when it declares one,
         * never above [ceilingSeconds] (the record's §6.2 clamp); the ceiling itself when it declares none.
         */
        fun effectiveTimeoutSeconds(
            datasource: Datasource,
            ceilingSeconds: Int,
        ): Int = (datasource.queryTimeoutSeconds ?: ceilingSeconds).coerceIn(1, ceilingSeconds)
    }
}

/**
 * One prepared read-only statement on its leased connection — see [ReadOnlyStatementLease].
 *
 * Exactly ONE of two endings wins, decided by one compare-and-set: [close] (the statement finished
 * — the connection goes back to its pool) or [abandon] (the caller gave up on a statement that may
 * still be running — the connection is DISCARDED, never returned). They must exclude each other:
 * an [abandon] that ran after a normal [close] would `cancel()` a connection the pool may already
 * have handed to its next borrower — cancelling THAT borrower's statement — so an [abandon] that
 * loses the race does nothing, and a [close] that loses it closes the statement and returns
 * nothing. Both are idempotent and never throw.
 */
class LeasedStatement internal constructor(
    val datasourceName: String,
    private val pool: ConnectionPool,
    private val connection: Connection,
    private val statement: PreparedStatement,
    /** Whether the statement binds an [IdentityBind]: every ending then runs inside [IdentityStatementScope] (#1135 r4 F3). */
    private val identity: Boolean = false,
) : AutoCloseable {
    /** [OPEN] until the first of [close] / [abandon] claims it. */
    private val ending = AtomicInteger(OPEN)

    /** Whether [abandon] won — the connection was discarded, not returned. */
    val isAbandoned: Boolean get() = ending.get() == ABANDONED

    /**
     * Executes the statement and hands its result set to [read] (closed after), translating a
     * failure: a connection-family `SQLException` is [DatasourceUnreachableException], a statement
     * timeout (`SQLTimeoutException`, pgjdbc's `57014`) [SqlProbeTimeoutException] with the time the
     * statement ran, any other `SQLException` [SqlProbeExecutionException] with the bounded driver text.
     */
    fun <T> query(read: (ResultSet) -> T): T = IdentityStatementScope.around(identity) { execute(read) }

    private fun <T> execute(read: (ResultSet) -> T): T {
        val startedAt = System.nanoTime()
        return try {
            statement.executeQuery().use(read)
        } catch (e: SQLException) {
            // The timeout first, as SqlProbe classifies it: `SQLTimeoutException` is ALSO in the
            // connection family (a dead network surfaces as one), and a statement that outlived
            // its own timeout is not an unreachable database.
            when {
                e.isStatementTimeout() -> throw SqlProbeTimeoutException(datasourceName, wallMs(startedAt), null, e)
                e.isConnectionFailure() -> ConnectionLease.unreachable(datasourceName, e)
                else -> throw SqlProbeExecutionException(datasourceName, e)
            }
        }
    }

    /**
     * The discard handle (parameter-engine record §5.2 step 3): `Statement.cancel()` — best effort
     * by the JDBC contract, and a driver may ignore it — then [ConnectionPool.discard], so the
     * physical connection is closed now and never handed to another borrower, whether or not the
     * cancel landed. Callable from any thread while [query] still blocks on another; a no-op once
     * [close] has returned the connection (see the class KDoc).
     *
     * #336 D2: a cancel refusal is one WARN (class + SQLState, `datasources.md` §5.3) — evidence,
     * not a reason to skip the discard, which runs unconditionally.
     */
    @Suppress("TooGenericExceptionCaught") // a cleanup ending refuses in ANY shape; the WARN is the evidence (§5.3)
    fun abandon() = IdentityStatementScope.around(identity) { discard() }

    @Suppress("TooGenericExceptionCaught") // see abandon()
    private fun discard() {
        if (!ending.compareAndSet(OPEN, ABANDONED)) return
        try {
            statement.cancel()
            // A cleanup ending may refuse with ANY exception shape — drivers raise
            // RuntimeExceptions from close/cancel as readily as SQLExceptions (#336 D2) —
            // and the WARN is the evidence either way. Nothing propagates: the discard runs.
        } catch (e: Exception) {
            logCleanupFailure("statement_cancel", e)
        }
        pool.discard(connection)
    }

    /**
     * Closes the statement and — unless [abandon] claimed the connection first — returns the
     * connection to its pool.
     *
     * #336 D2: a close failure is one WARN per refused ending, and a connection whose `close()`
     * refused is **discarded, never returned to service** — a driver that refuses the close may
     * be holding session state the pool would hand to the next borrower. The pool's own
     * `discard` is the disposition (for Hikari, `evictConnection`; the interface default closes).
     */
    @Suppress("TooGenericExceptionCaught") // a cleanup ending refuses in ANY shape; the WARN is the evidence (§5.3)
    override fun close() = IdentityStatementScope.around(identity) { end() }

    @Suppress("TooGenericExceptionCaught") // see close()
    private fun end() {
        if (ending.compareAndSet(OPEN, CLOSED)) {
            try {
                statement.close()
            } catch (e: Exception) {
                logCleanupFailure("statement_close", e)
            }
            try {
                connection.close()
            } catch (e: Exception) {
                logCleanupFailure("connection_close", e)
                pool.discard(connection)
            }
        } else if (ending.get() == ABANDONED) {
            // The connection is the pool's no more; only the statement object is ours to release.
            try {
                statement.close()
            } catch (e: Exception) {
                logCleanupFailure("statement_close", e)
            }
        }
    }

    /** The one cleanup WARN per refused ending: class + SQLState, the datasource named, never a message. */
    private fun logCleanupFailure(
        operation: String,
        e: Exception,
    ) {
        LOG.warn(
            "event=datasource.lease_cleanup_failed datasource={} operation={} error={} sql_state={}",
            datasourceName,
            operation,
            FailureShape.cause(e),
            FailureShape.sqlState(e),
        )
    }

    private fun wallMs(startedAt: Long): Long = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)

    private companion object {
        val LOG = LoggerFactory.getLogger(LeasedStatement::class.java)
        const val OPEN = 0
        const val CLOSED = 1
        const val ABANDONED = 2
    }
}
