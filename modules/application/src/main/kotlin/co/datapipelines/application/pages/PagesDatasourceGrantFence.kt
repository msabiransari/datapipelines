package co.datapipelines.application.pages

import co.datapipelines.datasources.DatasourceErrorCodes
import co.datapipelines.datasources.DatasourceGrantFence
import co.datapipelines.datasources.DefinitionSetChanged
import co.datapipelines.typesystem.DatapipelinesException
import java.util.UUID

/** The datasources grant port over [DesignWriter.grant] (#1349 A2); lock contention keeps datasource.write.busy. */
class PagesDatasourceGrantFence(
    private val writer: DesignWriter,
    override val protocolVersion: Int = 1,
) : DatasourceGrantFence,
    PagesWriterAdapter {
    override val adapterId: String = PagesWriterInventory.DATASOURCE_GRANTS

    override fun <T : Any> around(
        datasourceName: String,
        workspaceId: UUID,
        change: () -> T,
    ): T = writer.grant(datasourceName, workspaceId, DatasourceErrorCodes.WRITE_BUSY, change)

    /**
     * One reservation set per attempt over the planned owner and grantees; a set that changed under the locks (a
     * nonmember joined Pages, or a grant appeared or went) rolls back, its reservations are resolved, and the write
     * replans, up to [ATTEMPTS] times, then refuses datasource.write.busy with nothing written.
     */
    override fun <T : Any> definition(
        datasourceName: String,
        affected: () -> Set<UUID>,
        change: (Set<UUID>?) -> T,
    ): T {
        if (!writer.enrolled) return change(null)
        repeat(ATTEMPTS) {
            val planned = affected()
            try {
                return writer.definition(datasourceName, planned, DatasourceErrorCodes.WRITE_BUSY) { change(planned) }
            } catch (_: PlanChanged) {
                // replan below
            } catch (_: DefinitionSetChanged) {
                // replan below
            }
        }
        throw DatapipelinesException(
            DatasourceErrorCodes.WRITE_BUSY,
            "The datasource's workspaces kept changing; nothing was written. Retry.",
            mapOf("datasource_name" to datasourceName),
        )
    }

    override fun members(discover: () -> Collection<UUID>): Set<UUID> = writer.members(discover)

    override fun unjoined(workspaceIds: Collection<UUID>): Collection<UUID> = writer.unjoined(workspaceIds)

    private companion object {
        const val ATTEMPTS = 3
    }
}
