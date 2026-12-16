package co.datapipelines.web.pipelines

import co.datapipelines.application.dependencies.ReleasePlanningWalk
import co.datapipelines.application.dependencies.StatementBoundReached
import co.datapipelines.application.dependencies.StatementCeiling
import co.datapipelines.dependencies.Deadline
import co.datapipelines.dependencies.DeadlineExceeded
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.GraphSnapshot
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.PromotableFamily
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.dependencies.ScopedObjectKey
import co.datapipelines.pipeline.release.ReadProgress
import co.datapipelines.pipeline.release.ReleaseFamily
import co.datapipelines.pipeline.release.ReleaseNodeIdentity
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
class PromotionSourceReads(
    private val storedReleases: PromotionStoredReleases,
    private val walk: ReleasePlanningWalk,
    private val ceiling: StatementCeiling,
    private val transactions: TransactionOperations = TransactionOperations.withoutTransaction(),
    private val statementLimit: Duration? = null,
) {
    /** Bounded source projection for every registered portable family in rank order: one bounded read per family. */
    fun projection(
        workspaceId: UUID,
        deadline: Deadline,
        progress: ReadProgress = ReadProgress.NONE,
    ): PromotionStoredReleases.Projection =
        storedReleases.projection(workspaceId, progress) { family, read -> bounded(family, deadline, read) }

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
                    storedReleases.exists(workspaceId, family, name)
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

    private fun errorPrefixOf(family: FamilyKey): String = PromotionFamilies.errorPrefix(family, storedReleases.registry)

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

/** What a family's legacy step entries carry beside its codec document; null where that document is the whole entry. */
typealias LegacyEntryMembers = (workspaceId: UUID, family: FamilyKey, release: PlannedRelease) -> JsonNode?

/**
 * #523 / #1290 (P01a A3) — builds the planned releases of ANY registered portable family as step entries: its storage
 * reads the released definition, its codec encodes it and its digest names the content. The step's metadata (key, number,
 * hash, pins) stays beside the codec's bytes, never inside them; the legacy JSON entry is [PromotionWireBridge]'s.
 */
class PromotionStepPayloads(
    private val registry: PromotableFamilyRegistry,
    private val legacyMembers: LegacyEntryMembers = { _, _, _ -> null },
) {
    /** One planned [step] as the family-keyed step a receiver saves (`PromotionReceiveService.applyGenericStep`). */
    fun stepOf(
        workspaceId: UUID,
        workspaceName: String,
        sourceEnv: String,
        runId: String,
        step: PlannedStep,
    ): GenericPromotionStep {
        val entries = step.releases.map { genericEntryOf(workspaceId, step.family, it) }
        return GenericPromotionStep(sourceEnv, workspaceName, runId, step.family, entries.first().formatVersion, entries)
    }

    /** The entry of [release] of [family]; a release the source no longer holds is the family's own not-found. */
    fun genericEntryOf(
        workspaceId: UUID,
        family: FamilyKey,
        release: PlannedRelease,
    ): GenericStepEntry =
        encoded(registry.requirePortable(family), workspaceId, release)
            ?: throw PromotionFamilies.notFound(family, "${release.name}@${release.version}", registry)

    /** The legacy wire's JSON entry of [release] of [family], `pins` included: the generic entry, translated. */
    fun entryOf(
        workspaceId: UUID,
        family: FamilyKey,
        release: PlannedRelease,
    ): ObjectNode =
        PromotionWireBridge.toLegacyEntry(genericEntryOf(workspaceId, family, release), legacyMembers(workspaceId, family, release))

    private fun <T : Any> encoded(
        family: PromotableFamily<T>,
        workspaceId: UUID,
        release: PlannedRelease,
    ): GenericStepEntry? {
        val scope = OwnerScope.Workspace(workspaceId)
        val key = ScopedObjectKey(scope, PromotionWireBridge.logicalKeyOf(release.id))
        val stored = checkNotNull(family.storage).readReleased(scope, key, release.version) ?: return null
        val format = checkNotNull(family.descriptor.highestFormatVersion())
        return GenericStepEntry(
            key = family.identity(scope, stored).key,
            legacyId = release.id,
            name = release.name,
            version = release.version,
            formatVersion = format,
            bodyHash = family.digest(stored, format),
            payloadBytes = family.encode(stored, format),
            pins = release.pins,
        )
    }
}
