package co.datapipelines.pages

import co.datapipelines.dependencies.WorkMeter
import co.datapipelines.pages.internal.DesignRows
import co.datapipelines.pages.internal.DesignStorage
import co.datapipelines.pages.internal.DesignTables
import java.sql.Connection
import java.util.UUID

/** Scoped permanent-name lookup for transfer. Only the receiver allocates a physical object ID. */
class DesignTransferIndex(
    private val db: Connection,
    private val workspace: UUID,
    private val kind: DesignKind,
) {
    private val tables = DesignTables.of(kind)

    fun address(name: String): DesignAddress? =
        db.prepareStatement("SELECT id FROM ${tables.heads} WHERE workspace_id = ? AND name = ?").use { statement ->
            statement.setObject(1, workspace)
            statement.setString(2, name)
            statement.executeQuery().use { result ->
                if (result.next()) DesignAddress(workspace, kind, result.getObject(1, UUID::class.java)) else null
            }
        }

    fun find(
        name: String,
        version: Int,
    ): DesignVersion? = address(name)?.let { DesignRows(db, it).version(version) }

    fun pointer(name: String): DesignHead? {
        val address = address(name) ?: return null
        val rows = DesignRows(db, address)
        return rows.query(
            "SELECT name, revision, current_version FROM ${tables.heads} WHERE workspace_id = ? AND id = ?",
            listOf(workspace, address.id),
            rows::headOf,
        )
    }

    /** Read one graph frontier, never the rows at a family pointer in place of an exact pin. */
    fun exact(
        requests: Set<Pair<String, Int>>,
        meter: WorkMeter,
    ): Map<Pair<String, Int>, DesignVersion> {
        if (requests.isEmpty()) return emptyMap()
        val pairs = requests.joinToString { "(?::text, ?::int)" }
        val query =
            """
            SELECT h.id, h.name, h.revision, h.current_version, v.version, v.status, v.schema_format,
                   v.body_hash, v.body_json, v.pins_json, v.requirements_json
              FROM (VALUES $pairs) AS asked(name, version)
              JOIN ${tables.heads} h ON h.name = asked.name AND h.workspace_id = ?
              JOIN ${tables.versions} v ON h.workspace_id = v.workspace_id AND h.id = v.object_id AND v.version = asked.version
             WHERE v.status = 'RELEASED'
            """.trimIndent()
        return db.prepareStatement(query).use { statement ->
            var slot = 1
            for ((name, version) in requests) {
                meter.unit()
                statement.setString(slot++, name)
                statement.setInt(slot++, version)
            }
            statement.setObject(slot, workspace)
            statement.executeQuery().use { result ->
                buildMap {
                    while (result.next()) {
                        meter.unit()
                        val address = DesignAddress(workspace, kind, result.getObject("id", UUID::class.java))
                        val head = DesignRows(db, address).headOf(result)
                        val row = DesignStorage.decode(head, result)
                        meter.check()
                        put(head.name to row.version, row)
                    }
                }
            }
        }
    }

    /** The newest released row and the current pointer are independent, including after a local rollback. */
    fun <T> inventory(
        name: String?,
        visit: (DesignVersion) -> T,
    ): List<T> {
        val newest = if (name == null) "DISTINCT ON (h.name COLLATE \"C\")" else ""
        val match = if (name == null) "" else "AND h.name = ?"
        val direction = if (name == null) "DESC" else "ASC"
        val query =
            """
            SELECT $newest h.id, h.name, h.revision, h.current_version, v.version, v.status, v.schema_format,
                   v.body_hash, v.body_json, v.pins_json, v.requirements_json
              FROM ${tables.heads} h JOIN ${tables.versions} v
                ON h.workspace_id = v.workspace_id AND h.id = v.object_id
             WHERE h.workspace_id = ? AND v.status = 'RELEASED' $match
             ORDER BY h.name COLLATE "C", v.version $direction
            """.trimIndent()
        return db.prepareStatement(query).use { statement ->
            statement.setObject(1, workspace)
            if (name != null) statement.setString(2, name)
            statement.executeQuery().use { result ->
                buildList {
                    while (result.next()) {
                        val address = DesignAddress(workspace, kind, result.getObject("id", UUID::class.java))
                        val head = DesignRows(db, address).headOf(result)
                        add(visit(DesignStorage.decode(head, result)))
                    }
                }
            }
        }
    }
}
