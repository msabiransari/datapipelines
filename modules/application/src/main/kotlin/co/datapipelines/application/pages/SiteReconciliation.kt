package co.datapipelines.application.pages

import co.datapipelines.auth.AuthErrorCodes
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.ServingParticipants
import co.datapipelines.pages.WorkspaceContinuity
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
 * the effect transaction, the evidence is consumed and the Pages hold is released last. It opens no content connection.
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
        val (workspaceId, revision) = site(siteId) ?: throw DatapipelinesException(PagesErrorCodes.PAGE_NOT_FOUND, "Site not found")
        when (authority.decide(workspaceId)) {
            ReconcileAuthority.Decision.ADMINISTRATOR -> Unit
            ReconcileAuthority.Decision.NOT_ADMINISTRATOR -> throw DatapipelinesException(AuthErrorCodes.ROLE_REQUIRED, "Role required")
            ReconcileAuthority.Decision.UNAVAILABLE -> throw unavailable()
        }
        val scope = ContinuityScope(continuity.installation, workspaceId)
        val held = witness.observe(scope)
        // Nothing held for this evidence: an old or replayed submission after release is refused like any stale proof.
        if (held.state != WorkspacePrefix.State.HELD) throw recoveryHold()
        if (held.pending != null) throw unavailable()
        val report = evidence.find(evidenceId)?.takeIf { it.matches(workspaceId, held) } ?: throw recoveryHold()
        if (revision != expectedRevision) throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "Stale site revision")
        // Consumed evidence is only the interrupted request's own: its pending record names the consuming operation.
        val interrupted = evidence.pending(evidenceId)
        if (report.consumedBy != null && report.consumedBy != interrupted) throw recoveryHold()
        val operation = evidence.begin(report, siteId, expectedRevision, interrupted ?: UUID.randomUUID())
        if (interrupted != null && operation != interrupted) throw recoveryHold()
        verifyUnderMarkerLock(workspaceId, siteId, expectedRevision, held)
        if (report.consumedBy == null) evidence.consume(evidenceId, operation)
        val released = witness.release(witness.observe(scope).also { check(it.position == held.position) })
        check(released.state != WorkspacePrefix.State.HELD)
        return Result(siteId, workspaceId, expectedRevision, operation)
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
                        val revisions = siteRevisions(db, workspaceId)
                        val locked = revisions[siteId] ?: throw DatapipelinesException(PagesErrorCodes.PAGE_NOT_FOUND, "Site not found")
                        if (locked != expectedRevision) throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "Stale site revision")
                        val participants = ServingParticipants.captured(db, continuity.installation, workspaceId)
                        if (participants.isEmpty()) throw recoveryHold()
                        true
                    },
                )
            },
        )
    }

    private fun lockMarker(
        db: Connection,
        workspaceId: UUID,
        held: WorkspacePrefix,
    ) {
        val sql = "SELECT committed_sequence, metadata_epoch, installation_id FROM site_continuity WHERE workspace_id = ? FOR UPDATE"
        db.prepareStatement(sql).use { statement ->
            statement.setObject(1, workspaceId)
            statement.executeQuery().use { rows ->
                if (!rows.next()) throw recoveryHold()
                val expected = held.markers?.metadata ?: throw recoveryHold()
                val matches =
                    rows.getLong(1) == expected.committedSequence && rows.getLong(2) == expected.epoch &&
                        rows.getObject(3, UUID::class.java) == continuity.installation
                if (!matches) throw recoveryHold()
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

    private fun recoveryHold() = DatapipelinesException(PagesErrorCodes.PAGE_RECOVERY_HOLD, "Recovery evidence does not match")

    private fun unavailable() = DatapipelinesException(PagesErrorCodes.PAGE_UNAVAILABLE, "Continuity cannot be verified")
}
