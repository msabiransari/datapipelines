package co.datapipelines.auth

import java.util.UUID

/**
 * Pages continuity around a workspace lifecycle change (#1349 A2): on an enrolled installation an affected workspace is
 * reserved before the lifecycle transaction and settled after it; a confirmed hold refuses with 409 page.recovery_hold
 * and pending or unverifiable continuity with 503 page.unavailable, before any change. A workspace with no Pages
 * participant, proved under its own lock, changes with zero reservations; contention on that lock is workspace.write.busy.
 */
interface WorkspaceLifecycleFence {
    fun <T : Any> around(
        workspaceId: UUID,
        lifecycle: () -> T,
    ): T

    /**
     * The creation of a workspace whose row does not exist yet. The same 409 and 503 refuse a retained identity before
     * [create]; there is no row to lock, and [create] runs in its own transactions.
     */
    fun <T : Any> creation(
        workspaceId: UUID,
        create: () -> T,
    ): T

    companion object {
        /** Auth-only fixtures and installations without Pages. */
        val NONE: WorkspaceLifecycleFence =
            object : WorkspaceLifecycleFence {
                override fun <T : Any> around(
                    workspaceId: UUID,
                    lifecycle: () -> T,
                ): T = lifecycle()

                override fun <T : Any> creation(
                    workspaceId: UUID,
                    create: () -> T,
                ): T = create()
            }
    }
}
