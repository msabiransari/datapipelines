package co.datapipelines.web.pipelines

import co.datapipelines.application.endpoints.ApiRoute
import co.datapipelines.application.endpoints.EndpointMethod
import co.datapipelines.application.endpoints.EndpointRouteKey
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.release.StoredReleaseRow
import co.datapipelines.web.api.ApiException
import com.fasterxml.jackson.databind.JsonNode

/**
 * Neutral target stored-release row projected from any inventory source (legacy [PromotionWire.Inventory] bridge or
 * direct in-process / typed v1 inventory), keyed by [LogicalObjectKey] rather than wire-specific fields.
 */
data class TargetStoredRelease(
    val family: FamilyKey,
    val key: LogicalObjectKey,
    val legacyId: String,
    val name: String,
    val newestVersion: Int,
    val newestHash: String,
    val pointer: String,
    val currentVersion: Int?,
)

/**
 * Family-keyed target inventory projection consumed by [PromotableView], [PromotionPlanner] and [PromotionPlanWalk]
 * (P01a #1290 A3). Legacy six-field wire translation stays confined to [PromotionWireBridge].
 */
data class TargetInventoryProjection(
    val deployment: String,
    val authoringEnabled: Boolean,
    val workspace: String,
    val promotionSteps: Int?,
    val datasources: List<String>,
    val storedByFamily: Map<FamilyKey, List<TargetStoredRelease>>,
    val supportedFamilies: Set<FamilyKey>,
    val legacyInventory: PromotionWire.Inventory? = null,
) {
    fun rowsFor(family: FamilyKey): List<TargetStoredRelease>? = storedByFamily[family]

    fun findByKey(
        family: FamilyKey,
        key: LogicalObjectKey,
        clock: PromotionPlanDeadline = PromotionPlanDeadline.UNBOUNDED,
        phase: PromotionPlanDeadline.Phase = PromotionPlanDeadline.Phase.ROWS,
    ): TargetStoredRelease? =
        storedByFamily[family]?.firstOrNull {
            clock.tick(phase)
            it.key == key
        }

    fun findByLegacyId(
        family: FamilyKey,
        legacyId: String,
        clock: PromotionPlanDeadline = PromotionPlanDeadline.UNBOUNDED,
        phase: PromotionPlanDeadline.Phase = PromotionPlanDeadline.Phase.ROWS,
    ): TargetStoredRelease? =
        storedByFamily[family]?.firstOrNull {
            clock.tick(phase)
            it.legacyId == legacyId
        }
}

/**
 * Compatibility bridge between P01a's family-keyed engine projections and the legacy six-field [PromotionWire] format.
 *
 * #1291 (P01b) replaces this bridge with the typed v1 envelope. Until then, any family outside the six legacy wire arms
 * fails preflight explicitly before any push and is never silently dropped.
 */
object PromotionWireBridge {
    val LEGACY_WIRE_FAMILIES: Set<FamilyKey> =
        linkedSetOf(
            FamilyKey.TEMPLATE,
            FamilyKey.PARAMETER_SET,
            FamilyKey.PIPELINE,
            FamilyKey.VISUALIZATION,
            FamilyKey.DASHBOARD,
            FamilyKey.API_ENDPOINT,
        )

