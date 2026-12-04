package co.datapipelines.web.pipelines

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
 */
class PromotionStoredReleases(
    private val pipelines: PipelineRepository,
    private val templates: TemplateRepository,
    private val parameterSets: ParameterSetRepository,
    private val visualizations: VisualizationRepository,
    private val dashboards: DashboardRepository,
) {
    /** The five grouped reads, in family rank: each list ordered by id as UTF-8 bytes. */
    fun projection(workspaceId: UUID): Projection =
        Projection(
            templates = rowsOf(workspaceId, FamilyKey.TEMPLATE),
            parameterSets = rowsOf(workspaceId, FamilyKey.PARAMETER_SET),
            pipelines = rowsOf(workspaceId, FamilyKey.PIPELINE),
            visualizations = rowsOf(workspaceId, FamilyKey.VISUALIZATION),
            dashboards = rowsOf(workspaceId, FamilyKey.DASHBOARD),
        )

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
    fun releases(
        workspaceId: UUID,
        family: FamilyKey,
        id: String,
        progress: ReadProgress = ReadProgress.NONE,
    ): List<StoredReleaseVersion> {
        if (family == FamilyKey.TEMPLATE) return templates.findReleasedVersions(workspaceId, id, progress)
        val uuid = runCatching { UUID.fromString(id) }.getOrNull()?.takeIf { it.toString() == id } ?: return emptyList()
        return when (family) {
            FamilyKey.PARAMETER_SET -> parameterSets.findReleasedVersions(workspaceId, uuid, progress)
            FamilyKey.PIPELINE -> pipelines.findReleasedVersions(workspaceId, uuid, progress)
            FamilyKey.VISUALIZATION -> visualizations.findReleasedVersions(workspaceId, uuid, progress)
            FamilyKey.DASHBOARD -> dashboards.findReleasedVersions(workspaceId, uuid, progress)
            else -> throw IllegalArgumentException("not a level-1 promotion family: $family")
        }
    }

    /** The five families' rows. [of] reads one family's list by its key. */
    data class Projection(
        val templates: List<StoredReleaseRow>,
        val parameterSets: List<StoredReleaseRow>,
        val pipelines: List<StoredReleaseRow>,
        val visualizations: List<StoredReleaseRow>,
        val dashboards: List<StoredReleaseRow>,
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
            )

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
         * True when [inventory] is a level-1 answer the planner can read: steps reported AND all five lists present. Since
         * #523 r9 the client refuses a step-capable answer without the five lists (`malformed_response`), so through the
         * client this is the level test; the list test stays for an inventory built by hand.
         */
        fun readable(inventory: PromotionWire.Inventory): Boolean =
            (inventory.promotionSteps ?: 0) >= 1 &&
                PromotionFamilies.RANKED.all { targetRows(inventory, it) != null }
    }
}
