package co.datapipelines.application.pages

import co.datapipelines.auth.WorkspaceLifecycleFence
import java.util.UUID

/** The auth lifecycle port over [DesignWriter.lifecycle] (#1349 A2). */
class PagesWorkspaceLifecycleFence(
    private val writer: DesignWriter,
) : WorkspaceLifecycleFence {
    override fun <T : Any> around(
        workspaceId: UUID,
        lifecycle: () -> T,
    ): T = writer.lifecycle(workspaceId, lifecycle)
}
