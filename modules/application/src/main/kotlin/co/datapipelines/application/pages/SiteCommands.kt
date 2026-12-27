package co.datapipelines.application.pages

import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.SiteNames
import co.datapipelines.typesystem.DatapipelinesException
import java.sql.Connection
import java.util.UUID

/** A created site: disabled, at its first revision. */
data class SiteHead(
    val id: UUID,
    val workspaceId: UUID,
    val name: String,
    val revision: Long,
)

/**
 * Disabled-site creation (A2). Private to the authenticated orchestration layer: P8's route admits a selected workspace
 * administrator and maps the domain codes. Before operator enrollment the command is refused with
 * 409 page.enrollment_required. On an enrolled installation it is the workspace's first witnessed write when the
 * workspace has not joined, and it settles exactly one operation whose receipt carries the site revision.
 */
class SiteCommands(
    private val writer: DesignWriter,
) {
    fun createDisabled(
        workspaceId: UUID,
        name: String,
    ): SiteHead {
        if (!SiteNames.valid(name)) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "Site names are lowercase slugs of 1 to 63 characters")
        }
        val id = UUID.randomUUID()
        val revision =
            writer.site(workspaceId, { db -> requireFree(db, workspaceId, name) }) { db ->
                requireFree(db, workspaceId, name)
                insert(db, id, workspaceId, name)
            }
        return SiteHead(id, workspaceId, name, revision)
    }

    private fun requireFree(
        db: Connection,
        workspaceId: UUID,
        name: String,
    ) {
        val taken =
            db.prepareStatement("SELECT 1 FROM sites WHERE workspace_id = ? AND name = ?").use { statement ->
                statement.setObject(1, workspaceId)
                statement.setString(2, name)
                statement.executeQuery().use { it.next() }
            }
        if (taken) throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "A site with this name exists")
    }

    private fun insert(
        db: Connection,
        id: UUID,
        workspaceId: UUID,
        name: String,
    ): Long {
        val sql =
            "INSERT INTO sites(id, workspace_id, name, enabled, revision, policies_json, branding_json) " +
                "VALUES (?, ?, ?, false, $FIRST_REVISION, '{}'::jsonb, '{}'::jsonb)"
        db.prepareStatement(sql).use { statement ->
            listOf(id, workspaceId, name).forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            check(statement.executeUpdate() == 1)
        }
        return FIRST_REVISION
    }

    private companion object {
        const val FIRST_REVISION: Long = 1
    }
}
