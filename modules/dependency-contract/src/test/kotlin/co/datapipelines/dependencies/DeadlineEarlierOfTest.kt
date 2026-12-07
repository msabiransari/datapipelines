package co.datapipelines.dependencies

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * #523 r16 (D67) — [Deadline.earlierOf]: the two originals as one deadline, expired at any moment when either is (each by
 * its own clock), [Deadline.remaining] the smaller of the two, and NO clock read to build it. A single deadline answers
 * exactly as before.
 */
class DeadlineEarlierOfTest {
    @Test
    fun `building the combined deadline reads no clock`() {
        val a = CountingClock(T0)
        val b = CountingClock(T0)
        val left = Deadline.after(Duration.ofSeconds(1), a)
        val right = Deadline.after(Duration.ofSeconds(20), b)
        val readsBefore = a.reads + b.reads

        left.earlierOf(right).withStatementLimit(Duration.ofSeconds(5))
        right.earlierOf(left)

        (a.reads + b.reads) shouldBe readsBefore
    }

    @Test
    fun `either side unbounded - the other side, exactly`() {
        val clock = CountingClock(T0)
        val bounded = Deadline.after(Duration.ofSeconds(3), clock)

        for (combined in listOf(bounded.earlierOf(Deadline.none()), Deadline.none().earlierOf(bounded))) {
            combined.unbounded shouldBe false
            combined.remaining() shouldBe Duration.ofSeconds(3)
            combined.expired() shouldBe false
            clock.now = T0.plusSeconds(3)
            combined.expired() shouldBe true
            clock.now = T0
        }
        val neither = Deadline.none().earlierOf(Deadline.none())
        neither.unbounded shouldBe true
        neither.remaining() shouldBe null
        neither.expired() shouldBe false
        neither.statementBound() shouldBe null
    }

    @Test
    fun `equal clocks - one expiry at the earlier instant, one clock read per check`() {
        val clock = CountingClock(T0)
        val combined = Deadline.after(Duration.ofSeconds(20), clock).earlierOf(Deadline.after(Duration.ofSeconds(1), clock))
        combined.toString() shouldBe "Deadline(at=${T0.plusSeconds(1)})"

        val before = clock.reads
        combined.expired() shouldBe false
        clock.reads - before shouldBe 1
        combined.remaining() shouldBe Duration.ofSeconds(1)
        clock.reads - before shouldBe 2
    }

    @Test
    fun `two clocks - expired when either is by its own clock, remaining the smaller`() {
        val press = CountingClock(T0)
        val family = CountingClock(Instant.parse("2030-01-01T00:00:00Z"))
        val combined = Deadline.after(Duration.ofSeconds(1), press).earlierOf(Deadline.after(Duration.ofSeconds(20), family))

        combined.remaining() shouldBe Duration.ofSeconds(1)
        combined.expired() shouldBe false
        family.now = family.now.plusSeconds(19)
        combined.remaining() shouldBe Duration.ofSeconds(1)
        family.now = family.now.plusSeconds(1)
        combined.expired() shouldBe true
        combined.remaining() shouldBe Duration.ZERO
        family.now = family.now.minusSeconds(20)
        press.now = press.now.plusSeconds(1)
        combined.expired() shouldBe true
    }

    @Test
    fun `expiry at the earlier instant exactly - never later than either original`() {
        val clock = CountingClock(T0)
        val press = Deadline.after(Duration.ofSeconds(1), clock)
        val combined = Deadline.after(Duration.ofSeconds(20), clock).earlierOf(press)

        clock.now = T0.plusMillis(999)
        combined.expired() shouldBe false
        combined.remaining() shouldBe Duration.ofMillis(1)
        clock.now = T0.plusSeconds(1)
        press.expired() shouldBe true
        combined.expired() shouldBe true
        combined.statementBound() shouldBe Duration.ZERO
    }

    @Test
    fun `the statement limit - the smaller of the two that are set, and withStatementLimit keeps both expiries`() {
        val a = CountingClock(T0)
        val b = CountingClock(T0)
        val left = Deadline.after(Duration.ofSeconds(10), a).withStatementLimit(Duration.ofSeconds(4))
        val right = Deadline.after(Duration.ofSeconds(20), b).withStatementLimit(Duration.ofSeconds(2))

        left.earlierOf(right).statementLimit shouldBe Duration.ofSeconds(2)
        left.earlierOf(Deadline.none()).statementLimit shouldBe Duration.ofSeconds(4)
        Deadline.none().earlierOf(Deadline.none()).statementLimit shouldBe null

        val limited = left.earlierOf(right).withStatementLimit(Duration.ofSeconds(30))
        limited.statementBound() shouldBe Duration.ofSeconds(10)
        b.now = T0.plusSeconds(19)
        limited.statementBound() shouldBe Duration.ofSeconds(1)
        b.now = T0.plusSeconds(20)
        limited.expired() shouldBe true
    }

    @Test
    fun `a single deadline answers as before - after, none, withStatementLimit, remaining, expired, statementBound`() {
        val clock = CountingClock(T0)
        val single = Deadline.after(Duration.ofSeconds(5), clock)
        clock.reads shouldBe 1
        single.toString() shouldBe "Deadline(at=${T0.plusSeconds(5)})"
        single.remaining() shouldBe Duration.ofSeconds(5)
        single.statementBound() shouldBe Duration.ofSeconds(5)
        single.withStatementLimit(Duration.ofSeconds(2)).statementBound() shouldBe Duration.ofSeconds(2)
        single.withStatementLimit(Duration.ofSeconds(2)).toString() shouldBe "Deadline(at=${T0.plusSeconds(5)})[statement=PT2S]"
        clock.now = T0.plusSeconds(6)
        single.remaining() shouldBe Duration.ZERO
        single.expired() shouldBe true
        Deadline.none().toString() shouldBe "Deadline.none"
        Deadline.none().withStatementLimit(Duration.ofSeconds(2)).statementBound() shouldBe Duration.ofSeconds(2)
    }

    /** A clock a test sets by hand; [reads] counts every read. */
    private class CountingClock(
        var now: Instant,
    ) : Clock() {
        var reads = 0

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): Instant {
            reads++
            return now
        }
    }

    private companion object {
        val T0: Instant = Instant.parse("2026-12-03T00:00:00Z")
    }
}
