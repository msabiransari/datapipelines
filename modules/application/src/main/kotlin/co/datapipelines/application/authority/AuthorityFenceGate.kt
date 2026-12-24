package co.datapipelines.application.authority

import co.datapipelines.application.admission.FenceReactivationOutcome
import co.datapipelines.application.admission.WriteAdmissionDigests
import co.datapipelines.application.admission.WriteAdmissionRepository
import co.datapipelines.application.admission.WriteAdmissionStore
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.FenceTarget

/**
 * What restoring an ended authority may do with its fences (#1325, #1293 round 2 R2-D3, R2-D6). Both calls run inside the
 * caller's metadata transaction, and the fences are locked before any registry or Business row.
 */
interface AuthorityFenceGate {
    /** The canonical key used by admission and the transition service for this target. */
    fun keyOf(target: FenceTarget): Digest32

    /** Locks the fence rows that exist, `FOR UPDATE` in key order. */
    fun lock(targets: Collection<FenceTarget>)

    /**
     * Reopens the fences of a restored authority. The active form advances each settled closed fence to a new epoch and
     * refuses while its transition is unsettled; the inactive form reopens nothing and refuses when any fence reads closed.
     */
    fun reopen(targets: Collection<FenceTarget>): FenceReactivationOutcome

    companion object {
        /** The reason every refusal for want of a transition runtime carries. */
        const val RUNTIME_UNAVAILABLE = "transition_runtime_unavailable"
    }
}

/** The form production has until a lane registers the transition runtime: it reads fences and never opens one. */
internal class ReadOnlyFenceGate(
    private val repository: WriteAdmissionRepository,
    private val digests: WriteAdmissionDigests,
) : AuthorityFenceGate {
    override fun keyOf(target: FenceTarget): Digest32 = digests.fenceKey(target)

    override fun lock(targets: Collection<FenceTarget>) {
        val keys = targets.map(digests::fenceKey).distinct().sorted()
        if (keys.isNotEmpty()) repository.lockFencesForUpdate(keys)
    }

    override fun reopen(targets: Collection<FenceTarget>): FenceReactivationOutcome {
        val keys = targets.map(digests::fenceKey).distinct().sorted()
        val locked = if (keys.isEmpty()) emptyList() else repository.lockFencesForUpdate(keys)
        return if (locked.any { it.closed }) {
            FenceReactivationOutcome.Unavailable(AuthorityFenceGate.RUNTIME_UNAVAILABLE)
        } else {
            FenceReactivationOutcome.Reactivated(locked.associate { it.fenceKey to it.epoch })
        }
    }
}

/** The form a verified runtime supplies: the write admission store reopens settled fences under a new epoch. */
internal class StoreFenceGate(
    private val store: WriteAdmissionStore,
    private val digests: WriteAdmissionDigests,
) : AuthorityFenceGate {
    override fun keyOf(target: FenceTarget): Digest32 = digests.fenceKey(target)

    override fun lock(targets: Collection<FenceTarget>) {
        store.lockFencesForUpdateInCurrentTransaction(targets.map(digests::fenceKey))
    }

    override fun reopen(targets: Collection<FenceTarget>): FenceReactivationOutcome =
        store.reactivateSettledFencesInCurrentTransaction(targets.map(digests::fenceKey))
}
