package co.datapipelines.web.pipelines

import co.datapipelines.application.endpoints.ApiRoute
import co.datapipelines.application.endpoints.StoredEndpointReleaseRow
import co.datapipelines.application.promotion.BuiltInPromotableFamilies
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.PromotableFamilyDescriptor
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.dependencies.TransferClassification
import co.datapipelines.pipeline.ReadLens
import co.datapipelines.pipeline.release.StoredReleaseRow

/**
 * The listing rule (promotion-tree-walk R2a, #523 §E, #1290 P01a A3), computed over family-keyed projections so any
 * registered portable family appears in [byFamily] with its descriptor label and deterministic key ordering, while
 * preserving all existing six-family accessors and lazy visualization/dashboard lens reads.
 */
@Suppress("LongParameterList") // family-keyed view plus compatibility arms and counts
class PromotableView private constructor(
    val byFamily: Map<FamilyKey, List<Candidate>>,
    val familyLabels: Map<FamilyKey, String>,
    val familyPluralLabels: Map<FamilyKey, String>,
    val examinedByFamily: Map<FamilyKey, Int>,
    private val arms: DashboardArms,
) {
    /** One listed row (R2a): object name/display name, N, T, hash, logical key components, and descriptor label. */
    data class Candidate(
        val name: String,
        val displayName: String,
        val localVersion: Int,
        val targetVersion: Int,
        val bodyHash: String,
        val id: String = name,
        val route: ApiRoute? = null,
        val keyComponents: List<String> = listOf(id),
        val familyLabel: String = "",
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

    val pipelines: List<Candidate> get() = byFamily[FamilyKey.PIPELINE].orEmpty()
    val templates: List<Candidate> get() = byFamily[FamilyKey.TEMPLATE].orEmpty()
    val parameterSets: List<Candidate> get() = byFamily[FamilyKey.PARAMETER_SET].orEmpty()
    val visualizations: List<Candidate> get() = arms.visualizations
    val dashboards: List<Candidate> get() = arms.dashboards
    val endpoints: List<Candidate> get() = byFamily[FamilyKey.API_ENDPOINT].orEmpty()

    val examinedPipelines: Int get() = examinedByFamily[FamilyKey.PIPELINE] ?: 0
    val examinedTemplates: Int get() = examinedByFamily[FamilyKey.TEMPLATE] ?: 0

    val pipelineLens: ReadLens by lazy { ReadLens.Only(pipelines.mapTo(LinkedHashSet()) { it.name }) }
    val templateLens: ReadLens by lazy { ReadLens.Only(templates.mapTo(LinkedHashSet()) { it.name }) }
    val parameterSetLens: ReadLens by lazy { ReadLens.Only(parameterSets.mapTo(LinkedHashSet()) { it.name }) }
    val visualizationsLens: ReadLens get() = arms.visualizationsLens
    val dashboardsLens: ReadLens get() = arms.dashboardsLens
    val endpointLens: ReadLens by lazy { ReadLens.Only(endpoints.mapTo(LinkedHashSet()) { it.name }) }

    fun pipeline(name: String): Candidate? = pipelines.firstOrNull { it.name == name }

    fun parameterSet(name: String): Candidate? = parameterSets.firstOrNull { it.name == name }

    /** Candidates of any registered portable [family]. */
    fun candidates(family: FamilyKey): List<Candidate> =
        when (family) {
            FamilyKey.VISUALIZATION -> visualizations
            FamilyKey.DASHBOARD -> dashboards
            else -> byFamily[family].orEmpty()
        }

    /** The rows of [family], as the planner reads them; each row counts one unit on [clock]. */
    fun rows(
        family: FamilyKey,
        clock: PromotionPlanDeadline = PromotionPlanDeadline.UNBOUNDED,
    ): List<PromotionRow> =
        candidates(family).map {
            clock.tick(PromotionPlanDeadline.Phase.ROWS)
            PromotionRow(
                family = family,
                id = it.id,
                name = it.name,
                displayName = it.displayName,
                newest = it.localVersion,
                target = it.targetVersion,
                route = it.route,
                keyComponents = it.keyComponents,
            )
        }

    companion object {
        private val DEFAULT_DESCRIPTORS: Map<FamilyKey, PromotableFamilyDescriptor> =
            BuiltInPromotableFamilies.ALL.associateBy { it.key }

        /** Computes listed candidates for one family over a neutral [TargetInventoryProjection]. */
        fun rowsOf(
            family: FamilyKey,
            projection: List<StoredReleaseRow>,
            target: TargetInventoryProjection,
            descriptor: PromotableFamilyDescriptor? = DEFAULT_DESCRIPTORS[family],
            clock: PromotionPlanDeadline = PromotionPlanDeadline.UNBOUNDED,
        ): List<Candidate> {
            if (family == FamilyKey.API_ENDPOINT && (target.promotionSteps ?: 0) < PromotionWire.API_PROMOTION_STEPS) {
                return emptyList()
            }
            val label = descriptor?.label ?: family.wire
            val comparator = candidateOrder(family, descriptor)
            return listed(projection, { it.pointer }, { it.newestVersion }, comparator, clock) { row ->
                val key = LogicalObjectKey(row.keyComponents)
                val targetRow =
                    target.findByKey(family, key, clock, PromotionPlanDeadline.Phase.ROWS)
                        ?: target.findByLegacyId(family, row.id, clock, PromotionPlanDeadline.Phase.ROWS)
                val targetVersion = targetRow?.newestVersion ?: 0
                Candidate(
                    name = row.name,
                    displayName = row.displayName ?: row.name,
                    localVersion = row.newestVersion,
                    targetVersion = targetVersion,
                    bodyHash = row.newestHash,
                    id = row.id,
                    route = PromotionWireBridge.routeFromComponents(family, row.keyComponents),
                    keyComponents = row.keyComponents,
                    familyLabel = label,
                )
            }
        }

        /** Compatibility overload accepting legacy [PromotionWire.Inventory]. */
        fun rowsOf(
            family: FamilyKey,
            projection: List<StoredReleaseRow>,
            inventory: PromotionWire.Inventory,
            clock: PromotionPlanDeadline = PromotionPlanDeadline.UNBOUNDED,
        ): List<Candidate> = rowsOf(family, projection, PromotionWireBridge.fromWire(inventory), DEFAULT_DESCRIPTORS[family], clock)

        /** API arm compatibility helper over [StoredEndpointReleaseRow] and [PromotionWire.Inventory]. */
        fun endpointRowsOf(
            projection: List<StoredEndpointReleaseRow>,
            inventory: PromotionWire.Inventory,
            clock: PromotionPlanDeadline = PromotionPlanDeadline.UNBOUNDED,
        ): List<Candidate> {
            if ((inventory.promotionSteps ?: 0) < PromotionWire.API_PROMOTION_STEPS) return emptyList()
            val label = BuiltInPromotableFamilies.API_ENDPOINT.label
            return listed(
                projection,
                { if (it.legacy) LEGACY else it.pointer },
                { it.newestVersion },
                compareBy(ApiRoute.ORDER) { requireNotNull(it.route) { "an API candidate holds its route" } },
                clock,
            ) { row ->
                val phase = PromotionPlanDeadline.Phase.ROWS
                val target = PromotionPlanner.targetVersion(inventory, FamilyKey.API_ENDPOINT, row.routeKey, clock, phase, row.route)
                Candidate(
                    name = row.routeKey,
                    displayName = row.routeKey,
                    localVersion = row.newestVersion,
                    targetVersion = target,
                    bodyHash = row.newestHash,
                    id = row.routeKey,
                    route = row.route,
                    keyComponents = listOf(row.path, row.method),
                    familyLabel = label,
                )
            }
        }

        private fun candidateOrder(
            family: FamilyKey,
            descriptor: PromotableFamilyDescriptor?,
        ): Comparator<Candidate> =
            when {
                family == FamilyKey.API_ENDPOINT -> {
                    compareBy { LogicalObjectKey(it.keyComponents) }
                }

                descriptor?.checksNameHeld == true || family == FamilyKey.TEMPLATE -> {
                    compareBy<Candidate> { it.name }.thenComparing({ it.id }, PromotionFamilies.BYTES)
                }

                else -> {
                    compareBy { LogicalObjectKey(it.keyComponents) }
                }
            }

        private const val LEGACY = "legacy"

        private fun <R> listed(
            projection: List<R>,
            pointerOf: (R) -> String,
            newestOf: (R) -> Int,
            order: Comparator<Candidate>,
            clock: PromotionPlanDeadline,
            candidateOf: (R) -> Candidate,
        ): List<Candidate> =
            projection
                .filter {
                    clock.tick(PromotionPlanDeadline.Phase.ROWS)
                    pointerOf(it) == StoredReleaseRow.POINTER_RELEASE
                }.mapNotNull { row ->
                    clock.tick(PromotionPlanDeadline.Phase.ROWS)
                    candidateOf(row).takeIf { newestOf(row) > it.targetVersion }
                }.let { candidates ->
                    clock.whole { candidates.sortedWith(clock.ticking(PromotionPlanDeadline.Phase.ROWS, order)) }
                }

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
         * Family-keyed view over ALL registered portable families in [registry] against a neutral
         * [TargetInventoryProjection] (used for both production six-family and seven-family extension flows).
         */
        fun of(
            projection: PromotionStoredReleases.Projection,
            target: TargetInventoryProjection,
            registry: PromotableFamilyRegistry? = null,
            clock: PromotionPlanDeadline = PromotionPlanDeadline.UNBOUNDED,
        ): PromotableView {
            val descriptors =
                registry?.portable?.map { it.descriptor }
                    ?: BuiltInPromotableFamilies.PORTABLE
            val byFamily = LinkedHashMap<FamilyKey, List<Candidate>>(descriptors.size)
            val labels = LinkedHashMap<FamilyKey, String>(descriptors.size)
            val plurals = LinkedHashMap<FamilyKey, String>(descriptors.size)
            val examined = LinkedHashMap<FamilyKey, Int>(descriptors.size)
            for (desc in descriptors) {
                if (desc.classification != TransferClassification.PORTABLE) continue
                val sourceRows = projection.of(desc.key)
                examined[desc.key] = sourceRows.size
                labels[desc.key] = desc.label
                plurals[desc.key] = desc.pluralLabel
                byFamily[desc.key] = rowsOf(desc.key, sourceRows, target, desc, clock)
            }
            val arms =
                DashboardArms(
                    byFamily[FamilyKey.VISUALIZATION].orEmpty(),
                    byFamily[FamilyKey.DASHBOARD].orEmpty(),
                )
            return PromotableView(byFamily, labels, plurals, examined, arms)
        }

        /** Compatibility overload over [PromotionWire.Inventory]. */
        fun of(
            projection: PromotionStoredReleases.Projection,
            inventory: PromotionWire.Inventory,
            clock: PromotionPlanDeadline = PromotionPlanDeadline.UNBOUNDED,
        ): PromotableView = of(projection, PromotionWireBridge.fromWire(inventory), registry = null, clock = clock)

        /** Compatibility overload with lazy/external artifact arms (used by [PromotableViews.presentView]). */
        fun of(
            templates: List<StoredReleaseRow>,
            parameterSets: List<StoredReleaseRow>,
            pipelines: List<StoredReleaseRow>,
            endpoints: List<StoredEndpointReleaseRow>,
            inventory: PromotionWire.Inventory,
            clock: PromotionPlanDeadline = PromotionPlanDeadline.UNBOUNDED,
            arms: () -> DashboardArms,
        ): PromotableView {
            val evaluatedArms = arms()
            val byFamily =
                linkedMapOf(
                    FamilyKey.TEMPLATE to rowsOf(FamilyKey.TEMPLATE, templates, inventory, clock),
                    FamilyKey.PARAMETER_SET to rowsOf(FamilyKey.PARAMETER_SET, parameterSets, inventory, clock),
                    FamilyKey.PIPELINE to rowsOf(FamilyKey.PIPELINE, pipelines, inventory, clock),
                    FamilyKey.VISUALIZATION to evaluatedArms.visualizations,
                    FamilyKey.DASHBOARD to evaluatedArms.dashboards,
                    FamilyKey.API_ENDPOINT to endpointRowsOf(endpoints, inventory, clock),
                )
            val labels = BuiltInPromotableFamilies.PORTABLE.associate { it.key to it.label }
            val plurals = BuiltInPromotableFamilies.PORTABLE.associate { it.key to it.pluralLabel }
            val examined =
                mapOf(
                    FamilyKey.TEMPLATE to templates.size,
                    FamilyKey.PARAMETER_SET to parameterSets.size,
                    FamilyKey.PIPELINE to pipelines.size,
                    FamilyKey.VISUALIZATION to evaluatedArms.visualizations.size,
                    FamilyKey.DASHBOARD to evaluatedArms.dashboards.size,
                    FamilyKey.API_ENDPOINT to endpoints.size,
                )
            return PromotableView(byFamily, labels, plurals, examined, evaluatedArms)
        }
    }
}
