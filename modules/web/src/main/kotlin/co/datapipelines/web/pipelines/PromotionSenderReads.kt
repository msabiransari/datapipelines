package co.datapipelines.web.pipelines

import co.datapipelines.application.dependencies.ReleasePlanningWalk
import co.datapipelines.application.dependencies.StatementBoundReached
import co.datapipelines.application.dependencies.StatementCeiling
import co.datapipelines.dependencies.Deadline
import co.datapipelines.dependencies.DeadlineExceeded
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.GraphSnapshot
import co.datapipelines.parameters.ParameterSetRepository
import co.datapipelines.pipeline.PipelineJson
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.release.ReadProgress
import co.datapipelines.pipeline.release.ReleaseNodeIdentity
import co.datapipelines.templates.ScriptBlocks
import co.datapipelines.templates.Template
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.visualization.DashboardRepository
import co.datapipelines.visualization.VisualizationRepository
import co.datapipelines.web.parameters.ParameterSetPromotion
import co.datapipelines.web.visualizations.DashboardPromotion
import co.datapipelines.web.visualizations.VisualizationPromotion
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.springframework.transaction.support.TransactionOperations
import java.time.Duration
import java.util.UUID

/**
 * #523 (§B, §C) — what the SENDER reads of itself for one press: the planner's [PromotionSource] (whether a name exists,
 * the RELEASED numbers of an object, the raw tree of one exact release through [ReleasePlanningWalk.snapshot] with the
 * caller's authority), over the stored-release read and the family repositories.
 *
 * ## Every read is bounded by the press's deadline (R1 (1), R11)
 * The walk bounds its own statements. [PromotionSource.exists] and [PromotionSource.releases] are reads of their own, and
 * the planner's LAST data read is often one of them (the RELEASED numbers of a pinned object the walk just reached). Each
 * runs in its own planning transaction ([transactions]) under the [ceiling], every statement bounded by the smaller of
 * [statementLimit] and the press's time left, read when the statement starts — so a read blocked on the database ends at
 * the press's deadline and not when the lock is released. A read the press's deadline ended is [DeadlineExceeded] (the
 * planner's `plan_limit_exceeded`); one the statement limit ended first is the family's `metadata_unavailable`, as the
 * walk answers for its own bound. The [ceiling] has no default: production names it, as every release source does
 * (`ReleaseStatementCeilingWiringTest`). The other two default to no transaction and no statement limit: hand-built
 * unit tests.
 */
