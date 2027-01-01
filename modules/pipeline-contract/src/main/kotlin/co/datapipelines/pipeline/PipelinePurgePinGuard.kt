package co.datapipelines.pipeline

import co.datapipelines.typesystem.DatapipelinesException
import java.util.UUID

/** Private page references are projected before leaving their owner. Hidden references still prevent removal. */
data class PageVersionPin(
    val pageId: UUID,
    val version: Int,
)

/** A site exposure grant pinning a pipeline version (#1349 P-11): disclosed only when visible to the caller. */
data class SiteGrantPin(
    val siteId: UUID,
    val grantId: UUID,
)

data class PageBlockers(
    val visible: List<PageVersionPin> = emptyList(),
    val concealed: Boolean = false,
    /** Visible, current-installation site grants; a grant the caller may not see only sets [concealed]. */
    val siteGrants: List<SiteGrantPin> = emptyList(),
) {
    val blocked: Boolean get() = concealed || visible.isNotEmpty() || siteGrants.isNotEmpty()
}

/** Entity checks pass a null version. Version checks match the exact addressed pin. */
fun interface PipelinePageReferences {
    fun pins(
        workspace: UUID,
        name: String,
        version: Int?,
    ): PageBlockers

    /**
     * #1354 A2: passes verified `site.manage` disclosure context from the calling transport.
     * Implementations that do not override this method fall back to their default visibility.
     */
    fun pins(
        workspace: UUID,
        name: String,
        version: Int?,
        siteGrantsVisible: Boolean,
    ): PageBlockers = pins(workspace, name, version)

    companion object {
        /** Direct isolated assemblies without a Pages store. Web always binds the database adapter. */
        val NONE = PipelinePageReferences { _, _, _ -> PageBlockers() }
    }
}

/**
 * The shared pin preflight for pipeline discard and purge, before any destructive write: parent pipelines, dashboards
 * and — since #786 B.4 (record §14, A39) — live API versions and live schedules.
 *
 * Pipeline management roles read the native references directly. Pages can also hold staged
 * or concealed versions. The Pages port returns just their blocking decision alongside visible
 * addresses. The refusal and the dialog use this same projection.
 */
