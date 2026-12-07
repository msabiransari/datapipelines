package co.datapipelines.web.pipelines

import co.datapipelines.application.endpoints.ApiRoute
import co.datapipelines.application.endpoints.EndpointRouteKey
import co.datapipelines.dependencies.Deadline
import co.datapipelines.dependencies.DeadlineExceeded
import co.datapipelines.dependencies.DiagnosticKind
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.GraphSnapshot
import co.datapipelines.dependencies.Lifecycle
import co.datapipelines.dependencies.Node
import co.datapipelines.dependencies.Resolution
import co.datapipelines.dependencies.Selector
import co.datapipelines.parameters.ParameterErrorCodes
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.release.ReadProgress
import co.datapipelines.pipeline.release.ReleaseFamily
import co.datapipelines.pipeline.release.ReleaseRefusal
import co.datapipelines.pipeline.release.StoredReleaseRow
import co.datapipelines.pipeline.release.Utf8Bytes
import co.datapipelines.web.api.ApiErrors
import co.datapipelines.web.api.ApiException
import co.datapipelines.web.pipelines.PromotionPlanDeadline.Phase
import java.util.UUID

/**
 * The plan of one press (promotion-tree-walk R3, frozen by #523 §B): the steps in the order they are sent. #792 reads it
 * inside Promote before the run is minted, #888 marks from the same inventory read; neither re-plans.
 */
data class PromotionPlan(
    val steps: List<PlannedStep>,
) {
    /** The number of (object, release) pairs the plan sends. */
    val plannedReleases: Int get() = steps.sumOf { it.releases.size }
}

/**
 * One step: ONE object, or the objects of one group (R3, O17). [objects] are in object-key order (the PLAN's order);
 * [releases] in the order they are sent and saved.
 */
data class PlannedStep(
    val family: FamilyKey,
    val objects: List<PlannedObject>,
    val releases: List<PlannedRelease>,
)

/** An object of a step: its promotion identity and its current name on the source, the name R3 orders by. */
data class PlannedObject(
    val id: String,
    val name: String,
)

/** One planned release of the object [id]: its number, its stored hash, the name it bears, and what it pins. */
data class PlannedRelease(
    val id: String,
    val version: Int,
    val bodyHash: String,
    val name: String,
    val pins: List<PlannedPin>,
)

/**
 * One pin of a release (§B's pin rule): [key] is what the body pins the object by (the pinned node's requested lookup
 * key); [id] its PROMOTION identity — a template's NAME, every other family's entity id; [version] and [bodyHash] the
 * pinned release's on the source.
 */
data class PlannedPin(
    val family: FamilyKey,
    val key: String,
    val version: Int,
    val id: String,
    val bodyHash: String,
)

/**
 * The five level-1 families in their rank (§A): template 1, parameter set 2, pipeline 3, visualization 4, dashboard 5; and
 * level 2's sixth, the API (`api_endpoint`, rank 6, level 2), which [ALL] adds after them.
 */
object PromotionFamilies {
    val RANKED: List<FamilyKey> =
        listOf(FamilyKey.TEMPLATE, FamilyKey.PARAMETER_SET, FamilyKey.PIPELINE, FamilyKey.VISUALIZATION, FamilyKey.DASHBOARD)

    /** level 2 — the six promotion families in rank: the five of level 1, then the API (level 2). */
    val ALL: List<FamilyKey> = RANKED + FamilyKey.API_ENDPOINT

    /** The family's rank; a family outside the six is not a promotion family. */
    fun rank(family: FamilyKey): Int {
        val index = ALL.indexOf(family)
        require(index >= 0) { "not a promotion family: $family" }
        return index + 1
    }

    fun releaseFamily(family: FamilyKey): ReleaseFamily = ReleaseFamily.entries.single { it.wire == family.wire }

