package co.datapipelines.web.pipelines

import co.datapipelines.application.endpoints.PublishedEndpointVersionRepository
import co.datapipelines.application.endpoints.StoredEndpointReleaseRow
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.dependencies.StoredObjectSummary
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
 * #523 / #1290 (P01a A3) — family-keyed stored-release reads across every registered portable family.
 *
 * Built-in families keep their single grouped SQL statement per family (preserving `PromotionStoredReleasesStatementCountTest`
 * and `ReadProgress` metering), while any additional registered portable family dispatches directly through its
 * `PromotableFamily.storage` port without touching this class.
 */
@Suppress("LongParameterList") // built-in repository fast paths plus optional unified registry
class PromotionStoredReleases(
    private val pipelines: PipelineRepository,
    private val templates: TemplateRepository,
    private val parameterSets: ParameterSetRepository,
    private val visualizations: VisualizationRepository,
    private val dashboards: DashboardRepository,
    private val endpoints: PublishedEndpointVersionRepository,
    private val registry: PromotableFamilyRegistry? = null,
) {
    /**
     * All registered portable families' grouped reads in ascending rank order: built-in six plus any registered
     * portable extension family.
     */
    fun projection(workspaceId: UUID): Projection {
        val portableKeys = registry?.portableKeys ?: PromotionFamilies.ALL
        val byFamily = LinkedHashMap<FamilyKey, List<StoredReleaseRow>>(portableKeys.size)
        var rawEndpoints: List<StoredEndpointReleaseRow> = emptyList()
        for (family in portableKeys) {
            if (family == FamilyKey.API_ENDPOINT) {
                rawEndpoints = endpointRows(workspaceId)
                byFamily[family] = rawEndpoints.filterNot { it.legacy }.map { it.asReleaseRow() }
            } else {
                byFamily[family] = rowsOf(workspaceId, family)
            }
        }
        return Projection(byFamily = byFamily, endpoints = rawEndpoints)
    }

    /**
     * Whether the SUBMITTED [routeKey] names a canonical non-legacy route of the workspace in any state.
     */
    fun endpointExists(
        workspaceId: UUID,
        routeKey: String,
    ): Boolean {
        val route =
            co.datapipelines.application.endpoints.EndpointRouteKey
                .parse(routeKey) ?: return false
        val canonical =
            co.datapipelines.application.endpoints.EndpointPath
                .parse(route.path)
                .getOrNull()
                ?.pattern == route.path
        return canonical && endpoints.findEntity(workspaceId, route.method, route.path) != null
    }

    /** level 2 — the API family's grouped read: one row per route with a RELEASED version, legacy rows included. */
    fun endpointRows(
        workspaceId: UUID,
        progress: ReadProgress = ReadProgress.NONE,
    ): List<StoredEndpointReleaseRow> = endpoints.findStoredReleases(workspaceId, progress)

    /**
     * ONE portable family's grouped read. Built-in five families preserve metered SQL reads; `api_endpoint` returns
     * canonical non-legacy rows; any registered portable extension dispatches through [PromotableFamilyRegistry].
     */
    fun rowsOf(
        workspaceId: UUID,
        family: FamilyKey,
        progress: ReadProgress = ReadProgress.NONE,
    ): List<StoredReleaseRow> =
        when (family) {
            FamilyKey.TEMPLATE -> templates.findStoredReleases(workspaceId, progress)
            FamilyKey.PARAMETER_SET -> parameterSets.findStoredReleases(workspaceId, progress)
            FamilyKey.PIPELINE -> pipelines.findStoredReleases(workspaceId, progress)
            FamilyKey.VISUALIZATION -> visualizations.findStoredReleases(workspaceId, progress)
            FamilyKey.DASHBOARD -> dashboards.findStoredReleases(workspaceId, progress)
            FamilyKey.API_ENDPOINT -> endpointRows(workspaceId, progress).filterNot { it.legacy }.map { it.asReleaseRow() }
            else -> rowsFromRegistry(workspaceId, family, progress)
        }

    /**
     * The RELEASED numbers of the object [id] of [family], ascending, each with its stored hash and the name it bears.
     */
    @Suppress("ReturnCount") // template, API, UUID families, and generic registry extensions each resolve cleanly
    fun releases(
        workspaceId: UUID,
        family: FamilyKey,
        id: String,
        progress: ReadProgress = ReadProgress.NONE,
    ): List<StoredReleaseVersion> {
        if (family == FamilyKey.TEMPLATE) return templates.findReleasedVersions(workspaceId, id, progress)
        if (family == FamilyKey.API_ENDPOINT) {
            val route =
                co.datapipelines.application.endpoints.EndpointRouteKey
                    .parse(id) ?: return emptyList()
            return endpoints.findReleasedNumbers(workspaceId, route.method, route.path, progress)
        }
        if (family in UUID_FAMILIES) {
            val uuid = runCatching { UUID.fromString(id) }.getOrNull()?.takeIf { it.toString() == id } ?: return emptyList()
            return when (family) {
                FamilyKey.PARAMETER_SET -> parameterSets.findReleasedVersions(workspaceId, uuid, progress)
                FamilyKey.PIPELINE -> pipelines.findReleasedVersions(workspaceId, uuid, progress)
                FamilyKey.VISUALIZATION -> visualizations.findReleasedVersions(workspaceId, uuid, progress)
                FamilyKey.DASHBOARD -> dashboards.findReleasedVersions(workspaceId, uuid, progress)
                else -> emptyList()
            }
        }
        return releasesFromRegistry(workspaceId, family, id, progress)
    }

    private fun rowsFromRegistry(
        workspaceId: UUID,
        family: FamilyKey,
        progress: ReadProgress,
    ): List<StoredReleaseRow> {
        val reg = registry ?: throw IllegalArgumentException("not a registered promotion family: $family")
        val storage = checkNotNull(reg.requirePortable(family).storage)
        val rows = storage.listStoredObjects(OwnerScope.Workspace(workspaceId))
        return rows
            .filterNot { it.legacy }
            .map { summary ->
                progress.unit()
                summaryToRow(summary)
            }
    }

    private fun releasesFromRegistry(
        workspaceId: UUID,
        family: FamilyKey,
        id: String,
        progress: ReadProgress,
    ): List<StoredReleaseVersion> {
        val reg = registry ?: throw IllegalArgumentException("not a registered promotion family: $family")
        val storage = checkNotNull(reg.requirePortable(family).storage)
        val key = LogicalObjectKey.decodeOrNull(id) ?: LogicalObjectKey.of(id)
        val scope = OwnerScope.Workspace(workspaceId)
        return storage.listReleasedVersions(scope, co.datapipelines.dependencies.ScopedObjectKey(scope, key)).map {
            progress.unit()
            StoredReleaseVersion(it.version, it.bodyHash, it.name)
        }
    }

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
        private val UUID_FAMILIES =
            setOf(FamilyKey.PARAMETER_SET, FamilyKey.PIPELINE, FamilyKey.VISUALIZATION, FamilyKey.DASHBOARD)

        fun summaryToRow(summary: StoredObjectSummary): StoredReleaseRow =
            StoredReleaseRow(
                id = summary.legacyId,
                name = summary.name,
                displayName = summary.displayName,
                newestVersion = summary.newestVersion,
                newestHash = summary.newestHash,
                pointer = summary.pointer.wire,
                currentVersion = summary.currentVersion,
                keyComponents = summary.key.key.components,
            )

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