    /** Projects a legacy [PromotionWire.Inventory] into a family-keyed [TargetInventoryProjection]. */
    fun fromWire(inventory: PromotionWire.Inventory): TargetInventoryProjection {
        val stored = inventory.storedReleases
        val byFamily = LinkedHashMap<FamilyKey, List<TargetStoredRelease>>()
        val supported = LinkedHashSet<FamilyKey>()
        val level = inventory.promotionSteps ?: 0

        if (stored != null) {
            putLegacyArm(byFamily, supported, FamilyKey.TEMPLATE, stored.templates)
            putLegacyArm(byFamily, supported, FamilyKey.PARAMETER_SET, stored.parameterSets)
            putLegacyArm(byFamily, supported, FamilyKey.PIPELINE, stored.pipelines)
            putLegacyArm(byFamily, supported, FamilyKey.VISUALIZATION, stored.visualizations)
            putLegacyArm(byFamily, supported, FamilyKey.DASHBOARD, stored.dashboards)
            if (level >= PromotionWire.API_PROMOTION_STEPS && stored.endpoints != null) {
                supported += FamilyKey.API_ENDPOINT
                byFamily[FamilyKey.API_ENDPOINT] =
                    stored.endpoints.map { row ->
                        val routeKey =
                            EndpointMethod.of(row.method)?.let { EndpointRouteKey.of(it, row.path) }
                                ?: "${row.method} ${row.path}"
                        TargetStoredRelease(
                            family = FamilyKey.API_ENDPOINT,
                            key = LogicalObjectKey.of(row.path, row.method),
                            legacyId = routeKey,
                            name = routeKey,
                            newestVersion = row.newestVersion,
                            newestHash = row.newestHash,
                            pointer = row.pointer,
                            currentVersion = row.currentVersion,
                        )
                    }
            }
        }
        return TargetInventoryProjection(
            deployment = inventory.deployment,
            authoringEnabled = inventory.authoringEnabled,
            workspace = inventory.workspace,
            promotionSteps = inventory.promotionSteps,
            datasources = inventory.datasources,
            storedByFamily = byFamily,
            supportedFamilies = supported,
            legacyInventory = inventory,
        )
    }

    /** Builds a [TargetInventoryProjection] directly from family-keyed stored rows (used for in-process and extension proofs). */
    fun fromProjection(
        deployment: String,
        authoringEnabled: Boolean,
        workspace: String,
        datasources: List<String>,
        byFamily: Map<FamilyKey, List<StoredReleaseRow>>,
        supportedFamilies: Set<FamilyKey> = byFamily.keys,
        promotionSteps: Int = PromotionWire.PROMOTION_STEPS,
    ): TargetInventoryProjection =
        TargetInventoryProjection(
            deployment = deployment,
            authoringEnabled = authoringEnabled,
            workspace = workspace,
            promotionSteps = promotionSteps,
            datasources = datasources,
            storedByFamily =
                byFamily.mapValues { (family, rows) ->
                    rows.map { row ->
                        TargetStoredRelease(
                            family = family,
                            key = LogicalObjectKey(row.keyComponents),
                            legacyId = row.id,
                            name = row.name,
                            newestVersion = row.newestVersion,
                            newestHash = row.newestHash,
                            pointer = row.pointer,
                            currentVersion = row.currentVersion,
                        )
                    }
                },
            supportedFamilies = supportedFamilies,
        )

    /**
     * Preflight guard at legacy [PromotionWire] egress: refuses any [PromotionPlan] containing a step whose family has
     * no legacy six-field arm before any push is attempted. Never silently drops entries.
     */
    fun requireWireRepresentable(plan: PromotionPlan) {
        val unrepresentable =
            plan.steps
                .map { it.family }
                .distinct()
                .filter { it !in LEGACY_WIRE_FAMILIES }
        if (unrepresentable.isNotEmpty()) {
            throw wireUnsupported(unrepresentable.first())
        }
    }

