package co.datapipelines.pages

import co.datapipelines.pages.WorkspaceJournal.Companion.firstUse
import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.ServingAdmission
import co.datapipelines.pages.witness.WitnessHead
import java.sql.Connection
import java.util.UUID

/** One metadata snapshot of an installation: every workspace with a metadata root, and the receipt rows of pending members. */
data class ParticipantSnapshot(
    val markers: Map<UUID, MetadataMarker?>,
    val receipts: Map<UUID, List<ReceiptRow>> = emptyMap(),
)

/**
 * Metadata evidence is collected between independent witness observations; no JDBC handle enters a replay. The inventory reads
 * one repeatable snapshot for the given pending reservations, by workspace.
 */
class ServingParticipants(
    private val inventory: (Map<UUID, WorkspaceReservation>) -> ParticipantSnapshot,
    private val content: (ContinuityScope, StoreParticipant) -> ContentMarker? = { _, _ -> null },
) {
    /**
     * Every witnessed member and every workspace with a metadata root must be in a state a starting peer admits
     * ([ContinuityState.starts]). An interrupted first use or reservation is admitted: it answers 503 until it is recovered.
     */
    fun verify(
        admission: ServingAdmission,
        deployment: EnrollmentRecord,
        expected: WitnessHead,
    ) {
        val members = admission.members(expected)
        check(members.all { it.installationId == deployment.installation })
        val witnessed = members.associate { it.workspaceId to admission.prefix(it, expected) }
        val observed = inventory(witnessed.mapNotNull { (workspace, prefix) -> prefix.pending?.let { workspace to it } }.toMap())
        for (workspace in witnessed.keys + observed.markers.keys) {
            val prefix = witnessed[workspace] ?: admission.prefix(ContinuityScope(deployment.installation, workspace), expected)
            val bound =
                prefix.pending?.let {
                    it.target.content?.store ?: it.predecessor.markers.content
                        ?.store
                }
                    ?: prefix.markers?.metadata?.store
            val remote = bound?.let { content(prefix.scope, it) }
            check(classifyContinuity(prefix, observed.markers, observed.receipts[workspace].orEmpty(), remote).starts)
        }
    }

    companion object {
        /** The startup inventory of [installation]; the caller supplies one repeatable-read transaction. */
        fun snapshot(
            db: Connection,
            installation: UUID,
            pending: Map<UUID, WorkspaceReservation>,
        ): ParticipantSnapshot {
            val journal = WorkspaceJournal(db)
            return ParticipantSnapshot(captured(db, installation), pending.mapValues { journal.receipts(it.value) })
        }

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
                       m.binding_id, m.binding_generation, m.first_use_fence, m.first_use_operation_id,
                       (${WorkspaceJournal.CLEAN_FIRST_USE_SQL}) AS first_use_clean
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
                            if (owner != null && owner != installation) throw ContinuityHold()
                            val binding = rows.getObject("binding_id", UUID::class.java)
                            val store = binding?.let { StoreParticipant(it, rows.getLong("binding_generation")) }
                            val sequence = rows.getLong("committed_sequence")
                            val epoch = rows.getLong("metadata_epoch")
                            val scope = ContinuityScope(installation, workspace)
                            put(workspace, owner?.let { MetadataMarker(scope, sequence, epoch, store, rows.firstUse()) })
                        }
                    }
                }
            }
        }
    }
}
