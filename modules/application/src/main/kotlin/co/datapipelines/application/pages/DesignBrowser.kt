package co.datapipelines.application.pages

import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignSlice
import co.datapipelines.pages.PrivateDesignIndex
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.WorkspaceReadPin
import co.datapipelines.pipeline.NavigationRequest
import co.datapipelines.pipeline.NavigationRow
import co.datapipelines.pipeline.ReadLens
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import java.sql.Connection
import java.util.UUID

/** The authority is supplied on each request. Do not carry a prior view across navigation or history restoration. */
class DesignBrowser(
    private val jdbc: JdbcOperations,
    private val authoring: Boolean,
    private val continuity: WorkspaceContinuity? = null,
) {
    fun pin(workspace: UUID): WorkspaceReadPin? = continuity?.pin(workspace)

    fun revalidate(pin: WorkspaceReadPin) {
        checkNotNull(continuity).revalidate(pin)
    }

    fun count(workspace: UUID): Int = read(workspace) { PrivateDesignIndex.count(it, workspace, authoring) }

    fun admitted(
        workspace: UUID,
        kind: DesignKind,
        peer: Map<String, Int>,
    ): ReadLens = ReadLens.Only(read(workspace) { PrivateDesignIndex.newer(it, workspace, kind, peer) })

    fun navigation(request: NavigationRequest): List<NavigationRow> =
        read(request.workspaceId) { db ->
            val names = (request.lens as? ReadLens.Only)?.names
            val slice = DesignSlice(request.parent, request.query, request.after, request.limit)
            PrivateDesignIndex.level(db, request.workspaceId, names, authoring, slice).map { leaf ->
                NavigationRow(leaf.path, leaf.path.substringAfterLast('/'), leaf.id, leaf.version, leaf.draft)
            }
        }

    private fun <T : Any> read(
        workspace: UUID,
        block: (Connection) -> T,
    ): T {
        val pin = continuity?.pin(workspace)
        val result = checkNotNull(jdbc.execute(ConnectionCallback(block)))
        if (pin != null) continuity.revalidate(pin)
        return result
    }
}
