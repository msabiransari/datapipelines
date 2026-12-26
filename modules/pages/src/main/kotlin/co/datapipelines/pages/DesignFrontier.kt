package co.datapipelines.pages

import co.datapipelines.dependencies.WorkMeter
import co.datapipelines.pages.internal.DesignStorage
import co.datapipelines.pages.internal.DesignTables
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.util.UUID

/** One exact-version frontier. The caller supplies the statement so the graph ceiling applies before execution. */
class DesignFrontier(
    private val workspace: UUID,
    private val kind: DesignKind,
    private val requests: Set<Pair<String, Int>>,
    private val meter: WorkMeter,
) {
    private val tables = DesignTables.of(kind)
    private val pairs = requests.joinToString { "(?::text, ?::int)" }
    val query =
        """
        SELECT h.id, h.name, h.revision, h.current_version, v.version, v.status, v.schema_format,
               v.body_hash, v.body_json, v.pins_json, v.requirements_json
          FROM (VALUES $pairs) AS asked(name, version)
          JOIN ${tables.heads} h ON h.name = asked.name AND h.workspace_id = ?
          JOIN ${tables.versions} v ON h.workspace_id = v.workspace_id AND h.id = v.object_id AND v.version = asked.version
         WHERE v.status = 'RELEASED'
        """.trimIndent()

    fun bind(statement: PreparedStatement) {
        var slot = 1
        for ((name, version) in requests) {
            meter.unit()
            statement.setString(slot++, name)
            statement.setInt(slot++, version)
        }
        statement.setObject(slot, workspace)
    }

    fun read(result: ResultSet): Map<Pair<String, Int>, DesignVersion> =
        buildMap {
            while (result.next()) {
                meter.unit()
                val address = DesignAddress(workspace, kind, result.getObject("id", UUID::class.java))
                val current = result.getInt("current_version").takeUnless { result.wasNull() }
                val head = DesignHead(address, result.getString("name"), result.getLong("revision"), current)
                val row = DesignStorage.decode(head, result)
                meter.check()
                put(head.name to row.version, row)
            }
        }
}