@Suppress("LongParameterList") // the five family repositories and the three bounds of a read
class PromotionSourceReads(
    private val storedReleases: PromotionStoredReleases,
    private val walk: ReleasePlanningWalk,
    private val pipelines: PipelineRepository,
    private val templates: TemplateRepository,
    private val parameterSets: ParameterSetRepository,
    private val visualizations: VisualizationRepository,
    private val dashboards: DashboardRepository,
    private val ceiling: StatementCeiling,
    private val transactions: TransactionOperations = TransactionOperations.withoutTransaction(),
    private val statementLimit: Duration? = null,
) {
    /**
     * #523 r9 (R11) — the press's source projection (§A's stored-release read on this server): the six grouped reads in
     * family rank (the API's at level 2 too), ONE data statement each, each a bounded read of its family under the
     * press's [deadline] (its own planning transaction, the ceiling, the statement limit). The page and the lens keep
     * [PromotionStoredReleases]'s unbounded entry; only the press reads through here. #523 r11: the read's JVM work —
     * each row the repository maps and each comparison of its id sort — counts on [progress], which ends it in progress
     * at the press's deadline (the statement ceiling bounds the database's work, not this).
     */
    fun projection(
        workspaceId: UUID,
        deadline: Deadline,
        progress: ReadProgress = ReadProgress.NONE,
    ): PromotionStoredReleases.Projection {
        fun rows(family: FamilyKey) = bounded(family, deadline) { storedReleases.rowsOf(workspaceId, family, progress) }
        return PromotionStoredReleases.Projection(
            templates = rows(FamilyKey.TEMPLATE),
            parameterSets = rows(FamilyKey.PARAMETER_SET),
            pipelines = rows(FamilyKey.PIPELINE),
            visualizations = rows(FamilyKey.VISUALIZATION),
            dashboards = rows(FamilyKey.DASHBOARD),
            endpoints = bounded(FamilyKey.API_ENDPOINT, deadline) { storedReleases.endpointRows(workspaceId, progress) },
        )
    }

    /** The source of ONE press in [workspaceId], walked as [actor] (`Authority.Member`). */
    fun forPress(
        workspaceId: UUID,
        actor: UUID,
    ): PromotionSource =
        object : PromotionSource {
            override fun exists(
                family: FamilyKey,
                name: String,
                deadline: Deadline,
            ): Boolean =
                bounded(family, deadline) {
                    when (family) {
                        FamilyKey.TEMPLATE -> templates.existsId(workspaceId, name)
                        FamilyKey.PARAMETER_SET -> parameterSets.findRecordByName(workspaceId, name) != null
                        FamilyKey.PIPELINE -> pipelines.findByNameAnyStatus(workspaceId, name) != null
                        FamilyKey.VISUALIZATION -> visualizations.findRecordByName(workspaceId, name) != null
                        FamilyKey.DASHBOARD -> dashboards.findRecordByName(workspaceId, name) != null
                        FamilyKey.API_ENDPOINT -> storedReleases.endpointExists(workspaceId, name)
                        else -> throw IllegalArgumentException("not a promotion family: $family")
                    }
                }

            override fun releases(
                family: FamilyKey,
                id: String,
                deadline: Deadline,
                progress: ReadProgress,
            ): List<SourceRelease> =
                bounded(family, deadline) {
                    storedReleases.releases(workspaceId, family, id, progress).map {
                        progress.unit()
                        SourceRelease(it.version, it.bodyHash, it.name)
                    }
                }

            override fun snapshot(
                family: FamilyKey,
                key: String,
                version: Int,
                deadline: Deadline,
            ): GraphSnapshot =
                walk.snapshot(ReleaseNodeIdentity(workspaceId, PromotionFamilies.releaseFamily(family), key, version), actor, deadline)
        }

    /**
     * One planner read of [family] under the press's [deadline] (see the class KDoc): refused before it starts when the
     * deadline is spent, run in its own planning transaction under the ceiling, and refused after it when the deadline
     * ran out while it ran — a result read past the deadline is never returned.
     */
    @Suppress("ThrowsCount") // spent before, cancelled in flight, spent after: the three endings by time
    private fun <T : Any> bounded(
        family: FamilyKey,
        deadline: Deadline,
        read: () -> T,
    ): T {
        if (deadline.expired()) throw DeadlineExceeded(family)
        val bound = statementLimit?.let(deadline::withStatementLimit) ?: deadline
        val value =
            try {
                checkNotNull(transactions.execute { ceiling.within(bound::statementBound, read) }) { "a planner read answers a value" }
            } catch (reached: StatementBoundReached) {
                val ended = DeadlineExceeded(family).apply { initCause(reached) }
                throw if (deadline.expired()) {
                    ended
                } else {
                    ReleasePlanningWalk.metadataUnavailable(
                        PromotionFamilies.releaseFamily(family),
                        ended,
                    )
                }
            }
        if (deadline.expired()) throw DeadlineExceeded(family)
        return value
    }
}

/**
 * #523 (§C) — one planned release as the step entry the receiver reads: the same members, built the same way, as the
 * base's sender built that family's entry (the frozen literal step files are the witness), plus the `pins` rows of §B's
 * pin rule. A planned release that is no longer RELEASED here is a planning race the press reports as the root family's
 * not-found, never a half-built entry.
 */
