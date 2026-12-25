package co.datapipelines.pages

import co.datapipelines.pages.internal.DesignTables
import java.sql.Connection
import java.util.UUID

/** Metadata-only permanent names. A discarded version still owns its name, and a staged-only version is counted separately. */
object DesignInventory {
    fun names(
        db: Connection,
        workspaceId: UUID,
        kind: DesignKind,
    ): List<String> {
        val table = DesignTables.of(kind).heads
        return db.prepareStatement("SELECT name FROM $table WHERE workspace_id = ?").use { statement ->
            statement.setObject(1, workspaceId)
            statement.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) add(rows.getString(1))
                }
            }
        }
    }
}
