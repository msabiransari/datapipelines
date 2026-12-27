package co.datapipelines.datasources

import java.util.UUID

/**
 * Pages continuity around an explicit grant or revoke of a datasource to one workspace (#1349 A2, the REST and UI grant
 * roots). On an enrolled installation an affected Pages workspace is reserved before the grant transaction and settled
 * after it; a confirmed hold refuses with 409 page.recovery_hold and pending or unverifiable continuity with 503
 * page.unavailable, before any change. A workspace with no Pages participant takes the existing path with zero
 * reservations. The managed-lake revoke refusal stays in the handlers and runs before this fence.
 */
interface DatasourceGrantFence {
    fun <T : Any> around(
        datasourceName: String,
        workspaceId: UUID,
        change: () -> T,
    ): T

    /**
     * The workspaces among [discover]'s answer that must take [around] one at a time: Pages members, and workspaces whose
     * membership cannot be verified (their [around] refuses). A bulk platform write excludes them. Without Pages, or before
     * enrollment, none, and [discover] is not called.
     */
    fun members(discover: () -> Collection<UUID>): Set<UUID> = emptySet()

    /**
     * Called inside the bulk write's transaction once its workspace rows are locked: the planned nonmembers that still
     * have no Pages metadata participant. First membership is serialized on the same workspace lock, so a workspace
     * that joined after planning is dropped here and waits for the next pass. Without Pages, all of them.
     */
    fun unjoined(workspaceIds: Collection<UUID>): Collection<UUID> = workspaceIds

    companion object {
        /** Handler unit fixtures and installations without Pages. */
        val NONE: DatasourceGrantFence =
            object : DatasourceGrantFence {
                override fun <T : Any> around(
                    datasourceName: String,
                    workspaceId: UUID,
                    change: () -> T,
                ): T = change()
            }
    }
}
