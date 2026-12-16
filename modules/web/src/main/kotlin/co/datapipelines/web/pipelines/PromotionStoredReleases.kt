package co.datapipelines.web.pipelines

import co.datapipelines.application.endpoints.PublishedEndpointVersionRepository
import co.datapipelines.application.endpoints.StoredEndpointReleaseRow
import co.datapipelines.application.promotion.BuiltInPromotableFamilies
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.dependencies.PromotableStoragePort
import co.datapipelines.dependencies.ScopedObjectKey
import co.datapipelines.dependencies.StoredObjectSummary
import co.datapipelines.dependencies.WorkMeter
import co.datapipelines.parameters.ParameterSetRepository
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.release.ReadProgress
import co.datapipelines.pipeline.release.StoredReleaseRow
import co.datapipelines.pipeline.release.StoredReleaseVersion
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.visualization.DashboardRepository
import co.datapipelines.visualization.VisualizationRepository
import java.util.UUID

/**
 * #523 / #1290 (P01a A3) — the stored-release reads of every registered portable family, each through its own
 * `PromotableFamily.storage`: one grouped statement per family, the caller's [ReadProgress] handed into it. No family is
 * named here; a family the registry does not hold is refused by the registry.
 */
class PromotionStoredReleases(
    /** The one authority on which families exist; the sender's other reads dispatch through it too. */
    val registry: PromotableFamilyRegistry,
) {
    /** Over the six built-in repositories alone: reads only, through the same registry dispatch (directly built callers). */
    @Suppress("LongParameterList") // the six families' repositories
    constructor(
        pipelines: PipelineRepository,
        templates: TemplateRepository,
        parameterSets: ParameterSetRepository,
        visualizations: VisualizationRepository,
        dashboards: DashboardRepository,
        endpoints: PublishedEndpointVersionRepository,
    ) : this(
        BuiltInPromotableFamilies.readOnlyRegistry(pipelines, templates, parameterSets, visualizations, dashboards, endpoints),
    )

    /** Every registered portable family's grouped read, in ascending rank order; [read] bounds one family's read. */
    fun projection(
        workspaceId: UUID,
        progress: ReadProgress = ReadProgress.NONE,
        read: (FamilyKey, () -> List<StoredObjectSummary>) -> List<StoredObjectSummary> = { _, body -> body() },
    ): Projection {
        val byFamily = LinkedHashMap<FamilyKey, List<StoredReleaseRow>>(registry.portableKeys.size)
        val legacyRoutes = ArrayList<StoredEndpointReleaseRow>()
        for (family in registry.portableKeys) {
            val summaries = read(family) { summariesOf(workspaceId, family, progress) }
            byFamily[family] = rowsFrom(summaries)
            legacyRoutes += PromotionWireBridge.endpointRowsOf(family, summaries)
        }
        return Projection(byFamily = byFamily, endpoints = legacyRoutes)
    }

    /** Whether the workspace holds an object of [family] submitted as [name], in any lifecycle state. */
    fun exists(
        workspaceId: UUID,
        family: FamilyKey,
        name: String,
    ): Boolean = storageOf(family).existsByName(OwnerScope.Workspace(workspaceId), name)

    /** level 2 — the API family's rows as the legacy wire carries them: the legacy (not promotable) routes included. */
    fun endpointRows(
        workspaceId: UUID,
        progress: ReadProgress = ReadProgress.NONE,
    ): List<StoredEndpointReleaseRow> =
        PromotionWireBridge.endpointRowsOf(FamilyKey.API_ENDPOINT, summariesOf(workspaceId, FamilyKey.API_ENDPOINT, progress))

    /** ONE portable family's grouped read; an object the family marks legacy is never a promotion row. */
    fun rowsOf(
        workspaceId: UUID,
        family: FamilyKey,
        progress: ReadProgress = ReadProgress.NONE,
    ): List<StoredReleaseRow> = rowsFrom(summariesOf(workspaceId, family, progress))

    /** The RELEASED numbers of the object [id] of [family], ascending, each with its stored hash and the name it bears. */
    fun releases(
        workspaceId: UUID,
        family: FamilyKey,
        id: String,
        progress: ReadProgress = ReadProgress.NONE,
    ): List<StoredReleaseVersion> {
        val storage = storageOf(family)
        if (id.isEmpty()) return emptyList()
        val scope = OwnerScope.Workspace(workspaceId)
        return storage
            .listReleasedVersions(scope, ScopedObjectKey(scope, PromotionWireBridge.logicalKeyOf(id)), progress.meter())
            .map { StoredReleaseVersion(it.version, it.bodyHash, it.name) }
    }

    private fun storageOf(family: FamilyKey): PromotableStoragePort<*> = checkNotNull(registry.requirePortable(family).storage)

    private fun summariesOf(
        workspaceId: UUID,
        family: FamilyKey,
        progress: ReadProgress,
    ): List<StoredObjectSummary> = storageOf(family).listStoredObjects(OwnerScope.Workspace(workspaceId), progress.meter())

    private fun rowsFrom(summaries: List<StoredObjectSummary>): List<StoredReleaseRow> =
        summaries.filterNot { it.legacy }.map(PromotionWireBridge::releaseRowOf)

    /**
     * Family-keyed stored-release projection (`byFamily`) retaining compatibility accessors for existing six-family
     * callers and the legacy `PromotionWire.StoredReleases` bridge.
     */
    data class Projection(
        val byFamily: Map<FamilyKey, List<StoredReleaseRow>>,
        val endpoints: List<StoredEndpointReleaseRow> = emptyList(),
    ) {
        constructor(
            templates: List<StoredReleaseRow>,
            parameterSets: List<StoredReleaseRow>,
            pipelines: List<StoredReleaseRow>,
            visualizations: List<StoredReleaseRow>,
            dashboards: List<StoredReleaseRow>,
            endpoints: List<StoredEndpointReleaseRow> = emptyList(),
        ) : this(
            byFamily =
                linkedMapOf(
                    FamilyKey.TEMPLATE to templates,
                    FamilyKey.PARAMETER_SET to parameterSets,
                    FamilyKey.PIPELINE to pipelines,
                    FamilyKey.VISUALIZATION to visualizations,
                    FamilyKey.DASHBOARD to dashboards,
                    FamilyKey.API_ENDPOINT to endpoints.filterNot { it.legacy }.map { it.asReleaseRow() },
                ),
            endpoints = endpoints,
        )

        val templates: List<StoredReleaseRow> get() = byFamily[FamilyKey.TEMPLATE].orEmpty()
        val parameterSets: List<StoredReleaseRow> get() = byFamily[FamilyKey.PARAMETER_SET].orEmpty()
        val pipelines: List<StoredReleaseRow> get() = byFamily[FamilyKey.PIPELINE].orEmpty()
        val visualizations: List<StoredReleaseRow> get() = byFamily[FamilyKey.VISUALIZATION].orEmpty()
        val dashboards: List<StoredReleaseRow> get() = byFamily[FamilyKey.DASHBOARD].orEmpty()

        /** Returns the stored-release rows for any registered portable [family]. */
        fun of(family: FamilyKey): List<StoredReleaseRow> = byFamily[family].orEmpty()

        /** Compatibility copy helper preserving named-arm copies for existing tests and callers. */
        fun copy(
            templates: List<StoredReleaseRow> = this.templates,
            parameterSets: List<StoredReleaseRow> = this.parameterSets,
            pipelines: List<StoredReleaseRow> = this.pipelines,
            visualizations: List<StoredReleaseRow> = this.visualizations,
            dashboards: List<StoredReleaseRow> = this.dashboards,
            endpoints: List<StoredEndpointReleaseRow> = this.endpoints,
        ): Projection =
            Projection(
                byFamily =
                    LinkedHashMap(byFamily).apply {
                        put(FamilyKey.TEMPLATE, templates)
                        put(FamilyKey.PARAMETER_SET, parameterSets)
                        put(FamilyKey.PIPELINE, pipelines)
                        put(FamilyKey.VISUALIZATION, visualizations)
                        put(FamilyKey.DASHBOARD, dashboards)
                        put(FamilyKey.API_ENDPOINT, endpoints.filterNot { it.legacy }.map { it.asReleaseRow() })
                    },
                endpoints = endpoints,
            )

        /** Legacy six-field wire bridge projection; fails if an unrepresentable extension family is present. */
        fun toWire(): PromotionWire.StoredReleases = PromotionWireBridge.toWireStoredReleases(this)

        companion object {
            val EMPTY = Projection(emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
        }
    }

    companion object {
        /** Legacy wire helper: target rows of a level-1 family, or null when missing. */
        fun targetRows(
            inventory: PromotionWire.Inventory,
            family: FamilyKey,
        ): List<PromotionWire.StoredRelease>? {
            val stored = inventory.storedReleases ?: return null
            return when (family) {
                FamilyKey.TEMPLATE -> stored.templates
                FamilyKey.PARAMETER_SET -> stored.parameterSets
                FamilyKey.PIPELINE -> stored.pipelines
                FamilyKey.VISUALIZATION -> stored.visualizations
                FamilyKey.DASHBOARD -> stored.dashboards
                else -> throw IllegalArgumentException("not a level-1 promotion family: $family")
            }
        }

        fun targetEndpointRows(inventory: PromotionWire.Inventory): List<PromotionWire.StoredEndpointRelease>? =
            inventory.storedReleases?.endpoints

        fun readable(inventory: PromotionWire.Inventory): Boolean {
            val level = inventory.promotionSteps ?: 0
            return level >= 1 &&
                PromotionFamilies.RANKED.all { targetRows(inventory, it) != null } &&
                (level < PromotionWire.API_PROMOTION_STEPS || targetEndpointRows(inventory) != null)
        }
    }
}

/** [this] read's progress as the storage ports' meter: the same units and the same clock reads, [WorkMeter.NONE] for none. */
internal fun ReadProgress.meter(): WorkMeter =
    if (this === ReadProgress.NONE) {
        WorkMeter.NONE
    } else {
        object : WorkMeter {
            override fun unit() = this@meter.unit()

            override fun check() = this@meter.check()
        }
    }