class PromotionStepPayloads(
    private val pipelines: PipelineRepository,
    private val templates: TemplateRepository,
    private val parameterSets: ParameterSetPromotion,
    private val visualizations: VisualizationPromotion,
    private val dashboards: DashboardPromotion,
    /** level 2 — an API release's entry: the stored release at the source's number, its stored hash (never recomputed). */
    private val endpoints: EndpointPromotion,
) {
    /** The entry of [release] of [family], `pins` included. */
    fun entryOf(
        workspaceId: UUID,
        family: FamilyKey,
        release: PlannedRelease,
    ): ObjectNode {
        val entry =
            when (family) {
                FamilyKey.TEMPLATE -> templates.findVersion(workspaceId, release.id, release.version)?.let(::templatePayloadOf)
                FamilyKey.PARAMETER_SET -> uuid(release)?.let { parameterSets.entryAt(workspaceId, it, release.version) }
                FamilyKey.PIPELINE -> uuid(release)?.let { pipelinePayloadOf(workspaceId, it, release.version) }
                FamilyKey.VISUALIZATION -> uuid(release)?.let { visualizations.entryAt(workspaceId, it, release.version) }
                FamilyKey.DASHBOARD -> uuid(release)?.let { dashboards.entryAt(workspaceId, it, release.version) }
                FamilyKey.API_ENDPOINT -> endpoints.entryOf(workspaceId, release.id, release.version)
                else -> throw IllegalArgumentException("not a promotion family: $family")
            } as? ObjectNode ?: throw PromotionFamilies.notFound(family, "${release.name}@${release.version}")
        val pins = entry.putArray("pins")
        release.pins.forEach { pin ->
            pins
                .addObject()
                .put("family", pin.family.wire)
                .put("key", pin.key)
                .put("version", pin.version)
                .put("id", pin.id)
                .put("body_hash", pin.bodyHash)
        }
        return entry
    }

    private fun uuid(release: PlannedRelease): UUID? = PromotionStepFamilies.uuidOf(release.id)

    /**
     * One template version, built FIELD BY FIELD (moved unchanged from the base's sender): `created_at` and `created_by`
     * are the source's and mean nothing on the target, and the import path reads exactly these fields.
     */
    private fun templatePayloadOf(stored: Template): JsonNode {
        val node = MAPPER.createObjectNode()
        node.put("schema_version", stored.schemaVersion)
        node.put("id", stored.id)
        node.put("engine", stored.engine)
        node.put("type", stored.type.wire)
        stored.dialect?.let { node.put("dialect", it.wire) }
        node.put("display_name", stored.displayName)
        node.put("description", stored.description)
        node.put("body", stored.body)
        node.put("is_library", stored.isLibrary)
        // 7b: the script blocks are version content (inside the hash the receiver recomputes).
        stored.contract?.let { node.set<JsonNode>("contract", ScriptBlocks.mapper.valueToTree<JsonNode>(it)) }
        stored.invariants?.let { node.set<JsonNode>("invariants", ScriptBlocks.mapper.valueToTree<JsonNode>(it)) }
        stored.tests?.let { node.set<JsonNode>("tests", ScriptBlocks.mapper.valueToTree<JsonNode>(it)) }
        // 7e: the cited facts ride OUTSIDE the hash (script-nodes §2.3).
        stored.implements?.let { ids -> node.putArray("implements").apply { ids.forEach { add(it) } } }
        node.put("version", stored.version)
        node.put("body_hash", stored.bodyHash)
        val imports = node.putArray("imports")
        stored.imports.forEach { imported ->
            imports
                .addObject()
                .put("id", imported.id)
                .put("version", imported.version)
                .put("alias", imported.alias)
        }
        return node
    }

    /**
     * The pipeline's stored body plus `id`, `version`, `body_hash`, `released_at` and #328's `caller_output` (moved
     * unchanged from the base's sender); null when the version is not RELEASED here.
     */
    private fun pipelinePayloadOf(
        workspaceId: UUID,
        id: UUID,
        version: Int,
    ): JsonNode? {
        val detail = pipelines.findVersionDetail(workspaceId, id, version)?.takeIf { it.status == PipelineVersionStatus.RELEASED }
        val body = detail?.let { pipelines.findVersionBody(workspaceId, id, version) } ?: return null
        val node = MAPPER.readTree(body) as ObjectNode
        node.put("id", id.toString())
        node.put("version", version)
        node.put("body_hash", detail.bodyHash)
        pipelines.releasedAtFor(workspaceId, listOf(id to version))[id to version]?.let { node.put("released_at", it.toString()) }
        // #328 — the record rides OUTSIDE the hash; the receiver validates its shape before storing it.
        detail.callerOutputJson?.let { node.set<JsonNode>("caller_output", MAPPER.readTree(it)) }
        return node
    }

    private companion object {
        val MAPPER = PipelineJson.objectMapper()
    }
}
