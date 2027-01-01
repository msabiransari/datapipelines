package co.datapipelines.pages

import java.sql.Connection

/**
 * #1349 A3: whether a site still retains an exact design version, read under the caller's workspace writer lock. A page
 * version is retained by any site route naming it (active or not, on an enabled or disabled site, so a resumable
 * exposure counts); a shape version by an editor mapping or a site exposure grant. A retained version cannot be
 * discarded or purged; the route, mapping or grant is switched or removed first.
 */
object SiteRetention {
    fun retains(
        db: Connection,
        address: DesignAddress,
        version: Int,
    ): Boolean {
        val sql =
            when (address.kind) {
                DesignKind.PAGE -> {
                    "SELECT 1 FROM site_routes WHERE workspace_id = ? AND page_id = ? AND exposed_version = ?"
                }

                DesignKind.SHAPE -> {
                    "SELECT 1 FROM site_editor_shapes WHERE workspace_id = ? AND shape_id = ? AND shape_version = ? " +
                        "UNION ALL SELECT 1 FROM site_exposure_grants WHERE workspace_id = ? AND shape_id = ? AND shape_version = ?"
                }
            }
        return db.prepareStatement("$sql LIMIT 1").use { statement ->
            val key = listOf(address.workspaceId, address.id, version)
            val args = if (address.kind == DesignKind.PAGE) key else key + key
            args.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeQuery().use { it.next() }
        }
    }
}
