package co.datapipelines.web.pipelines

import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.pages.WorkspaceContinuity
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.util.UUID

/**
 * The enrolled root reader (#1349 P-10): every page version a site route of [workspace] retains, active or not and on an
 * enabled or disabled site, so a disabled but resumable exposure still counts. The read runs under the enrolled read
 * fence: the workspace is pinned before the statement and revalidated after it, so a confirmed hold refuses with 409
 * page.recovery_hold and pending or unverifiable continuity with 503 page.unavailable, and no roots are accepted.
 */
class SiteRouteRoots(
    private val jdbc: NamedParameterJdbcTemplate,
    private val continuity: WorkspaceContinuity,
) : RetainedPageRoots {
    override fun visit(
        workspace: UUID,
        accept: (LogicalObjectKey, Int) -> Unit,
    ): Boolean {
        val pin = continuity.pin(workspace)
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
        continuity.revalidate(pin)
        roots.forEach { (name, version) -> accept(LogicalObjectKey.of(name), version) }
        return true
    }
}
