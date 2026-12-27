package co.datapipelines.application.pages

import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.typesystem.DatapipelinesException
import org.springframework.jdbc.core.JdbcOperations
import org.springframework.transaction.support.TransactionOperations
import java.time.Duration
import java.util.UUID

/** One tick's counts. An inactive sweep (stock installation) reads nothing. */
data class PagesRecoveryReport(
    val active: Boolean,
    val scanned: Int,
    val awaiting: Int,
    val recovered: Int,
    val deferred: Int,
)

/**
 * Recovers a workspace reservation that a writer left pending (A3; B 439 liveness). A reservation is recovered only when
 * the same pending head is observed again on a later tick at least [minimumAge] after its first sighting, so a writer
 * always has that long (production: twice its lock budget, and at least one tick interval) to finish. Recovery competes
 * on the marker row with any late writer and the late writer loses (WorkspaceSettlement.recover); held and ready
 * workspaces are untouched. Each tick reads one bounded batch of joined workspaces in identifier order and continues
 * from there on the next tick.
 */
class PagesRecoverySweep(
    compatibility: DesignCompatibility,
    transaction: TransactionOperations,
    private val jdbc: JdbcOperations,
    private val minimumAge: Duration,
    private val batch: Int = DEFAULT_BATCH,
    private val clock: () -> Long = System::nanoTime,
) {
    private val continuity: WorkspaceContinuity? = compatibility.continuity
    private val settlement = continuity?.let { WorkspaceSettlement(it, checkNotNull(compatibility.authority), transaction, jdbc) }
    private var seen: Map<UUID, Sighting> = emptyMap()
    private var cursor: UUID? = null

    init {
        require(batch > 0 && !minimumAge.isNegative)
    }

    @Synchronized
    fun tick(): PagesRecoveryReport {
        val coordinator = settlement ?: return PagesRecoveryReport(false, 0, 0, 0, 0)
        val reader = checkNotNull(continuity)
        val workspaces = next(reader.installation)
        val now = clock()
        val pending = mutableMapOf<UUID, Sighting>()
        var recovered = 0
        var deferred = 0
        for (workspace in workspaces) {
            when (val visit = visit(reader, coordinator, workspace, now)) {
                is Visit.Awaiting -> pending[workspace] = visit.sighting
                Visit.Recovered -> recovered++
                Visit.Deferred -> deferred++
                Visit.Idle -> Unit
            }
        }
        seen = seen.filterKeys { it !in workspaces } + pending
        return PagesRecoveryReport(true, workspaces.size, pending.size, recovered, deferred)
    }

    private fun visit(
        reader: WorkspaceContinuity,
        coordinator: WorkspaceSettlement,
        workspace: UUID,
        now: Long,
    ): Visit {
        val prefix = reader.observe(ContinuityScope(reader.installation, workspace))
        val reservation = prefix.pending
        if (prefix.state != WorkspacePrefix.State.PENDING || reservation == null) return Visit.Idle
        val first = seen[workspace]?.takeIf { it.head == reservation.pendingHead } ?: Sighting(reservation.pendingHead, now)
        if (first.at == now || now - first.at < minimumAge.toNanos()) return Visit.Awaiting(first)
        return try {
            coordinator.recover(reservation)
            Visit.Recovered
        } catch (_: DatapipelinesException) {
            Visit.Deferred
        }
    }

    private fun next(installation: UUID): List<UUID> {
        val after = cursor
        val rows =
            if (after == null) {
                jdbc.queryForList(FIRST, UUID::class.java, installation, batch)
            } else {
                jdbc.queryForList(AFTER, UUID::class.java, installation, after, batch)
            }.map { checkNotNull(it) }
        cursor = if (rows.size < batch) null else rows.last()
        return rows
    }

    private sealed interface Visit {
        data class Awaiting(
            val sighting: Sighting,
        ) : Visit

        data object Recovered : Visit

        data object Deferred : Visit

        data object Idle : Visit
    }

    private data class Sighting(
        val head: UUID,
        val at: Long,
    )

    private companion object {
        const val DEFAULT_BATCH = 100
        const val FIRST = "SELECT workspace_id FROM site_continuity WHERE installation_id = ? ORDER BY workspace_id LIMIT ?"
        const val AFTER =
            "SELECT workspace_id FROM site_continuity WHERE installation_id = ? AND workspace_id > ? ORDER BY workspace_id LIMIT ?"
    }
}
