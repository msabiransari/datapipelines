package co.datapipelines.pages

import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.typesystem.DatapipelinesException
import java.util.UUID

/** A successor installation cannot reuse an old workspace's receipts. */
data class ContinuityScope(
    val installationId: UUID,
    val workspaceId: UUID,
)

/** A physical store participates at one exact generation. */
data class StoreParticipant(
    val bindingId: UUID,
    val generation: Long,
) {
    init {
        require(generation > 0)
    }
}

/**
 * The durable intent of a first use (#1431), committed under the workspace lock before the witness learns of the workspace.
 * [clean] says that the workspace had no site, content store or receipt in the same snapshot; only a clean record resumes.
 */
data class FirstUseIntent(
    val fence: Long,
    val operationId: UUID,
    val clean: Boolean,
)

/**
 * Metadata marker read in the same transaction as the protected rows. With [firstUse] it is the record of a first use that
 * has not committed; without it the marker is confirmed. A witnessed marker never carries one.
 */
data class MetadataMarker(
    val scope: ContinuityScope,
    val committedSequence: Long,
    val epoch: Long,
    val store: StoreParticipant?,
    val firstUse: FirstUseIntent? = null,
) {
    init {
        require(committedSequence >= 0 && epoch >= 0)
    }
}

/** P4 supplies this observation from the restricted view in the content snapshot. */
data class ContentMarker(
    val scope: ContinuityScope,
    val store: StoreParticipant,
    val committedSequence: Long,
    val epoch: Long,
) {
    init {
        require(committedSequence >= 0 && epoch >= 0)
    }
}

/** Compare every participant, even when the current request uses only metadata. */
data class ParticipantMarkers(
    val metadata: MetadataMarker,
    val content: ContentMarker?,
) {
    init {
        require(metadata.store == content?.store)
        if (content != null) {
            require(metadata.scope == content.scope)
            require(metadata.committedSequence == content.committedSequence)
        }
    }
}

/** The journal position changes even when a recovery hold ends with identical database markers. */
data class ContinuityPin(
    val head: UUID,
    val markers: ParticipantMarkers,
) {
    /** Re-read the independent ready head after releasing the final database connection. */
    fun accepts(
        observedMetadata: MetadataMarker?,
        observedContent: ContentMarker?,
        current: ContinuityPin?,
    ): Boolean = this == current && markers.metadata == observedMetadata && markers.content == observedContent
}

/** The pending transition fixes both participant sets before the first local effect. */
data class WorkspaceReservation(
    val operationId: UUID,
    val predecessor: ContinuityPin,
    val pendingHead: UUID,
    val target: ParticipantMarkers,
) {
    init {
        val before = predecessor.markers.metadata
        require(pendingHead != predecessor.head)
        require(target.metadata.scope == before.scope)
        require(target.metadata.committedSequence == Math.incrementExact(before.committedSequence))
    }
}

/** Immutable outcome stored under the owning marker lock. */
enum class OperationOutcome { COMMITTED, CANCELLED, REFUSED }

/** The checked revision also survives a validated no-op and a lost reply. */
data class WorkspaceReceipt(
    val operationId: UUID,
    val metadata: MetadataMarker,
    val outcome: OperationOutcome,
    val resultingSiteRevision: Long? = null,
) {
    init {
        require(resultingSiteRevision == null || (outcome == OperationOutcome.COMMITTED && resultingSiteRevision > 0))
    }
}

/** Evaluate only after the pending head has been verified and the metadata marker locked. */
internal enum class MarkerDecision { WRITE, CANCEL, REPLAY, HOLD }

/** A cancellation and a delayed writer compete for the same immutable receipt. */
internal fun WorkspaceReservation.decide(
    locked: MetadataMarker?,
    receipt: WorkspaceReceipt?,
    recovering: Boolean,
): MarkerDecision {
    val before = predecessor.markers.metadata
    return when {
        receipt != null -> {
            val expected = if (receipt.outcome == OperationOutcome.CANCELLED) cancelledMarker() else target.metadata
            if (receipt.operationId == operationId && locked == expected && receipt.metadata == expected) {
                MarkerDecision.REPLAY
            } else {
                MarkerDecision.HOLD
            }
        }

        locked != before -> {
            MarkerDecision.HOLD
        }

        recovering -> {
            MarkerDecision.CANCEL
        }

        else -> {
            MarkerDecision.WRITE
        }
    }
}

/** Cancellation consumes the reserved sequence without changing membership. */
fun WorkspaceReservation.cancelledMarker(): MetadataMarker =
    predecessor.markers.metadata.copy(committedSequence = target.metadata.committedSequence)

/**
 * What the witness and the metadata say together about one workspace of an active installation: the rows S1 to S9 of the
 * continuity state table (metadata-db.md §4.109). [starts] admits a starting peer; it never means that the workspace serves.
 */
