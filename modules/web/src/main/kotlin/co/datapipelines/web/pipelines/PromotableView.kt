package co.datapipelines.web.pipelines

import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.pipeline.ReadLens
import co.datapipelines.pipeline.release.StoredReleaseRow

/**
 * The listing rule (promotion-tree-walk R2a, #523 §E), computed by ONE function — [of] — that three callers share: the
 * page (`plan`, the cached inventory), the lens (`viewFor`, the cached inventory) and the selection guard of `promote`
 * (the FRESH inventory). No caller has a second copy of the rule.
 *
 * ## The rule, the same for the five families
 * X is a row when N(X) > T(X) and X's pointer on the source names a RELEASE (pointer word `release`):
 * - N, the row's name, its identity and the source pointer come from the SOURCE projection (§A's stored-release read
 *   on this server: one row per object with at least one RELEASED version). `other` (the pointer names a draft) and
 *   `none` (no pointer) are never a row; an object with no RELEASED version has no projection row.
 * - T comes from the target's `stored_releases`, matched by `id`; 0 when the target has no row for that `id`. A target
 *   row of ANOTHER `id` with the same name changes nothing.
 * - Neither pointer's NUMBER is compared with anything, and no hash is: equal content at a higher number is a row (O6).
 *
 * ## The lenses
 * Each family's lens is its rows' names. The two artifact arms ([DashboardArms]) are derived together, from their two
 * projection lists, so the lens can read them lazily (#330: one thunk, evaluated once, on the first read of either).
 */
