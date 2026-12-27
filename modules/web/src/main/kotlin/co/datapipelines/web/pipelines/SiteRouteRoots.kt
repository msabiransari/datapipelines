package co.datapipelines.web.pipelines

import co.datapipelines.dependencies.LogicalObjectKey
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.util.UUID

/**
 * The enrolled root reader (#1349 P-10): every page version a site route of [workspace] retains, active or not and on an
 * enabled or disabled site, so a disabled but resumable exposure still counts. It is one statement on the caller's
 * connection and asks the witness nothing: both callers run it inside a metadata transaction, and the continuity proof is
 * theirs, taken outside that transaction (the inventory's pin and revalidation, the receive step's reservation).
 */
class SiteRouteRoots(
    private val jdbc: NamedParameterJdbcTemplate,
) : RetainedPageRoots {
    override fun visit(
        workspace: UUID,
        accept: (LogicalObjectKey, Int) -> Unit,
    ): Boolean {
        val roots =
            jdbc.query(
                """
                SELECT p.name, r.exposed_version
                  FROM site_routes r
                  JOIN pages p ON p.id = r.page_id AND p.workspace_id = r.workspace_id
                 WHERE r.workspace_id = :workspace
                 ORDER BY p.name, r.exposed_version
                """.trimIndent(),
                MapSqlParameterSource("workspace", workspace),
            ) { rs, _ -> rs.getString(1) to rs.getInt(2) }
        roots.forEach { (name, version) -> accept(LogicalObjectKey.of(name), version) }
        return true
    }
}