enum class ContinuityState(
    val starts: Boolean,
) {
    /** S1: neither store knows the workspace. */
    NONMEMBER(true),

    /** S2: the first use is recorded and not witnessed. */
    INTENDED(true),

    /** S3: metadata without a witnessed membership, and no first use that could explain it. */
    UNWITNESSED(false),

    /** S4: the first use is recorded and its membership is witnessed. */
    JOINED(true),

    /** S5: both stores agree on a confirmed marker. */
    MEMBER(true),

    /** S6: the witnessed membership and the metadata disagree, a lost row included. */
    DIVERGED(false),

    /** S7: a reservation that recovery can finish: its slot is free, or it holds exactly this reservation's receipt. */
    INTERRUPTED(true),

    /** S8: a reservation whose predecessor, slot or receipt is not the one the witness recorded. */
    CONTRADICTED(false),

    /** S9: a hold decides alone. */
    HELD(true),
}

/**
 * The one decision about a workspace, shared by admission, startup, the sweep and a writer's confirmation. Pure: [snapshot]
 * holds every workspace that has a metadata root, and [pendingRows] every receipt row that touches the pending reservation's
 * operation or sequence. [observedContent] stays null where no content store can be read (before P4).
 */
fun classifyContinuity(
    prefix: WorkspacePrefix,
    snapshot: Map<UUID, MetadataMarker?>,
    pendingRows: List<ReceiptRow> = emptyList(),
    observedContent: ContentMarker? = null,
): ContinuityState {
    val local = snapshot[prefix.scope.workspaceId]
    return when (prefix.state) {
        WorkspacePrefix.State.UNUSED -> {
            when {
                prefix.scope.workspaceId !in snapshot -> ContinuityState.NONMEMBER
                local.resumable(prefix) -> ContinuityState.INTENDED
                else -> ContinuityState.UNWITNESSED
            }
        }

        WorkspacePrefix.State.READY -> {
            prefix.settledState(local, observedContent)
        }

        WorkspacePrefix.State.PENDING -> {
            val recoverable = prefix.pending?.recoverable(prefix, local, pendingRows, observedContent) ?: false
            if (recoverable) ContinuityState.INTERRUPTED else ContinuityState.CONTRADICTED
        }

        WorkspacePrefix.State.HELD -> {
            ContinuityState.HELD
        }

        // A retired installation is refused by its outer admission before any workspace is classified.
        WorkspacePrefix.State.RETIRED -> {
            throw ContinuityHold()
        }
    }
}

private fun WorkspacePrefix.settledState(
    local: MetadataMarker?,
    observedContent: ContentMarker?,
): ContinuityState =
    when {
        local == null -> ContinuityState.DIVERGED
        unwritten() && local.resumable(this) -> ContinuityState.JOINED
        markers?.content != observedContent -> ContinuityState.DIVERGED
        markers?.metadata == local -> ContinuityState.MEMBER
        else -> ContinuityState.DIVERGED
    }

/**
 * The one decision about the record of a first use that may still take its next witness step (#1431), shared by the sweep's
 * visit and every head retry of a writer or of the sweep: an intended (unused) or joined (still unwritten at zero) workspace
 * over a clean record of the current fence and scope, still at zero, of [operation] when one is given. Null otherwise: no
 * append is made for the record, whatever changed in it.
 */
fun interruptedFirstUse(
    prefix: WorkspacePrefix,
    local: MetadataMarker?,
    operation: UUID? = null,
): FirstUseIntent? {
    val active = prefix.state == WorkspacePrefix.State.UNUSED || prefix.state == WorkspacePrefix.State.READY
    if (!active || !local.resumable(prefix, operation)) return null
    val state = classifyContinuity(prefix, mapOf(prefix.scope.workspaceId to local))
    return local?.firstUse?.takeIf { state == ContinuityState.INTENDED || state == ContinuityState.JOINED }
}

/**
 * A clean record of the current fence, still at zero, of [operation] when one is given. A confirmed marker, a foreign fence
 * or operation, or any other row never resumes.
 */
private fun MetadataMarker?.resumable(
    prefix: WorkspacePrefix,
    operation: UUID? = null,
): Boolean {
    val intent = this?.firstUse ?: return false
    val current = intent.fence == prefix.deployment.fence && (operation == null || intent.operationId == operation)
    return current && intent.clean && scope == prefix.scope && committedSequence == 0L && epoch == 0L && store == null
}

/** Nothing beyond the membership itself was ever witnessed: a record cannot stand for later history. */
private fun WorkspacePrefix.unwritten(): Boolean = markers?.metadata?.let { it.committedSequence == 0L && it.epoch == 0L } ?: false

private fun WorkspaceReservation.recoverable(
    prefix: WorkspacePrefix,
    local: MetadataMarker?,
    rows: List<ReceiptRow>,
    observedContent: ContentMarker?,
): Boolean {
    val hasBoundContent = predecessor.markers.content != null || target.content != null
    if (hasBoundContent && observedContent == null) return false
    val (metaOk, outcome) = metadataMatchesPending(prefix, local, rows)
    return metaOk && (!hasBoundContent || contentMatchesPending(observedContent, outcome))
}

