package co.datapipelines.application.promotion

import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.pages.DesignInventory
import co.datapipelines.pages.DesignKind
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import java.util.UUID

/**
 * Workspace deletion covers staged-only arrivals, with one vote per permanent scoped family identity, and the retained
 * Pages site content (#1349 A3): every site row and every content-store binding, retired or not, since a retired binding
 * still names content another installation may hold. Zero counts are omitted.
 */
class DesignWorkspaceContent(
    private val jdbc: JdbcOperations,
    private val staging: PromotionStagedVersionRepository,
) {
    fun counts(workspaceId: UUID): Map<String, Int> =
        buildMap {
            for (family in DesignKind.entries) {
                val count = count(workspaceId, family)
                if (count > 0) put(family.name.lowercase() + "s", count)
            }
            for ((key, table) in SITE_CONTENT) {
                val count =
                    checkNotNull(jdbc.queryForObject("SELECT count(*) FROM $table WHERE workspace_id = ?", Int::class.java, workspaceId))
                if (count > 0) put(key, count)
            }
        }

    private fun count(
        workspaceId: UUID,
        kind: DesignKind,
    ): Int {
        val ordinary = jdbc.execute(ConnectionCallback { db -> DesignInventory.names(db, workspaceId, kind) })
        val identities = staging.stagedKeys(workspaceId, FamilyKey(kind.name.lowercase())).toMutableSet()
        checkNotNull(ordinary).forEach { identities.add(LogicalObjectKey(listOf(it)).encode()) }
        return identities.size
    }

    private companion object {
        /** Count key to its table; fixed identifiers, never caller input. */
        val SITE_CONTENT = listOf("sites" to "sites", "store_bindings" to "site_content_stores")
    }
}
