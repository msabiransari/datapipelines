package co.datapipelines.integration

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.sql.Connection
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Holds every transaction of [site] that wrote a configuration event at its COMMIT, until [open]. A deferred trigger waits there
 * for an advisory lock that this test's own session has. The server is told to look for a client that is gone, so a child that is
 * killed at the barrier takes its transaction with it.
 */
internal class CommitBarrier(
    private val site: FleetInstallation,
) : AutoCloseable {
    private val target = site.database.database
    private val administrator = JdbcTemplate(DriverManagerDataSource(target.jdbcUrl, target.username, target.password))
    private val holder: Connection = checkNotNull(administrator.dataSource).connection

    init {
        val name = target.jdbcUrl.substringAfterLast('/')
        administrator.execute("""ALTER DATABASE "$name" SET client_connection_check_interval = '200ms'""")
        holder.createStatement().use { it.execute("SELECT pg_advisory_lock($LOCK)") }
        site.execute(
            """
            CREATE FUNCTION public.rollout_barrier() RETURNS trigger LANGUAGE plpgsql AS
            'BEGIN PERFORM set_config(''lock_timeout'', ''0'', true); PERFORM pg_advisory_xact_lock($LOCK); RETURN NULL; END'
            """.trimIndent(),
        )
        site.execute(
            "CREATE CONSTRAINT TRIGGER rollout_barrier AFTER INSERT ON public.system_config_audit DEFERRABLE INITIALLY DEFERRED " +
                "FOR EACH ROW EXECUTE FUNCTION public.rollout_barrier()",
        )
    }

    /** The backends that wait at the barrier now. */
    fun waiting(): List<Int> =
        administrator
            .queryForList(
                "SELECT a.pid FROM pg_locks l JOIN pg_stat_activity a ON a.pid = l.pid WHERE l.locktype = 'advisory' " +
                    "AND NOT l.granted AND a.datname = current_database() AND l.objid = $LOCK",
                Int::class.java,
            ).map { checkNotNull(it) }

    /** Waits until one transaction stands at its COMMIT, and returns its backend. */
    fun awaitOne(): Int {
        FleetServer.awaitTrue("one transaction at its commit", seconds = 120) { waiting().size == 1 }
        return waiting().single()
    }

    /** The other sessions that wait for a row, such as a competitor behind the singleton. */
    fun behind(): Int =
        requireNotNull(
            administrator.queryForObject(
                "SELECT count(DISTINCT a.pid) FROM pg_locks l JOIN pg_stat_activity a ON a.pid = l.pid WHERE NOT l.granted " +
                    "AND l.locktype IN ('transactionid', 'tuple') AND a.datname = current_database()",
                Int::class.java,
            ),
        )

    /** Waits until the server has given up [backend], whose client is gone. Its transaction is rolled back then. */
    fun awaitGone(backend: Int) =
        FleetServer.awaitTrue("the end of the abandoned transaction") {
            administrator.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE pid = ?", Int::class.java, backend) == 0
        }

    /** Lets everyone through from now on. */
    fun open() {
        if (!holder.isClosed) holder.close()
        site.execute("DROP TRIGGER IF EXISTS rollout_barrier ON public.system_config_audit")
    }

    override fun close() {
        open()
        site.execute("DROP FUNCTION IF EXISTS public.rollout_barrier()")
    }

    private companion object {
        const val LOCK = 1367
    }
}

/**
 * One child's way to the database of [site]. It forwards everything, except that a connection which wrote a configuration event
 * never hears that its COMMIT succeeded. The child stays before whatever it does after a commit.
 */
internal class LostCommitReply(
    site: FleetInstallation,
) : AutoCloseable {
    private val address =
        URI.create(
            site.database.database.jdbcUrl
                .removePrefix("jdbc:"),
        )
    private val listener = ServerSocket(0, BACKLOG, InetAddress.getLoopbackAddress())
    private val sockets: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
    private val withheld = CountDownLatch(1)

    /** What the child connects to. */
    val url: String = "jdbc:" + URI(address.scheme, null, "127.0.0.1", listener.localPort, address.path, null, null)

    init {
        thread(isDaemon = true, name = "lost-commit-reply") {
            quietly { while (true) relay(listener.accept()) }
        }
    }

    /** True once a reply to such a COMMIT arrived here and was kept. */
    val holds: Boolean get() = withheld.count == 0L

    fun awaitHeld() = FleetServer.awaitTrue("a withheld commit reply", seconds = 120) { holds }

    override fun close() {
        listener.close()
        sockets.forEach { it.close() }
    }

    private fun relay(client: Socket) {
        val server = Socket(address.host, address.port)
        sockets += listOf(client, server)
        val session = Session()
        thread(isDaemon = true, name = "lost-commit-questions") { pump(client, server, session::ask) }
        thread(isDaemon = true, name = "lost-commit-answers") { pump(server, client, session::answers) }
    }

    /** [pass] sees each chunk first and decides whether it goes on. */
    private fun pump(
        from: Socket,
        to: Socket,
        pass: (String) -> Boolean,
    ) = quietly {
        val buffer = ByteArray(BUFFER_BYTES)
        while (true) {
            val read = from.getInputStream().read(buffer)
            if (read < 0) break
            if (pass(String(buffer, 0, read, Charsets.ISO_8859_1))) to.getOutputStream().write(buffer, 0, read)
        }
        from.close()
        to.close()
    }

    /**
     * The answer names the COMMIT and the question may not: a connection that committed before sends its prepared statement alone,
     * and a starting server commits on its pool before it touches the configuration.
     */
    private inner class Session {
        @Volatile private var recorded = false

        @Volatile private var held = false

        fun ask(chunk: String): Boolean {
            if (EVENT in chunk) recorded = true
            return true
        }

        fun answers(chunk: String): Boolean {
            if (recorded && COMMIT in chunk) {
                held = true
                withheld.countDown()
            }
            return !held
        }
    }

    private fun quietly(work: () -> Unit) {
        try {
            work()
        } catch (_: IOException) {
            // The child, the database or this relay is gone, which ends the session alone.
        }
    }

    private companion object {
        const val BACKLOG = 50
        const val BUFFER_BYTES = 8192
        const val EVENT = "INSERT INTO public.system_config_audit"
        const val COMMIT = "COMMIT"
    }
}

