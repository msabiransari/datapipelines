package co.datapipelines.application.pages

import co.datapipelines.auth.AuthErrorCodes
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.ServingParticipants
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.WorkspaceJournal
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.typesystem.DatapipelinesException
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import org.springframework.transaction.support.TransactionOperations
import java.sql.Connection
import java.util.UUID

/** The independent, current workspace-wide administrator decision (P9 binds the real reader; P3 binds it in tests only). */
fun interface ReconcileAuthority {
    enum class Decision { ADMINISTRATOR, NOT_ADMINISTRATOR, UNAVAILABLE }

    fun decide(workspaceId: UUID): Decision
}

/** One custody-verified recovery report (P4 records it with `recovery-evidence`; P3 binds it in tests only). */
data class RecoveryReport(
    val evidenceId: UUID,
    val installation: UUID,
    val workspaceId: UUID,
    val holdGeneration: UUID,
    val manifestDigest: String,
    /** The reconciliation operation that consumed this evidence, if any. */
    val consumedBy: UUID? = null,
)

/** P4's custody-verified report lookup and the durable pending record of a reconciliation (B 402–404). */
interface RecoveryEvidence {
    fun find(evidenceId: UUID): RecoveryReport?

    /** The operation of the journaled pending reconciliation for this evidence, if one exists. */
    fun pending(evidenceId: UUID): UUID?

    /**
     * Journal the pending reconciliation (evidence ID, operation ID, hold generation and submitted revision) before any
     * release, and answer the operation that is pending for this evidence: the given one, or the original one of an
     * interrupted request with the same workspace, site and submitted revision. A mismatched pending record refuses.
     */
    fun begin(
        report: RecoveryReport,
        siteId: UUID,
        expectedRevision: Long,
        operation: UUID,
    ): UUID

    fun consume(
        evidenceId: UUID,
        operation: UUID,
    )
}

/**
 * Application's held-site reconcile command for P8's POST /sites/{site}/reconcile (B 245, 402–404; I 241, 331–333),
 * metadata-only. The order is the record's: the independent authority decides first (403 auth.role_required for a
 * proven non-administrator, 503 page.unavailable when it cannot be verified) with nothing touched; then the
 * evidence must match this installation, the site's workspace and its current held generation, unconsumed or pending
 * for this very request (409 page.recovery_hold otherwise); a stale site revision gives 409 page.conflict. The pending
 * record is journaled, every site and the metadata participant of the workspace are checked under the marker lock in
 * the effect transaction (a first-use record refuses there and before journaling), the evidence is consumed and the Pages
 * hold is released last. It opens no content connection.
 *
 * The format-1 witness journal has no reservation while held, so the release keeps the markers the hold recorded and
 * the site revision is checked, not advanced (handback, Deviations).
 */
