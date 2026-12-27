package co.datapipelines.integration

import io.restassured.response.Response
import java.sql.Connection
import java.sql.DriverManager
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** One request and the server it is sent to, named as that server's connections are ([named]). */
internal class PeerRequest<out T>(
    val peer: String,
    val send: () -> T,
)

/** A request seen waiting: its server, its backend, its place in the queue, and the place it waited for (null: the holder). */
internal data class SeenWaiter(
    val peer: String,
    val pid: Int,
    val position: Int,
    val behind: Int?,
)

/** The answers in the order the requests queued, and what was seen of them before the holder let go. */
internal class QueuedRequests<T>(
    val results: List<T>,
    val seen: List<SeenWaiter>,
) {
    /** Which server's request waited, in the order they queued. */
    val peers: List<String> get() = seen.map { it.peer }
}

/** The same database for one server: every connection it opens carries [peer] as its application name. */
internal fun SharedE2e.SharedPostgresRef.named(peer: String): SharedE2e.SharedPostgresRef =
    copy(jdbcUrl = jdbcUrl + (if ('?' in jdbcUrl) "&" else "?") + "ApplicationName=" + peer)

/**
 * Orders requests of running applications by the primary's own locks (#1239). A holder takes a row; a request counts as queued
 * only when an independent autocommit connection sees exactly one backend of the server it was sent to that was not waiting
 * before, waiting for a lock of the holder or of a request ahead of it. Only then does the next step run. An application name
 * names a server and not a request, so while one is awaited the case sends that server nothing else; a second new waiter of the
 * same server fails the observation. No step waits on time, and every wait is bounded.
 */
internal class OauthLockWatch(
    private val database: SharedE2e.SharedPostgresRef,
    private val boundSeconds: Long = BOUND_SECONDS,
) {
    /** Holds what [lock] takes while [requests] queue behind it in order, then lets go. */
    fun <T> queued(
        lock: String,
        requests: List<PeerRequest<T>>,
    ): QueuedRequests<T> =
        line { line ->
            line.hold(lock)
            val running = requests.map { line.enter(it) }
            val seen = line.seen.toList()
            line.release()
            QueuedRequests(running.map { it.get(boundSeconds, TimeUnit.SECONDS) }, seen)
        }

    /** A queue whose steps the case orders itself. */
    fun <R> line(block: (Line) -> R): R =
        connect().use { holder ->
            holder.autoCommit = false
            Line(holder).use(block)
        }

    inner class Line(
        private val holder: Connection,
    ) : AutoCloseable {
        private val holderPid = pidOf(holder)

        /** Every request seen waiting, in the order it came to wait. */
        val seen = CopyOnWriteArrayList<SeenWaiter>()

        fun hold(lock: String) {
            holder.createStatement().use { it.execute(lock) }
        }

        /** Sends [request] and returns once its own backend waits for the holder or for a request ahead of it. */
        fun <T> enter(request: PeerRequest<T>): CompletableFuture<T> =
            connect().use { watch ->
                val before = waiting(watch, request.peer).keys
                CompletableFuture.supplyAsync(request.send).also { seen += await(watch, request.peer, before, it) }
            }

        fun release() = holder.commit()

        override fun close() = holder.rollback()

        private fun await(
            watch: Connection,
            peer: String,
            before: Set<Int>,
            request: CompletableFuture<*>,
        ): SeenWaiter {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(boundSeconds)
            while (true) {
                val fresh = waiting(watch, peer).filterKeys { it !in before }
                check(fresh.size <= 1) { "${fresh.size} new requests of $peer wait at once" }
                fresh.entries
                    .singleOrNull()
                    ?.let { (pid, blockers) -> placed(peer, pid, blockers) }
                    ?.let { return it }
                check(!request.isDone) { "the request to $peer finished before it waited: ${ending(request)}" }
                check(System.nanoTime() < deadline) { "the request to $peer was not seen waiting within $boundSeconds s" }
                Thread.sleep(POLL_MILLIS)
            }
        }

        private fun placed(
            peer: String,
            pid: Int,
            blockers: List<Int>,
        ): SeenWaiter? {
            val ahead = seen.lastOrNull { it.pid in blockers }
            return if (ahead == null && holderPid !in blockers) null else SeenWaiter(peer, pid, seen.size, ahead?.position)
        }
    }

    private fun ending(request: CompletableFuture<*>): String =
        runCatching { request.get() }.fold({ (it as? Response)?.statusLine ?: "answered" }, { it.toString() })

    /** The backends of [peer] that wait for a lock, each with the backends it waits for. */
    private fun waiting(
        watch: Connection,
        peer: String,
    ): Map<Int, List<Int>> =
        watch
            .prepareStatement(
                "SELECT pid, pg_blocking_pids(pid) FROM pg_stat_activity " +
                    "WHERE datname = current_database() AND application_name = ? AND wait_event_type = 'Lock'",
            ).use { statement ->
                statement.setString(1, peer)
                statement.executeQuery().use { rows ->
                    buildMap { while (rows.next()) put(rows.getInt(1), (rows.getArray(2).array as Array<*>).map { it as Int }) }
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
        const val BOUND_SECONDS = 30L
        const val POLL_MILLIS = 20L
    }
}
