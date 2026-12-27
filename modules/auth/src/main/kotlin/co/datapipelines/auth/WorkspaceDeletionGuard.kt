package co.datapipelines.auth

import java.util.UUID

/** Web returns the members to invalidate only after the locked count and deletion commit together. */
fun interface WorkspaceDeletionGuard {
    fun locked(
        workspaceId: UUID,
        delete: () -> List<WorkspaceMemberRow>,
    ): List<WorkspaceMemberRow>

    companion object {
        /** Auth-only fixtures with no metadata writer or product content. */
        val AUTH_ONLY = WorkspaceDeletionGuard { _, delete -> delete() }
    }
}