private fun WorkspaceReservation.metadataMatchesPending(
    prefix: WorkspacePrefix,
    local: MetadataMarker?,
    rows: List<ReceiptRow>,
): Pair<Boolean, OperationOutcome?> {
    if (rows.isEmpty()) {
        val before = predecessor.markers.metadata
        val zero = before.committedSequence == 0L && before.epoch == 0L
        return (local == before || (zero && local.resumable(prefix, operationId))) to null
    }
    val receipt = rows.singleOrNull()?.strict(target.metadata.scope) ?: return false to null
    val expected = if (receipt.outcome == OperationOutcome.CANCELLED) cancelledMarker() else target.metadata
    val ok = receipt.operationId == operationId && receipt.metadata == expected && local == expected
    return ok to receipt.outcome
}

private fun WorkspaceReservation.contentMatchesPending(
    observed: ContentMarker?,
    outcome: OperationOutcome?,
): Boolean {
    if (observed == null) return false
    val prior = predecessor.markers.content
    val next = target.content
    val cancelled = prior?.copy(committedSequence = target.metadata.committedSequence)
    val pristine =
        if (prior == null && next != null) {
            ContentMarker(next.scope, next.store, 0L, 0L)
        } else {
            null
        }
    val allowed =
        when (outcome) {
            null -> listOfNotNull(prior, next, cancelled, pristine)
            OperationOutcome.CANCELLED -> listOfNotNull(prior, cancelled, pristine)
            OperationOutcome.COMMITTED, OperationOutcome.REFUSED -> listOfNotNull(prior, next, pristine)
        }
    return observed in allowed
}

/** A nonmember is a positive observation at a verified enrollment, never a fallback from failed replay. */
@ConsistentCopyVisibility
data class WorkspaceReadPin internal constructor(
    val scope: ContinuityScope,
    val identity: WitnessIdentity,
    val epoch: Long,
    val ready: ContinuityPin?,
    val position: UUID?,
)

/** Both witness probes run outside the participant snapshots, including on a verified empty history. */
class WorkspaceContinuity(
    val installation: UUID,
    private val history: (ContinuityScope) -> WorkspacePrefix,
    private val metadata: (ContinuityScope) -> Map<UUID, MetadataMarker?>,
    private val content: (ContinuityScope, StoreParticipant) -> ContentMarker? = { _, _ -> null },
) {
    fun pin(
        workspace: UUID,
        readMetadata: (ContinuityScope) -> Map<UUID, MetadataMarker?> = metadata,
    ): WorkspaceReadPin =
        try {
            val scope = ContinuityScope(installation, workspace)
            val observed = observe(scope)
            val before = admitted(observed)
            val snapshot = readMetadata(scope)
            val store =
                before.ready
                    ?.markers
                    ?.metadata
                    ?.store
            val remote = store?.let { content(scope, it) }
            if (before != admitted(observe(scope))) unavailable()
            when (classifyContinuity(observed, snapshot, observedContent = remote)) {
                ContinuityState.NONMEMBER, ContinuityState.MEMBER -> before
                ContinuityState.INTENDED, ContinuityState.JOINED -> unavailable()
                else -> hold()
            }
        } catch (failure: DatapipelinesException) {
            throw failure
        } catch (_: Exception) {
            unavailable()
        }

    fun revalidate(expected: WorkspaceReadPin) {
        if (pin(expected.scope.workspaceId) != expected) unavailable()
    }

    /** Also used for a pending command. Only the exact admitted installation can return a position. */
    fun observe(scope: ContinuityScope): WorkspacePrefix =
        history(scope).also {
            check(it.scope == scope && scope.installationId == installation && it.deployment.identity.installation == installation)
        }

    /** A pending or held workspace refuses before its metadata is read. */
    private fun admitted(state: WorkspacePrefix): WorkspaceReadPin {
        val selected =
            when (state.state) {
                WorkspacePrefix.State.UNUSED -> null
                WorkspacePrefix.State.READY -> ContinuityPin(checkNotNull(state.position), checkNotNull(state.markers))
                WorkspacePrefix.State.PENDING -> unavailable()
                WorkspacePrefix.State.HELD, WorkspacePrefix.State.RETIRED -> hold()
            }
        return WorkspaceReadPin(state.scope, state.deployment.identity, state.deployment.fence, selected, state.position)
    }

    private fun hold(): Nothing = throw DatapipelinesException(PagesErrorCodes.PAGE_RECOVERY_HOLD, "Workspace admission held")

    private fun unavailable(): Nothing = throw DatapipelinesException(PagesErrorCodes.PAGE_UNAVAILABLE, "Workspace admission unavailable")
}
