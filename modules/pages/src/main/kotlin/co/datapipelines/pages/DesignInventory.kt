package co.datapipelines.pages

import co.datapipelines.pages.internal.DesignTables
import java.sql.Connection
import java.util.UUID

/** Metadata-only permanent names. A discarded version still owns its name, and a staged-only version is counted separately. */
object DesignInventory {
    /** Recheck only after the class-two workspace lock. Receiver staging has no ordinary identity to lock. */
    fun active(
        db: Connection,
        workspaceId: UUID,
    ): Boolean =
        db.prepareStatement("SELECT id FROM workspaces WHERE id = ? AND NOT is_deleted AND deactivated_at IS NULL").use { sql ->
            sql.setObject(1, workspaceId)
            sql.executeQuery().use { it.next() }
        }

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
