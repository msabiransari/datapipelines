package co.datapipelines.web.pipelines

import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.Permission
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.web.dependencies.TargetMarkSource
import co.datapipelines.web.dependencies.TargetMarks
import co.datapipelines.web.dependencies.TargetMarks.FamilyFacts
import co.datapipelines.web.dependencies.TargetMarks.Release
import co.datapipelines.web.dependencies.TargetMarks.TargetKey

/**
 * #888 (§C) — the production [TargetMarkSource]: the target marks of a tree read, from the cache the promoter lens already
 * reads ([PromotionTargetClient.cachedInventory]) and from nothing else — never the fresh read, never a push. It adapts the
 * client for the tree as [PromotableViews] adapts it for the lens, and it edits and calls nothing of the lens.
 *
 * In THIS order: a principal who does not hold `promotion.read` → [TargetMarks.NONE], the client untouched; no target
 * configured → [TargetMarks.NONE], no cached read (it would log a failed probe every window for a deployment that promotes
 * nowhere); otherwise ONE cached read of the active workspace's inventory, by its name, read by [targetMarksOf].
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

/**
 * #888 (§C) — the ONE function from what the cached read gave to the marks. Every answer gets exactly one outcome, and
 * `absent` is written only from a list the target sent — proved by a name read from the list's own parent
 * ([PromotionTargetClient.CachedInventory.Present.sentMembers], `sentReleaseLists`), never by a decoded default — whose
 * every element is usable, read under its own workspace, at a level that lists that family:
 *
 * | # | the cached read | five families | API | datasources |
 * |---|---|---|---|---|
 * | D1 | `Unreachable` (any reason) | unknown | unknown | unknown |
 * | D2 | the answer's `workspace` is not [activeWorkspace] | unknown | unknown | unknown |
 * | D3 | `promotion_steps` absent, null or below 1 | unknown | unknown | by the list |
 * | D4 | steps ≥ 1, `stored_releases` or one of its five lists not sent | unknown | unknown | unknown |
 * | D5 | steps = 1, the five lists sent | by the rows | unknown | by the list |
 * | D6 | steps ≥ 2, `endpoints` not sent | unknown | unknown | unknown |
 * | D6a | steps ≥ 2, the six lists sent | by the rows | by the rows | by the list |
 *
 * The datasource list: not sent (D7) or holding a non-name (D7a) → every datasource node unknown; otherwise each node is
 * `present` when listed and `absent` when not (D8, D9). A family's rows: one usable row → the comparison (R-a); no row for
 * the key → `absent` (R-b); two or more rows for one key, or a row whose `newest_version` is below 1 or whose `newest_hash`
 * is blank → unknown for that key (R-c, R-d); an element nobody can key (JSON `null`, a blank `id`, `path` or `method`) →
 * unknown for every node of the family (R-e). No string the target sent reaches the answer: a mark is a word and an integer.
 */
fun targetMarksOf(
    cached: PromotionTargetClient.CachedInventory,
    activeWorkspace: String,
): TargetMarks =
    when (cached) {
        is PromotionTargetClient.CachedInventory.Unreachable -> NOTHING_CAN_BE_SAID
        is PromotionTargetClient.CachedInventory.Present -> presentMarks(cached, activeWorkspace)
    }

/** Every family "nothing can be said": a map with no family in it. */
private val NOTHING_CAN_BE_SAID = TargetMarks.of(emptyMap())

private const val STORED_RELEASES = "stored_releases"
private const val DATASOURCES = "datasources"

@Suppress("ReturnCount") // the decision table's rows, each answered on its own line in the table's order
private fun presentMarks(
    cached: PromotionTargetClient.CachedInventory.Present,
    activeWorkspace: String,
): TargetMarks {
    val inventory = cached.inventory
    if (inventory.workspace != activeWorkspace) return NOTHING_CAN_BE_SAID
    val steps = inventory.promotionSteps
    val datasources = FamilyKey.DATASOURCE to datasourceFacts(cached)
    if (steps == null || steps < 1) return TargetMarks.of(mapOf(datasources))
    val unsent =
        STORED_RELEASES !in cached.sentMembers ||
            PromotionFamilies.RANKED.any { PromotionFamilies.arm(it) !in cached.sentReleaseLists }
    if (unsent) return NOTHING_CAN_BE_SAID
    val five = PromotionFamilies.RANKED.associateWith { family -> rowFacts(PromotionStoredReleases.targetRows(inventory, family)) }
    if (steps < PromotionWire.API_PROMOTION_STEPS) return TargetMarks.of(five + datasources)
    if (PromotionFamilies.arm(FamilyKey.API_ENDPOINT) !in cached.sentReleaseLists) return NOTHING_CAN_BE_SAID
    val api = FamilyKey.API_ENDPOINT to endpointFacts(PromotionStoredReleases.targetEndpointRows(inventory))
    return TargetMarks.of(five + api + datasources)
}

/** D7–D9: the datasource list, read only when the target sent it, its elements read as nullable values. */
private fun datasourceFacts(cached: PromotionTargetClient.CachedInventory.Present): FamilyFacts {
    if (DATASOURCES !in cached.sentMembers) return FamilyFacts.Unknown
    val listed: List<String?> = cached.inventory.datasources
    if (listed.any { it == null }) return FamilyFacts.Unknown
    return FamilyFacts.Names(listed.filterNotNull().toSet())
}

/** R-a to R-e over one of the five lists: by id (a template's id is its name). A list that was not decoded says nothing. */
private fun rowFacts(rows: List<PromotionWire.StoredRelease>?): FamilyFacts {
    val listed: List<PromotionWire.StoredRelease?> = rows ?: return FamilyFacts.Unknown
    if (listed.any { it == null || it.id.isBlank() }) return FamilyFacts.Unknown
    return indexed(listed.filterNotNull().map { TargetKey.Id(it.id) to Release(it.newestVersion, it.newestHash) })
}

/** R-a to R-e over the API list: by the row's stored path and method, the two strings as sent. */
private fun endpointFacts(rows: List<PromotionWire.StoredEndpointRelease>?): FamilyFacts {
    val listed: List<PromotionWire.StoredEndpointRelease?> = rows ?: return FamilyFacts.Unknown
    if (listed.any { it == null || it.path.isBlank() || it.method.isBlank() }) return FamilyFacts.Unknown
    return indexed(listed.filterNotNull().map { TargetKey.Route(it.method, it.path) to Release(it.newestVersion, it.newestHash) })
}

/** One usable row per key is indexed; a key with two or more rows (R-c) or an invalid release (R-d) is unusable. */
private fun indexed(rows: List<Pair<TargetKey, Release>>): FamilyFacts {
    val byKey = rows.groupBy({ it.first }, { it.second })
    val usable = byKey.filterValues { it.size == 1 && valid(it.single()) }.mapValues { it.value.single() }
    return FamilyFacts.Rows(usable, byKey.keys - usable.keys)
}

private fun valid(release: Release): Boolean = release.version >= 1 && release.hash.isNotBlank()
