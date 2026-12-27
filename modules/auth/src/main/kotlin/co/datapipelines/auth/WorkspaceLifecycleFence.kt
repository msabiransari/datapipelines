package co.datapipelines.auth

import java.util.UUID

/**
 * Pages continuity around a workspace lifecycle change (#1349 A2): on an enrolled installation an affected workspace is
 * reserved before the lifecycle transaction and settled after it; a confirmed hold refuses with 409 page.recovery_hold
 * and pending or unverifiable continuity with 503 page.unavailable, before any change. A workspace with no Pages
 * participant takes the existing path with zero reservations.
 */
interface WorkspaceLifecycleFence {
    fun <T : Any> around(
        workspaceId: UUID,
        lifecycle: () -> T,
    ): T

    companion object {
        /** Auth-only fixtures and installations without Pages. */
        val NONE: WorkspaceLifecycleFence =
            object : WorkspaceLifecycleFence {
                override fun <T : Any> around(
                    workspaceId: UUID,
                    lifecycle: () -> T,
                ): T = lifecycle()
            }
    }
}