    /** The wire arm of [family] in a step and in the answer's counts. */
    fun arm(family: FamilyKey): String =
        when (family) {
            FamilyKey.TEMPLATE -> "templates"
            FamilyKey.PARAMETER_SET -> "parameter_sets"
            FamilyKey.PIPELINE -> "pipelines"
            FamilyKey.VISUALIZATION -> "visualizations"
            FamilyKey.DASHBOARD -> "dashboards"
            FamilyKey.API_ENDPOINT -> "endpoints"
            else -> throw IllegalArgumentException("not a promotion family: $family")
        }

    /** The family's import conflict code (R4.4 rank 8, R7.4's pinned-release conflict). */
    fun conflictCode(family: FamilyKey): String =
        when (family) {
            FamilyKey.TEMPLATE -> PipelineErrorCodes.Template.VERSION_CONFLICT
            FamilyKey.PARAMETER_SET -> ParameterErrorCodes.VERSION_CONFLICT
            FamilyKey.PIPELINE -> PipelineErrorCodes.Import.VERSION_CONFLICT
            FamilyKey.VISUALIZATION -> co.datapipelines.visualization.VisualizationErrorCodes.VERSION_CONFLICT
            FamilyKey.DASHBOARD -> co.datapipelines.visualization.DashboardErrorCodes.VERSION_CONFLICT
            FamilyKey.API_ENDPOINT -> PipelineErrorCodes.Endpoint.VERSION_CONFLICT
            else -> throw IllegalArgumentException("not a promotion family: $family")
        }

    /** The family's catalogued not-found (R4.2's `absent`), through the [ApiErrors] factory the family already uses. */
    fun notFound(
        family: FamilyKey,
        name: String,
    ): ApiException =
        when (family) {
            FamilyKey.TEMPLATE -> ApiErrors.templateNotFound(name)
            FamilyKey.PARAMETER_SET -> ApiErrors.parameterNotFound(name)
            FamilyKey.PIPELINE -> ApiErrors.pipelineNotFound(name)
            FamilyKey.VISUALIZATION -> ApiErrors.visualizationNotFound(name)
            FamilyKey.DASHBOARD -> ApiErrors.dashboardNotFound(name)
            FamilyKey.API_ENDPOINT -> ApiErrors.endpointNotFound(name)
            else -> throw IllegalArgumentException("not a promotion family: $family")
        }

    /** Text as UTF-8 bytes, unsigned, byte by byte: the one string order of promotion (§A), never a collator. */
    val BYTES: Comparator<String> = Utf8Bytes
}

/**
 * The object key (§A): family rank, the current source name as UTF-8 bytes, then the identity. An API's key also holds its
 * typed [route] (rank 6): two APIs compare by the route's path and then its method, as UTF-8 bytes ([ApiRoute.ORDER]),
 * never by the route key's bytes. The five families pass no route and compare exactly as before.
 */
data class PromotionObjectKey(
    val family: FamilyKey,
    val name: String,
    val id: String,
    val route: ApiRoute? = null,
) : Comparable<PromotionObjectKey> {
    override fun compareTo(other: PromotionObjectKey): Int = ORDER.compare(this, other)

    companion object {
        val ORDER: Comparator<PromotionObjectKey> =
            compareBy<PromotionObjectKey> { PromotionFamilies.rank(it.family) }
                .then { a, b -> if (a.route != null && b.route != null) ApiRoute.ORDER.compare(a.route, b.route) else 0 }
                .thenComparing({ it.name }, PromotionFamilies.BYTES)
                .thenComparing({ it.id }, PromotionFamilies.BYTES)
    }
}

/** A listed row of §E (R2a): an object whose N is above T and whose source pointer names a release. */
data class PromotionRow(
    val family: FamilyKey,
    val id: String,
    val name: String,
    val displayName: String,
    /** N: the highest RELEASED number on the source. */
    val newest: Int,
    /** T: the highest RELEASED number the target stores, 0 when it stores none. */
    val target: Int,
    /** An API row's typed route, as the source stores it; null for the five families. */
    val route: ApiRoute? = null,
)

/** One RELEASED version of a source object: its number, its stored hash and the name that release bears. */
data class SourceRelease(
    val version: Int,
    val bodyHash: String,
    val name: String,
)

