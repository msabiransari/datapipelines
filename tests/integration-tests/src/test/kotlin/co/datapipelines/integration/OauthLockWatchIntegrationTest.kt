package co.datapipelines.integration

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.sql.Connection
import java.sql.DriverManager
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** What the observer of the race suites may and may not take for the request it waits for (#1239). */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OauthLockWatchIntegrationTest {
    private val database by lazy { SharedE2e.scratchDatabase("oauth_lock_watch_1239") }

    @Test
    fun `a stranger that waits for the same holder is never taken for the request`() {
        val finished = CountDownLatch(1)
        val failure =
            shouldThrow<IllegalStateException> {
                OauthLockWatch(database, SHORT_SECONDS).line { line ->
                    line.hold(BOTH)
                    withStranger(line) { line.enter(PeerRequest(ONE) { finished.await(WAIT_SECONDS, TimeUnit.SECONDS) }) }
                }
            }
        finished.countDown()
        failure.message shouldContain "$ONE was not seen waiting"
    }

    @Test
    fun `with a stranger waiting the request's own backend is returned, and the one behind it names it`() {
        val pids = List(2) { AtomicInteger() }
        OauthLockWatch(database).line { line ->
            line.hold(BOTH)
            withStranger(line) { stranger ->
                val first = line.enter(PeerRequest(ONE) { waitFor(ONE, SECOND, pids[0]) })
                val second = line.enter(PeerRequest(TWO) { waitFor(TWO, SECOND, pids[1]) })
                line.seen shouldContainExactly listOf(SeenWaiter(ONE, pids[0].get(), 0, null), SeenWaiter(TWO, pids[1].get(), 1, 0))
                line.seen.map { it.pid }.forEach { it shouldNotBe stranger }
                line.release()
                listOf(first, second).forEach { it.get(WAIT_SECONDS, TimeUnit.SECONDS) shouldBe true }
            }
        }
    }

    @Test
    fun `two new waiters of one server cannot be told apart and fail the observation`() {
        val failure =
            shouldThrow<IllegalStateException> {
                OauthLockWatch(database).line { line ->
                    line.hold(BOTH)
                    val sibling = CountDownLatch(1)
                    line.enter(
                        PeerRequest(ONE) {
                            // Neither waits for the holder, so only their number can end the observation.
                            connection(ONE).use { own ->
                                own.createStatement().use { it.execute("SELECT pg_advisory_lock(9)") }
                                val others = List(2) { CompletableFuture.supplyAsync { waitFor(ONE, "SELECT pg_advisory_lock(9)") } }
                                sibling.await(SHORT_SECONDS, TimeUnit.SECONDS)
                                own.createStatement().use { it.execute("SELECT pg_advisory_unlock(9)") }
                                others.all { it.get(WAIT_SECONDS, TimeUnit.SECONDS) }
                            }
                        },
                    )
                }
            }
        failure.message shouldContain "2 new requests of $ONE wait at once"
    }

    @Test
    fun `a request that ends without waiting is reported with its ending`() {
        val failure =
            shouldThrow<IllegalStateException> {
                OauthLockWatch(database).line { line ->
                    line.hold(BOTH)
                    line.enter(PeerRequest(ONE) { "done" })
                }
            }
        failure.message shouldContain "$ONE finished before it waited"
    }

    /** Runs [block] while a connection of nobody's waits for the first of the holder's locks, and gives it that backend. */
    private fun withStranger(
        line: OauthLockWatch.Line,
        block: (Int) -> Unit,
    ) {
        val pid = AtomicInteger()
        val stranger = CompletableFuture.supplyAsync { waitFor(STRANGER, FIRST, pid) }
        connection("watch").use { watch ->
            val waits = "SELECT count(*) FROM pg_stat_activity WHERE application_name = '$STRANGER' AND wait_event_type = 'Lock'"
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
            while (number(watch, waits) == 0) {
                check(System.nanoTime() < deadline) { "the stranger never waited" }
                Thread.sleep(POLL_MILLIS)
            }
        }
        try {
            block(pid.get())
        } finally {
            line.release()
            stranger.get(WAIT_SECONDS, TimeUnit.SECONDS)
        }
    }

    private fun waitFor(
        name: String,
        lock: String,
        pid: AtomicInteger = AtomicInteger(),
    ): Boolean =
        connection(name).use { own ->
            pid.set(number(own, "SELECT pg_backend_pid()"))
            own.createStatement().use { it.execute(lock) }
        }

    private fun number(
        connection: Connection,
        query: String,
    ): Int =
        connection.createStatement().use { statement ->
            statement.executeQuery(query).use {
                it.next()
                it.getInt(1)
            }
        }

    private fun connection(name: String): Connection =
        database.named(name).let { DriverManager.getConnection(it.jdbcUrl, it.username, it.password) }

    private companion object {
        const val ONE = "watch-one"
        const val TWO = "watch-two"
        const val STRANGER = "watch-stranger"
        const val FIRST = "SELECT pg_advisory_xact_lock(1)"
        const val SECOND = "SELECT pg_advisory_xact_lock(2)"
        const val BOTH = "SELECT pg_advisory_xact_lock(1), pg_advisory_xact_lock(2)"
        const val SHORT_SECONDS = 2L
        const val WAIT_SECONDS = 20L
        const val POLL_MILLIS = 20L
    }
}