class PipelinePurgePinGuard(
    private val pipelines: PipelineRepository,
    private val dashboards: PipelineVersionConsumers,
    private val endpointVersions: EndpointVersionConsumers,
    private val schedules: ScheduleConsumers,
    private val designs: PipelinePageReferences = PipelinePageReferences.NONE,
) {
    /** Everything that pins one pipeline version, by consumer family. */
    data class Pinners(
        val pipelines: List<TemplatePin> = emptyList(),
        val dashboards: List<DashboardPin> = emptyList(),
        val endpointVersions: List<EndpointVersionPin> = emptyList(),
        val schedules: List<SchedulePin> = emptyList(),
        val pages: PageBlockers = PageBlockers(),
    ) {
        val isEmpty: Boolean
            get() = pipelines.isEmpty() && dashboards.isEmpty() && endpointVersions.isEmpty() && schedules.isEmpty() && !pages.blocked
    }

    /** A sole draft takes the entity: dashboards, API versions and schedules are checked across all stored versions. */
    fun refuseIfDraftPinned(
        workspaceId: UUID,
        record: PipelineRecord,
        version: Int,
        siteGrantsVisible: Boolean = false,
    ) {
        refuseIfPinned(
            workspaceId = workspaceId,
            record = record,
            version = version,
            entityPurge = pipelines.listVersions(workspaceId, record.id).size == 1,
            siteGrantsVisible = siteGrantsVisible,
        )
    }

    /** Parent pipelines always use live exact pins; only the other families' scope changes for entity purge. */
    fun refuseIfPinned(
        workspaceId: UUID,
        record: PipelineRecord,
        version: Int,
        entityPurge: Boolean = false,
        siteGrantsVisible: Boolean = false,
    ) {
        val pinners = pinnersOf(workspaceId, record, version, entityPurge, siteGrantsVisible)
        if (!pinners.isEmpty) throw pinned(record, version, pinners)
    }

    /** The consumer reads [refuseIfPinned] judges, also the discard concurrency recovery's re-read. */
    fun pinnersOf(
        workspaceId: UUID,
        record: PipelineRecord,
        version: Int,
        entityPurge: Boolean = false,
        siteGrantsVisible: Boolean = false,
    ): Pinners =
        Pinners(
            pages = designs.pins(workspaceId, record.name, version.takeUnless { entityPurge }, siteGrantsVisible),
            pipelines = pipelines.findLiveParentsPinningVersion(workspaceId, record.name, version),
            dashboards =
                if (entityPurge) {
                    dashboards.anyVersionPins(workspaceId, record.name)
                } else {
                    dashboards.liveVersionPins(workspaceId, record.name, version)
                },
            endpointVersions =
                if (entityPurge) {
                    endpointVersions.anyVersionPins(workspaceId, record.name)
                } else {
                    endpointVersions.liveVersionPins(workspaceId, record.name, version)
                },
            schedules =
                if (entityPurge) {
                    schedules.anyVersionPins(workspaceId, record.name)
                } else {
                    schedules.liveVersionPins(workspaceId, record.name, version)
                },
        )

    /** The existing pinned refusal shape, shared with the discard concurrency recovery. */
    fun pinned(
        record: PipelineRecord,
        version: Int,
        pinners: Pinners,
    ): DatapipelinesException =
        DatapipelinesException(
            code = PipelineErrorCodes.Versioning.PINNED,
            message =
                "Version $version of '${record.name.truncateForError()}' is pinned by " +
                    listOfNotNull(
                        pinners.pipelines.takeIf { it.isNotEmpty() }?.let { "${it.size} live pipeline version(s)" },
                        pinners.dashboards.takeIf { it.isNotEmpty() }?.let { "${it.size} dashboard version(s)" },
                        pinners.endpointVersions.takeIf { it.isNotEmpty() }?.let { "${it.size} API version(s)" },
                        "a protected reference".takeIf { pinners.pages.blocked },
                        pinners.schedules.takeIf { it.isNotEmpty() }?.let { "${it.size} schedule(s)" },
                    ).joinToString(" and ") +
                    "; discard or repoint them first.",
            details =
                buildMap<String, Any> {
                    put("pipeline_id", record.id.toString())
                    put("version", version)
                    put(
                        "pinned_by",
                        pinners.pipelines.map {
                            mapOf(
                                "pipeline" to it.pipelineName,
                                "version" to it.pipelineVersion,
                                "node" to it.nodeId,
                            )
                        },
                    )
                    putPages(pinners.pages)
                    if (pinners.dashboards.isNotEmpty()) {
                        put(
                            "referencing_dashboards",
                            pinners.dashboards.map { mapOf("dashboard" to it.name, "version" to it.version, "status" to it.status.name) },
                        )
                    }
                    if (pinners.endpointVersions.isNotEmpty()) {
                        put(
                            "referencing_api_versions",
                            pinners.endpointVersions.map {
                                mapOf(
                                    "path" to it.path,
                                    "version" to it.version,
                                    "status" to it.status.name,
                                    "pipeline_version" to it.pipelineVersion,
                                )
                            },
                        )
                    }
                    if (pinners.schedules.isNotEmpty()) {
                        put(
                            "referencing_schedules",
                            pinners.schedules.map { mapOf("schedule" to it.name, "pipeline_version" to it.pipelineVersion) },
                        )
                    }
                },
        )

    /**
     * The page part of [pinned]'s details, the one disclosure projection every pinned surface uses: `referencing_pages`
     * for visible versions only, `referencing_site_grants` (#1349 P-11) for visible current site grants only, each exactly
     * `{site_id, grant_id}`, and a concealed reference admitted only as `pins_hidden`, never by identity or count.
     */
    private fun MutableMap<String, Any>.putPages(pages: PageBlockers) {
        if (pages.concealed) put("pins_hidden", true)
        if (pages.visible.isNotEmpty()) {
            put("referencing_pages", pages.visible.map { mapOf("page_id" to it.pageId.toString(), "version" to it.version) })
        }
        if (pages.siteGrants.isNotEmpty()) {
            put(
                "referencing_site_grants",
                pages.siteGrants.map { mapOf("site_id" to it.siteId.toString(), "grant_id" to it.grantId.toString()) },
            )
        }
    }
}
