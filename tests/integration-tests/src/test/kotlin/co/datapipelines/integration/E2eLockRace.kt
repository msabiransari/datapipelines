package co.datapipelines.integration

import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * A deterministic two-transaction lock race on real PostgreSQL (#1237 r2 C6).
 *
 * A "holder" transaction takes [holdThenRace]'s `firstLock`; the racer runs on another thread
 * until PostgreSQL reports it waiting on a lock the holder owns (`pg_blocking_pids`, polled from a
 * fresh connection so the view is never a frozen snapshot); only then does the holder ask for
 * `secondLock` and commit. Two transactions that take the same two locks in opposite orders
 * deadlock here every time (SQLSTATE 40P01); the same order never does. No step waits on time.
 */
object E2eLockRace {
    data class Outcome(
        /** Null when the holder obtained its second lock; otherwise the failure, with its SQLSTATE. */
        val secondLockFailure: String?,
        /** Null when the racer completed; otherwise its failure, with its SQLSTATE. */
        val racerFailure: String?,
    )

    private const val TIMEOUT_SECONDS = 30L
    private const val POLL_MILLIS = 25L

    fun holdThenRace(
        jdbcUrl: String,
        username: String,
        password: String,
        firstLock: String,
        secondLock: String,
        waitingOnTable: String,
        racer: () -> Unit,
    ): Outcome =
        DriverManager.getConnection(jdbcUrl, username, password).use { holder ->
            holder.autoCommit = false
            holder.createStatement().use { it.execute("SET LOCAL lock_timeout = '20s'") }
            holder.createStatement().use { it.executeQuery(firstLock).close() }
            val holderPid = backendPid(holder)
            val executor = Executors.newSingleThreadExecutor()
            try {
                val racing = executor.submit<Throwable?> { runCatching(racer).exceptionOrNull() }
                awaitBlockedBy(jdbcUrl, username, password, holderPid, waitingOnTable, racing)
                val secondFailure = runCatching { holder.createStatement().use { it.executeQuery(secondLock).close() } }.exceptionOrNull()
                if (secondFailure == null) holder.commit() else holder.rollback()
                val racerFailure = racing.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                Outcome(secondFailure?.let(::describe), racerFailure?.let(::describe))
            } finally {
                executor.shutdownNow()
            }
        }

    private fun backendPid(connection: Connection): Int =
        connection.createStatement().use { s ->
            s.executeQuery("SELECT pg_backend_pid()").use { rs ->
                rs.next()
                rs.getInt(1)
            }
        }

    private fun awaitBlockedBy(
        jdbcUrl: String,
        username: String,
        password: String,
        holderPid: Int,
        table: String,
        racing: Future<Throwable?>,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS)
        while (System.nanoTime() < deadline) {
            if (racing.isDone) {
                val early = runCatching { racing.get() }.getOrElse { (it as? ExecutionException)?.cause ?: it }
                error("the racer finished before it waited on $table: ${early?.let(::describe) ?: "completed"}")
            }
            if (blockedWaiters(jdbcUrl, username, password, holderPid, table) > 0) return
            Thread.sleep(POLL_MILLIS)
        }
        error("no session waited on a $table lock held by pid $holderPid within $TIMEOUT_SECONDS s")
    }

    private fun blockedWaiters(
        jdbcUrl: String,
        username: String,
        password: String,
        holderPid: Int,
        table: String,
    ): Int =
        DriverManager.getConnection(jdbcUrl, username, password).use { c ->
            c
                .prepareStatement(
                    "SELECT COUNT(*) FROM pg_stat_activity " +
                        "WHERE wait_event_type = 'Lock' AND ? = ANY(pg_blocking_pids(pid)) AND query ILIKE ?",
                ).use { ps ->
                    ps.setInt(1, holderPid)
                    ps.setString(2, "%$table%")
                    ps.executeQuery().use { rs ->
                        rs.next()
                        rs.getInt(1)
                    }
                }
        }

    private fun describe(failure: Throwable): String {
        val sqlState =
            generateSequence(failure) { it.cause }
                .filterIsInstance<SQLException>()
                .firstNotNullOfOrNull { it.sqlState }
        return "${sqlState ?: "no-sqlstate"} ${failure.javaClass.simpleName}: ${failure.message}"
    }
}
