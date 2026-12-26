package co.datapipelines.web.pipelines

import co.datapipelines.application.endpoints.ApiRoute
import co.datapipelines.application.endpoints.EndpointMethod
import co.datapipelines.application.endpoints.EndpointRouteKey
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.PointerState
import co.datapipelines.dependencies.ReleaseVisibility
import co.datapipelines.dependencies.StoredObjectSummary
import co.datapipelines.pipeline.release.StoredReleaseRow

/** One exact stored release version reported by a promotion target (eligible or staged). */
data class TargetStoredVersion(
    val family: FamilyKey,
    val key: LogicalObjectKey,
    val legacyId: String,
    val name: String,
    val version: Int,
    val bodyHash: String,
    val formatVersion: Int,
    val visibility: ReleaseVisibility,
    val currentVersion: Int?,
    val pointerState: String,
)

/** Per-object highest stored release summary projected from a target's inventory. */
data class TargetStoredRelease(
    val family: FamilyKey,
    val key: LogicalObjectKey,
    val legacyId: String,
    val name: String,
    val newestVersion: Int,
    val newestHash: String,
    val pointer: String,
    val currentVersion: Int?,
    val newestVisibility: ReleaseVisibility = ReleaseVisibility.ELIGIBLE,
)

/** One registered portable family's target-side advertisement and stored releases. */
data class TargetFamilyInfo(
    val family: FamilyKey,
    val transferClassification: String,
    val formatVersions: Set<Int>,
    val capabilities: Map<String, Any?>,
    val storedVersions: List<TargetStoredVersion>,
    val newestByObject: List<TargetStoredRelease>,
)

/**
 * Neutral family-keyed target inventory projection consumed by [PromotableView], [PromotionPlanner] and
 * [PromotionPlanWalk] (#1291 A1, replacing the retired six-field wire bridge).
 */
data class TargetInventoryProjection(
    val envelopeVersion: Int,
    val deployment: String,
    val authoringEnabled: Boolean,
    val businessEnabled: Boolean,
    val workspace: String,
    val datasources: List<String>,
    val lakeTableStates: Boolean,
    val families: Map<FamilyKey, TargetFamilyInfo>,
    internal val exposure: RetainedExposure.Complete? = null,
) {
    val supportedFamilies: Set<FamilyKey> get() = families.keys

    fun familyInfo(family: FamilyKey): TargetFamilyInfo? = families[family]

    fun rowsFor(family: FamilyKey): List<TargetStoredRelease>? = families[family]?.newestByObject

    fun versionsFor(family: FamilyKey): List<TargetStoredVersion> = families[family]?.storedVersions.orEmpty()

    fun findByKey(
        family: FamilyKey,
        key: LogicalObjectKey,
        clock: PromotionPlanDeadline = PromotionPlanDeadline.UNBOUNDED,
        phase: PromotionPlanDeadline.Phase = PromotionPlanDeadline.Phase.ROWS,
    ): TargetStoredRelease? =
        families[family]?.newestByObject?.firstOrNull {
            clock.tick(phase)
            it.key == key
        }

    fun findByLegacyId(
        family: FamilyKey,
        legacyId: String,
        clock: PromotionPlanDeadline = PromotionPlanDeadline.UNBOUNDED,
        phase: PromotionPlanDeadline.Phase = PromotionPlanDeadline.Phase.ROWS,
    ): TargetStoredRelease? =
        families[family]?.newestByObject?.firstOrNull {
            clock.tick(phase)
            it.legacyId == legacyId
        }

    fun findExactVersion(
        family: FamilyKey,
        key: LogicalObjectKey,
        version: Int,
        clock: PromotionPlanDeadline = PromotionPlanDeadline.UNBOUNDED,
        phase: PromotionPlanDeadline.Phase = PromotionPlanDeadline.Phase.ROWS,
    ): TargetStoredVersion? =
        families[family]?.storedVersions?.firstOrNull {
            clock.tick(phase)
            it.key == key && it.version == version
        }

    fun highestCommonFormat(
        family: FamilyKey,
        senderFormats: Set<Int>,
    ): Int? {
        val targetFormats = families[family]?.formatVersions ?: return null
        return senderFormats.intersect(targetFormats).maxOrNull()
    }
}

