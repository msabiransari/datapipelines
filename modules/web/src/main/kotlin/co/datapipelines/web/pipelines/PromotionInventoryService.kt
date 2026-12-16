package co.datapipelines.web.pipelines

import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.auth.WorkspaceNotFoundException
import co.datapipelines.auth.WorkspaceRepository
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.templates.TemplateRepository
import java.util.UUID

/**
 * The RECEIVER's answer to "what do you already have?" (versioning §10.2, rest-api §18.1).
 *
 * Everything a sender needs to compute the delta, in ONE read: the per-pipeline and
 * per-template `(name, current_version, body_hash)` triples, the datasource names §10.5's
 * pre-validation checks against, and the target's own posture.
 *
 * ## Why both arms filter RELEASED
 * D63 permits the current pointer to name a draft after a development-posture discard
 * fallback or manual switch (versioning §3.4). Under the #563 ruling (§10.2), that object is
 * not promotable until the pointer names a release. The wire therefore ships only RELEASED
 * pointer rows: what a promoter may promote, never a draft's version or hash.
 *
 * ## The stepped promotion (#523)
 * `promotion_steps` says which steps this receiver accepts (level 2: 2 — one object, or one group, per step, and an API as a
 * row of its own; a level-1 server said 1), and
 * `stored_releases` gives, per object that stores a RELEASED version, T (the highest stored RELEASED number), its hash and
 * the pointer word — the only member a sender on this version plans against (R10). The older lists above stay as they
 * were for an older sender; this version's sender does not read them. `lake_table_states` (#792) says this server answers
 * the lake question, always `true`.
 *
 * ## Workspace by NAME
 * Workspace names are a global namespace (§13.12 `duplicate_name`), so a name is the one
 * identifier that means the same thing on both deployments — the ids do not. An unknown name
 * is `workspace.not_found` (404): the promotion peer is a trusted deployment, not a principal
 * probing for existence, so the no-oracle rule that hides unknown workspaces from ordinary
 * callers does not apply to it.
 */
@Suppress("LongParameterList") // one constructor-injected read per family the inventory reports, plus #523's stored releases
class PromotionInventoryService(
    private val workspaces: WorkspaceRepository,
    private val pipelines: PipelineRepository,
    private val templates: TemplateRepository,
    private val datasources: DatasourceRegistry,
    private val deploymentName: String,
    private val authoringEnabled: Boolean,
    /** #194 lane D — the parameter sets (the record's §8.3). Required: the inventory never silently omits them (#300). */
    private val parameterSets: co.datapipelines.parameters.ParameterSetRepository,
    /** #10 L1c — the two transfer families' current releases, the sender's delta input for them. */
    private val visualizations: co.datapipelines.visualization.VisualizationService,
    private val dashboards: co.datapipelines.visualization.DashboardService,
    /** #523 (R10), level 2 — the six grouped stored-release reads behind `stored_releases`. */
    private val storedReleases: PromotionStoredReleases,
) {
    /** The inventory of [workspaceName], or [WorkspaceNotFoundException] when this deployment has no such workspace. */
    fun inventoryOf(workspaceName: String): PromotionWire.Inventory {
        val workspaceId = workspaceIdOf(workspaceName)
        return PromotionWire.Inventory(
            deployment = deploymentName,
            authoringEnabled = authoringEnabled,
            workspace = workspaceName,
            pipelines = pipelineEntries(workspaceId),
            templates = templateEntries(workspaceId),
            datasources = datasourceNames(workspaceId),
            parameterSets = parameterSetEntries(workspaceId),
            visualizations = artifactEntries(visualizations.currentVersions(workspaceId)),
            dashboards = artifactEntries(dashboards.currentVersions(workspaceId)),
            // #1040 — this build imports method-bearing routes exactly pinned; the advertisement is a property of
            // the binary (what it can store faithfully), never of the mutations-enabled serving switch.
            endpointCapabilities = EndpointPromotion.CAPABILITIES,
            // #523 (R10), level 2: one object, or one group, per step; an API is a row and a step of its own.
            promotionSteps = PromotionWire.PROMOTION_STEPS,
            storedReleases = storedReleases.projection(workspaceId).toWire(),
            // #792: this build answers the lake question (rest-api §18.3).
            lakeTableStates = true,
        )
    }

    /** The names of the datasources [workspaceId] may use here, sorted: what a release's local requirements are met from. */
    fun datasourceNames(workspaceId: UUID): List<String> = datasources.listVisible(workspaceId = workspaceId).map { it.name }.sorted()

    /** The workspace id behind [workspaceName], for callers that then read it directly. */
    fun workspaceIdOf(workspaceName: String): UUID = contextFor(workspaceName).id

    /**
     * The resolved workspace, as the context a principal carries.
     *
     * The receiver stamps this onto the promotion principal for the duration of an import
     * (see [PromotionReceiveService]) — several resolvers on the write path read the ACTIVE
     * workspace off the principal rather than taking it as a parameter, and a promotion
     * payload's workspace is the honest answer for them.
     */
    fun contextFor(workspaceName: String): WorkspaceContext =
        workspaces.findByName(workspaceName)?.let { WorkspaceContext(it.id, it.name) }
            ?: throw WorkspaceNotFoundException(workspaceName)

    /**
     * One entry per live pipeline. The per-pipeline version read is a second query each — the
     * inventory is workspace-scale and answered once per promotion, and the alternative is a
     * new repository join in `pipeline-contract`, which this round's fence deliberately keeps
     * to the error codes.
     */
    private fun pipelineEntries(workspaceId: UUID): List<PromotionWire.Entry> =
        pipelines
            .findAll(workspaceId)
            .mapNotNull { record ->
                pipelines
                    .findCurrentVersionDetail(workspaceId, record.id)
                    ?.takeIf { it.status == PipelineVersionStatus.RELEASED }
                    ?.let { version ->
                        // Use the released pointer row's own number, never a draft fallback.
                        PromotionWire.Entry(record.name, version.version, version.bodyHash)
                    }
            }.sortedBy { it.name }

    /** One entry per live template whose CURRENT version is RELEASED. */
    private fun templateEntries(workspaceId: UUID): List<PromotionWire.Entry> {
        val entries = mutableListOf<PromotionWire.Entry>()
        var offset = 0
        while (true) {
            val page = templates.list(workspaceId = workspaceId, offset = offset, limit = PAGE, releasedOnly = true)
            page.forEach { entries += PromotionWire.Entry(it.id, it.version, it.bodyHash) }
            if (page.size < PAGE) break
            offset += PAGE
        }
        return entries.sortedBy { it.name }
    }

    /** One entry per live parameter set's current RELEASED version (the promoter lens's input). */
    private fun parameterSetEntries(workspaceId: UUID): List<PromotionWire.Entry> =
        parameterSets
            .findCurrentVersions(workspaceId)
            .map { PromotionWire.Entry(it.name, it.version, it.bodyHash) }
            .sortedBy { it.name }

    /**
     * One entry per live artifact's current RELEASED version (#10 L1c) — `currentVersions` holds released
     * pointers only (a draft never enters), NO lens: the receiver's own inventory is the whole-truth input
     * the sender's delta is computed against.
     */
    private fun artifactEntries(current: List<co.datapipelines.visualization.CurrentArtifactVersion>): List<PromotionWire.Entry> =
        current.map { PromotionWire.Entry(it.name, it.version, it.bodyHash) }.sortedBy { it.name }

    private companion object {
        /** `TemplateRepository.MAX_PAGE_LIMIT`; the loop above pages rather than assuming one page. */
        const val PAGE = 200
    }
}
