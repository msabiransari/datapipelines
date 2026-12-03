package co.datapipelines.web.pipelines

import co.datapipelines.dependencies.Deadline
import co.datapipelines.pipeline.release.ReadProgress
import co.datapipelines.web.api.ApiException

/**
 * #523 r10 (R11, R3, R4.3) — the press's ONE planning [deadline] read INSIDE planning work, not only between its phases.
 *
 * A press opens one [Deadline] when the fresh inventory arrives; the source reads receive that deadline unchanged, and
 * every in-memory pass of planning — the rows, the selection, the walk's own bookkeeping, both graphs of R3, the
 * offenders and their ordering — counts its work here with [tick], one unit per element it visits (a row, a release, a
 * pin, an edge, a traversal step, one comparison of a sort). Every [INTERVAL] units the clock is read; once the deadline
 * has passed, the pass ends where it stands with the ONE standalone refusal of R4.3 ([refusal]: `plan_limit_exceeded`
 * for `plan_deadline_seconds`, the configured seconds as `maximum`). The exception leaves the pass, so no partial plan,
 * order or offender list is ever returned. [check] reads the clock at once: the phase boundaries.
 *
 * The largest piece of work between two clock reads is [INTERVAL] units, each of them constant work over the planning
 * data (a hash lookup, one comparison of two object keys, one step of a traversal), whatever the size of one object's
 * release list or one release's pins.
 *
 * [unbounded] is the page's and the lens's: no deadline, no counting, no state — one instance shared by every caller.
 *
 * #523 r11: the count also reaches the JVM work INSIDE the bounded source reads ([progress]: each row a repository maps,
 * each comparison of its id sort, each release of an object's list converted), and a completed ordinary refusal is held
 * to the deadline before it leaves planning ([completed]): R4.2 and R4.4 describe completed work, so one built past the
 * deadline is the standalone refusal instead.
 */
class PromotionPlanDeadline(
    /** The press's deadline, opened when the fresh inventory arrived; every source read of the press receives it. */
    val deadline: Deadline,
    /** The configured `plan-deadline-seconds`: the refusal's `maximum`. */
    private val seconds: Int,
    /** What the work counted so far is, per phase (tests observe progress through it); [Observer.NONE] in production. */
    private val observer: Observer = Observer.NONE,
) {
    /** The planning passes, in the order a press runs them; a unit of work is counted against exactly one. */
    enum class Phase {
        /** #523 r11 — the five grouped reads' JVM work: each row the repository maps, each comparison of its id sort. */
        SOURCE_ROWS,

        /** The rows of §E (R2a) over the projection, and their materialization for the planner. */
        ROWS,

        /** R4.2 — the ticked names against the rows, and the refusal that names every failing one. */
        SELECTION,

        /** #523 r11 — an object's RELEASED numbers as the source read returns them: each row mapped, each one converted. */
        SOURCE_RELEASES,

        /** R2 — release admission, snapshot processing (its node index included), and the planned releases handed to R3. */
        WALK,

        /** R3's check: the version and object graphs built over the planned releases. */
        CHECK_GRAPH,

        /** R3's check: the strongly connected components, the cycles and mixed groups found and described. */
        CHECK_TRAVERSAL,

        /** R4.4 — the offenders gathered, de-duplicated and ordered, and the refusal written. */
        OFFENDERS,

        /** R3's ordering: the graphs and groups built again for the steps. */
        STEPS_GRAPH,

        /** R3's ordering: the groups that may come first, queued (the ready queue's initialization). */
        STEPS_ORDER,

        /**
         * #523 r11 — R3's ordering: the steps EMITTED, one group after another, and all the work each emission calls: the
         * group taken from the queue, its releases laid out, queued and released in order, the step built, and the groups
         * that waited for it queued.
         */
        STEPS_EMIT,
    }

    /** Told each counted unit: its phase and the units of that phase counted so far, this one included. */
    fun interface Observer {
        fun visited(
            phase: Phase,
            units: Long,
        )

        /** #523 r11 — told after each step R3's ordering has appended: the steps emitted so far, this one included. */
        fun emitted(steps: Int) {}

        companion object {
            val NONE: Observer = Observer { _, _ -> }
        }
    }

    private val bounded = !deadline.unbounded
    private val visited = LongArray(Phase.entries.size)
    private var sinceRead = 0

    /** The clock read now: the standalone refusal once the deadline has passed. A phase boundary. */
    fun check() {
        if (deadline.expired()) throw refusal()
    }

    /** One unit of work of [phase]; every [INTERVAL] units the clock is read ([check]). Nothing for [unbounded]. */
    fun tick(phase: Phase) {
        if (!bounded) return
        visited[phase.ordinal]++
        observer.visited(phase, visited[phase.ordinal])
        if (++sinceRead >= INTERVAL) {
            sinceRead = 0
            check()
        }
    }

    /**
     * #523 r11 — the callback a bounded source read counts its JVM work on (rows mapped, comparisons, conversions): one
     * unit of [phase] each. [ReadProgress.NONE] for [unbounded], so the page's and the lens's reads are unchanged. #523
     * r13: its [ReadProgress.check] is this deadline's [check].
     */
    fun progress(phase: Phase): ReadProgress =
        if (bounded) {
            // #523 r13: the read's own clock reads (ReadProgress.check, around a unit operation) are this deadline's.
            object : ReadProgress {
                override fun unit() = tick(phase)

                override fun check() = this@PromotionPlanDeadline.check()
            }
        } else {
            ReadProgress.NONE
        }

    /**
     * #523 r11 — [value], a completed ordinary refusal (R4.2, R4.4), once the clock has been read NOW: built past the
     * deadline, it is the standalone refusal instead. Completion is a check of its own, not the next interval's.
     */
    fun <T> completed(value: T): T {
        check()
        return value
    }

    /** #523 r11 — R3's ordering has appended its [steps]-th step (the observer is told; nothing for [unbounded]). */
    fun emitted(steps: Int) {
        if (bounded) observer.emitted(steps)
    }

    /**
     * #523 r13 (D50.3) — [step], one library step over a whole collection that counted work produced (a sort's array copy,
     * a presized allocation), between two clock reads: an expired press starts no such step, and ends as soon as the one
     * in flight returns. Its limit is the limit on that collection. A sort inside [step] still counts each comparison
     * ([ticking]).
     */
    inline fun <T> whole(step: () -> T): T {
        check()
        val value = step()
        check()
        return value
    }

    /** [order] with one unit of [phase] counted per comparison, so a long sort is ended in progress. */
    fun <T> ticking(
        phase: Phase,
        order: Comparator<in T>,
    ): Comparator<T> =
        Comparator { a, b ->
            tick(phase)
            order.compare(a, b)
        }

    /** R4.3 — the ONE refusal of an expired planning deadline: `limit` and `maximum`, nothing else. */
    fun refusal(cause: Throwable? = null): ApiException =
        PromotionRefusals.planLimitExceeded(PromotionRefusals.LIMIT_DEADLINE, seconds, cause)

    companion object {
        /** Units of work between two clock reads. */
        const val INTERVAL = 256

        /** The page's and the lens's: never expires, counts nothing, holds no state. */
        val UNBOUNDED: PromotionPlanDeadline = PromotionPlanDeadline(Deadline.none(), 0)
    }
}
