package co.datapipelines.application.pages

import co.datapipelines.auth.WorkspaceErrorCodes
import co.datapipelines.auth.WorkspaceLifecycleFence
import java.util.UUID

/** The auth lifecycle port over [DesignWriter.lifecycle] (#1349 A2); lock contention answers workspace.write.busy. */
class PagesWorkspaceLifecycleFence(
    private val writer: DesignWriter,
    override val protocolVersion: Int = 1,
) : WorkspaceLifecycleFence,
    PagesWriterAdapter {
    override val adapterId: String = PagesWriterInventory.WORKSPACE_LIFECYCLE

    override fun <T : Any> around(
        workspaceId: UUID,
        lifecycle: () -> T,
    ): T = writer.lifecycle(workspaceId, WorkspaceErrorCodes.WRITE_BUSY, lifecycle)

    override fun <T : Any> creation(
        workspaceId: UUID,
        create: () -> T,
    ): T = writer.creation(workspaceId, create)
}
