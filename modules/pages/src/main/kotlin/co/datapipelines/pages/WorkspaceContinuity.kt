package co.datapipelines.pages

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

/** Metadata marker read in the same transaction as the protected rows. */
data class MetadataMarker(
    val scope: ContinuityScope,
    val committedSequence: Long,
    val epoch: Long,
    val store: StoreParticipant?,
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
internal fun WorkspaceReservation.cancelledMarker(): MetadataMarker =
    predecessor.markers.metadata.copy(committedSequence = target.metadata.committedSequence)
