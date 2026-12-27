package co.datapipelines.pages

import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.ServingAdmission
import co.datapipelines.pages.witness.WitnessHead
import co.datapipelines.pages.witness.WorkspacePrefix
import java.sql.Connection
import java.util.UUID

/** Metadata evidence is collected between independent witness observations; no JDBC handle enters a replay. */
class ServingParticipants(
    private val inventory: () -> Map<UUID, MetadataMarker?>,
) {
    fun verify(
        admission: ServingAdmission,
        deployment: EnrollmentRecord,
        expected: WitnessHead,
    ) {
        val members = admission.members(expected)
        val observed = inventory()
        val operating = members.associateBy { it.workspaceId }
        check(observed.keys.all { it in operating })
        operating.forEach { (workspace, scope) ->
            val state = admission.prefix(scope, expected)
            val participant = observed[workspace]
            check(scope.installationId == deployment.installation)
            if (state.state == WorkspacePrefix.State.READY) {
                check(participant != null && participant == state.markers?.metadata)
                check(participant.store == null)
            } else {
                check(state.state == WorkspacePrefix.State.HELD)
            }
        }
    }

    companion object {
        /**
         * Dependent rows are covered via immediate FKs to the roots. A foreign installation marker can
         * never prove membership. A detached reservation alone does not create a metadata participant.
         */
        fun captured(
            db: Connection,
            installation: UUID,
            selected: UUID? = null,
        ): Map<UUID, MetadataMarker?> {
            val condition = if (selected == null) "" else " WHERE w.workspace_id = ?"
            val sql =
                """
                SELECT w.workspace_id, m.installation_id, m.committed_sequence, m.metadata_epoch,
                       m.binding_id, m.binding_generation
                  FROM (
                    SELECT workspace_id FROM public.site_continuity
                    UNION SELECT workspace_id FROM public.sites
                    UNION SELECT workspace_id FROM public.site_content_stores
                  ) w
                  LEFT JOIN public.site_continuity m USING (workspace_id)$condition
                """.trimIndent()
            return db.prepareStatement(sql).use { query ->
                if (selected != null) query.setObject(1, selected)
                query.executeQuery().use { rows ->
                    buildMap {
                        while (rows.next()) {
                            val workspace = rows.getObject("workspace_id", UUID::class.java)
                            val owner = rows.getObject("installation_id", UUID::class.java)
                            check(owner == null || owner == installation)
                            val binding = rows.getObject("binding_id", UUID::class.java)
                            val store = binding?.let { StoreParticipant(it, rows.getLong("binding_generation")) }
                            val sequence = rows.getLong("committed_sequence")
                            val epoch = rows.getLong("metadata_epoch")
                            val scope = ContinuityScope(installation, workspace)
                            put(workspace, owner?.let { MetadataMarker(scope, sequence, epoch, store) })
                        }
                    }
                }
            }
        }
    }
}
