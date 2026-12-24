package co.datapipelines.application.configuration

/** How the release history a build ships relates to the one an installation holds. */
internal sealed interface HistoryRelation {
    data object Equal : HistoryRelation

    /** The build holds every installed step and [pending] more, by key and then version. */
    class ShippedAhead(
        val pending: List<SettingRelease>,
    ) : HistoryRelation

    /** The installation holds every shipped step and more. */
    data object InstalledAhead : HistoryRelation

    /** Each side holds a step the other does not. */
    data object Mixed : HistoryRelation

    /** A step is missing or a common step differs. [problems] is sorted by key and never empty. */
    class Incoherent(
        val problems: List<ConfigurationOutcome.Refused>,
    ) : HistoryRelation
}

/** Compares structure and common payloads first. A direction means nothing while either is broken. */
internal fun compareHistories(
    installed: SettingsCatalog,
    shipped: SettingsCatalog,
): HistoryRelation {
    val held = installed.releases.sortedWith(RELEASE_ORDER)
    val offered = shipped.releases.sortedWith(RELEASE_ORDER)
    val problems = historyProblems(held.groupBy { it.key }, offered.groupBy { it.key })
    val heldSteps = held.mapTo(mutableSetOf()) { it.key to it.version }
    val offeredSteps = offered.mapTo(mutableSetOf()) { it.key to it.version }
    val pending = offered.filter { (it.key to it.version) !in heldSteps }
    val extra = heldSteps - offeredSteps
    return when {
        problems.isNotEmpty() -> HistoryRelation.Incoherent(problems)
        pending.isNotEmpty() && extra.isNotEmpty() -> HistoryRelation.Mixed
        pending.isNotEmpty() -> HistoryRelation.ShippedAhead(pending)
        extra.isNotEmpty() -> HistoryRelation.InstalledAhead
        else -> HistoryRelation.Equal
    }
}

private fun historyProblems(
    held: Map<String, List<SettingRelease>>,
    offered: Map<String, List<SettingRelease>>,
): List<ConfigurationOutcome.Refused> =
    (held.keys + offered.keys).sorted().mapNotNull { key ->
        val sides = listOf(held[key].orEmpty(), offered[key].orEmpty())
        when {
            sides.any { !contiguous(it) } -> {
                ConfigurationOutcome.Refused(ConfigurationReason.VERSION_GAP, key)
            }

            else -> {
                sides[0]
                    .zip(sides[1])
                    .firstOrNull { (a, b) -> canonicalReleaseEntry(a.authored) != canonicalReleaseEntry(b.authored) }
                    ?.let { (step) -> ConfigurationOutcome.Refused(ConfigurationReason.ALTERED_ENTRY, key, version = step.version) }
            }
        }
    }

private fun contiguous(steps: List<SettingRelease>): Boolean = steps.map { it.version } == (1..steps.size).toList()

/** A stored row was read completely and does not hold a revision. Says nothing of the row, whose text may be anything. */
class ConfigurationStructureException : RuntimeException("invalid_installed_state")

/** The stored history of [key] cannot be read as one contiguous sequence. Carries no stored text beyond the key. */
class ConfigurationHistoryException(
    val key: String,
) : RuntimeException("invalid_installed_history")
