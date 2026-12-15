package co.datapipelines.application.admission

import co.datapipelines.datasources.pooling.ConnectionPool
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLTimeoutException
import java.sql.Statement
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/** The remaining deadline ran out before the next writer step could start. */
internal class WriterDeadlineExceededException : SQLTimeoutException("writer operation deadline exceeded")

/**
 * The resources one supervised writer operation holds: its single leased [Connection], the pool that
 * connection must be discarded from, and the statement currently on the wire.
 *
 * Ownership moves under [lock]: a lease that arrives after expiry is discarded instead of used, and a
 * connection handed to another owner ([detach]) is never touched by a later expiry.
 */
internal class WriterOperation(
    private val budget: OperationBudget,
) {
    private val lock = Any()
    private var expired = false
    private var pool: ConnectionPool? = null
    private var connection: Connection? = null
    private var statement: Statement? = null
    private var priorNetworkTimeoutMs = 0

    /** True once the driver's commit was entered: from here on the writer MAY hold a durable outcome. */
    @Volatile
    var commitEntered: Boolean = false
        private set

    @Volatile
    var detached: Boolean = false
        private set

    fun remainingMs(): Long = budget.remainingMs()

    fun requireBudget() {
        if (synchronized(lock) { expired } || budget.expired) throw WriterDeadlineExceededException()
    }

    /** Leases the operation's only connection from [from]. */
    fun lease(from: ConnectionPool): Connection {
        requireBudget()
        val leased = from.leaseConnection()
        val accepted =
            synchronized(lock) {
                if (!expired) {
                    pool = from
                    connection = leased
                }
                !expired
            }
        if (!accepted || budget.expired) {
            if (accepted) release(leased, healthy = false) else from.discard(leased)
            throw WriterDeadlineExceededException()
        }
        priorNetworkTimeoutMs = leased.networkTimeout
        return leased
    }

    /** Takes responsibility for a connection another operation already verified and detached. */
    fun adopt(
        conn: Connection,
        from: ConnectionPool,
    ) {
        priorNetworkTimeoutMs = conn.networkTimeout
        synchronized(lock) {
            pool = from
            connection = conn
        }
    }

    /** Drops any remaining ownership without touching the connection; its transaction closes it. */
    fun disown() {
        synchronized(lock) { connection = null }
    }

    /** Returns a healthy connection to its pool with its network timeout restored; discards any other. */
    fun release(
        conn: Connection,
        healthy: Boolean,
    ) {
        val owner =
            synchronized(lock) {
                if (connection !== conn) return
                connection = null
                pool
            }
        val restored = healthy && runCatching { conn.setNetworkTimeout(DIRECT, priorNetworkTimeoutMs) }.isSuccess
        if (restored) runCatching { conn.close() } else owner?.discard(conn)
    }

    /** Gives up ownership of [conn] so it can outlive this operation; fails if the deadline already claimed it. */
    fun detach(conn: Connection) {
        conn.setNetworkTimeout(DIRECT, priorNetworkTimeoutMs)
        synchronized(lock) {
            if (expired || connection !== conn) throw WriterDeadlineExceededException()
            connection = null
            detached = true
        }
    }

    /** Bounds the current transaction's lock waits and statements by the remaining budget. */
    fun applyLocalTimeouts(conn: Connection) {
        val remaining = remainingMs()
        query(conn, WriterStatements.SET_LOCAL_TIMEOUTS_SQL, {
            setString(1, "${OperationBudget.lockTimeoutMs(remaining)}ms")
            setString(2, "${OperationBudget.statementTimeoutMs(remaining)}ms")
        }) { }
    }

    /** Runs one read of [sql] bounded by the remaining budget and registered for cancellation. */
    fun <T> query(
        conn: Connection,
        sql: String,
        bind: PreparedStatement.() -> Unit = {},
        read: (ResultSet) -> T,
    ): T {
        requireBudget()
        val remaining = remainingMs().coerceAtLeast(1L)
        conn.setNetworkTimeout(DIRECT, remaining.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        return conn.prepareStatement(sql).use { stmt ->
            stmt.queryTimeout = OperationBudget.queryTimeoutSeconds(remaining)
            stmt.bind()
            track(stmt)
            try {
                stmt.executeQuery().use(read)
            } finally {
                synchronized(lock) { statement = null }
            }
        }
    }

    private fun track(stmt: Statement) {
        synchronized(lock) {
            if (expired) throw WriterDeadlineExceededException()
            statement = stmt
        }
    }

    /** Marks the commit boundary atomically with expiry: an expired operation never starts a commit. */
    fun enterCommit() {
        requireBudget()
        synchronized(lock) {
            if (expired) throw WriterDeadlineExceededException()
            commitEntered = true
        }
    }

    /** Ends the operation at its deadline: cancels the statement, aborts the connection and evicts it. */
    fun expire() {
        val (stmt, conn, owner) =
            synchronized(lock) {
                expired = true
                Triple(statement, connection, pool).also { connection = null }
            }
        if (conn == null) return
        CLEANUP_THREADS.execute {
            runCatching { stmt?.cancel() }
            runCatching { conn.abort(DIRECT) }
            runCatching { owner?.discard(conn) }
        }
    }

    private companion object {
        val DIRECT = Executor(Runnable::run)
        val CLEANUP_THREADS: ExecutorService = WriterOperationSupervisor.daemonPool("write-settlement-cleanup")
    }
}

/** Runs a whole writer operation, pool wait and verification included, inside one remaining-deadline budget. */
internal object WriterOperationSupervisor {
    private val WORKERS: ExecutorService = daemonPool("write-settlement")

    private val WATCHDOG: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "write-settlement-watchdog").apply { isDaemon = true }
        }

    /**
     * Runs [block] on a worker thread and waits at most the budget's remainder.
     *
     * @param onExpired the outcome once the deadline passes; its argument says whether a commit was entered.
     * @param onFailure the outcome for an exception [block] did not map; same argument.
     */
    fun <T> run(
        budget: OperationBudget,
        onExpired: (commitEntered: Boolean) -> T,
        onFailure: (commitEntered: Boolean) -> T,
        block: (WriterOperation) -> T,
    ): T {
        if (budget.expired) return onExpired(false)
        val operation = WriterOperation(budget)
        val workerScoped = WriterHoldScope.isWorkerThread()
        val future = WORKERS.submit<T> { WriterHoldScope.withWorkerScope(workerScoped) { block(operation) } }
        return try {
            future.get(budget.remainingMs().coerceAtLeast(1L), TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            operation.expire()
            settleExpired(operation, future, onExpired)
        } catch (_: InterruptedException) {
            operation.expire()
            try {
                settleExpired(operation, future, onExpired)
            } finally {
                Thread.currentThread().interrupt()
            }
        } catch (e: ExecutionException) {
            val late = e.cause is WriterDeadlineExceededException || budget.expired
            if (late) onExpired(operation.commitEntered) else onFailure(operation.commitEntered)
        }
    }

    /** A result that was already decided when the deadline fired is kept; otherwise the worker is interrupted. */
    private fun <T> settleExpired(
        operation: WriterOperation,
        future: Future<T>,
        onExpired: (Boolean) -> T,
    ): T {
        if (!future.isDone && !operation.detached) {
            future.cancel(true)
            return onExpired(operation.commitEntered)
        }
        return try {
            future.get()
        } catch (_: ExecutionException) {
            onExpired(operation.commitEntered)
        }
    }

    /**
     * Runs the settled write's span on [lease]'s connection under a watchdog: at the deadline the connection is
     * aborted and evicted, so a domain statement the span does not own cannot outlive the budget either.
     */
    fun <T> superviseSpan(
        operation: WriterOperation,
        lease: VerifiedWriterLease,
        block: () -> T,
    ): T {
        operation.adopt(lease.connection, lease.pool)
        val watchdog = WATCHDOG.schedule(operation::expire, operation.remainingMs().coerceAtLeast(0L), TimeUnit.MILLISECONDS)
        try {
            return block().also {
                operation.requireBudget()
                operation.detach(lease.connection)
            }
        } finally {
            watchdog.cancel(false)
            operation.disown()
        }
    }

    fun daemonPool(prefix: String): ExecutorService {
        val sequence = AtomicInteger()
        return Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "$prefix-${sequence.incrementAndGet()}").apply { isDaemon = true }
        }
    }
}