/** Neutral logical identity and inventory-projection helpers for envelope v1 promotion (#1291 A1). */
object PromotionIdentities {
    /** Projects an envelope v1 [PromotionWire.Inventory] into a [TargetInventoryProjection], counting every row on [clock]. */
    fun fromWire(
        inventory: PromotionWire.Inventory,
        clock: PromotionPlanDeadline = PromotionPlanDeadline.UNBOUNDED,
    ): TargetInventoryProjection {
        val byFamily = LinkedHashMap<FamilyKey, TargetFamilyInfo>(inventory.families.size)
        inventory.families.forEach { (familyWire, familyInv) ->
            val familyKey = FamilyKey(familyWire)
            byFamily[familyKey] = familyInfoFromWire(familyKey, familyInv, clock)
        }
        return TargetInventoryProjection(
            envelopeVersion = inventory.envelopeVersion,
            deployment = inventory.deployment,
            authoringEnabled = inventory.authoringEnabled,
            businessEnabled = inventory.businessEnabled,
            workspace = inventory.workspace,
            datasources = inventory.datasources,
            lakeTableStates = inventory.lakeTableStates,
            families = byFamily,
            exposure = RetainedExposure.decode(byFamily, clock),
        )
    }

    internal fun familyInfoFromWire(
        familyKey: FamilyKey,
        familyInv: PromotionWire.FamilyInventory,
        clock: PromotionPlanDeadline,
    ): TargetFamilyInfo {
        val versions =
            familyInv.storedReleases.map { row ->
                clock.tick(PromotionPlanDeadline.Phase.ROWS)
                val key = LogicalObjectKey(row.identity)
                val visibility =
                    if (row.visibility == PromotionWire.VISIBILITY_STAGED) {
                        ReleaseVisibility.STAGED
                    } else {
                        ReleaseVisibility.ELIGIBLE
                    }
                TargetStoredVersion(
                    family = familyKey,
                    key = key,
                    legacyId = legacyIdOf(familyKey, key),
                    name = row.name,
                    version = row.version,
                    bodyHash = row.bodyHash,
                    formatVersion = row.formatVersion,
                    visibility = visibility,
                    currentVersion = row.currentVersion,
                    pointerState = row.pointerState,
                )
            }
        val newest =
            versions
                .groupBy { it.key }
                .values
                .map { group ->
                    val top = group.maxBy { it.version }
                    TargetStoredRelease(
                        family = familyKey,
                        key = top.key,
                        legacyId = top.legacyId,
                        name = top.name,
                        newestVersion = top.version,
                        newestHash = top.bodyHash,
                        pointer = storedPointerOf(top.pointerState),
                        currentVersion = top.currentVersion,
                        newestVisibility = top.visibility,
                    )
                }
        return TargetFamilyInfo(
            family = familyKey,
            transferClassification = familyInv.transferClassification,
            formatVersions = familyInv.formatVersions.toSet(),
            capabilities = familyInv.capabilities,
            storedVersions = versions,
            newestByObject = newest,
        )
    }

    /** Builds a [TargetInventoryProjection] directly from family-keyed stored rows (in-process/unit harnesses). */
    fun fromProjection(
        deployment: String,
        authoringEnabled: Boolean,
        workspace: String,
        datasources: List<String>,
        byFamily: Map<FamilyKey, List<StoredReleaseRow>>,
        supportedFamilies: Set<FamilyKey> = byFamily.keys,
        formatVersions: Map<FamilyKey, Set<Int>> = emptyMap(),
        capabilities: Map<FamilyKey, Map<String, Any?>> = emptyMap(),
    ): TargetInventoryProjection {
        val families = LinkedHashMap<FamilyKey, TargetFamilyInfo>(supportedFamilies.size)
        supportedFamilies.forEach { family ->
            val rows = byFamily[family].orEmpty()
            val storedVersions =
                rows.map { row ->
                    val key = LogicalObjectKey(row.keyComponents)
                    TargetStoredVersion(
                        family = family,
                        key = key,
                        legacyId = row.id,
                        name = row.name,
                        version = row.newestVersion,
                        bodyHash = row.newestHash,
                        formatVersion = formatVersions[family]?.maxOrNull() ?: 1,
                        visibility = ReleaseVisibility.ELIGIBLE,
                        currentVersion = row.currentVersion,
                        pointerState = wirePointerOf(row.pointer),
                    )
                }
            val newest =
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
            families[family] =
                TargetFamilyInfo(
                    family = family,
                    transferClassification = "portable",
                    formatVersions = formatVersions[family] ?: setOf(1),
                    capabilities = capabilities[family].orEmpty(),
                    storedVersions = storedVersions,
                    newestByObject = newest,
                )
        }
        return TargetInventoryProjection(
            envelopeVersion = PromotionWire.ENVELOPE_VERSION,
            deployment = deployment,
            authoringEnabled = authoringEnabled,
            businessEnabled = false,
            workspace = workspace,
            datasources = datasources,
            lakeTableStates = true,
            families = families,
        )
    }