/**
 * What the planner reads of the SOURCE (§B). Every read is handed the press's [Deadline]; the planner also reads the
 * clock around each one, so a read that runs past the deadline is refused when it returns (R11).
 */
interface PromotionSource {
    /** Whether an object of [family] is named [name] on the source in ANY state — read only for a caller who is not lensed. */
    fun exists(
        family: FamilyKey,
        name: String,
        deadline: Deadline,
    ): Boolean

    /**
     * The RELEASED versions of the object whose promotion identity is [id], ascending by number. #523 r11: each release
     * the read maps and converts is one unit of [progress] (the press's deadline, read inside the JVM work of the read).
     */
    fun releases(
        family: FamilyKey,
        id: String,
        deadline: Deadline,
        progress: ReadProgress = ReadProgress.NONE,
    ): List<SourceRelease>

    /**
     * The raw tree of one exact release ([co.datapipelines.application.dependencies.ReleasePlanningWalk.snapshot]): the
     * root is the object [key] (its pin key: the name) at [version]. Throws [DeadlineExceeded] when the press's deadline
     * ended the walk, and the root family's `metadata_unavailable` when the walk's OWN bound did.
     */
    fun snapshot(
        family: FamilyKey,
        key: String,
        version: Int,
        deadline: Deadline,
    ): GraphSnapshot
}

/**
 * The PURE planner of one press (promotion-tree-walk R2–R4, R4a, R11; #523 §B): no HTTP, no clock of its own, no write.
 * It reads the source through [PromotionSource], the target through the decoded inventory, and the listing through the
 * rows of §E handed in. It answers a [PromotionPlan] or throws the ONE refusal of R4 (an [ApiException]); a walk that its
 * own configured bound ended passes through unchanged (`<family>.release.metadata_unavailable`).
 */
