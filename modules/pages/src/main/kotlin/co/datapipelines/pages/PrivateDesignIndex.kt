package co.datapipelines.pages

import co.datapipelines.pages.internal.DesignTables
import java.sql.Connection
import java.util.UUID

/** The tree never projects authored text or design JSON. */
data class DesignLeaf(
    val path: String,
    val id: UUID?,
    val version: Int?,
    val draft: Int?,
)

/** Workspace predicates precede release comparisons, folder derivation, counting and pagination. */
data class DesignSlice(
    val parent: String,
    val search: String?,
    val after: String,
    val limit: Int,
)

object PrivateDesignIndex {
    fun count(
        db: Connection,
        workspace: UUID,
        drafts: Boolean,
    ): Int {
        val sql = "WITH visible AS (${visible(null, drafts)}) SELECT count(*) FROM visible"
        return db.prepareStatement(sql).use { query ->
            query.setObject(1, workspace)
            query.executeQuery().use { rows ->
                check(rows.next())
                rows.getInt(1)
            }
        }
    }

    fun newer(
        db: Connection,
        workspace: UUID,
        kind: DesignKind,
        remote: Map<String, Int>,
    ): Set<String> {
        val tables = DesignTables.of(kind)
        val select =
            """
            SELECT h.name, max(v.version) AS latest
              FROM ${tables.heads} h
              JOIN ${tables.versions} v ON v.workspace_id = h.workspace_id AND v.object_id = h.id
             WHERE h.workspace_id = ? AND EXISTS (SELECT 1 FROM ${tables.versions} c
                    WHERE c.workspace_id=h.workspace_id AND c.object_id=h.id AND c.version=h.current_version AND c.status='RELEASED')
               AND v.status = 'RELEASED'
             GROUP BY h.name
            """.trimIndent()
        return db.prepareStatement(select).use { query ->
            query.setObject(1, workspace)
            query.executeQuery().use { rows ->
                buildSet {
                    while (rows.next()) {
                        val name = rows.getString("name")
                        if (rows.getInt("latest") > remote.getOrDefault(name, 0)) add(name)
                    }
                }
            }
        }
    }

    fun level(
        db: Connection,
        workspace: UUID,
        admitted: Set<String>?,
        drafts: Boolean,
        slice: DesignSlice,
    ): List<DesignLeaf> {
        val parent = slice.parent
        val search = slice.search
        if (admitted?.isEmpty() == true) return emptyList()
        val prefix = if (parent.isEmpty()) "" else "$parent/"
        val filter = if (search != null) "AND position(lower(?) IN lower(name)) > 0" else ""
        val path = if (search != null) "name" else "prefix || split_part(tail, '/', 1)"
        val sql =
            """
            WITH visible AS (${visible(admitted, drafts)}),
            scoped AS (
                SELECT *, ?::text AS prefix, substr(name, char_length(?)+1) AS tail FROM visible
                 WHERE starts_with(name, ?) $filter
            ), paths AS (SELECT *, $path AS leaf FROM scoped),
            nodes AS (
                SELECT DISTINCT leaf, CASE WHEN leaf = name THEN id END AS resource,
                       CASE WHEN leaf = name THEN version END AS version,
                       CASE WHEN leaf = name THEN draft END AS draft,
                       CASE WHEN leaf = name THEN '1:' || leaf ELSE '0:' || leaf END AS ordering
                  FROM paths
            )
            SELECT leaf, resource, version, draft FROM nodes
             WHERE ordering COLLATE "C" > CAST(? AS text) COLLATE "C" ORDER BY ordering COLLATE "C" LIMIT ?
            """.trimIndent()
        return db.prepareStatement(sql).use { query ->
            var index = 1
            query.setObject(index++, workspace)
            if (admitted != null) query.setArray(index++, db.createArrayOf("text", admitted.toTypedArray()))
            query.setString(index++, prefix)
            query.setString(index++, prefix)
            query.setString(index++, prefix)
            if (search != null) query.setString(index++, search)
            query.setString(index++, slice.after)
            query.setInt(index, slice.limit)
            query.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) {
                        add(
                            DesignLeaf(
                                rows.getString(1),
                                rows.getObject(2, UUID::class.java),
                                rows.getObject("version") as? Int,
                                rows.getObject("draft") as? Int,
                            ),
                        )
                    }
                }
            }
        }
    }

    /** Select the current release, otherwise the working version if editable. A restricted view sees only a release. */
    private fun visible(
        names: Set<String>?,
        drafts: Boolean,
    ): String {
        val restricted = if (names == null) "" else "AND h.name = ANY(?)"
        val draft =
            if (drafts && names == null) {
                "(SELECT max(v.version) FROM page_versions v WHERE v.workspace_id=h.workspace_id AND v.object_id=h.id AND v.status='DRAFT')"
            } else {
                "NULL::integer"
            }
        return """
            SELECT h.id, h.name, coalesce(c.version, $draft) AS version, $draft AS draft
              FROM pages h LEFT JOIN page_versions c
                ON c.workspace_id=h.workspace_id AND c.object_id=h.id AND c.version=h.current_version AND c.status='RELEASED'
             WHERE h.workspace_id = ? $restricted AND (c.version IS NOT NULL OR $draft IS NOT NULL)
            """.trimIndent()
    }
}
