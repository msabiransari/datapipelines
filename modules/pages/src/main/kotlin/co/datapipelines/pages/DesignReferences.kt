package co.datapipelines.pages

import co.datapipelines.pages.internal.DesignRows
import co.datapipelines.pages.internal.DesignTables
import java.sql.Connection
import java.util.UUID

/** A private design reference. Never project a stored digest into a lifecycle refusal. */
data class ReferringDesign(
    val objectId: UUID,
    val version: Int,
    val status: DesignStatus,
    val name: String,
)

/** Workspace-local reference reads. Write-side callers must already own the workspace metadata lock. */
class DesignReferences(
    private val db: Connection,
    private val workspaceId: UUID,
) {
    /** Resolve a permanent name to its scoped ID before addressing an exact stored version. */
    fun named(
        kind: DesignKind,
        reference: ObjectReference,
    ): DesignVersion? {
        val table = DesignTables.of(kind).heads
        val id =
            db.prepareStatement("SELECT id FROM $table WHERE workspace_id = ? AND name = ?").use { sql ->
                sql.setObject(1, workspaceId)
                sql.setString(2, reference.name)
                sql.executeQuery().use { row -> if (row.next()) row.getObject(1, UUID::class.java) else null }
            } ?: return null
        return DesignRows(db, DesignAddress(workspaceId, kind, id)).version(reference.version)?.takeUnless {
            it.status == DesignStatus.DISCARDED
        }
    }

    /** A staged version has no ordinary address. Read only the existence of a matching pin. */
    fun stagedPagePins(
        family: String,
        name: String,
        version: Int?,
    ): Boolean {
        require(family == "pipeline" || family == "shape")
        val query =
            """
            SELECT EXISTS (
                SELECT 1 FROM promotion_staged_version v CROSS JOIN LATERAL jsonb_array_elements(v.pins_json) p
                 WHERE v.workspace_id = ? AND v.family = 'page'
                   AND p->>'family' = ? AND p->>'name' = ? AND (?::int IS NULL OR (p->>'version')::int = ?)
            )
            """.trimIndent()
        return db.prepareStatement(query).use { statement ->
            statement.setObject(1, workspaceId)
            statement.setString(2, family)
            statement.setString(NAME_ARG, name)
            statement.setObject(ENTITY_ONLY_ARG, version)
            statement.setObject(VERSION_ARG, version)
            statement.executeQuery().use { rows ->
                check(rows.next())
                rows.getBoolean(1)
            }
        }
    }

    /**
     * #1349 P-11: the site exposure grants of this workspace whose pipeline pin names [name] (at [version] when not null),
     * as (site id, grant id) in site and grant order. A grant's `pipeline_pin_json` uses the page pin element shape:
     * family, name, version.
     */
    fun siteGrantPins(
        name: String,
        version: Int?,
    ): List<Pair<UUID, UUID>> {
        val query =
            """
            SELECT site_id, grant_id FROM site_exposure_grants
             WHERE workspace_id = ? AND pipeline_pin_json->>'family' = 'pipeline' AND pipeline_pin_json->>'name' = ?
               AND (?::int IS NULL OR (pipeline_pin_json->>'version')::int = ?)
             ORDER BY site_id, grant_id
            """.trimIndent()
        return db.prepareStatement(query).use { statement ->
            statement.setObject(1, workspaceId)
            statement.setString(2, name)
            statement.setObject(ENTITY_ONLY_ARG - 1, version)
            statement.setObject(VERSION_ARG - 1, version)
            statement.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) add(rows.getObject(1, UUID::class.java) to rows.getObject(2, UUID::class.java))
                }
            }
        }
    }

    /** Include drafts and retained pins. A null [version] checks the entire named entity. */
    fun pagePins(
        family: String,
        name: String,
        version: Int?,
    ): List<ReferringDesign> {
        require(family == "pipeline" || family == "shape")
        val query =
            """
            SELECT h.id, h.name, v.version, v.status
              FROM pages h JOIN page_versions v ON h.id = v.object_id AND h.workspace_id = v.workspace_id
             WHERE h.workspace_id = ? AND EXISTS (
                 SELECT 1 FROM jsonb_array_elements(v.pins_json) p
                  WHERE p->>'family' = ? AND p->>'name' = ? AND (?::int IS NULL OR (p->>'version')::int = ?)
             )
             ORDER BY h.id, v.version
            """.trimIndent()
        return db.prepareStatement(query).use { statement ->
            statement.setObject(1, workspaceId)
            statement.setString(2, family)
            statement.setString(NAME_ARG, name)
            statement.setObject(ENTITY_ONLY_ARG, version)
            statement.setObject(VERSION_ARG, version)
            statement.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) {
                        val id = rows.getObject(1, UUID::class.java)
                        add(ReferringDesign(id, rows.getInt("version"), DesignStatus.valueOf(rows.getString("status")), rows.getString(2)))
                    }
                }
            }
        }
    }

    private companion object {
        const val NAME_ARG = 3
        const val ENTITY_ONLY_ARG = 4
        const val VERSION_ARG = 5
    }
}