class PromotableView private constructor(
    /** The pipeline rows, name-ordered. */
    val pipelines: List<Candidate>,
    /** The template rows, name-ordered (a template's name is its identity). */
    val templates: List<Candidate>,
    /** The parameter-set rows, name-ordered. */
    val parameterSets: List<Candidate>,
    private val arms: DashboardArms,
    /** How many pipelines this server stores with a RELEASED version — so an empty listing reads as "in sync", not "broken". */
    val examinedPipelines: Int,
    /** The same count for templates. */
    val examinedTemplates: Int,
) {
    /** One row (R2a): the object's name and display name, N, T, and the hash of the source's release N. */
    data class Candidate(
        val name: String,
        val displayName: String,
        /** N: the highest RELEASED number on the source. */
        val localVersion: Int,
        /** T: the highest RELEASED number the target stores, 0 when it stores none. */
        val targetVersion: Int,
        val bodyHash: String,
        /** The promotion identity: a template's name, every other family's entity id. */
        val id: String = name,
    )

    /** The two artifact arms, derived together (#330). */
    data class DashboardArms(
        val visualizations: List<Candidate>,
        val dashboards: List<Candidate>,
    ) {
        val visualizationsLens: ReadLens
            get() = ReadLens.Only(visualizations.mapTo(LinkedHashSet()) { it.name })

        val dashboardsLens: ReadLens
            get() = ReadLens.Only(dashboards.mapTo(LinkedHashSet()) { it.name })
    }

    /** The visualization rows, name-ordered. */
    val visualizations: List<Candidate> get() = arms.visualizations

    /** The dashboard rows, name-ordered. */
    val dashboards: List<Candidate> get() = arms.dashboards

    /**
     * The name lens the reads of pipelines run through (auth.md §11A.1's 404 rule). #523 r10: built on its first read, so
     * a press — which reads rows, never a lens — does no work for it under its planning deadline.
     */
    val pipelineLens: ReadLens by lazy { ReadLens.Only(pipelines.mapTo(LinkedHashSet()) { it.name }) }

    /** The name lens for templates. */
    val templateLens: ReadLens by lazy { ReadLens.Only(templates.mapTo(LinkedHashSet()) { it.name }) }

    /** The name lens for parameter sets. */
    val parameterSetLens: ReadLens by lazy { ReadLens.Only(parameterSets.mapTo(LinkedHashSet()) { it.name }) }

    val visualizationsLens: ReadLens get() = arms.visualizationsLens

    val dashboardsLens: ReadLens get() = arms.dashboardsLens

    /** The pipeline row the lens admits by name, or null when it is hidden (the 404 rule). */
    fun pipeline(name: String): Candidate? = pipelines.firstOrNull { it.name == name }

    /** The parameter-set row the lens admits by name, or null when it is hidden. */
    fun parameterSet(name: String): Candidate? = parameterSets.firstOrNull { it.name == name }

    /** The rows of [family], as the planner reads them; #523 r10: each row one unit of the press's [clock] (R11). */
    fun rows(
        family: FamilyKey,
        clock: PromotionPlanDeadline = PromotionPlanDeadline.UNBOUNDED,
    ): List<PromotionRow> =
        candidates(family).map {
            clock.tick(PromotionPlanDeadline.Phase.ROWS)
            PromotionRow(family, it.id, it.name, it.displayName, it.localVersion, it.targetVersion)
        }

    private fun candidates(family: FamilyKey): List<Candidate> =
        when (family) {
            FamilyKey.TEMPLATE -> templates
            FamilyKey.PARAMETER_SET -> parameterSets
            FamilyKey.PIPELINE -> pipelines
            FamilyKey.VISUALIZATION -> visualizations
            FamilyKey.DASHBOARD -> dashboards
            else -> throw IllegalArgumentException("not a level-1 promotion family: $family")
        }

    companion object {
        /**
         * The rule over one family's projection rows against [inventory] (R2a). #523 r10: the press passes its deadline
         * [clock] (R11) — each projection row, target row read and comparison of the name sort is one unit of it, so an
         * expired deadline ends the derivation in progress; the page and the lens keep the unbounded default.
         */
        fun rowsOf(
            family: FamilyKey,
            projection: List<StoredReleaseRow>,
            inventory: PromotionWire.Inventory,
            clock: PromotionPlanDeadline = PromotionPlanDeadline.UNBOUNDED,
        ): List<Candidate> =
            projection
                .filter {
                    clock.tick(PromotionPlanDeadline.Phase.ROWS)
                    it.pointer == StoredReleaseRow.POINTER_RELEASE
                }.mapNotNull { row ->
                    clock.tick(PromotionPlanDeadline.Phase.ROWS)
                    val target = PromotionPlanner.targetVersion(inventory, family, row.id, clock, PromotionPlanDeadline.Phase.ROWS)
                    if (row.newestVersion > target) {
                        Candidate(row.name, row.displayName ?: row.name, row.newestVersion, target, row.newestHash, row.id)
                    } else {
                        null
                    }
                }.let { candidates ->
                    clock.whole { candidates.sortedWith(clock.ticking(PromotionPlanDeadline.Phase.ROWS, compareBy { it.name })) }
                }

        /** The two artifact arms from their projection lists (#330's one derivation, page and lens). */
        fun dashboardArms(
            inventory: PromotionWire.Inventory,
            visualizations: List<StoredReleaseRow>,
            dashboards: List<StoredReleaseRow>,
            clock: PromotionPlanDeadline = PromotionPlanDeadline.UNBOUNDED,
        ): DashboardArms =
            DashboardArms(
                rowsOf(FamilyKey.VISUALIZATION, visualizations, inventory, clock),
                rowsOf(FamilyKey.DASHBOARD, dashboards, inventory, clock),
            )

        /**
         * The whole view over the source [projection] against [inventory]: the page's, the lens's, the guard's. The press
         * passes its deadline [clock] (#523 r10, R11); the page and the lens read unbounded.
         */
        fun of(
            projection: PromotionStoredReleases.Projection,
            inventory: PromotionWire.Inventory,
            clock: PromotionPlanDeadline = PromotionPlanDeadline.UNBOUNDED,
        ): PromotableView =
            of(projection.templates, projection.parameterSets, projection.pipelines, inventory, clock) {
                dashboardArms(inventory, projection.visualizations, projection.dashboards, clock)
            }

        /** As [of], with the artifact arms supplied by [arms] — read eagerly here; the lens reads them lazily. */
        fun of(
            templates: List<StoredReleaseRow>,
            parameterSets: List<StoredReleaseRow>,
            pipelines: List<StoredReleaseRow>,
            inventory: PromotionWire.Inventory,
            clock: PromotionPlanDeadline = PromotionPlanDeadline.UNBOUNDED,
            arms: () -> DashboardArms,
        ): PromotableView =
            PromotableView(
                rowsOf(FamilyKey.PIPELINE, pipelines, inventory, clock),
                rowsOf(FamilyKey.TEMPLATE, templates, inventory, clock),
                rowsOf(FamilyKey.PARAMETER_SET, parameterSets, inventory, clock),
                arms(),
                examinedPipelines = pipelines.size,
                examinedTemplates = templates.size,
            )
    }
}
