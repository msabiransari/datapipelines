package co.datapipelines.pages.store

import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.WorkspaceJournal
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.pages.witness.WorkspacePrefix
import java.sql.Connection

/** Host exclusion has drained serving replicas. An unresolved participant keeps the durable closure. */
internal class WorkspaceHold(
    private val authority: WorkspaceAuthority,
    private val evidence: (ContinuityScope) -> WorkspaceObservation,
) {
    fun apply(scope: ContinuityScope): String {
        val before = authority.observe(scope)
        if (before.state == WorkspacePrefix.State.UNUSED) requireSettled(evidence(scope).exists)
        val closed = authority.close(before)
        requireSettled(closed.pending == null && evidence(scope).exact(closed))
        val verified = authority.observe(scope)
        requireSettled(verified.state == WorkspacePrefix.State.HELD && verified.position == closed.position)
        return WitnessCoordinates
            .encode(
                mapOf(
                    "workspace_id" to scope.workspaceId.toString(),
                    "hold_generation" to checkNotNull(verified.holdGeneration).toString(),
                ),
            ).decodeToString()
    }

    private fun requireSettled(verified: Boolean) {
        if (!verified) throw StoreRefusal(StoreFailure.HOLD)
    }
}

internal data class WorkspaceObservation(
    val exists: Boolean,
    val operational: Boolean,
    val marker: co.datapipelines.pages.MetadataMarker?,
) {
    fun exact(prefix: WorkspacePrefix): Boolean =
        exists && prefix.joined == operational && prefix.markers?.metadata == marker && marker?.store == null

    companion object {
        /** Every dependent row has an immediate foreign-key path to one of these three workspace roots. */
        fun inspect(
            connection: Connection,
            scope: ContinuityScope,
        ): WorkspaceObservation {
            check(!connection.autoCommit && connection.transactionIsolation == Connection.TRANSACTION_REPEATABLE_READ)
            val marker = WorkspaceJournal(connection).observe(scope)
            return connection.prepareStatement(PROBE).use { statement ->
                for (parameter in 1..INPUTS) statement.setObject(parameter, scope.workspaceId)
                statement.executeQuery().use { result ->
                    check(result.next())
                    WorkspaceObservation(result.getBoolean(1), result.getBoolean(2), marker)
                }
            }
        }

        private const val INPUTS = 4
        private const val PROBE =
            "SELECT EXISTS (SELECT 1 FROM public.workspaces WHERE id = ?), " +
                "EXISTS (SELECT 1 FROM public.site_continuity WHERE workspace_id = ?) OR " +
                "EXISTS (SELECT 1 FROM public.site_content_stores WHERE workspace_id = ?) OR " +
                "EXISTS (SELECT 1 FROM public.sites WHERE workspace_id = ?)"
    }
}
