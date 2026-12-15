package co.datapipelines.application.transition

import co.datapipelines.application.SharedPostgres
import co.datapipelines.authorization.TransitionAction
import co.datapipelines.authorization.TransitionError
import co.datapipelines.authorization.TransitionOutcome
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.sql.DriverManager
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * #1286 D7: begin, finalization and exchange lock the command, then the fences in byte order, then the row. Each race
 * is forced: one side is held inside its transaction while `pg_stat_activity`, read on its own connection, shows the
 * other waiting for exactly that backend.
 */
internal object LockOrderScenarios {
    private const val WAIT_SECONDS = 20L
    private const val OBSERVE_SECONDS = 2L

    /** The worker finalizes a switch while the browser, having finalized it already, exchanges it. */
    fun completeRacingAFinalizer() {
        onCleanFixture { f ->
            f.eligibility.gatherUnavailable = true
            val pending = f.transitions.begin(f.switchCommand(), f.browser()).shouldBeInstanceOf<TransitionOutcome.Pending>()
            f.eligibility.gatherUnavailable = false
            val worker = Gate()
            val browser = Gate()
            val browserGathers = AtomicInteger()
            f.eligibility.onGather = {
                when (Thread.currentThread().name) {
                    "worker" -> worker.hold()
                    "browser" -> if (browserGathers.incrementAndGet() == 2) browser.hold()
                }
            }
            DriverManager
                .getConnection(
                    SharedPostgres.postgres.jdbcUrl,
                    SharedPostgres.postgres.username,
                    SharedPostgres.postgres.password,
                ).use {
                    val tick = onThread("worker") { f.runtime.tick() }
                    worker.awaitHeld()
                    val complete = onThread("browser") { f.transitions.complete(pending.transitionId, proofOf(f, pending)) }
                    browser.awaitHeld()
                    it.autoCommit = false
                    val holder =
                        it.createStatement().executeQuery("SELECT pg_backend_pid() FROM (SELECT 1 FROM write_fences FOR UPDATE) x").run {
                            next()
                            getInt(1)
                        }
                    worker.release()
                    val workerPid = awaitBlockedBy(holder)
                    browser.release()
                    awaitBlockedBy(workerPid)
                    it.rollback()
                    complete.value().shouldBeInstanceOf<TransitionOutcome.Completed>().credentialExchange shouldBe true
                    tick.value().failed shouldBe 0
                }
            f.issuance.grants shouldHaveSize 1
        }
    }

    /** A logout that arrives while the exchange holds the session waits for it, then closes the session. */
    fun closeWaitsForTheExchange() {
        onCleanFixture { f ->
            val done = f.transitions.begin(f.switchCommand(), f.browser()).shouldBeInstanceOf<TransitionOutcome.Completed>()
            val exchanging = Gate()
            var exchangePid = 0
            f.eligibility.onRecheck = {
                if (Thread.currentThread().name == "browser") {
                    exchangePid = backendPid(f)
                    exchanging.hold()
                }
            }
            val proof = f.proof(done.proof.shouldNotBeNull(), f.browser())
            val complete = onThread("browser") { f.transitions.complete(done.transitionId, proof) }
            exchanging.awaitHeld()
            val logout = onThread("logout") { logout(f) }
            awaitBlockedBy(exchangePid)
            exchanging.release()
            complete.value().shouldBeInstanceOf<TransitionOutcome.Completed>().credentialExchange shouldBe true
            logout.value().shouldBeInstanceOf<TransitionOutcome.Terminated>()
        }
    }

    /** An exchange that arrives while a logout holds the session waits for it, then finds the session closed. */
    fun exchangeWaitsForTheClose() {
        onCleanFixture { f ->
            val done = f.transitions.begin(f.switchCommand(), f.browser()).shouldBeInstanceOf<TransitionOutcome.Completed>()
            val closing = Gate()
            var closePid = 0
            f.applier.onApply = {
                closePid = backendPid(f)
                closing.hold()
            }
            val logout = onThread("logout") { logout(f) }
            closing.awaitHeld()
            val proof = f.proof(done.proof.shouldNotBeNull(), f.browser())
            val complete = onThread("browser") { f.transitions.complete(done.transitionId, proof) }
            awaitBlockedBy(closePid)
            closing.release()
            logout.value().shouldBeInstanceOf<TransitionOutcome.Terminated>()
            complete.value() shouldBe
                TransitionOutcome.Rejected(TransitionError.CONTEXT_CHANGED, TransitionExchange.REASON_SESSION_CLOSED)
            f.issuance.grants shouldHaveSize 0
        }
    }

    private fun logout(f: TransitionFixture): TransitionOutcome =
        f.transitions.begin(
            f.sessionCommand(TransitionAction.LOGOUT, "bye", expected = 2),
            f.browser(revision = 2, active = "tenant-2"),
        )

    private fun proofOf(
        f: TransitionFixture,
        pending: TransitionOutcome.Pending,
    ) = f.proof(pending.proof.shouldNotBeNull(), f.browser())

    /** The backend of the transaction the calling adapter runs in. */
    private fun backendPid(f: TransitionFixture): Int =
        f.jdbc.queryForObject("SELECT pg_backend_pid()", emptyMap<String, Any>(), Int::class.java)!!

    private fun <T> onThread(
        name: String,
        block: () -> T,
    ): Future<T> {
        val executor = Executors.newSingleThreadExecutor { Thread(it, name).apply { isDaemon = true } }
        return executor.submit(Callable(block)).also { executor.shutdown() }
    }

    private fun <T> Future<T>.value(): T = get(WAIT_SECONDS, TimeUnit.SECONDS)

    /** The backend seen waiting for a lock [pid] holds. */
    private fun awaitBlockedBy(pid: Int): Int {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(OBSERVE_SECONDS)
        while (System.nanoTime() < end) {
            SharedPostgres.ownerJdbc
                .queryForList(
                    "SELECT pid FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND ? = ANY(pg_blocking_pids(pid))",
                    Int::class.java,
                    pid,
                ).firstOrNull()
                ?.let { return it }
            Thread.onSpinWait()
        }
        error("nobody waits on backend $pid")
    }

    /** Holds one thread until the test releases it. */
    private class Gate {
        private val held = CountDownLatch(1)
        private val released = CountDownLatch(1)

        fun hold() {
            held.countDown()
            check(released.await(WAIT_SECONDS, TimeUnit.SECONDS)) { "never released" }
        }

        fun awaitHeld() {
            check(held.await(WAIT_SECONDS, TimeUnit.SECONDS)) { "never reached" }
        }

        fun release() {
            released.countDown()
        }
    }
}
