package co.datapipelines.application.oauth

import co.datapipelines.application.business.BusinessTestBed
import co.datapipelines.application.business.RecordingDataSource
import org.springframework.jdbc.core.JdbcTemplate
import java.sql.Connection
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/** One request, seen while it waited: its name, its backend, its place in the queue and the table its statement wanted. */
internal data class SeenRequest(
    val name: String,
    val pid: Int,
    val position: Int,
    val table: String,
    /** The name of the request it waited behind, or [RequestLockWatch.HOLDER]. */
    val behind: String,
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
    /** Where the holder's own connection comes from. */
    private val holders: DataSource,
    private val observer: JdbcTemplate,
    /** What the watched requests run on, which gives each of them the name of its connections. */
    private val requests: RecordingDataSource,
    /** Runs at the start of each poll for the named request, before the wait state is read; this helper's test orders a race. */
    private val beforeLook: (String) -> Unit = {},
) {
    constructor(bed: BusinessTestBed, beforeLook: (String) -> Unit = {}) :
        this(requireNotNull(bed.migrator.dataSource), bed.observer, bed.dataSource, beforeLook)

    fun <T> queued(
        lock: String,
        queue: List<Pair<String, () -> T>>,
    ): Queued<T> =
        line { line ->
            line.hold(lock)
            val running = queue.map { (name, request) -> line.enter(name, request) }
            line.release()
            Queued(running.map { it.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) }, line.seen)
        }

    /** A queue whose steps the case orders itself, also from inside one of its own requests. */
    fun <R> line(block: (Line) -> R): R =
        holders.connection.use { holder ->
            holder.autoCommit = false
            Line(holder).use(block)
        }

    inner class Line(
        private val holder: Connection,
    ) : AutoCloseable {
        private val ahead = CopyOnWriteArrayList(listOf(HOLDER to pidOf(holder)))
        private val known = waiting().map { it.pid }.toSet()

        /** Every request that was seen waiting, in the order it came to wait. */
        val seen = CopyOnWriteArrayList<SeenRequest>()

        fun hold(lock: String) {
            holder.createStatement().use { it.execute(lock) }
        }

        /** Starts [request] and returns once it waits behind the holder or a request ahead of it. */
        fun <T> enter(
            name: String,
            request: () -> T,
        ): CompletableFuture<T> =
            CompletableFuture.supplyAsync { requests.labelled(name, request) }.also { future ->
                val waiter = await(name, future)
                val behind = ahead.last { it.second in waiter.behind }.first
                seen += SeenRequest(name, waiter.pid, seen.size, waiter.table, behind)
                ahead += name to waiter.pid
            }

        fun release() = holder.commit()

        override fun close() = holder.rollback()

        private fun await(
            name: String,
            request: CompletableFuture<*>,
        ): Waiter {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS)
            while (true) {
                beforeLook(name)
                val waiters = waiting()
                // Read after the wait state (#1439): a request entered from inside another one is recorded before the outer one
                // can wait behind it, so a list read first can miss a waiter that this look already sees.
                val recorded = ahead.map { it.second }
                val fresh = waiters.filter { it.pid !in known && it.pid !in recorded }
                check(fresh.size <= 1) { "more than one new request waits: ${fresh.map { it.name }}" }
                fresh.singleOrNull()?.takeIf { it.name == name && it.behind.any(recorded::contains) }?.let { return it }
                check(!request.isDone) { "$name finished before it waited" }
                check(System.nanoTime() < deadline) { "$name was not seen waiting within $TIMEOUT_SECONDS s" }
                Thread.sleep(POLL_MILLIS)
            }
        }
    }

    private class Waiter(
        val pid: Int,
        val name: String,
        val table: String,
        val behind: List<Int>,
    )

    /** Read on a new autocommit connection each time: inside a transaction this view never changes. */
    private fun waiting(): List<Waiter> =
        observer.query(
            "SELECT pid, application_name, query, pg_blocking_pids(pid) AS behind FROM pg_stat_activity " +
                "WHERE datname = current_database() AND wait_event_type = 'Lock'",
        ) { rs, _ ->
            Waiter(
                pid = rs.getInt("pid"),
                name = rs.getString("application_name"),
                table = TABLE.find(rs.getString("query"))?.groupValues?.get(1) ?: "none",
                behind = (rs.getArray("behind").array as Array<*>).map { it as Int },
            )
        }

    private fun pidOf(connection: Connection): Int =
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT pg_backend_pid()").use {
                it.next()
                it.getInt(1)
            }
        }

    companion object {
        /** The connection of the case itself, which holds what the first request waits for. */
        const val HOLDER = "holder"
        private const val TIMEOUT_SECONDS = 15L
        private const val POLL_MILLIS = 20L
        private val TABLE = Regex("(?:FROM|INTO|UPDATE)\\s+([a-z_.]+)")
    }
}
