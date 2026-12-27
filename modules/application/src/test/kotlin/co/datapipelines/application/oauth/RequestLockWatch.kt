package co.datapipelines.application.oauth

import co.datapipelines.application.business.BusinessTestBed
import java.sql.Connection
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** One request, seen while it waited: its name, its backend and its place in the queue. */
internal data class SeenRequest(
    val name: String,
    val pid: Int,
    val position: Int,
)

/** The results of the requests in their order, and what the observer saw before the holder let go. */
internal class Queued<T>(
    val results: List<T>,
    val seen: List<SeenRequest>,
)

/**
 * Orders requests by the primary's own locks (#1239). A holder takes a row; each request runs with a connection name of its
 * own and is started only after an independent autocommit connection saw exactly the one before it wait for the holder, or for
 * a request ahead of it. Only then does the holder let go. No step waits on time, and every wait is bounded.
 */
internal class RequestLockWatch(
    private val bed: BusinessTestBed,
) {
    fun <T> queued(
        lock: String,
        requests: List<Pair<String, () -> T>>,
    ): Queued<T> =
        requireNotNull(bed.migrator.dataSource).connection.use { holder ->
            holder.autoCommit = false
            holder.createStatement().use { it.execute(lock) }
            val ahead = mutableListOf(pidOf(holder))
            val known = waiting().map { it.pid }.toSet()
            val running =
                requests.map { (name, request) ->
                    CompletableFuture.supplyAsync { bed.dataSource.labelled(name, request) }.also { future ->
                        ahead += await(name, future, ahead, known)
                    }
                }
            holder.commit()
            Queued(
                results = running.map { it.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) },
                seen = requests.mapIndexed { position, (name, _) -> SeenRequest(name, ahead[position + 1], position) },
            )
        }

    private class Waiter(
        val pid: Int,
        val name: String,
        val behind: List<Int>,
    )

    private fun await(
        name: String,
        request: CompletableFuture<*>,
        ahead: List<Int>,
        known: Set<Int>,
    ): Int {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS)
        while (true) {
            val fresh = waiting().filter { it.pid !in known && it.pid !in ahead }
            check(fresh.size <= 1) { "more than one new request waits: ${fresh.map { it.name }}" }
            fresh.singleOrNull()?.takeIf { it.name == name && it.behind.any(ahead::contains) }?.let { return it.pid }
            check(!request.isDone) { "$name finished before it waited" }
            check(System.nanoTime() < deadline) { "$name was not seen waiting within $TIMEOUT_SECONDS s" }
            Thread.sleep(POLL_MILLIS)
        }
    }

    /** Read on a new autocommit connection each time: inside a transaction this view never changes. */
    private fun waiting(): List<Waiter> =
        bed.observer.query(
            "SELECT pid, application_name, pg_blocking_pids(pid) AS behind FROM pg_stat_activity " +
                "WHERE datname = current_database() AND wait_event_type = 'Lock'",
        ) { rs, _ -> Waiter(rs.getInt("pid"), rs.getString("application_name"), (rs.getArray("behind").array as Array<*>).map { it as Int }) }

    private fun pidOf(connection: Connection): Int =
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT pg_backend_pid()").use {
                it.next()
                it.getInt(1)
            }
        }

    private companion object {
        const val TIMEOUT_SECONDS = 15L
        const val POLL_MILLIS = 20L
    }
}