class SiteReconciliation(
    private val continuity: WorkspaceContinuity,
    private val witness: WorkspaceAuthority,
    private val transaction: TransactionOperations,
    private val jdbc: JdbcOperations,
    private val authority: ReconcileAuthority,
    private val evidence: RecoveryEvidence,
) {
    data class Result(
        val siteId: UUID,
        val workspaceId: UUID,
        val revision: Long,
        val operationId: UUID,
    )

    fun reconcile(
        siteId: UUID,
        expectedRevision: Long,
        evidenceId: UUID,
    ): Result {
        val (workspaceId, revision) = site(siteId) ?: throw notFound()
        authorize(workspaceId)
        val scope = ContinuityScope(continuity.installation, workspaceId)
        val held = witness.observe(scope)
        val report = admitted(workspaceId, held, evidenceId)
        refuseUnless(revision == expectedRevision) { conflict() }
        // Consumed evidence is only the interrupted request's own: its pending record names the consuming operation.
        val interrupted = evidence.pending(evidenceId)
        refuseUnless(report.consumedBy == null || report.consumedBy == interrupted) { recoveryHold() }
        // Before anything is journaled: an interrupted first use is no reconcilable marker, whatever the evidence says.
        refuseUnless(!checkNotNull(jdbc.execute(ConnectionCallback { db -> firstUse(db, scope) }))) { recoveryHold() }
        val operation = evidence.begin(report, siteId, expectedRevision, interrupted ?: UUID.randomUUID())
        refuseUnless(interrupted == null || operation == interrupted) { recoveryHold() }
        verifyUnderMarkerLock(workspaceId, siteId, expectedRevision, held)
        if (report.consumedBy == null) evidence.consume(evidenceId, operation)
        val released = witness.release(witness.observe(scope).also { check(it.position == held.position) })
        check(released.state != WorkspacePrefix.State.HELD)
        return Result(siteId, workspaceId, expectedRevision, operation)
    }

    /** The independent authority decides before any witness or evidence read. */
    private fun authorize(workspaceId: UUID) {
        when (authority.decide(workspaceId)) {
            ReconcileAuthority.Decision.ADMINISTRATOR -> Unit
            ReconcileAuthority.Decision.NOT_ADMINISTRATOR -> throw DatapipelinesException(AuthErrorCodes.ROLE_REQUIRED, "Role required")
            ReconcileAuthority.Decision.UNAVAILABLE -> throw unavailable()
        }
    }

    /** The held workspace with no pending reservation, and the custody-verified evidence bound to its hold generation. */
    private fun admitted(
        workspaceId: UUID,
        held: WorkspacePrefix,
        evidenceId: UUID,
    ): RecoveryReport {
        // Nothing held for this evidence: an old or replayed submission after release is refused like any stale proof.
        refuseUnless(held.state == WorkspacePrefix.State.HELD) { recoveryHold() }
        refuseUnless(held.pending == null) { unavailable() }
        return evidence.find(evidenceId)?.takeIf { it.matches(workspaceId, held) } ?: throw recoveryHold()
    }

    private fun RecoveryReport.matches(
        workspaceId: UUID,
        held: WorkspacePrefix,
    ): Boolean =
        installation == continuity.installation && this.workspaceId == workspaceId && holdGeneration == held.holdGeneration &&
            manifestDigest.isNotBlank()

    /** Every site of the workspace and its metadata participant, under the marker row lock, in one short transaction. */
    private fun verifyUnderMarkerLock(
        workspaceId: UUID,
        siteId: UUID,
        expectedRevision: Long,
        held: WorkspacePrefix,
    ) {
        checkNotNull(
            transaction.execute {
                jdbc.execute(
                    ConnectionCallback { db ->
                        lockMarker(db, workspaceId, held)
                        refuseUnless(!firstUse(db, held.scope)) { recoveryHold() }
                        val revisions = siteRevisions(db, workspaceId)
                        val locked = revisions[siteId] ?: throw notFound()
                        refuseUnless(locked == expectedRevision) { conflict() }
                        val participants = ServingParticipants.captured(db, continuity.installation, workspaceId)
                        refuseUnless(participants.isNotEmpty()) { recoveryHold() }
                        true
                    },
                )
            },
        )
    }

    /** The workspace's marker is the record of a first use that never committed (#1431); only the sweep finishes one. */
    private fun firstUse(
        db: Connection,
        scope: ContinuityScope,
    ): Boolean = WorkspaceJournal(db).observe(scope)?.firstUse != null

    private fun lockMarker(
        db: Connection,
        workspaceId: UUID,
        held: WorkspacePrefix,
    ) {
        val sql = "SELECT committed_sequence, metadata_epoch, installation_id FROM site_continuity WHERE workspace_id = ? FOR UPDATE"
        db.prepareStatement(sql).use { statement ->
            statement.setObject(1, workspaceId)
            statement.executeQuery().use { rows ->
                refuseUnless(rows.next()) { recoveryHold() }
                val expected = held.markers?.metadata ?: throw recoveryHold()
                val matches =
                    rows.getLong("committed_sequence") == expected.committedSequence && rows.getLong("metadata_epoch") == expected.epoch &&
                        rows.getObject("installation_id", UUID::class.java) == continuity.installation
                refuseUnless(matches) { recoveryHold() }
            }
        }
    }

    private fun siteRevisions(
        db: Connection,
        workspaceId: UUID,
    ): Map<UUID, Long> =
        db.prepareStatement("SELECT id, revision FROM sites WHERE workspace_id = ? ORDER BY id FOR UPDATE").use { statement ->
            statement.setObject(1, workspaceId)
            statement.executeQuery().use { rows ->
                buildMap { while (rows.next()) put(rows.getObject(1, UUID::class.java), rows.getLong(2)) }
            }
        }

    private fun site(siteId: UUID): Pair<UUID, Long>? =
        jdbc
            .query("SELECT workspace_id, revision FROM sites WHERE id = ?", { rows, _ ->
                rows.getObject(1, UUID::class.java) to rows.getLong(2)
            }, siteId)
            .firstOrNull()

    private inline fun refuseUnless(
        admitted: Boolean,
        refusal: () -> DatapipelinesException,
    ) {
        if (!admitted) throw refusal()
    }

    private fun notFound() = DatapipelinesException(PagesErrorCodes.PAGE_NOT_FOUND, "Site not found")

    private fun conflict() = DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "Stale site revision")

    private fun recoveryHold() = DatapipelinesException(PagesErrorCodes.PAGE_RECOVERY_HOLD, "Recovery evidence does not match")

    private fun unavailable() = DatapipelinesException(PagesErrorCodes.PAGE_UNAVAILABLE, "Continuity cannot be verified")
}
