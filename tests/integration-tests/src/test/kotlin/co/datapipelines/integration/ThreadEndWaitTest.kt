package co.datapipelines.integration

import io.kotest.assertions.withClue
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * [ThreadEndWait.awaitEnd] on its own terms, one test per behaviour the trickle sites rely on. Each verdict
 * is chosen to hold on a box a hundred times slower: sleeps only stage a release (never synchronise a
 * verdict), every thread is joined before a verdict is read, and the expiry cases cannot pass by timing.
 */
internal class ThreadEndWaitTest {
    @Test
    fun `an ended thread and a counted latch return at once`() {
        val latch = CountDownLatch(1)
        val worker = thread(name = "tew-ended") { latch.countDown() }
        latch.await(JOIN_MILLIS, TimeUnit.MILLISECONDS) shouldBe true
        worker.join(JOIN_MILLIS)
        val elapsed =
            ThreadEndWait.awaitEnd(
                "at-once",
                LARGE_BOUND_MILLIS,
                latch = latch,
                threads = listOf(worker),
                clue = { error("a green site must not evaluate its clue") },
            )
        withClue("an ended site returns in a small fraction of the bound") { elapsed shouldBeLessThan AT_ONCE_LIMIT_MILLIS }
    }

    @Test
    fun `a parked thread on a small bound fails and the failure carries name, stack and clue`() {
        val inPosition = CountDownLatch(1)
        val release = CountDownLatch(1)
        val parked =
            thread(name = "tew-parked") {
                inPosition.countDown()
                release.await()
            }
        inPosition.await(JOIN_MILLIS, TimeUnit.MILLISECONDS) shouldBe true
        val clueEvaluated = CountDownLatch(1)
        val failure =
            runCatching {
                ThreadEndWait.awaitEnd(
                    "small-bound",
                    SMALL_BOUND_MILLIS,
                    threads = listOf(parked),
                    clue = {
                        clueEvaluated.countDown()
                        "clue marker for the parked site"
                    },
                )
            }.exceptionOrNull()
        release.countDown()
        parked.join(JOIN_MILLIS)
        withClue("the clue is evaluated on expiry only") { clueEvaluated.await(JOIN_MILLIS, TimeUnit.MILLISECONDS) shouldBe true }
        withClue("the expiry throws instead of returning: ${failure?.javaClass}") { (failure is AssertionError) shouldBe true }
        val message = (failure as AssertionError).message.orEmpty()
        message shouldContain "site=small-bound"
        message shouldContain "bound_ms=$SMALL_BOUND_MILLIS"
        message shouldContain "waited_ms="
        message shouldContain "tew-parked"
        message shouldContain "CountDownLatch.await"
        message shouldContain "clue marker for the parked site"
    }

    @Test
    fun `a parked thread released by another thread ends the wait green in both orders`() {
        releasedBeforeTheWaitBegins()
        releasedWhileTheWaitRuns()
    }

    @Test
    fun `one ended and one parked thread and only the parked one is named`() {
        val done = thread(name = "tew-done") { }
        done.join(JOIN_MILLIS)
        val release = CountDownLatch(1)
        val parked =
            thread(name = "tew-parked-mixed") {
                release.await()
            }
        val failure =
            runCatching {
                ThreadEndWait.awaitEnd("mixed", SMALL_BOUND_MILLIS, threads = listOf(done, parked))
            }.exceptionOrNull()
        release.countDown()
        parked.join(JOIN_MILLIS)
        withClue("the expiry throws instead of returning: ${failure?.javaClass}") { (failure is AssertionError) shouldBe true }
        val message = (failure as AssertionError).message.orEmpty()
        message shouldContain "tew-parked-mixed"
        message shouldNotContain "tew-done"
    }

    @Test
    fun `the product chain bound is reflected positive and a rename fails by name`() {
        ThreadEndWait.productRequestChainMillis shouldBeGreaterThan 0L
        val renamed =
            runCatching {
                ThreadEndWait.reflectRequestChainMillis(
                    "co.datapipelines.datasources.LakeHttpBounds",
                    "requestChainMillis\$defaultX",
                )
            }.exceptionOrNull()
        withClue("a moved or renamed method fails instead of falling back: ${renamed?.javaClass}") {
            (renamed is AssertionError) shouldBe true
        }
        val message = (renamed as AssertionError).message.orEmpty()
        message shouldContain "requestChainMillis\$defaultX"
        message shouldContain "LakeHttpBounds"
    }

    private fun releasedBeforeTheWaitBegins() {
        val release = CountDownLatch(1)
        val parked = thread(name = "tew-released-early") { release.await() }
        val releaser = thread(name = "tew-releaser-early") { release.countDown() }
        releaser.join(JOIN_MILLIS)
        parked.join(JOIN_MILLIS)
        val elapsed =
            ThreadEndWait.awaitEnd(
                "released-early",
                LARGE_BOUND_MILLIS,
                threads = listOf(parked),
                clue = { "unused" },
            )
        withClue("the wait returns at once when the thread already ended") { elapsed shouldBeLessThan AT_ONCE_LIMIT_MILLIS }
    }

    private fun releasedWhileTheWaitRuns() {
        val release = CountDownLatch(1)
        val parked = thread(name = "tew-released-late") { release.await() }
        val releaser =
            thread(name = "tew-releaser-late") {
                Thread.sleep(RELEASE_DELAY_MILLIS)
                release.countDown()
            }
        val elapsed =
            ThreadEndWait.awaitEnd(
                "released-late",
                LARGE_BOUND_MILLIS,
                threads = listOf(parked),
                clue = { "unused" },
            )
        parked.join(JOIN_MILLIS)
        releaser.join(JOIN_MILLIS)
        withClue("the wait ends when the thread ends, well before the bound") { elapsed shouldBeLessThan RELEASED_DURING_LIMIT_MILLIS }
    }

    private companion object {
        const val LARGE_BOUND_MILLIS = 5000L
        const val SMALL_BOUND_MILLIS = 300L
        const val RELEASE_DELAY_MILLIS = 250L
        const val JOIN_MILLIS = 5000L
        const val AT_ONCE_LIMIT_MILLIS = 1000L
        const val RELEASED_DURING_LIMIT_MILLIS = 2500L
    }
}
