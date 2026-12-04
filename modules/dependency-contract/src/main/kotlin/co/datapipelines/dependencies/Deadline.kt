package co.datapipelines.dependencies

import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * The cumulative metadata deadline of one walk (record §25.4): every provider statement uses the smaller of its own
 * limit and [remaining], and the walk refuses to start a batch once it [expired] ([DeadlineExceeded]). Built over an
 * injectable [Clock] so a test controls time; [none] is unbounded (G1's release-planning seam, which #786 activates).
 *
 * #523 r16 (D67): a deadline is a set of [expiries], each an instant on its own clock — none for [none], one for [after],
 * and one per original clock for [earlierOf]. It is expired once any of them has passed, each read on its own clock.
 */
class Deadline private constructor(
    private val expiries: List<Expiry>,
    /** #786 R3: one statement's own ceiling (§25.4 `statement-timeout-seconds`); null = none beyond the deadline. */
    val statementLimit: Duration? = null,
) {
    /** One expiry: the instant [at] on [clock]. Instants of two different clocks are never compared. */
    private class Expiry(
        val clock: Clock,
        val at: Instant,
    ) {
        fun remaining(): Duration = Duration.between(clock.instant(), at).coerceAtLeast(Duration.ZERO)

        fun passed(): Boolean = !clock.instant().isBefore(at)
    }

    /**
     * This deadline with [limit] as the per-statement ceiling (#786 R3, additive): the same clock and the same expiry, so
     * the cumulative budget is unchanged; only [statementBound] reads the limit.
     */
    fun withStatementLimit(limit: Duration): Deadline {
        require(limit > Duration.ZERO) { "a statement limit is positive, got $limit" }
        return Deadline(expiries, limit)
    }

    /**
     * #523 r16 (D67) — this deadline and [other] as one: expired at any moment when either is, each read on its own
     * clock, and [remaining] the smaller of the two. Building it reads no clock, so no time left is ever measured into a
     * new expiry: the answer is never later than either original. Two expiries on an equal clock become the earlier
     * instant, so a check reads that clock once; an unbounded side adds nothing. The statement limit is the smaller of
     * the two that are set.
     */
    fun earlierOf(other: Deadline): Deadline {
        val merged = ArrayList(expiries)
        for (expiry in other.expiries) {
            val same = merged.indexOfFirst { it.clock == expiry.clock }
            if (same < 0) {
                merged.add(expiry)
            } else if (expiry.at.isBefore(merged[same].at)) {
                merged[same] = expiry
            }
        }
        return Deadline(merged, listOfNotNull(statementLimit, other.statementLimit).minOrNull())
    }

    /**
     * The bound of a statement starting NOW (§25.4): `min(statementLimit, remaining())`, whichever of the two is set;
     * null when neither is. [Duration.ZERO] once the deadline has passed — a provider never starts a statement on a zero
     * bound (to PostgreSQL `0` means no timeout); it refuses with [DeadlineExceeded] instead.
     */
    fun statementBound(): Duration? {
        val remaining = remaining()
        return when {
            statementLimit == null -> remaining
            remaining == null -> statementLimit
            else -> minOf(statementLimit, remaining)
        }
    }

    /** The time left, never negative; null when unbounded. Each expiry's clock is read once. */
    fun remaining(): Duration? = expiries.minOfOrNull { it.remaining() }

    /** True once the deadline has passed; never for an unbounded deadline. */
    fun expired(): Boolean = expiries.any { it.passed() }

    /** True for [none]. */
    val unbounded: Boolean get() = expiries.isEmpty()

    override fun toString(): String =
        (if (unbounded) "Deadline.none" else expiries.joinToString(prefix = "Deadline(", postfix = ")") { "at=${it.at}" }) +
            (statementLimit?.let { "[statement=$it]" } ?: "")

    companion object {
        private val NONE = Deadline(emptyList())

        /** No deadline: [remaining] is null and the deadline never expires. */
        fun none(): Deadline = NONE

        /** A deadline [budget] after [clock]'s now. */
        fun after(
            budget: Duration,
            clock: Clock = Clock.systemUTC(),
        ): Deadline {
            require(!budget.isNegative) { "a deadline budget is not negative, got $budget" }
            return Deadline(listOf(Expiry(clock, clock.instant().plus(budget))))
        }
    }
}

/**
 * The walk refused to start a provider batch after its [Deadline] expired — never a partial graph (§25.4). The caller
 * maps it to its own refusal (G4: `dependencies.metadata.unavailable`; #786: `<family>.release.metadata_unavailable`).
 */
class DeadlineExceeded(
    val family: FamilyKey,
) : RuntimeException("the metadata deadline expired before a $family batch")

/**
 * #523 r11 (promotion-tree-walk R11) — one unit of a walk's IN-MEMORY work (a reference followed from the memo, a node or
 * edge copied into the snapshot, a fingerprint record built or compared), counted so that a caller whose deadline must
 * also bound the work between and after the metadata reads can end it in progress. [NONE] counts nothing: every walk
 * except the promotion planner's snapshot runs with it, exactly as before.
 *
 * #523 r12 (owner ruling 2026-12-03, the cooperative deadline): the meter also reaches the providers — each row a batch
 * read maps and each element their reference extraction visits is a [unit] — and [check] reads the deadline NOW, immediately
 * before and immediately after an operation that finishes as a unit (one stored body's read and decode, one library step
 * over a whole collection), so an expired walk starts no further such operation and ends as soon as the one in flight
 * returns.
 */
fun interface WorkMeter {
    /** One counted unit; every [INTERVAL] units the meter reads its deadline. */
    fun unit()

    /** Reads the deadline now (nothing for [NONE]); the next [INTERVAL] units are counted from here. */
    fun check() {}

    companion object {
        /** Units of work between two reads of the deadline by [reading]. */
        const val INTERVAL = 256

        /** No meter: the walk's work is bounded only by its reads' checks, as it always was. */
        val NONE: WorkMeter =
            object : WorkMeter {
                override fun unit() {}

                override fun toString(): String = "WorkMeter.NONE"
            }

        /**
         * A meter that reads [deadline] every [INTERVAL] units and at every [check], and, once it has passed, ends the work
         * in progress with [DeadlineExceeded] for [family] — the same exception an expired read raises, so the caller's
         * existing translation applies unchanged.
         */
        fun reading(
            deadline: Deadline,
            family: FamilyKey,
        ): WorkMeter =
            object : WorkMeter {
                private var since = 0

                override fun unit() {
                    if (++since >= INTERVAL) check()
                }

                override fun check() {
                    since = 0
                    if (deadline.expired()) throw DeadlineExceeded(family)
                }
            }
    }
}
