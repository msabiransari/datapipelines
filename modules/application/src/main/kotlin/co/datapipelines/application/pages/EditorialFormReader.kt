package co.datapipelines.application.pages

import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.util.UUID

/** Released shape reference and definition used to render an editorial form. */
data class EditorialFormShape(
    val shapeRef: String,
    val body: String,
)

/** Workspace-scoped form reads inside the caller's session and continuity checks. */
class EditorialFormReader(
    private val jdbc: NamedParameterJdbcTemplate,
) {
    /** The create form answers a site of another workspace as the record routes do: not found (`1354-r2.3`). */
    fun requireSite(
        workspaceId: UUID,
        siteId: UUID,
    ) {
        val held =
            jdbc.query(
                "SELECT 1 FROM sites WHERE workspace_id = :ws AND id = :site",
                mapOf("ws" to workspaceId, "site" to siteId),
            ) { _, _ ->
                true
            }
        if (held.isEmpty()) throw DatapipelinesException(PagesErrorCodes.CONTENT_NOT_FOUND, "Site not found")
    }

    /** Reads the active version and its stored body for the requested editorial form. */
    fun loadActiveShape(
        workspaceId: UUID,
        siteId: UUID,
        recordType: String,
    ): EditorialFormShape? {
        val sql =
            """
            SELECT s.name AS shape_name, e.shape_version, v.body_json::text AS body_text
              FROM site_editor_shapes e
              JOIN shapes s ON s.workspace_id = e.workspace_id AND s.id = e.shape_id
              JOIN shape_versions v ON v.workspace_id = e.workspace_id AND v.object_id = e.shape_id AND v.version = e.shape_version
             WHERE e.workspace_id = :ws AND e.site_id = :site AND e.editor_type = :type
            """.trimIndent()
        return jdbc
            .query(sql, mapOf("ws" to workspaceId, "site" to siteId, "type" to recordType)) { rs, _ ->
                val ref = "${rs.getString("shape_name")}@${rs.getInt("shape_version")}"
                EditorialFormShape(ref, rs.getString("body_text"))
            }.firstOrNull()
    }
}
