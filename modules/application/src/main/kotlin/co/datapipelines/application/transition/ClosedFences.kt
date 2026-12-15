package co.datapipelines.application.transition

import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.TransitionAction
import co.datapipelines.authorization.TransitionLifecycle
import co.datapipelines.authorization.WriteFence
import java.util.UUID

/** One transition recorded on a fence at or after the fence's current epoch. */
internal data class FenceClaim(
    val fenceKey: Digest32,
    val transitionId: UUID,
    val state: TransitionLifecycle,
)

/**
 * What a new transition does with the fences it finds already closed (#1286 D3).
 *
 * Normally it joins them: it waits for their unsettled decisions but never owns, advances or reopens them. A fresh
 * access reduction instead takes over a fence whose every current claim failed, because a failed transition leaves it
 * closed with nobody to reopen it. A fence any completed or terminated transition also claims stays joined, so a
 * revocation is never undone; one a pending transition claims makes the reduction a competing one.
 */
internal data class ClosedFences(
    val joined: List<WriteFence>,
    /** Fence key to the epoch it is closed at and the failed transition that holds it. */
    val takeover: Map<Digest32, Pair<Long, UUID>>,
    val contested: Boolean,
) {
    companion object {
        /** Classifies [closed], read under `FOR UPDATE`; [claims] are its claims, read under the same locks. */
        fun classify(
            action: TransitionAction,
            closed: List<WriteFence>,
            claims: List<FenceClaim>,
        ): ClosedFences {
            if (action != TransitionAction.ACCESS_REDUCTION) return ClosedFences(closed, emptyMap(), contested = false)
            val byFence = claims.groupBy { it.fenceKey }
            val takeover =
                closed
                    .mapNotNull { fence ->
                        val holder = fence.transitionId
                        val own = byFence[fence.fenceKey].orEmpty()
                        val abandoned = own.any { it.transitionId == holder } && own.all { it.state == TransitionLifecycle.FAILED }
                        if (holder != null && abandoned) fence.fenceKey to (fence.epoch to holder) else null
                    }.toMap()
            return ClosedFences(
                joined = closed.filter { it.fenceKey !in takeover },
                takeover = takeover,
                contested = claims.any { it.state == TransitionLifecycle.PENDING },
            )
        }
    }
}
