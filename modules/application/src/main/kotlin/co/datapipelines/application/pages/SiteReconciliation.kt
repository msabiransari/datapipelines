package co.datapipelines.application.pages

import co.datapipelines.auth.AuthErrorCodes
import co.datapipelines.pages.ContentMarkerProbe
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.MetadataMarker
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.ServingParticipants
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.WorkspaceJournal
import co.datapipelines.pages.witness.ReportParticipant
import co.datapipelines.pages.witness.WitnessReconciliationPort
import co.datapipelines.pages.witness.WitnessRefusedException
import co.datapipelines.pages.witness.WitnessReportRecord
import co.datapipelines.pages.witness.WitnessUnavailableException
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.pages.witness.activeParticipants
import co.datapipelines.typesystem.DatapipelinesException
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import org.springframework.transaction.support.TransactionOperations
import java.sql.Connection
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/** The independent, current workspace-wide administrator decision (P9 binds the real reader; P3 binds it in tests only). */
fun interface ReconcileAuthority {
    enum class Decision { ADMINISTRATOR, NOT_ADMINISTRATOR, UNAVAILABLE }

    fun decide(workspaceId: UUID): Decision

    companion object {
        const val DEFAULT_TIMEOUT_MS = 5_000L

        /** The most administrator checks one JVM runs at a time; one more answers [Decision.UNAVAILABLE] at once. */
        const val MAX_CONCURRENT_CHECKS = 8

        private val checks = BoundedAuthorityChecks()

        /**
         * Evaluates [decide] within [timeoutMs], mapping timeouts, interrupts, a full pool, or unexpected exceptions
         * cleanly to [Decision.UNAVAILABLE] (`503 page.unavailable`). When the caller stops waiting, the running check is
         * interrupted; one that ignores the interrupt keeps its slot, so at most [MAX_CONCURRENT_CHECKS] threads are ever
         * inside an authority (#1354-r2.4, #1354-r6.1).
         */
        @Suppress("TooGenericExceptionCaught", "SwallowedException")
        fun ReconcileAuthority.decideBounded(
            workspaceId: UUID,
            timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        ): Decision {
            val future = checks.submit { decide(workspaceId) } ?: return Decision.UNAVAILABLE
            return try {
                future.get(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                future.cancel(true)
                Decision.UNAVAILABLE
            } catch (_: InterruptedException) {
                future.cancel(true)
                Thread.currentThread().interrupt()
                Decision.UNAVAILABLE
            } catch (ex: ExecutionException) {
                if (ex.cause is DatapipelinesException) throw ex.cause as DatapipelinesException
                org.slf4j.LoggerFactory
                    .getLogger(ReconcileAuthority::class.java)
                    .debug("ReconcileAuthority call failed", ex)
                Decision.UNAVAILABLE
            } catch (ex: Exception) {
                org.slf4j.LoggerFactory
                    .getLogger(ReconcileAuthority::class.java)
                    .debug("ReconcileAuthority decision unavailable", ex)
                Decision.UNAVAILABLE
            }
        }
    }
}

/**
 * Runs administrator checks on at most [limit] daemon threads. A check holds its slot until it has left the authority, not
 * until its caller stops waiting, and nothing waits for a slot: [submit] answers null when all are taken.
 */
internal class BoundedAuthorityChecks(
    limit: Int = ReconcileAuthority.MAX_CONCURRENT_CHECKS,
) {
    private val slots = Semaphore(limit)

    /** The queue only bridges the moment between a freed slot and its thread asking for the next task. */
    private val executor =
        ThreadPoolExecutor(limit, limit, IDLE_SECONDS, TimeUnit.SECONDS, LinkedBlockingQueue()) { runnable ->
            Thread(runnable, THREAD_NAME).apply { isDaemon = true }
        }.apply { allowCoreThreadTimeOut(true) }

    /** The running check, whose `cancel(true)` interrupts it, or null when no slot is free. */
    fun submit(check: () -> ReconcileAuthority.Decision): Future<ReconcileAuthority.Decision>? {
        if (!slots.tryAcquire()) return null
        val held = AtomicBoolean(true)
        val free = { if (held.compareAndSet(true, false)) slots.release() }
        // Freed before the caller sees the answer, so that a caller's next check never meets its own slot.
        val task =
            FutureTask {
                try {
                    check()
                } finally {
                    free()
                }
            }
        var started = false
        try {
            executor.execute {
                try {
                    task.run()
                } finally {
                    // A task cancelled before it started never runs its own body.
                    free()
                }
            }
            started = true
        } finally {
            if (!started) free()
        }
        return task
    }

    private companion object {
        const val THREAD_NAME = "dp-pages-reconcile-auth"
        const val IDLE_SECONDS = 30L
    }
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
    /** Full interval participants recorded in R1 (default empty for legacy unit fixtures). */
    val participants: List<ReportParticipant> = emptyList(),
    /** Optional full witness record carried from [WitnessReconciliationPort.findReport]. */
    val witnessRecord: WitnessReportRecord? = null,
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
 * Application's held-site reconcile command for P8's POST /sites/{site}/reconcile (B 245, 402–404; I 241, 331–333;
 * Section E / F-4 c1–c3). Advances durable (R2, R4, J) monotonically along (0,0,0) -> (1,0,0) -> (1,1,0) -> (1,1,1)
 * with shared C6/C8 active-participant comparator, E-7 reconciled release, and zero unmapped exceptions.
 */
class SiteReconciliation
    @JvmOverloads
    constructor(
        private val continuity: WorkspaceContinuity,
        private val witness: WorkspaceAuthority,
        private val transaction: TransactionOperations,
        private val jdbc: JdbcOperations,
        private val authority: ReconcileAuthority,
        private val evidence: RecoveryEvidence,
        private val reconciliationPort: WitnessReconciliationPort? = null,
        private val contentProbe: ContentMarkerProbe = ContentMarkerProbe { _, _ -> null },
        private val authorityTimeoutMs: Long = ReconcileAuthority.DEFAULT_TIMEOUT_MS,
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
            // Legacy compatibility overload for P3 unit fixtures: resolves workspace from siteId first.
            val (workspaceId, revision) = site(siteId) ?: throw notFound()
            return executeReconcile(workspaceId, siteId, revision, expectedRevision, evidenceId) {}
        }

        /**
         * Workspace-confined reconciliation entry point (#1354-r2.4, B 225, A2):
         * verifies `sites.workspace_id = expectedWorkspaceId AND sites.id = siteId` BEFORE invoking
         * [ReconcileAuthority.decide], [RecoveryEvidence], or any hold lookup, and rechecks
         * `workspace_id = expectedWorkspaceId` under the marker lock in C8.
         */
        fun reconcile(
            expectedWorkspaceId: UUID,
            siteId: UUID,
            expectedRevision: Long,
            evidenceId: UUID,
            beforeAction: () -> Unit = {},
        ): Result {
            // C1: confined site lookup before authority, witness, or evidence reads.
            val revision = confinedSiteRevision(expectedWorkspaceId, siteId) ?: throw notFound()
            beforeAction()
            return executeReconcile(expectedWorkspaceId, siteId, revision, expectedRevision, evidenceId, beforeAction)
        }

        @Suppress("LongParameterList")
        private fun executeReconcile(
            workspaceId: UUID,
            siteId: UUID,
            revision: Long,
            expectedRevision: Long,
            evidenceId: UUID,
            beforeAction: () -> Unit,
        ): Result {
            // C2: independent workspace-wide administrator authority
            authorize(workspaceId)
            val scope = ContinuityScope(continuity.installation, workspaceId)
            // C3: L1-checked observation and report admission
            val held = mappedWitness { continuity.observe(scope) }
            val report = admitted(workspaceId, held, evidenceId)
            // C4: unlocked site revision check
            refuseUnless(revision == expectedRevision) { conflict() }
            // C5: pending vs consumedBy check
            val interrupted = mappedWitness { evidence.pending(evidenceId) }
            refuseUnless(report.consumedBy == null || report.consumedBy == interrupted) { recoveryHold() }
            // C6 (F-4 c1): read-only active-participant & marker pre-check before begin
            verifyParticipantsReadOnly(workspaceId, held, report)
            beforeAction()
            // C7: journal pending reconciliation (R2)
            val operation = mappedWitness { evidence.begin(report, siteId, expectedRevision, interrupted ?: UUID.randomUUID()) }
            refuseUnless(interrupted == null || operation == interrupted) { recoveryHold() }
            // C8: locked metadata/site/captured recheck + unlocked active-B content probe
            verifyUnderMarkerLock(workspaceId, siteId, expectedRevision, held, report, beforeAction)
            // C9: consume report (R4)
            if (report.consumedBy == null) mappedWitness { evidence.consume(evidenceId, operation) }
            // C10 (F-4 c2, c3): reconciled release via E-9 port + L1-checked committed_prefix verification
            releaseAndVerify(scope, held, evidenceId, operation)
            return Result(siteId, workspaceId, expectedRevision, operation)
        }

        private fun releaseAndVerify(
            scope: ContinuityScope,
            held: WorkspacePrefix,
            evidenceId: UUID,
            operation: UUID,
        ) {
            val expectedMarkers = checkNotNull(held.selectedMarkers)
            val proposed = held.proposedReleasePayload(evidenceId)
            val port = reconciliationPort
            if (port != null) {
                mappedWitness { port.reconciledRelease(evidenceId, operation, proposed) }
            } else {
                mappedWitness { witness.release(witness.observe(scope).also { check(it.position == held.position) }) }
            }
            val after = mappedWitness { continuity.observe(scope) }
            if (port != null) {
                refuseUnless(after.hasRelease(evidenceId, held.position, expectedMarkers)) { unavailable() }
            } else {
                refuseUnless(after.state != WorkspacePrefix.State.HELD) { unavailable() }
            }
        }

        /** The independent authority decides before any witness or evidence read, bounded by [authorityTimeoutMs]. */
        private fun authorize(workspaceId: UUID) {
            val decision =
                with(ReconcileAuthority) {
                    authority.decideBounded(workspaceId, authorityTimeoutMs)
                }
            when (decision) {
                ReconcileAuthority.Decision.ADMINISTRATOR -> Unit
                ReconcileAuthority.Decision.NOT_ADMINISTRATOR -> throw DatapipelinesException(AuthErrorCodes.ROLE_REQUIRED, "Role required")
                ReconcileAuthority.Decision.UNAVAILABLE -> throw unavailable()
            }
        }

        /** C3: state != HELD -> 409 before HELD && pending != null -> 503 before find(E). */
        private fun admitted(
            workspaceId: UUID,
            held: WorkspacePrefix,
            evidenceId: UUID,
        ): RecoveryReport {
            refuseUnless(held.state == WorkspacePrefix.State.HELD) { recoveryHold() }
            refuseUnless(held.pending == null) { unavailable() }
            val found = mappedWitness { evidence.find(evidenceId) }
            return found?.takeIf { it.matches(workspaceId, held) } ?: throw recoveryHold()
        }

        private fun RecoveryReport.matches(
            workspaceId: UUID,
            held: WorkspacePrefix,
        ): Boolean =
            installation == continuity.installation && this.workspaceId == workspaceId && holdGeneration == held.holdGeneration &&
                manifestDigest.isNotBlank()

        /** C6 (F-4 c1): read-only comparator without row locks before begin. */
        private fun verifyParticipantsReadOnly(
            workspaceId: UUID,
            held: WorkspacePrefix,
            report: RecoveryReport,
        ) {
            verifyActiveParticipantsAgainstHold(report, held)
            checkNotNull(
                jdbc.execute(
                    ConnectionCallback { db ->
                        compareMetadataAndStore(db, workspaceId, held, lock = false)
                        val captured = ServingParticipants.captured(db, continuity.installation, workspaceId)
                        refuseUnless(captured.isNotEmpty() && captured[workspaceId] == held.markers?.metadata) { recoveryHold() }
                        true
                    },
                ),
            )
            verifyActiveContentMarker(held)
        }

        /** C8: locked C8a marker/store -> C8b site/revision -> C8c captured, then post-lock C8d active-B probe. */
        @Suppress("LongParameterList")
        private fun verifyUnderMarkerLock(
            workspaceId: UUID,
            siteId: UUID,
            expectedRevision: Long,
            held: WorkspacePrefix,
            report: RecoveryReport,
            beforeAction: () -> Unit,
        ) {
            verifyActiveParticipantsAgainstHold(report, held)
            checkNotNull(
                transaction.execute {
                    jdbc.execute(
                        ConnectionCallback { db ->
                            compareMetadataAndStore(db, workspaceId, held, lock = true)
                            val revisions = siteRevisions(db, workspaceId)
                            val locked = revisions[siteId] ?: throw notFound()
                            beforeAction()
                            refuseUnless(locked == expectedRevision) { conflict() }
                            val captured = ServingParticipants.captured(db, continuity.installation, workspaceId)
                            refuseUnless(captured.isNotEmpty() && captured[workspaceId] == held.markers?.metadata) { recoveryHold() }
                            true
                        },
                    )
                },
            )
            verifyActiveContentMarker(held)
        }

        /** Shared C6/C8 comparator for R1's activeParticipants(R1) against held.markers. */
        private fun verifyActiveParticipantsAgainstHold(
            report: RecoveryReport,
            held: WorkspacePrefix,
        ) {
            if (report.participants.isEmpty()) return
            val active = report.participants.activeParticipants()
            val activeMeta = active.filter { it.role == "metadata" }
            val activeContent = active.filter { it.role == "content" }
            val expectedStore = held.markers?.metadata?.store
            refuseUnless(activeMeta.size == 1) { recoveryHold() }
            if (expectedStore == null) {
                refuseUnless(activeContent.isEmpty()) { recoveryHold() }
            } else {
                val only = activeContent.singleOrNull() ?: throw recoveryHold()
                refuseUnless(only.bindingId == expectedStore.bindingId && only.generation == expectedStore.generation) {
                    recoveryHold()
                }
            }
        }

        /** Shared C6/C8 comparator for site_continuity and active site_content_stores rows. */
        private fun compareMetadataAndStore(
            db: Connection,
            workspaceId: UUID,
            held: WorkspacePrefix,
            lock: Boolean,
        ) {
            val expected = held.markers?.metadata
            val observed = readMarker(db, workspaceId, lock)
            refuseUnless(expected != null && observed != null && observed.firstUse == null && observed == expected) { recoveryHold() }
            val activeRow = readActiveStoreRow(db, workspaceId, lock)
            val expectedStore = checkNotNull(expected).store
            if (expectedStore == null) {
                refuseUnless(activeRow == null) { recoveryHold() }
            } else {
                val expectedEpoch = held.markers?.content?.epoch
                val matches =
                    expectedEpoch != null && activeRow != null &&
                        activeRow.first == expectedStore.bindingId && activeRow.second == expectedEpoch
                refuseUnless(matches) { recoveryHold() }
            }
        }

        private fun readActiveStoreRow(
            db: Connection,
            workspaceId: UUID,
            lock: Boolean,
        ): Pair<UUID, Long>? {
            val storeSql =
                "SELECT binding_id, epoch FROM site_content_stores WHERE workspace_id = ? AND retired_at IS NULL" +
                    if (lock) " FOR UPDATE" else ""
            return db.prepareStatement(storeSql).use { st ->
                st.setObject(1, workspaceId)
                st.executeQuery().use { rs ->
                    if (!rs.next()) {
                        null
                    } else {
                        val row = rs.getObject("binding_id", UUID::class.java) to rs.getLong("epoch")
                        refuseUnless(!rs.next()) { recoveryHold() }
                        row
                    }
                }
            }
        }

        /** Shared C6/C8d read-only probe on active binding B alone, always outside metadata locks. */
        private fun verifyActiveContentMarker(held: WorkspacePrefix) {
            val expectedContent = held.markers?.content ?: return
            val observed = mappedWitness { contentProbe.readMarker(held.scope, expectedContent.store.bindingId) }
            refuseUnless(observed == expectedContent) { recoveryHold() }
        }

        private fun readMarker(
            db: Connection,
            workspaceId: UUID,
            lock: Boolean,
        ): MetadataMarker? {
            if (!lock) return WorkspaceJournal(db).observe(ContinuityScope(continuity.installation, workspaceId))
            val sql =
                "SELECT installation_id, committed_sequence, metadata_epoch, binding_id, binding_generation, " +
                    "first_use_fence, first_use_operation_id FROM site_continuity WHERE workspace_id = ? FOR UPDATE"
            return db.prepareStatement(sql).use { st ->
                st.setObject(1, workspaceId)
                st.executeQuery().use { rs ->
                    if (!rs.next()) return null
                    val owner = rs.getObject("installation_id", UUID::class.java)
                    refuseUnless(owner == continuity.installation) { recoveryHold() }
                    val binding = rs.getObject("binding_id", UUID::class.java)
                    val gen = rs.getObject("binding_generation", Long::class.javaObjectType)
                    if ((binding == null) != (gen == null)) throw recoveryHold()
                    val firstFence = rs.getObject("first_use_fence", Long::class.javaObjectType)
                    val firstOp = rs.getObject("first_use_operation_id", UUID::class.java)
                    val firstUse =
                        if (firstFence != null && firstOp != null) {
                            co.datapipelines.pages.FirstUseIntent(firstFence, firstOp, clean = false)
                        } else {
                            null
                        }
                    MetadataMarker(
                        ContinuityScope(owner, workspaceId),
                        rs.getLong("committed_sequence"),
                        rs.getLong("metadata_epoch"),
                        binding?.let { co.datapipelines.pages.StoreParticipant(it, checkNotNull(gen)) },
                        firstUse,
                    )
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

        private fun confinedSiteRevision(
            expectedWorkspaceId: UUID,
            siteId: UUID,
        ): Long? =
            jdbc
                .query(
                    "SELECT revision FROM sites WHERE workspace_id = ? AND id = ?",
                    { rows, _ -> rows.getLong(1) },
                    expectedWorkspaceId,
                    siteId,
                ).firstOrNull()

        private fun site(siteId: UUID): Pair<UUID, Long>? =
            jdbc
                .query("SELECT workspace_id, revision FROM sites WHERE id = ?", { rows, _ ->
                    rows.getObject(1, UUID::class.java) to rows.getLong(2)
                }, siteId)
                .firstOrNull()

        /** F-4 c3: map witness/probe outcomes cleanly with zero unmapped exceptions; Errors always propagate. */
        @Suppress("TooGenericExceptionCaught")
        private inline fun <T> mappedWitness(block: () -> T): T =
            try {
                block()
            } catch (dp: DatapipelinesException) {
                throw dp
            } catch (_: WitnessRefusedException) {
                throw recoveryHold()
            } catch (_: WitnessUnavailableException) {
                throw unavailable()
            } catch (_: Exception) {
                throw unavailable()
            }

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
