package co.datapipelines.web.pipelines

import co.datapipelines.application.dependencies.ReleasePlanningWalk
import co.datapipelines.application.dependencies.StatementBoundReached
import co.datapipelines.application.dependencies.StatementCeiling
import co.datapipelines.application.endpoints.StoredEndpointReleaseRow
import co.datapipelines.dependencies.Deadline
import co.datapipelines.dependencies.DeadlineExceeded
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.GraphSnapshot
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.PromotableFamily
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.dependencies.ScopedObjectKey
import co.datapipelines.parameters.ParameterSetRepository
import co.datapipelines.pipeline.PipelineJson
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.release.ReadProgress
import co.datapipelines.pipeline.release.ReleaseFamily
import co.datapipelines.pipeline.release.ReleaseNodeIdentity
import co.datapipelines.pipeline.release.StoredReleaseRow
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
 * #523 / #1290 (P01a A3) — what the SENDER reads of itself for one press, dispatched by registered family key through
 * [PromotableFamilyRegistry] rather than closed family lists. Every read stays bounded by the press's deadline,
 * planning transaction, statement ceiling, and per-statement timeout.
 */
@Suppress("LongParameterList") // family repositories, registry, and read bounds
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
    private val registry: PromotableFamilyRegistry? = null,
) {
    /**
     * Bounded source projection for every registered portable family in rank order.
     */
    fun projection(
        workspaceId: UUID,
        deadline: Deadline,
        progress: ReadProgress = ReadProgress.NONE,
    ): PromotionStoredReleases.Projection {
        val portableKeys = registry?.portableKeys ?: PromotionFamilies.ALL
        val byFamily = LinkedHashMap<FamilyKey, List<StoredReleaseRow>>(portableKeys.size)
        var rawEndpoints: List<StoredEndpointReleaseRow> = emptyList()
        for (family in portableKeys) {
            if (family == FamilyKey.API_ENDPOINT) {
                rawEndpoints = bounded(family, deadline) { storedReleases.endpointRows(workspaceId, progress) }
                byFamily[family] = rawEndpoints.filterNot { it.legacy }.map { it.asReleaseRow() }
            } else {
                byFamily[family] = bounded(family, deadline) { storedReleases.rowsOf(workspaceId, family, progress) }
            }
        }
        return PromotionStoredReleases.Projection(byFamily = byFamily, endpoints = rawEndpoints)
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
                    existsOnSource(workspaceId, family, name)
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
            ): GraphSnapshot {
                val legacy = ReleaseFamily.fromWireOrNull(family.wire)
                return if (legacy != null) {
                    walk.snapshot(ReleaseNodeIdentity(workspaceId, legacy, key, version), actor, deadline)
                } else {
                    walk.snapshot(
                        workspaceId = workspaceId,
                        family = family,
                        lookupKey = key,
                        version = version,
                        errorPrefix = errorPrefixOf(family),
                        actor = actor,
                        deadline = deadline,
                    )
                }
            }
        }

    private fun existsOnSource(
        workspaceId: UUID,
        family: FamilyKey,
        name: String,
    ): Boolean =
        when (family) {
            FamilyKey.TEMPLATE -> {
                templates.existsId(workspaceId, name)
            }

            FamilyKey.PARAMETER_SET -> {
                parameterSets.findRecordByName(workspaceId, name) != null
            }

            FamilyKey.PIPELINE -> {
                pipelines.findByNameAnyStatus(workspaceId, name) != null
            }

            FamilyKey.VISUALIZATION -> {
                visualizations.findRecordByName(workspaceId, name) != null
            }

            FamilyKey.DASHBOARD -> {
                dashboards.findRecordByName(workspaceId, name) != null
            }

            FamilyKey.API_ENDPOINT -> {
                storedReleases.endpointExists(workspaceId, name)
            }

            else -> {
                val reg = registry ?: throw IllegalArgumentException("not a registered promotion family: $family")
                val storage = checkNotNull(reg.requirePortable(family).storage)
                storage.existsByName(OwnerScope.Workspace(workspaceId), name)
            }
        }

    private fun errorPrefixOf(family: FamilyKey): String =
        registry?.descriptor(family)?.errorPrefix ?: PromotionFamilies.errorPrefix(family)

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
                    ReleasePlanningWalk.metadataUnavailable(errorPrefixOf(family), ended)
                }
            }
        if (deadline.expired()) throw DeadlineExceeded(family)
        return value
    }
}

/**
 * #523 / #1290 (P01a A3) — builds one planned release's step entry JSON (`pins` included) via family-keyed dispatch.
 * Built-in six families keep exact wire parity; any registered portable extension family dispatches through its
 * `PromotableFamily.storage.readReleased` + `PromotableFamily.encode`.
 */
@Suppress("LongParameterList") // built-in payload builders plus optional unified registry
class PromotionStepPayloads(
    private val pipelines: PipelineRepository,
    private val templates: TemplateRepository,
    private val parameterSets: ParameterSetPromotion,
    private val visualizations: VisualizationPromotion,
    private val dashboards: DashboardPromotion,
    private val endpoints: EndpointPromotion,
    private val registry: PromotableFamilyRegistry? = null,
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
                else -> extensionPayloadOf(workspaceId, family, release)
            } as? ObjectNode ?: throw PromotionFamilies.notFound(family, "${release.name}@${release.version}", registry)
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

    private fun extensionPayloadOf(
        workspaceId: UUID,
        family: FamilyKey,
        release: PlannedRelease,
    ): JsonNode? {
        val reg = registry ?: throw IllegalArgumentException("not a registered promotion family: $family")
        return encodeFromFamily(reg.requirePortable(family), workspaceId, release)
    }

    private fun <T : Any> encodeFromFamily(
        family: PromotableFamily<T>,
        workspaceId: UUID,
        release: PlannedRelease,
    ): JsonNode? {
        val scope = OwnerScope.Workspace(workspaceId)
        val key = LogicalObjectKey.decodeOrNull(release.id) ?: LogicalObjectKey.of(release.id)
        val stored = checkNotNull(family.storage).readReleased(scope, ScopedObjectKey(scope, key), release.version) ?: return null
        val format = checkNotNull(family.descriptor.highestFormatVersion())
        val bytes = family.encode(stored, format)
        val node = MAPPER.readTree(bytes) as? ObjectNode ?: return null
        if (!node.has("id")) node.put("id", release.id)
        if (!node.has("version")) node.put("version", release.version)
        if (!node.has("body_hash")) node.put("body_hash", family.digest(stored, format))
        return node
    }

    private fun uuid(release: PlannedRelease): UUID? = PromotionStepFamilies.uuidOf(release.id)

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
        stored.contract?.let { node.set<JsonNode>("contract", ScriptBlocks.mapper.valueToTree<JsonNode>(it)) }
        stored.invariants?.let { node.set<JsonNode>("invariants", ScriptBlocks.mapper.valueToTree<JsonNode>(it)) }
        stored.tests?.let { node.set<JsonNode>("tests", ScriptBlocks.mapper.valueToTree<JsonNode>(it)) }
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
        detail.callerOutputJson?.let { node.set<JsonNode>("caller_output", MAPPER.readTree(it)) }
        return node
    }

    private companion object {
        val MAPPER = PipelineJson.objectMapper()
    }
}
