package co.datapipelines.web.pipelines

import co.datapipelines.application.endpoints.PublishedEndpointVersionRepository
import co.datapipelines.application.endpoints.StoredEndpointReleaseRow
import co.datapipelines.application.promotion.BuiltInPromotableFamilies
import co.datapipelines.application.promotion.PromotionStagedVersionRepository
import co.datapipelines.application.promotion.StagedVersionRecord
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.PointerState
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
 * Stored-release reads across every registered portable family through its [PromotableStoragePort], merged with
 * inert staged versions from [PromotionStagedVersionRepository] for promotion inventory and onward transfer (#1291).
 */
class PromotionStoredReleases(
    /** The one authority on which families exist; the sender's other reads dispatch through it too. */
    val registry: PromotableFamilyRegistry,
    /** Inert staged versions visible ONLY to promotion inventory and onward transfer (null in read-only unit tests). */
    val stagedVersions: PromotionStagedVersionRepository? = null,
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
        stagedVersions = null,
    )

    /**
     * Every registered portable family's grouped read, in ascending rank order; [read] bounds one family's read. A family of
     * [unread] is answered empty without its read (#1349: a press that sends no page or shape on an enrolled source).
     */
    fun projection(
        workspaceId: UUID,
        progress: ReadProgress = ReadProgress.NONE,
        unread: Set<FamilyKey> = emptySet(),
        read: (FamilyKey, () -> List<StoredObjectSummary>) -> List<StoredObjectSummary> = { _, body -> body() },
    ): Projection {
        val summariesByFamily = LinkedHashMap<FamilyKey, List<StoredObjectSummary>>(registry.portableKeys.size)
        for (family in registry.portableKeys) {
            summariesByFamily[family] =
                if (family in unread) emptyList() else read(family) { summariesOf(workspaceId, family, progress) }
        }
        val stagedByFamily = stagedVersions?.listByWorkspace(workspaceId).orEmpty().groupBy { it.family }
        val byFamily = LinkedHashMap<FamilyKey, List<StoredReleaseRow>>(registry.portableKeys.size)
        val endpointRows = ArrayList<StoredEndpointReleaseRow>()
        for (family in registry.portableKeys) {
            val summaries = summariesByFamily.getValue(family)
            val staged = if (family in unread) emptyList() else stagedByFamily[family].orEmpty()
            byFamily[family] = mergedRows(family, summaries, staged)
            if (family == FamilyKey.API_ENDPOINT) {
                endpointRows += endpointRowsOf(summaries, staged)
            }
        }
        return Projection(byFamily = byFamily, endpoints = endpointRows)
    }

    /** Whether the workspace holds an object of [family] submitted as [name], in any lifecycle state (live or staged). */
    fun exists(
        workspaceId: UUID,
        family: FamilyKey,
        name: String,
    ): Boolean =
        storageOf(family).existsByName(OwnerScope.Workspace(workspaceId), name) ||
            stagedVersions?.findByName(workspaceId, family, name)?.isNotEmpty() == true

    /** ONE portable family's grouped read; an object the family marks legacy is never a promotion row. */
    fun rowsOf(
        workspaceId: UUID,
        family: FamilyKey,
        progress: ReadProgress = ReadProgress.NONE,
    ): List<StoredReleaseRow> =
        mergedRows(
            family,
            summariesOf(workspaceId, family, progress),
            stagedVersions?.listByFamily(workspaceId, family).orEmpty(),
        )

    /** All released + staged version numbers of object [id] of [family], ascending. */
    fun releases(
        workspaceId: UUID,
        family: FamilyKey,
        id: String,
        progress: ReadProgress = ReadProgress.NONE,
    ): List<StoredReleaseVersion> {
        val storage = storageOf(family)
        if (id.isEmpty()) return emptyList()
        val scope = OwnerScope.Workspace(workspaceId)
        val logicalKey = PromotionIdentities.logicalKeyOf(family, id)
        val eligible =
            storage
                .listReleasedVersions(scope, ScopedObjectKey(scope, logicalKey), progress.meter())
                .map { StoredReleaseVersion(it.version, it.bodyHash, it.name) }
        val staged =
            stagedVersions
                ?.findByIdentity(workspaceId, family, logicalKey)
                .orEmpty()
                .map { StoredReleaseVersion(it.version, it.bodyHash, it.logicalName) }
        if (staged.isEmpty()) return eligible
        val merged = LinkedHashMap<Int, StoredReleaseVersion>()
        eligible.forEach { merged[it.version] = it }
        staged.forEach { merged.putIfAbsent(it.version, it) }
        return merged.values.sortedBy { it.version }
    }

    /** Exact eligible + staged stored releases for envelope v1 `GET /api/v1/promotion/inventory`. */
    fun inventoryReleases(
        workspaceId: UUID,
        family: FamilyKey,
        stagedForFamily: List<StagedVersionRecord> = stagedVersions?.listByFamily(workspaceId, family).orEmpty(),
    ): List<PromotionWire.StoredRelease> {
        val promotable = registry.requirePortable(family)
        val storage = checkNotNull(promotable.storage)
        val defaultFormat = checkNotNull(promotable.descriptor.highestFormatVersion())
        val scope = OwnerScope.Workspace(workspaceId)
        val liveSummaries = storage.listStoredObjects(scope, WorkMeter.NONE)
        val livePointer =
            liveSummaries.associate { summary ->
                val state = PromotionIdentities.wirePointerOf(summary.pointer)
                val current = summary.currentVersion.takeIf { summary.pointer == PointerState.RELEASE }
                summary.key.key to (state to current)
            }
        val rows = ArrayList<PromotionWire.StoredRelease>()
        liveSummaries.forEach { summary ->
            val (pointerState, currentVersion) = livePointer.getValue(summary.key.key)
            storage.listReleasedVersions(scope, summary.key, WorkMeter.NONE).forEach { rel ->
                rows +=
                    PromotionWire.StoredRelease(
                        identity = summary.key.key.components,
                        name = summary.name,
                        version = rel.version,
                        bodyHash = rel.bodyHash,
                        formatVersion = defaultFormat,
                        visibility = PromotionWire.VISIBILITY_ELIGIBLE,
                        currentVersion = currentVersion,
                        pointerState = pointerState,
                    )
            }
        }
        stagedForFamily.forEach { staged ->
            val (pointerState, currentVersion) = livePointer[staged.canonicalIdentity] ?: (PromotionWire.POINTER_NONE to null)
            rows +=
                PromotionWire.StoredRelease(
                    identity = staged.canonicalIdentity.components,
                    name = staged.logicalName,
                    version = staged.version,
                    bodyHash = staged.bodyHash,
                    formatVersion = staged.formatVersion,
                    visibility = PromotionWire.VISIBILITY_STAGED,
                    currentVersion = currentVersion,
                    pointerState = pointerState,
                )
        }
        return rows.sortedWith(compareBy<PromotionWire.StoredRelease> { LogicalObjectKey(it.identity) }.thenBy { it.version })
    }

    /** Exact eligible + staged release for onward transfer; returns null if neither store holds it. */
    fun findStagedExact(
        workspaceId: UUID,
        family: FamilyKey,
        key: LogicalObjectKey,
        version: Int,
    ): StagedVersionRecord? = stagedVersions?.findExact(workspaceId, family, key, version)

    private fun storageOf(family: FamilyKey): PromotableStoragePort<*> = checkNotNull(registry.requirePortable(family).storage)

    private fun summariesOf(
        workspaceId: UUID,
        family: FamilyKey,
        progress: ReadProgress,
    ): List<StoredObjectSummary> = storageOf(family).listStoredObjects(OwnerScope.Workspace(workspaceId), progress.meter())

    private fun mergedRows(
        family: FamilyKey,
        summaries: List<StoredObjectSummary>,
        staged: List<StagedVersionRecord>,
    ): List<StoredReleaseRow> {
        val byKey = LinkedHashMap<LogicalObjectKey, StoredReleaseRow>()
        summaries.filterNot { it.legacy }.forEach { summary ->
            byKey[summary.key.key] = PromotionIdentities.releaseRowOf(summary)
        }
        staged.groupBy { it.canonicalIdentity }.forEach { (key, records) ->
            val top = records.maxBy { it.version }
            val existing = byKey[key]
            if (existing == null || top.version > existing.newestVersion) {
                byKey[key] =
                    StoredReleaseRow(
                        id = PromotionIdentities.legacyIdOf(family, key),
                        name = top.logicalName,
                        displayName = top.displayName.takeUnless { family == FamilyKey.API_ENDPOINT },
                        newestVersion = top.version,
                        newestHash = top.bodyHash,
                        pointer = StoredReleaseRow.POINTER_RELEASE,
                        currentVersion = existing?.currentVersion,
                        keyComponents = key.components,
                    )
            }
        }
        return byKey.values.toList()
    }

    private fun endpointRowsOf(
        summaries: List<StoredObjectSummary>,
        staged: List<StagedVersionRecord>,
    ): List<StoredEndpointReleaseRow> {
        val byKey = LinkedHashMap<LogicalObjectKey, StoredEndpointReleaseRow>()
        summaries.forEach {
            val (path, method) = it.key.key.components
            byKey[it.key.key] =
                StoredEndpointReleaseRow(path, method, it.legacy, it.newestVersion, it.newestHash, it.pointer.wire, it.currentVersion)
        }
        staged.groupBy { it.canonicalIdentity }.forEach { (key, records) ->
            if (key.components.size != 2) return@forEach
            val top = records.maxBy { it.version }
            val existing = byKey[key]
            if (existing == null || top.version > existing.newestVersion) {
                byKey[key] =
                    StoredEndpointReleaseRow(
                        path = key.components[0],
                        method = key.components[1],
                        legacy = false,
                        newestVersion = top.version,
                        newestHash = top.bodyHash,
                        pointer = StoredReleaseRow.POINTER_RELEASE,
                        currentVersion = existing?.currentVersion,
                    )
            }
        }
        return byKey.values.toList()
    }

    /** Family-keyed stored-release projection (`byFamily`) across all registered portable families. */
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

        fun of(family: FamilyKey): List<StoredReleaseRow> = byFamily[family].orEmpty()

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

        companion object {
            val EMPTY = Projection(emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
        }
    }

    companion object {
        /** Envelope v1 inventory is readable iff `envelope_version == 1`. */
        fun readable(inventory: PromotionWire.Inventory): Boolean = inventory.envelopeVersion == PromotionWire.ENVELOPE_VERSION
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