/**
 * This test's own place in the queue for the singleton. Taken behind a winner that stands at its COMMIT and before a competitor
 * starts, it keeps the competitor out from the end of the winner until [release], so nobody changes the head while it is read.
 */
internal class SingletonGate(
    private val site: FleetInstallation,
) : AutoCloseable {
    private val session: Connection =
        checkNotNull(site.migrator.dataSource).connection.apply { autoCommit = false }
    private val taken =
        CompletableFuture.runAsync {
            session.createStatement().use { it.execute("SELECT 1 FROM public.system_config_state FOR UPDATE") }
        }

    /** Waits until [others] sessions, this one with them, wait for the singleton. */
    fun awaitQueued(
        barrier: CommitBarrier,
        others: Int,
    ) = FleetServer.awaitTrue("$others in the queue for the singleton", seconds = 120) { barrier.behind() == others }

    fun awaitTaken() {
        taken.get(WAIT_SECONDS, TimeUnit.SECONDS)
    }

    fun release() {
        awaitTaken()
        session.rollback()
        session.close()
    }

    override fun close() = session.close()

    private companion object {
        const val WAIT_SECONDS = 60L
    }
}

/** Which side of its COMMIT a winner dies on. */
internal enum class CommitEdge { BEFORE, AFTER }

/**
 * Ends a child at one [edge] of its COMMIT and gives [inspect] the installation as an independent connection finds it then, before
 * anyone else may touch the head. [winner] starts the child on the given address of the database. [competitor] starts once the
 * winner stands at its COMMIT, [late] once the competitor waits, and both are let go when [inspect] is done. It returns what
 * [competitor] did.
 */
internal fun <T> FleetInstallation.endAtCommit(
    edge: CommitEdge,
    winner: (url: String) -> DoomedChild,
    competitor: () -> T,
    waits: Boolean,
    late: (() -> Unit)? = null,
    inspect: () -> Unit,
): T {
    val before = CommandInstallation(UpgradeInstallation(database)).durable()
    LostCommitReply(this).use { reply ->
        CommitBarrier(this).use { barrier ->
            winner(if (edge == CommitEdge.AFTER) reply.url else database.database.jdbcUrl).use { child ->
                val backend = barrier.awaitOne()
                check(CommandInstallation(UpgradeInstallation(database)).durable() == before) { "a tentative row is visible" }
                return behindTheGate({ gate -> gate.lineUpRivals(barrier, competitor, waits, late) }) { gate ->
                    if (edge == CommitEdge.BEFORE) {
                        child.kill()
                        barrier.awaitGone(backend)
                    }
                    barrier.open()
                    if (edge == CommitEdge.AFTER) reply.awaitHeld()
                    gate.awaitTaken()
                    check(!child.wentOn()) { "the child went past its commit" }
                    inspect()
                    if (edge == CommitEdge.AFTER) child.kill()
                }
            }
        }
    }
}

/** Keeps the head still from the moment the winner is through, or dead, until [work] is done with it. */
private fun <T> FleetInstallation.behindTheGate(
    lineUp: (SingletonGate) -> T,
    work: (SingletonGate) -> Unit,
): T =
    SingletonGate(this).use { gate ->
        val rival = lineUp(gate)
        work(gate)
        gate.release()
        rival
    }

/** Lines the others up behind the winner, this gate first, so none of them moves the head before it is inspected. */
private fun <T> SingletonGate.lineUpRivals(
    barrier: CommitBarrier,
    competitor: () -> T,
    waits: Boolean,
    late: (() -> Unit)?,
): T {
    awaitQueued(barrier, 1)
    val rival = competitor()
    if (waits) awaitQueued(barrier, 2)
    if (late != null) {
        late()
        awaitQueued(barrier, 3)
    }
    return rival
}

/** A child that the test ends. [wentOn] is true once it did what only follows a commit. */
internal class DoomedChild(
    private val child: AutoCloseable,
    private val end: () -> Unit,
    val wentOn: () -> Boolean,
) : AutoCloseable {
    fun kill() = end()

    override fun close() = child.close()

    companion object {
        /** A starting server publishes and opens its port only after its commit. */
        fun of(server: FleetServer) = DoomedChild(server, server::kill) { server.listening }

        /** A command prints its receipt only after its commit. */
        fun of(command: ConfigurationBootProcess) = DoomedChild(command, command::kill) { "operation_id" in command.logs() }
    }
}
