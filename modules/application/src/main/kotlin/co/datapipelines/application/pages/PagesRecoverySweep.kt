package co.datapipelines.application.pages

import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.witness.WorkspacePrefix
import org.springframework.jdbc.core.JdbcOperations
import org.springframework.transaction.support.TransactionOperations
import java.time.Duration
import java.util.UUID

/**
 * One tick's counts. An inactive sweep (stock installation) reads nothing.
 *
 * Each scanned workspace contributes at most 1 to ([awaiting], [recovered], [deferred]) per tick:
 * - [awaiting] when `PENDING` is newly sighted or younger than `minimumAge`;
 * - [recovered] only when `coordinator.recover` returns normally after `WorkspaceAuthority.settle`'s `observe` confirmed `READY`;
 * - [deferred] when any witness or metadata step throws `Exception` (clearing that workspace from `seen`, including when `SETTLE`'s
 *   `append` succeeded durably and its post-append `observe` threw);
 * - `Idle` (`0, 0, 0`) when `observe` succeeds and sees `READY` or `HELD`.
 */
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
            when (val visit = isolated(reader, coordinator, workspace, now)) {
                is Visit.Awaiting -> pending[workspace] = visit.sighting
                Visit.Recovered -> recovered++
                Visit.Deferred -> deferred++
                Visit.Idle -> Unit
            }
        }
        seen = seen.filterKeys { it !in workspaces } + pending
        return PagesRecoveryReport(true, workspaces.size, pending.size, recovered, deferred)
    }

    /** One workspace's failure defers only that workspace; the rest of the batch and its sightings proceed. */
    @Suppress("TooGenericExceptionCaught") // Witness backends throw checked IOException/SQLException (DesignWriter.kt:261-268); never Error.
    private fun isolated(
        reader: WorkspaceContinuity,
        coordinator: WorkspaceSettlement,
        workspace: UUID,
        now: Long,
    ): Visit =
        try {
            visit(reader, coordinator, workspace, now)
        } catch (failure: Exception) {
            log.warn("event=pages.recovery.deferred workspace_id={} cause={}", workspace, failure.javaClass.simpleName)
            Visit.Deferred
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
        coordinator.recover(reservation)
        return Visit.Recovered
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
        val log: org.slf4j.Logger = org.slf4j.LoggerFactory.getLogger(PagesRecoverySweep::class.java)
        const val DEFAULT_BATCH = 100
        const val FIRST = "SELECT workspace_id FROM site_continuity WHERE installation_id = ? ORDER BY workspace_id LIMIT ?"
        const val AFTER =
            "SELECT workspace_id FROM site_continuity WHERE installation_id = ? AND workspace_id > ? ORDER BY workspace_id LIMIT ?"
    }
}
