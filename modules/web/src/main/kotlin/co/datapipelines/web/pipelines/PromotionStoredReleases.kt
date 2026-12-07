package co.datapipelines.web.pipelines

import co.datapipelines.application.endpoints.PublishedEndpointVersionRepository
import co.datapipelines.application.endpoints.StoredEndpointReleaseRow
import co.datapipelines.dependencies.FamilyKey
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
 * #523 (promotion-tree-walk R10, §A, §E) — the stored-release read of the five level-1 families, in ONE place for both of
 * its roles. On a TARGET it fills the inventory's `stored_releases`; on a SOURCE it is the source projection the listing
 * rule (R2a), the lens and the planner read: N, the current name, the identity and the pointer word. Five statements,
 * one per family, whatever the number of objects.
 *
 * It also lists the RELEASED numbers of one object (the planner's reader, §B): one statement per object asked.
 *
 * level 2 — the API family is the sixth grouped read ([endpointRows]): its rows carry the route as STORED (path and
 * method), not an id, so they are their own type ([StoredEndpointReleaseRow]) in their own list of the [Projection].
 */
class PromotionStoredReleases(
    private val pipelines: PipelineRepository,
    private val templates: TemplateRepository,
    private val parameterSets: ParameterSetRepository,
    private val visualizations: VisualizationRepository,
    private val dashboards: DashboardRepository,
    /** level 2 — the API family's stored-release read (the sixth grouped read) and its RELEASED numbers. */
    private val endpoints: PublishedEndpointVersionRepository,
) {
    /**
     * The six grouped reads, in family rank: each of the five lists ordered by id as UTF-8 bytes, the API list by the
     * route's path and then its method, as UTF-8 bytes.
     */
    fun projection(workspaceId: UUID): Projection =
        Projection(
            templates = rowsOf(workspaceId, FamilyKey.TEMPLATE),
            parameterSets = rowsOf(workspaceId, FamilyKey.PARAMETER_SET),
            pipelines = rowsOf(workspaceId, FamilyKey.PIPELINE),
            visualizations = rowsOf(workspaceId, FamilyKey.VISUALIZATION),
            dashboards = rowsOf(workspaceId, FamilyKey.DASHBOARD),
            endpoints = endpointRows(workspaceId),
        )

    /**
     * Whether the SUBMITTED [routeKey] names a route of the workspace in any state (R4.2, a caller who is not lensed):
     * false for a string [co.datapipelines.application.endpoints.EndpointRouteKey.parse] does not read, for a path that is
     * not the grammar's ONE canonical spelling, and for a legacy row. One statement at most.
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
     * ONE family's grouped read (the lens reads the two artifact families lazily, §E). #523 r11: the press passes its
     * [progress] (each row mapped and each comparison of the id sort one unit); every other caller keeps [ReadProgress.NONE].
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
            else -> throw IllegalArgumentException("not a level-1 promotion family: $family")
        }

    /**
     * The RELEASED numbers of the object [id] of [family], ascending, each with its stored hash and the name it bears. An
     * id that is not a UUID in a UUID family has no releases (an id the source never minted). #523 r11: each row mapped is
     * one unit of [progress].
     */
    @Suppress("ReturnCount") // a template by name, an API by route key, an unminted id: each answers before the UUID families
    fun releases(
        workspaceId: UUID,
        family: FamilyKey,
        id: String,
        progress: ReadProgress = ReadProgress.NONE,
    ): List<StoredReleaseVersion> {
        if (family == FamilyKey.TEMPLATE) return templates.findReleasedVersions(workspaceId, id, progress)
        if (family == FamilyKey.API_ENDPOINT) {
            // level 2 — an API's id is its route key; a string that names no route has no releases.
            val route =
                co.datapipelines.application.endpoints.EndpointRouteKey
                    .parse(id) ?: return emptyList()
            return endpoints.findReleasedNumbers(workspaceId, route.method, route.path, progress)
        }
        val uuid = runCatching { UUID.fromString(id) }.getOrNull()?.takeIf { it.toString() == id } ?: return emptyList()
        return when (family) {
            FamilyKey.PARAMETER_SET -> parameterSets.findReleasedVersions(workspaceId, uuid, progress)
            FamilyKey.PIPELINE -> pipelines.findReleasedVersions(workspaceId, uuid, progress)
            FamilyKey.VISUALIZATION -> visualizations.findReleasedVersions(workspaceId, uuid, progress)
            FamilyKey.DASHBOARD -> dashboards.findReleasedVersions(workspaceId, uuid, progress)
            else -> throw IllegalArgumentException("not a level-1 promotion family: $family")
        }
    }

    /**
     * The five families' rows, and level 2's API rows ([endpoints]: every stored route with a RELEASED version, legacy rows
     * included — the inventory reports them). [of] reads one of the five lists by its key; a SOURCE that lists, lenses or
     * plans an API leaves the legacy rows out by the repository's own parse verdict (`legacy`), in its own counted pass.
     */
    data class Projection(
        val templates: List<StoredReleaseRow>,
        val parameterSets: List<StoredReleaseRow>,
        val pipelines: List<StoredReleaseRow>,
        val visualizations: List<StoredReleaseRow>,
        val dashboards: List<StoredReleaseRow>,
        val endpoints: List<StoredEndpointReleaseRow> = emptyList(),
    ) {
        fun of(family: FamilyKey): List<StoredReleaseRow> =
            when (family) {
                FamilyKey.TEMPLATE -> templates
                FamilyKey.PARAMETER_SET -> parameterSets
                FamilyKey.PIPELINE -> pipelines
                FamilyKey.VISUALIZATION -> visualizations
                FamilyKey.DASHBOARD -> dashboards
                else -> throw IllegalArgumentException("not a level-1 promotion family: $family")
            }

        /** The wire member: exactly the five lists, each written when empty; the display name does not travel. */
        fun toWire(): PromotionWire.StoredReleases =
            PromotionWire.StoredReleases(
                templates = templates.map(::wireRow),
                parameterSets = parameterSets.map(::wireRow),
                pipelines = pipelines.map(::wireRow),
                visualizations = visualizations.map(::wireRow),
                dashboards = dashboards.map(::wireRow),
                endpoints = endpoints.map(::endpointWireRow),
            )

        /** level 2 — exactly the six members of an API row, the route as stored. */
        private fun endpointWireRow(row: StoredEndpointReleaseRow): PromotionWire.StoredEndpointRelease =
            PromotionWire.StoredEndpointRelease(row.path, row.method, row.newestVersion, row.newestHash, row.pointer, row.currentVersion)

        private fun wireRow(row: StoredReleaseRow): PromotionWire.StoredRelease =
            PromotionWire.StoredRelease(row.id, row.name, row.newestVersion, row.newestHash, row.pointer, row.currentVersion)

        companion object {
            /** An empty projection: a target that stores nothing. */
            val EMPTY = Projection(emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
        }
    }

    companion object {
        /**
         * The target's rows of [family] from an inventory, or null when the inventory cannot give them: no
         * `stored_releases`, or the family's list missing. A missing list is never read as an empty one (§A).
         */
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

        /**
         * level 2 — the target's API rows, or null when the inventory cannot give them: a level-1 answer (no `endpoints`
         * list), or a level-2 answer that lost it. A caller reads null at level 2 as an answer it cannot decode.
         */
        fun targetEndpointRows(inventory: PromotionWire.Inventory): List<PromotionWire.StoredEndpointRelease>? =
            inventory.storedReleases?.endpoints

        /**
         * True when [inventory] is an answer the planner can read: steps reported AND all five lists present, and at level 2
         * or more the API list too. Since #523 r9 the client refuses a step-capable answer without its lists
         * (`malformed_response`), so through the client this is the level test; the list test stays for an inventory built
         * by hand.
         */
        fun readable(inventory: PromotionWire.Inventory): Boolean {
            val level = inventory.promotionSteps ?: 0
            return level >= 1 &&
                PromotionFamilies.RANKED.all { targetRows(inventory, it) != null } &&
                (level < PromotionWire.API_PROMOTION_STEPS || targetEndpointRows(inventory) != null)
        }
    }
}
