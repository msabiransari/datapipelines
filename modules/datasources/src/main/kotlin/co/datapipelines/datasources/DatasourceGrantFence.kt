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