    /** Single-string engine identity of [key]: bare component for single-key, route key for API, reversible encoding otherwise. */
    fun legacyIdOf(
        family: FamilyKey,
        key: LogicalObjectKey,
    ): String {
        if (key.components.size == 1) return key.components.single()
        val method = if (family == FamilyKey.API_ENDPOINT) EndpointMethod.of(key.components[1]) else null
        return if (method != null) EndpointRouteKey.of(method, key.components[0]) else key.encode()
    }

    /** Decodes a single-string engine identity back to its [LogicalObjectKey]. */
    fun logicalKeyOf(
        family: FamilyKey,
        id: String,
    ): LogicalObjectKey {
        if (family == FamilyKey.API_ENDPOINT) {
            EndpointRouteKey.parse(id)?.let { return LogicalObjectKey.of(it.path, it.method.name) }
        }
        return LogicalObjectKey.decodeOrNull(id) ?: LogicalObjectKey.of(id)
    }

    /** Decodes a single-string engine identity without family context. */
    fun logicalKeyOf(id: String): LogicalObjectKey = LogicalObjectKey.decodeOrNull(id) ?: LogicalObjectKey.of(id)

    /** One inventory summary as the engine's row; an API's display name stays unset (its id and name are the route). */
    fun releaseRowOf(summary: StoredObjectSummary): StoredReleaseRow =
        StoredReleaseRow(
            id = summary.legacyId,
            name = summary.name,
            displayName = summary.displayName.takeUnless { summary.family == FamilyKey.API_ENDPOINT },
            newestVersion = summary.newestVersion,
            newestHash = summary.newestHash,
            pointer = summary.pointer.wire,
            currentVersion = summary.currentVersion,
            keyComponents = summary.key.key.components,
        )

    /** Extracts an [ApiRoute] when a row belongs to `api_endpoint` and carries `(path, method)` components. */
    fun routeFromComponents(
        family: FamilyKey,
        components: List<String>,
    ): ApiRoute? =
        if (family == FamilyKey.API_ENDPOINT && components.size == 2) {
            ApiRoute(components[0], components[1])
        } else {
            null
        }

    /** Maps internal [PointerState] to envelope v1 `pointer_state` (`"released"`, `"draft"`, `"none"`). */
    fun wirePointerOf(state: PointerState): String =
        when (state) {
            PointerState.RELEASE -> PromotionWire.POINTER_RELEASED
            PointerState.OTHER -> PromotionWire.POINTER_DRAFT
            PointerState.NONE -> PromotionWire.POINTER_NONE
        }

    /** Maps [StoredReleaseRow.pointer] (`"release"`, `"other"`, `"none"`) to envelope v1 `pointer_state`. */
    fun wirePointerOf(storedPointer: String): String =
        when (storedPointer) {
            StoredReleaseRow.POINTER_RELEASE -> PromotionWire.POINTER_RELEASED
            StoredReleaseRow.POINTER_OTHER -> PromotionWire.POINTER_DRAFT
            else -> PromotionWire.POINTER_NONE
        }

    /** Maps envelope v1 `pointer_state` (`"released"`, `"draft"`, `"none"`) to [StoredReleaseRow.pointer]. */
    fun storedPointerOf(wirePointer: String): String =
        when (wirePointer) {
            PromotionWire.POINTER_RELEASED -> StoredReleaseRow.POINTER_RELEASE
            PromotionWire.POINTER_DRAFT -> StoredReleaseRow.POINTER_OTHER
            else -> StoredReleaseRow.POINTER_NONE
        }
}
