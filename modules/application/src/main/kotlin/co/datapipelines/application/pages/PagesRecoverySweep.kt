package co.datapipelines.application.pages

import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.FirstUseIntent
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.WorkspaceJournal
import co.datapipelines.pages.WorkspaceReservation
import co.datapipelines.pages.interruptedFirstUse
import co.datapipelines.pages.witness.WorkspacePrefix
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import org.springframework.transaction.support.TransactionOperations
import java.time.Duration
import java.util.UUID

/**
 * One tick's counts. An inactive sweep (stock installation) reads nothing.
 *
 * Each scanned workspace contributes at most 1 to ([awaiting], [recovered], [deferred]) per tick:
 * - [awaiting] when `PENDING` or an interrupted first use is newly sighted or younger than `minimumAge`;
 * - [recovered] only when `coordinator.recover` (or `resume`, which ends in it) returns normally after
 *   `WorkspaceAuthority.settle`'s `observe` confirmed `READY`;
 * - [deferred] when any witness or metadata step throws `Exception` (clearing that workspace from `seen`, including when `SETTLE`'s
 *   `append` succeeded durably and its post-append `observe` threw);
 * - `Idle` (`0, 0, 0`) when `observe` succeeds and sees `READY` or `HELD`, or metadata that no recovery may touch.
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
 * workspaces are untouched. A first use that stopped before its reservation (#1431) is finished the same way, once its record
 * was seen unchanged for that long: every step it takes starts a new age. Each tick reads one bounded batch of joined
 * workspaces in identifier order and continues from there on the next tick.
 */
class PagesRecoverySweep(
    compatibility: DesignCompatibility,
    transaction: TransactionOperations,
    private val jdbc: JdbcOperations,
    private val minimumAge: Duration,
    private val batch: Int = DEFAULT_BATCH,
    private val clock: () -> Long = System::nanoTime,
    private val boundRecovery: ((WorkspaceReservation, Long) -> Unit)? = null,
    private val recoveryDeadlineMs: Long = WorkspaceSettlement.DEFAULT_RECOVERY_DEADLINE_MS,
) {
    private val continuity: WorkspaceContinuity? = compatibility.continuity
    private val settlement =
        continuity?.let {
            WorkspaceSettlement(
                it,
                checkNotNull(compatibility.authority),
                transaction,
                jdbc,
                compatibility.contentStores?.asPeerSettlement(),
                recoveryDeadlineMs,
            )
        }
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
    @Suppress("TooGenericExceptionCaught") // Witness throws checked IOException/SQLException (DesignWriter.kt:261-268); never Error.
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

    /**
     * Explicit immediate recovery of one pending [reservation] (B 396–398, 519; P5 P-10b): acquires the
     * reservation's owning marker lock first (content for record/attach/detach, metadata for mapping/selection/site)
     * bounded by [deadlineMs].
     */
    fun recoverReservation(
        reservation: WorkspaceReservation,
        deadlineMs: Long = recoveryDeadlineMs,
    ) {
        val coordinator = checkNotNull(settlement) { "Recovery sweep requires an enrolled installation" }
        recoverAt(coordinator, reservation, deadlineMs)
    }

    private fun recoverAt(
        coordinator: WorkspaceSettlement,
        reservation: WorkspaceReservation,
        budgetMs: Long,
    ) {
        val deadline =
            System.nanoTime() +
                java.util.concurrent.TimeUnit.MILLISECONDS
                    .toNanos(budgetMs.coerceAtLeast(1L))
        val recoverBound = boundRecovery
        if (recoverBound != null && isContentOwned(reservation)) {
            recoverBound(reservation, deadline)
        } else {
            coordinator.recover(reservation, deadline, budgetMs)
        }
    }

    private fun visit(
        reader: WorkspaceContinuity,
        coordinator: WorkspaceSettlement,
        workspace: UUID,
        now: Long,
    ): Visit {
        val prefix = reader.observe(ContinuityScope(reader.installation, workspace))
        val reservation = prefix.pending
        return when (prefix.state) {
            WorkspacePrefix.State.PENDING -> {
                val pending = checkNotNull(reservation)
                aged(workspace, Sight.Pending(pending.pendingHead), now) {
                    recoverAt(coordinator, pending, recoveryDeadlineMs)
                }
            }

            WorkspacePrefix.State.UNUSED, WorkspacePrefix.State.READY -> {
                val intent = interrupted(prefix) ?: return Visit.Idle
                val sight = Sight.FirstUse(prefix.joined, prefix.position, intent.fence, intent.operationId)
                aged(workspace, sight, now) { coordinator.resume(prefix, intent.operationId) }
            }

            WorkspacePrefix.State.HELD, WorkspacePrefix.State.RETIRED -> {
                Visit.Idle
            }
        }
    }

    /** The record of a first use that can still be finished; settled history beyond zero is never asked for one. */
    private fun interrupted(prefix: WorkspacePrefix): FirstUseIntent? {
        val written = prefix.markers?.metadata?.let { it.committedSequence > 0 || it.epoch > 0 || it.store != null } ?: false
        if (written) return null
        val read = ConnectionCallback { db -> listOfNotNull(WorkspaceJournal(db).observe(prefix.scope)) }
        return interruptedFirstUse(prefix, checkNotNull(jdbc.execute(read)).singleOrNull())
    }

    /** Acts only on a [sight] that an earlier tick already saw, unchanged, at least [minimumAge] ago. */
    private fun aged(
        workspace: UUID,
        sight: Sight,
        now: Long,
        finish: () -> Unit,
    ): Visit {
        val first = seen[workspace]?.takeIf { it.sight == sight } ?: Sighting(sight, now)
        if (first.at == now || now - first.at < minimumAge.toNanos()) return Visit.Awaiting(first)
        finish()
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

    /**
     * Owning marker selection (P5 P-10b): record writes advance content epoch (content-owned); attach/detach
     * change content store membership (handled by bound recovery); mapping, selection and site writes on a bound
     * workspace keep content epoch equal and advance metadata epoch only (metadata-owned).
     */
    private fun isContentOwned(reservation: WorkspaceReservation): Boolean {
        val prior = reservation.predecessor.markers.content
        val target = reservation.target.content
        val membershipChanged = (prior == null) != (target == null)
        val contentEpochAdvanced = prior != null && target != null && target.epoch > prior.epoch
        return membershipChanged || contentEpochAdvanced
    }

    private sealed interface Visit {
        data class Awaiting(
            val sighting: Sighting,
        ) : Visit

        data object Recovered : Visit

        data object Deferred : Visit

        data object Idle : Visit
    }

    /** What was seen unfinished. Any progress of it is a different sight, with an age of its own. */
    private sealed interface Sight {
        data class Pending(
            val head: UUID,
        ) : Sight

        data class FirstUse(
            val joined: Boolean,
            val position: UUID?,
            val fence: Long,
            val operationId: UUID,
        ) : Sight
    }

    private data class Sighting(
        val sight: Sight,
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