class PromotionPlanner(
    private val maxPlanVersions: Int,
    private val planDeadlineSeconds: Int,
    /** #523 r10 — told each unit of planning work counted on the press's deadline; [PromotionPlanDeadline.Observer.NONE] in production. */
    private val observer: PromotionPlanDeadline.Observer = PromotionPlanDeadline.Observer.NONE,
) {
    /** One press's input (§B). [selection] holds the SUBMITTED names per family. */
    data class Input(
        val workspaceId: UUID,
        val lensed: Boolean,
        val selection: Map<FamilyKey, List<String>>,
        val rows: Map<FamilyKey, List<PromotionRow>>,
        /** The source projection (§A's stored-release read on this server), per family. */
        val projection: Map<FamilyKey, List<StoredReleaseRow>>,
        val inventory: PromotionWire.Inventory,
        val source: PromotionSource,
        val deadline: Deadline,
    )

    /**
     * R4.1 — the target's posture, from the inventory alone, each reported alone. An API in the SUBMITTED [selection]
     * needs level 2: decided from the selection and the inventory only, before any read about an object, so it says
     * nothing about whether the ticked API exists.
     */
    @Suppress("ThrowsCount") // the authoring posture, an older target and a level below the selection's are three refusals
    fun checkPosture(
        inventory: PromotionWire.Inventory,
        selection: Map<FamilyKey, List<String>> = emptyMap(),
    ) {
        if (inventory.authoringEnabled) throw PromotionRefusals.targetIsAuthoring()
        val steps = inventory.promotionSteps
        if (steps == null || steps < 1) throw PromotionRefusals.stepsUnsupported(required = 1, reported = steps)
        if (selection[FamilyKey.API_ENDPOINT].orEmpty().isNotEmpty() && steps < PromotionWire.API_PROMOTION_STEPS) {
            throw PromotionRefusals.stepsUnsupported(required = PromotionWire.API_PROMOTION_STEPS, reported = steps)
        }
    }

    /**
     * #523 r10 (R11) — the press's [deadline] as planning reads it inside its work: the configured seconds for the refusal
     * and this planner's observer. Every in-memory pass of one press counts its work on one of these, over the ONE
     * deadline the press opened when the fresh inventory arrived.
     */
    fun deadlineOf(deadline: Deadline): PromotionPlanDeadline = PromotionPlanDeadline(deadline, planDeadlineSeconds, observer)

    /**
     * R4.2 to R4.4 and R4a: the plan of [input], or its one refusal. #523 r9 (R11): the whole of it runs under the press's
     * deadline ([withinDeadline]) — the name reads of R4.2 included — and the clock is read again at each phase boundary:
     * after R4.2, after the walk, before an offender refusal is given back and before the complete plan is returned.
     * #523 r10: and INSIDE each phase — the selection, the walk, both graphs of R3 and the offenders count their work on
     * the press's [PromotionPlanDeadline], which ends a pass in progress once the deadline has passed. #523 r11: the two
     * completed ordinary refusals (R4.2 and R4.4) leave through [PromotionPlanDeadline.completed] — the clock is read after
     * each is built, so one completed past the deadline is the standalone refusal; it never skips the trailing check.
     */
    fun plan(input: Input): PromotionPlan {
        val clock = deadlineOf(input.deadline)
        return withinDeadline(clock) {
            val roots = selected(input, clock)
            clock.check()
            val walk = PromotionPlanWalk(input, maxPlanVersions, clock)
            walk.plan(roots)
            clock.check()
            val offenders = walk.offenders()
            clock.check()
            // #523 r11: so does R4.4 — the envelope is built, then the clock is read before it leaves planning.
            if (offenders.isNotEmpty()) throw clock.completed(PromotionRefusals.offenders(offenders, clock))
            val steps = PromotionOrder.steps(walk.planned(), clock)
            clock.check()
            PromotionPlan(steps)
        }
    }

    /**
     * #523 r9 (R11) — one planning phase of a press under its deadline [clock]: refused before it starts when the deadline
     * is spent, a [DeadlineExceeded] raised inside it (a bounded source read the press's deadline ended) translated, and
     * refused after it when the deadline ran out while it ran. The ONE refusal is `plan_limit_exceeded` for
     * `plan_deadline_seconds`, with no offender; #523 r10: the phase's own counted work raises that same refusal in
     * progress. Every other failure passes unchanged: a family's own `metadata_unavailable`, the distinct-version limit,
     * an unrelated runtime failure.
     */
    fun <T> withinDeadline(
        clock: PromotionPlanDeadline,
        phase: () -> T,
    ): T {
        clock.check()
        val value =
            try {
                phase()
            } catch (expired: DeadlineExceeded) {
                throw clock.refusal(expired)
            }
        clock.check()
        return value
    }

    /** R4.2 — each ticked name, by caller; every name that fails is named in the one refusal. */
    private fun selected(
        input: Input,
        clock: PromotionPlanDeadline,
    ): List<PromotionRow> {
        val roots = ArrayList<PromotionRow>()
        val failures = ArrayList<NameOffender>()
        input.selection.forEach { (family, names) ->
            val byName = HashMap<String, PromotionRow>()
            input.rows[family].orEmpty().forEach { row ->
                clock.tick(Phase.SELECTION)
                byName[row.name] = row
            }
            val seen = HashSet<String>()
            names.forEach { name ->
                clock.tick(Phase.SELECTION)
                if (!seen.add(name)) return@forEach
                val row = byName[name]
                when {
                    row != null -> roots += row
                    input.lensed -> failures += NameOffender.absent(family, name)
                    else -> failures += classify(input, family, name, clock)
                }
            }
        }
        if (failures.isNotEmpty()) {
            clock.check()
            // #523 r11: R4.2 describes completed work — the refusal is built under the deadline, then the clock is read.
            throw clock.completed(PromotionRefusals.names(failures, clock))
        }
        return roots
    }

    /** A caller who is not lensed: absent, not released or not newer, told apart from the source (R4.2). */
    private fun classify(
        input: Input,
        family: FamilyKey,
        name: String,
        clock: PromotionPlanDeadline,
    ): NameOffender {
        val stored =
            input.projection[family].orEmpty().firstOrNull {
                clock.tick(Phase.SELECTION)
                it.name == name
            }
        if (stored == null) {
            val exists = input.source.exists(family, name, input.deadline)
            return if (exists) NameOffender.notReleased(family, name) else NameOffender.absent(family, name)
        }
        if (stored.pointer != StoredReleaseRow.POINTER_RELEASE) return NameOffender.notReleased(family, name)
        val target = targetVersion(input.inventory, family, stored.id, clock, Phase.SELECTION, submittedRoute(family, name))
        return NameOffender.notNewer(family, name, target)
    }

    /**
     * An API's route as the SUBMITTED string names it: the one decoding of a form value ([EndpointRouteKey.parse]). Only
     * reached for a string the source's canonical rows hold, so it reads back; null for the five families.
     */
    private fun submittedRoute(
        family: FamilyKey,
        name: String,
    ): ApiRoute? =
        if (family == FamilyKey.API_ENDPOINT) {
            EndpointRouteKey.parse(name)?.let { ApiRoute(it.path, it.method.name) }
        } else {
            null
        }

    companion object {
        /**
         * T(X) by identity (R10): the target's highest stored RELEASED number of [id], 0 when it stores none. #523 r10: each
         * target row read is one unit of [phase] on [clock] (none for the page's and the lens's unbounded reads).
         */
        fun targetVersion(
            inventory: PromotionWire.Inventory,
            family: FamilyKey,
            id: String,
            clock: PromotionPlanDeadline = PromotionPlanDeadline.UNBOUNDED,
            phase: Phase = Phase.ROWS,
            route: ApiRoute? = null,
        ): Int {
            if (family == FamilyKey.API_ENDPOINT) {
                val apiRoute = requireNotNull(route) { "an API's T is found by its route" }
                return targetEndpoint(inventory, apiRoute, clock, phase)?.newestVersion ?: 0
            }
            return PromotionStoredReleases
                .targetRows(inventory, family)
                .orEmpty()
                .firstOrNull {
                    clock.tick(phase)
                    it.id == id
                }?.newestVersion ?: 0
        }

        /**
         * The target's row of the API [route], found by an EQUALITY of the two strings — the row's stored `path` and
         * `method` against the route's (R10); null when the target has none. No path is parsed.
         */
        fun targetEndpoint(
            inventory: PromotionWire.Inventory,
            route: ApiRoute,
            clock: PromotionPlanDeadline = PromotionPlanDeadline.UNBOUNDED,
            phase: Phase = Phase.ROWS,
        ): PromotionWire.StoredEndpointRelease? =
            PromotionStoredReleases.targetEndpointRows(inventory).orEmpty().firstOrNull {
                clock.tick(phase)
                it.path == route.path && it.method == route.method
            }
    }
}

/** One R4.2 failure: the category and the submitted name; `target_version` only on a `not_newer` row. */
data class NameOffender(
    val category: String,
    val family: FamilyKey,
    val name: String,
    val code: String,
    val message: String,
    val targetVersion: Int? = null,
) {
    companion object {
        fun absent(
            family: FamilyKey,
            name: String,
        ): NameOffender {
            val refusal = PromotionFamilies.notFound(family, name)
            return NameOffender("absent", family, name, refusal.code, refusal.message.orEmpty())
        }

        fun notReleased(
            family: FamilyKey,
            name: String,
        ) = NameOffender(
            "not_released",
            family,
            name,
            PipelineErrorCodes.Versioning.PROMOTION_NOT_RELEASED,
            "'$name' has no released version this server serves; only a released current version can be promoted.",
        )

        fun notNewer(
            family: FamilyKey,
            name: String,
            target: Int,
        ) = NameOffender(
            "not_newer",
            family,
            name,
            PipelineErrorCodes.Versioning.PROMOTION_NOT_NEWER,
            "'$name' has no released version above version $target, the newest one the promotion target stores.",
            target,
        )
    }
}
