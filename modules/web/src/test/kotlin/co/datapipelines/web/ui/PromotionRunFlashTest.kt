package co.datapipelines.web.ui

import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpSession
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * #523 (§F) — the held result's contract: one entry per session, taken once by the token, the actor and the workspace
 * that held it within 60 s; a take that does not match removes NOTHING (only an expired entry is removed); and `hold`
 * and `take` never interleave (the bean's one lock).
 */
class PromotionRunFlashTest {
    private val actor = UUID.fromString("00000000-0000-0000-0000-000000000001")
    private val otherActor = UUID.fromString("00000000-0000-0000-0000-000000000002")
    private val workspace = UUID.fromString("11111111-1111-1111-1111-111111111111")
    private val otherWorkspace = UUID.fromString("22222222-2222-2222-2222-222222222222")

    /** A clock the test moves. */
    private class MovableClock(
        var now: Instant = Instant.parse("2026-12-01T10:00:00Z"),
    ) : Clock() {
        override fun getZone() = ZoneOffset.UTC

        override fun withZone(zone: java.time.ZoneId?) = this

        override fun instant(): Instant = now
    }

    private fun run(state: String) = PromotionRunFlash.Content.Run(mapOf("state" to state))

    @Test
    fun `a matching take returns the entry once`() {
        val flash = PromotionRunFlash()
        val session = MockHttpSession()
        val token = flash.hold(session, actor, workspace, run("completed"))

        val taken = flash.take(session, token, actor, workspace)
        taken.shouldNotBeNull()
        taken.content shouldBe run("completed")
        flash.take(session, token, actor, workspace).shouldBeNull()
    }

    @Test
    fun `a wrong token, another actor and another workspace get nothing and remove nothing`() {
        val flash = PromotionRunFlash()
        val session = MockHttpSession()
        val token = flash.hold(session, actor, workspace, run("stopped"))

        flash.take(session, UUID.randomUUID().toString(), actor, workspace).shouldBeNull()
        flash.take(session, token, otherActor, workspace).shouldBeNull()
        flash.take(session, token, actor, otherWorkspace).shouldBeNull()
        flash.take(session, token, actor, workspace).shouldNotBeNull()
    }

    @Test
    fun `an expired entry gives nothing and is removed`() {
        val clock = MovableClock()
        val flash = PromotionRunFlash(clock)
        val session = MockHttpSession()
        val token = flash.hold(session, actor, workspace, run("paused"))
        clock.now = clock.now.plusSeconds(61)

        flash.take(session, token, actor, workspace).shouldBeNull()
        session.getAttribute(PromotionRunFlash.SESSION_KEY).shouldBeNull()
    }

    @Test
    fun `an entry at exactly sixty seconds is still taken`() {
        val clock = MovableClock()
        val flash = PromotionRunFlash(clock)
        val session = MockHttpSession()
        val token = flash.hold(session, actor, workspace, run("paused"))
        clock.now = clock.now.plusSeconds(60)

        flash.take(session, token, actor, workspace).shouldNotBeNull()
    }

    @Test
    fun `a stale token of a replaced entry gets nothing and the current token still gets its entry`() {
        val flash = PromotionRunFlash()
        val session = MockHttpSession()
        val stale = flash.hold(session, actor, workspace, run("stopped"))
        val current = flash.hold(session, actor, workspace, run("completed"))
        stale shouldNotBe current

        flash.take(session, stale, actor, workspace).shouldBeNull()
        flash.take(session, current, actor, workspace)?.content shouldBe run("completed")
    }

    @Test
    fun `another session's valid token gets nothing from this session and keeps its own`() {
        val flash = PromotionRunFlash()
        val mine = MockHttpSession()
        val theirs = MockHttpSession()
        val myToken = flash.hold(mine, actor, workspace, run("completed"))
        val theirToken = flash.hold(theirs, actor, workspace, run("stopped"))

        flash.take(mine, theirToken, actor, workspace).shouldBeNull()
        flash.take(theirs, theirToken, actor, workspace)?.content shouldBe run("stopped")
        flash.take(mine, myToken, actor, workspace)?.content shouldBe run("completed")
    }

    @Test
    fun `two threads taking with the matching token at once - exactly one gets the entry, every round`() {
        val flash = PromotionRunFlash()
        repeat(ROUNDS) {
            val session = MockHttpSession()
            val token = flash.hold(session, actor, workspace, run("completed"))
            val start = CountDownLatch(1)
            val results = arrayOfNulls<PromotionRunFlash.Entry>(2)
            val threads =
                (0..1).map { i ->
                    Thread {
                        start.await()
                        results[i] = flash.take(session, token, actor, workspace)
                    }.apply { start() }
                }
            start.countDown()
            threads.forEach { it.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS)) }
            results.count { it != null } shouldBe 1
        }
    }

    @Test
    fun `a replacement waits for a take in flight - the take gets A and B is then taken exactly once`() {
        replacementRace(expired = false)
    }

    @Test
    fun `the same schedule with A expired - the take gets nothing, A is removed, B is taken exactly once`() {
        replacementRace(expired = true)
    }

    /**
     * Thread 1 takes with A's token and is parked by the hook after its read; thread 2 holds B. Thread 2 must WAIT on the
     * lock: returning while thread 1 is parked is the failure. Both latches are released in a `finally`.
     */
    private fun replacementRace(expired: Boolean) {
        val clock = MovableClock()
        val parked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val park = AtomicReference<() -> Unit>({})
        val flash = PromotionRunFlash(clock) { park.get().invoke() }
        val session = MockHttpSession()
        val tokenA = flash.hold(session, actor, workspace, run("completed"))
        if (expired) clock.now = clock.now.plusSeconds(61)
        park.set {
            parked.countDown()
            release.await(WAIT_SECONDS, TimeUnit.SECONDS)
        }
        val taken = AtomicReference<PromotionRunFlash.Entry?>()
        val tokenB = AtomicReference<String>()
        val thread1 = Thread { taken.set(flash.take(session, tokenA, actor, workspace)) }
        val thread2 = Thread { tokenB.set(flash.hold(session, actor, workspace, run("stopped"))) }
        try {
            thread1.start()
            parked.await(WAIT_SECONDS, TimeUnit.SECONDS) shouldBe true
            park.set {}
            thread2.start()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
            while (thread2.state != Thread.State.BLOCKED && thread2.isAlive && System.nanoTime() < deadline) {
                Thread.onSpinWait()
            }
            (tokenB.get() == null && thread2.state == Thread.State.BLOCKED) shouldBe true
        } finally {
            release.countDown()
            parked.countDown()
        }
        thread1.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS))
        thread2.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS))
        if (expired) {
            taken.get().shouldBeNull()
        } else {
            taken.get()?.token shouldBe tokenA
        }
        val b = tokenB.get().shouldNotBeNull()
        flash.take(session, b, actor, workspace)?.content shouldBe run("stopped")
        flash.take(session, b, actor, workspace).shouldBeNull()
    }

    private companion object {
        const val ROUNDS = 100
        const val WAIT_SECONDS = 30L
    }
}
