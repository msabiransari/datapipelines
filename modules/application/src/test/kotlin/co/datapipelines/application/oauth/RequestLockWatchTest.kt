package co.datapipelines.application.oauth

import co.datapipelines.application.business.BusinessTestBed
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The queue helper itself (#1439). A request entered from inside another request is recorded before the outer one can wait
 * behind it; a poll of the outer one that started before that record must still see one new waiter, not two. Two waiters
 * that nobody recorded are still refused.
 */
internal class RequestLockWatchTest {
    private val bed = BusinessTestBed.shared
    private val runtime = JdbcTemplate(bed.dataSource)

    @BeforeEach
    fun reset() = bed.reset()

    @Test
    fun `a nested waiter recorded while the outer poll looks is not a second new waiter`() {
        val outerPolled = CountDownLatch(1)
        val watch =
            RequestLockWatch(bed) { name ->
                if (name == "open" && outerPolled.count > 0) {
                    outerPolled.countDown()
                    awaitWaiting(setOf("move", "open"))
                }
            }
        val seen =
            watch.line { line ->
                line.hold(LOCK)
                val open =
                    line.enter("open") {
                        outerPolled.await(WAIT_SECONDS, TimeUnit.SECONDS) shouldBe true
                        val move = line.enter("move") { read() }
                        read() to move
                    }
                line.release()
                val (opened, move) = open.get(WAIT_SECONDS, TimeUnit.SECONDS)
                opened shouldBe 1L
                move.get(WAIT_SECONDS, TimeUnit.SECONDS) shouldBe 1L
                line.seen.map { it.name to it.behind }
            }
        seen shouldBe listOf("move" to RequestLockWatch.HOLDER, "open" to RequestLockWatch.HOLDER)
    }

    @Test
    fun `two waiters that nobody recorded are still refused`() {
        val outerPolled = CountDownLatch(1)
        val watch =
            RequestLockWatch(bed) { name ->
                if (name == "open" && outerPolled.count > 0) {
                    outerPolled.countDown()
                    awaitWaiting(setOf("stray", "open"))
                }
            }
        val stray = CompletableFuture<CompletableFuture<Long>>()
        val refused =
            watch.line { line ->
                line.hold(LOCK)
                val failure =
                    shouldThrow<IllegalStateException> {
                        line.enter("open") {
                            outerPolled.await(WAIT_SECONDS, TimeUnit.SECONDS) shouldBe true
                            val unrecorded = CompletableFuture.supplyAsync { bed.dataSource.labelled("stray") { read() } }
                            stray.complete(unrecorded)
                            awaitWaiting(setOf("stray"))
                            read()
                        }
                    }
                line.release()
                stray.get(WAIT_SECONDS, TimeUnit.SECONDS).get(WAIT_SECONDS, TimeUnit.SECONDS) shouldBe 1L
                failure.message
            }
        refused shouldContain "more than one new request waits"
        refused shouldContain "stray"
        refused shouldContain "open"
    }

    private fun read(): Long = requireNotNull(runtime.queryForObject("SELECT count(*) FROM business_auth.installation", Long::class.java))

    /** Bounded: returns once every named request waits for a lock, as an independent autocommit connection sees it. */
    private fun awaitWaiting(names: Set<String>) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        while (true) {
            val waiting =
                bed.observer
                    .queryForList(
                        "SELECT application_name FROM pg_stat_activity WHERE datname = current_database() AND wait_event_type = 'Lock'",
                        String::class.java,
                    ).toSet()
            if (waiting.containsAll(names)) return
            check(System.nanoTime() < deadline) { "$names were not seen waiting within $WAIT_SECONDS s; waiting: $waiting" }
            Thread.sleep(POLL_MILLIS)
        }
    }

    private companion object {
        const val LOCK = "LOCK TABLE business_auth.installation IN ACCESS EXCLUSIVE MODE"
        const val WAIT_SECONDS = 15L
        const val POLL_MILLIS = 20L
    }
}