    /** Translates a single [PlannedStep] and its encoded [entries] into the legacy six-field [PromotionWire.Batch]. */
    @Suppress("LongParameterList") // compatibility wire translation bridging step fields to PromotionWire.Batch
    fun toWireBatch(
        sourceEnv: String,
        keyFingerprint: String,
        workspace: String,
        runId: String,
        step: PlannedStep,
        entries: List<JsonNode>,
        lakeReferences: List<PromotionWire.LakeReference>?,
    ): PromotionWire.Batch {
        if (step.family !in LEGACY_WIRE_FAMILIES) throw wireUnsupported(step.family)

        fun arm(family: FamilyKey): List<JsonNode> = if (step.family == family) entries else emptyList()
        return PromotionWire.Batch(
            sourceEnv = sourceEnv,
            keyFingerprint = keyFingerprint,
            workspace = workspace,
            templates = arm(FamilyKey.TEMPLATE),
            parameterSets = arm(FamilyKey.PARAMETER_SET),
            pipelines = arm(FamilyKey.PIPELINE),
            visualizations = arm(FamilyKey.VISUALIZATION),
            dashboards = arm(FamilyKey.DASHBOARD),
            endpoints = arm(FamilyKey.API_ENDPOINT),
            lakeReferences = lakeReferences,
            runId = runId,
        )
    }

    /** Encodes a family-keyed stored-release [Projection] into the legacy six-field [PromotionWire.StoredReleases]. */
    fun toWireStoredReleases(projection: PromotionStoredReleases.Projection): PromotionWire.StoredReleases {
        val extra = projection.byFamily.keys - LEGACY_WIRE_FAMILIES
        if (extra.isNotEmpty()) throw wireUnsupported(extra.first())
        return PromotionWire.StoredReleases(
            templates = projection.of(FamilyKey.TEMPLATE).map(::wireRow),
            parameterSets = projection.of(FamilyKey.PARAMETER_SET).map(::wireRow),
            pipelines = projection.of(FamilyKey.PIPELINE).map(::wireRow),
            visualizations = projection.of(FamilyKey.VISUALIZATION).map(::wireRow),
            dashboards = projection.of(FamilyKey.DASHBOARD).map(::wireRow),
            endpoints = projection.endpoints.map(::endpointWireRow),
        )
    }

    /** Extracts a legacy [ApiRoute] when a row belongs to `api_endpoint` and carries `(path, method)` components. */
    fun routeFromComponents(
        family: FamilyKey,
        components: List<String>,
    ): ApiRoute? =
        if (family == FamilyKey.API_ENDPOINT && components.size == 2) {
            ApiRoute(components[0], components[1])
        } else {
            null
        }

    /** Checks whether [registry] contains any portable family outside the legacy wire arms. */
    fun unrepresentableFamilies(registry: PromotableFamilyRegistry): List<FamilyKey> =
        registry.portableKeys.filter { it !in LEGACY_WIRE_FAMILIES }

    private fun wireUnsupported(family: FamilyKey): ApiException =
        ApiException(
            PipelineErrorCodes.Versioning.PROMOTION_STEPS_UNSUPPORTED,
            "Family '${family.wire}' cannot be transferred over the legacy six-field promotion wire. " +
                "Upgrade both peers to the typed v1 promotion transport.",
            linkedMapOf("family" to family.wire),
        )

    private fun putLegacyArm(
        byFamily: MutableMap<FamilyKey, List<TargetStoredRelease>>,
        supported: MutableSet<FamilyKey>,
        family: FamilyKey,
        rows: List<PromotionWire.StoredRelease>?,
    ) {
        if (rows == null) return
        supported += family
        byFamily[family] =
            rows.map { row ->
                TargetStoredRelease(
                    family = family,
                    key = LogicalObjectKey.of(row.id),
                    legacyId = row.id,
                    name = row.name,
                    newestVersion = row.newestVersion,
                    newestHash = row.newestHash,
                    pointer = row.pointer,
                    currentVersion = row.currentVersion,
                )
            }
    }

    private fun endpointWireRow(
        row: co.datapipelines.application.endpoints.StoredEndpointReleaseRow,
    ): PromotionWire.StoredEndpointRelease =
        PromotionWire.StoredEndpointRelease(row.path, row.method, row.newestVersion, row.newestHash, row.pointer, row.currentVersion)

    private fun wireRow(row: StoredReleaseRow): PromotionWire.StoredRelease =
        PromotionWire.StoredRelease(row.id, row.name, row.newestVersion, row.newestHash, row.pointer, row.currentVersion)
}
