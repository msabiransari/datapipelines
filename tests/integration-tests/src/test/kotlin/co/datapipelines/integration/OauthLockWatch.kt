package co.datapipelines.integration

import io.restassured.response.Response
import java.sql.Connection
import java.sql.DriverManager
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Orders two requests of running applications by the primary's own locks (#1239): a holder takes a row, each request is
 * started only after an independent autocommit connection sees the one before it waiting for a lock (`pg_blocking_pids`),
 * and only then does the holder let go. No step waits on time, and every wait is bounded.
 */
internal class OauthLockWatch(
    private val database: SharedE2e.SharedPostgresRef,
) {
    /** Holds what [lock] takes while [requests] queue up behind it in order, runs [last] and commits; returns their results. */
    fun <T> queued(
        lock: String,
        requests: List<() -> T>,
        last: (Connection) -> Unit = {},
    ): List<T> =
        connect().use { holder ->
            holder.autoCommit = false
            holder.createStatement().use { it.execute(lock) }
            val pid = pidOf(holder)
            val running =
                requests.mapIndexed { position, request ->
                    CompletableFuture.supplyAsync(request).also { awaitWaiting(pid, position + 1, it) }
                }
            last(holder)
            holder.commit()
            running.map { it.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) }
        }

    /** Waits until [count] sessions wait, directly or through one another, for something session [holder] has. */
    fun awaitWaiting(
        holder: Int,
        count: Int,
        request: CompletableFuture<*>? = null,
    ) = await("$count sessions behind $holder", request) { waitingBehind(it, holder) >= count }

    /** Waits until [request] makes a session of this database wait for a lock an open, idle transaction holds. */
    fun awaitBlocked(request: CompletableFuture<*>) =
        await("a session waiting for a paused transaction", request) { watch ->
            watch.createStatement().use { statement ->
                statement.executeQuery(PAUSED_BLOCKER).use { it.next() }
            }
        }

    private fun await(
        what: String,
        request: CompletableFuture<*>?,
        seen: (Connection) -> Boolean,
    ) = connect().use { watch ->
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS)
        while (!seen(watch)) {
            check(request?.isDone != true) { "a request finished before it waited ($what): ${request?.let(::ending)}" }
            check(System.nanoTime() < deadline) { "never seen within $TIMEOUT_SECONDS s: $what" }
            Thread.sleep(POLL_MILLIS)
        }
    }

    private fun ending(request: CompletableFuture<*>): String =
        runCatching { request.get() }.fold({ (it as? Response)?.statusLine ?: "answered" }, { it.toString() })

    private fun waitingBehind(
        watch: Connection,
        holder: Int,
    ): Int =
        watch
            .prepareStatement(
                "WITH RECURSIVE behind(pid) AS (SELECT CAST(? AS integer) UNION SELECT a.pid FROM pg_stat_activity a " +
                    "JOIN behind b ON b.pid = ANY(pg_blocking_pids(a.pid)) WHERE a.wait_event_type = 'Lock') " +
                    "SELECT count(*) - 1 FROM behind",
            ).use { statement ->
                statement.setInt(1, holder)
                statement.executeQuery().use {
                    it.next()
                    it.getInt(1)
                }
            }

    private fun pidOf(connection: Connection): Int =
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT pg_backend_pid()").use {
                it.next()
                it.getInt(1)
            }
        }

    /** The server's own administrator: any other login is not shown what a session of another login waits for. */
    private fun connect(): Connection = DriverManager.getConnection(database.jdbcUrl, database.username, database.password)

    private companion object {
        const val TIMEOUT_SECONDS = 30L
        const val POLL_MILLIS = 20L
        const val PAUSED_BLOCKER =
            "SELECT 1 FROM pg_stat_activity waiting JOIN pg_stat_activity holding ON holding.pid = ANY(pg_blocking_pids(waiting.pid)) " +
                "WHERE waiting.datname = current_database() AND waiting.wait_event_type = 'Lock' " +
                "AND holding.state = 'idle in transaction'"
    }
}
