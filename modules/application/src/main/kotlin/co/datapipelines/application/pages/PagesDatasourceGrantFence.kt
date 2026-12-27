package co.datapipelines.application.pages

import co.datapipelines.datasources.DatasourceErrorCodes
import co.datapipelines.datasources.DatasourceGrantFence
import java.util.UUID

/** The datasources grant port over [DesignWriter.grant] (#1349 A2); lock contention keeps datasource.write.busy. */
class PagesDatasourceGrantFence(
    private val writer: DesignWriter,
) : DatasourceGrantFence {
    override fun <T : Any> around(
        datasourceName: String,
        workspaceId: UUID,
        change: () -> T,
    ): T = writer.grant(datasourceName, workspaceId, DatasourceErrorCodes.WRITE_BUSY, change)

    override fun members(discover: () -> Collection<UUID>): Set<UUID> = writer.members(discover)

    override fun unjoined(workspaceIds: Collection<UUID>): Collection<UUID> = writer.unjoined(workspaceIds)
}
