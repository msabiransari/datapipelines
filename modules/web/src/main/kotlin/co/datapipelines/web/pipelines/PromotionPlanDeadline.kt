package co.datapipelines.web.pipelines

import co.datapipelines.dependencies.Deadline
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
        /** The rows of §E (R2a) over the projection, and their materialization for the planner. */
        ROWS,

        /** R4.2 — the ticked names against the rows, and the refusal that names every failing one. */
        SELECTION,

        /** R2 — release admission, snapshot processing, and the planned releases handed to R3. */
        WALK,

        /** R3's check: the version and object graphs built over the planned releases. */
        CHECK_GRAPH,

        /** R3's check: the strongly connected components, the cycles and mixed groups found and described. */
        CHECK_TRAVERSAL,

        /** R4.4 — the offenders gathered, de-duplicated and ordered, and the refusal written. */
        OFFENDERS,

        /** R3's ordering: the graphs and groups built again for the steps. */
        STEPS_GRAPH,

        /** R3's ordering: the groups in order and the releases in order inside each group. */
        STEPS_ORDER,
    }

    /** Told each counted unit: its phase and the units of that phase counted so far, this one included. */
    fun interface Observer {
        fun visited(
            phase: Phase,
            units: Long,
        )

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
