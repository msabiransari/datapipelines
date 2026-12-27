package co.datapipelines.application.promotion

import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.pages.DesignInventory
import co.datapipelines.pages.DesignKind
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import java.util.UUID

/** Workspace deletion covers staged-only arrivals, with one vote per permanent scoped family identity. */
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
}
