package co.datapipelines.pages

import co.datapipelines.pages.internal.DesignRows
import co.datapipelines.pages.internal.DesignStorage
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

    /** Only actual draft versions violate receiver-only startup. A staged release has no draft row. */
    fun draftNames(
        db: Connection,
        kind: DesignKind,
    ): List<String> {
        val tables = DesignTables.of(kind)
        val sql =
            """
            SELECT h.name FROM ${tables.heads} h
            JOIN ${tables.versions} v ON h.workspace_id = v.workspace_id AND h.id = v.object_id
            WHERE v.status = 'DRAFT' ORDER BY h.name
            """.trimIndent()
        return db.prepareStatement(sql).use { command ->
            command.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) add(rows.getString(1))
                }
            }
        }
    }

    /** Discarded versions remain restorable. Never filter on the selected head or workspace liveness. */
    fun scanHistory(
        db: Connection,
        kind: DesignKind,
        visit: (Int, ByteArray) -> Unit,
    ) {
        val versions = DesignTables.of(kind).versions
        db.prepareStatement("SELECT schema_format, body_json FROM $versions").use { sql ->
            sql.executeQuery().use { rows ->
                while (rows.next()) visit(rows.getInt("schema_format"), rows.getBytes("body_json"))
            }
        }
    }

    /** Scan every workspace in the caller's single enrollment snapshot, including drafts and restorable releases. */
    fun visitEnrollmentVersions(
        db: Connection,
        kind: DesignKind,
        visit: (DesignVersion) -> Unit,
    ) {
        val tables = DesignTables.of(kind)
        val sql =
            """
            SELECT h.workspace_id, h.id, h.name, h.revision, h.current_version, v.version, v.status,
                   v.schema_format, v.body_hash, v.body_json, v.pins_json, v.requirements_json
              FROM ${tables.versions} v
              JOIN ${tables.heads} h ON h.workspace_id = v.workspace_id AND h.id = v.object_id
             ORDER BY h.workspace_id, h.id, v.version
            """.trimIndent()
        db.prepareStatement(sql).use { query ->
            query.fetchSize = INVENTORY_BATCH
            query.executeQuery().use { records ->
                while (records.next()) {
                    val key =
                        DesignAddress(records.getObject("workspace_id", UUID::class.java), kind, records.getObject("id", UUID::class.java))
                    val head = DesignRows(db, key).headOf(records)
                    visit(DesignStorage.decode(head, records))
                }
            }
        }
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

    private const val INVENTORY_BATCH = 128
}
