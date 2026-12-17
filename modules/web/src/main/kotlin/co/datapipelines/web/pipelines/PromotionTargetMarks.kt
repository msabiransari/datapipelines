package co.datapipelines.web.pipelines

import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.Permission
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.web.dependencies.TargetMarkSource
import co.datapipelines.web.dependencies.TargetMarks
import co.datapipelines.web.dependencies.TargetMarks.FamilyFacts
import co.datapipelines.web.dependencies.TargetMarks.Release
import co.datapipelines.web.dependencies.TargetMarks.TargetKey

/**
 * #888 / #1291 A1 — the production [TargetMarkSource] reading envelope v1 cached inventory from
 * [PromotionTargetClient.cachedInventory] across every registered portable family.
 */
class PromotionTargetMarks(
    private val client: PromotionTargetClient,
) : TargetMarkSource {
    override fun marksFor(principal: AuthenticatedPrincipal): TargetMarks {
        if (!principal.holds(Permission.PROMOTION_READ)) return TargetMarks.NONE
        if (!client.hasTarget) return TargetMarks.NONE
        val workspace = principal.requireWorkspace().name
        return targetMarksOf(client.cachedInventory(workspace), workspace)
    }
}

/** Projects a cached envelope v1 inventory into [TargetMarks] across every advertised family and datasource list. */
fun targetMarksOf(
    cached: PromotionTargetClient.CachedInventory,
    activeWorkspace: String,
): TargetMarks =
    when (cached) {
        is PromotionTargetClient.CachedInventory.Unreachable -> NOTHING_CAN_BE_SAID
        is PromotionTargetClient.CachedInventory.Present -> presentMarks(cached, activeWorkspace)
    }

private val NOTHING_CAN_BE_SAID = TargetMarks.of(emptyMap())
private const val FAMILIES = "families"
private const val DATASOURCES = "datasources"

@Suppress("ReturnCount")
private fun presentMarks(
    cached: PromotionTargetClient.CachedInventory.Present,
    activeWorkspace: String,
): TargetMarks {
    val inventory = cached.inventory
    if (inventory.workspace != activeWorkspace) return NOTHING_CAN_BE_SAID
    val datasources = FamilyKey.DATASOURCE to datasourceFacts(cached)
    if (inventory.envelopeVersion != PromotionWire.ENVELOPE_VERSION) return TargetMarks.of(mapOf(datasources))
    if (FAMILIES !in cached.sentMembers) return NOTHING_CAN_BE_SAID
    val byFamily = LinkedHashMap<FamilyKey, FamilyFacts>()
    inventory.families.forEach { (wire, info) ->
        if (wire !in cached.sentReleaseLists) return@forEach
        val family = runCatching { FamilyKey(wire) }.getOrNull() ?: return@forEach
        byFamily[family] = familyFacts(family, info.storedReleases)
    }
    byFamily[FamilyKey.DATASOURCE] = datasources.second
    return TargetMarks.of(byFamily)
}

private fun datasourceFacts(cached: PromotionTargetClient.CachedInventory.Present): FamilyFacts {
    if (DATASOURCES !in cached.sentMembers) return FamilyFacts.Unknown
    val listed: List<String?> = cached.inventory.datasources
    if (listed.any { it == null }) return FamilyFacts.Unknown
    return FamilyFacts.Names(listed.filterNotNull().toSet())
}

private fun familyFacts(
    family: FamilyKey,
    rows: List<PromotionWire.StoredRelease?>,
): FamilyFacts {
    if (rows.any { it == null || it.identity.isEmpty() || it.identity.any(String::isBlank) }) return FamilyFacts.Unknown
    val grouped = LinkedHashMap<TargetKey, MutableList<PromotionWire.StoredRelease>>()
    rows.filterNotNull().forEach { row ->
        val key =
            if (family == FamilyKey.API_ENDPOINT && row.identity.size == 2) {
                TargetKey.Route(row.identity[1], row.identity[0])
            } else {
                TargetKey.Id(PromotionIdentities.legacyIdOf(family, LogicalObjectKey(row.identity)))
            }
        grouped.getOrPut(key) { ArrayList() } += row
    }
    val usable = LinkedHashMap<TargetKey, Release>()
    val unusable = LinkedHashSet<TargetKey>()
    grouped.forEach { (key, versions) ->
        val dupVersion = versions.groupBy { it.version }.any { it.value.size > 1 }
        val top = versions.maxByOrNull { it.version }
        val validTop = top != null && top.version >= 1 && top.bodyHash.isNotBlank()
        if (dupVersion || !validTop) {
            unusable += key
        } else {
            usable[key] = Release(top!!.version, top.bodyHash)
        }
    }
    return FamilyFacts.Rows(usable, unusable)
}
