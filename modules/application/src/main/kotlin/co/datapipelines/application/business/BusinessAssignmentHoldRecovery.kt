package co.datapipelines.application.business

import co.datapipelines.application.transition.WriteRecoveryLimits
import co.datapipelines.auth.business.BusinessAssignmentHeldPair
import co.datapipelines.auth.business.BusinessAssignmentHoldWork
import co.datapipelines.auth.business.BusinessAssignmentRow
import co.datapipelines.auth.business.BusinessCommandReceiptRow
import co.datapipelines.auth.business.BusinessInstallationRow
import co.datapipelines.authorization.AuthorityKind
import co.datapipelines.authorization.TransitionAction
import co.datapipelines.authorization.TransitionView
import org.springframework.transaction.TransactionStatus
import java.util.UUID

/** The Business work source and activation hook for the existing F02 recovery worker. */
class BusinessAssignmentHoldRecovery internal constructor(
    private val repos: BusinessRepositories,
    private val consumer: BusinessAssignmentRecoveryConsumer,
) {
    private val work = repos.grants.holdRecovery
    private val history = repos.grants.assignmentRestore
    private val finalization = ThreadLocal<BusinessAssignmentScopeObservation>()

    /** Stage the affected pairs in the verifier's primary activation transaction, under the current installation lock. */
    fun stageActivation(
        installationId: UUID,
        activation: BusinessAssignmentRecoveryActivation,
        pairs: Set<BusinessAssignmentHeldPair>,
    ) {
        work.requirePrimaryTransaction()
        val installation = repos.installation.lockInstallationForUpdate()
        require(installation.installationId == installationId && installation.restoreEpoch == activation.restoreEpoch)
        require(history.latest(installationId)?.receiptId == activation.boundaryReceiptId)
        require(activation.releaseRevision > 0 && activation.historyEnd.isNotBlank())
        repos.identity.lockPrincipalsForUpdate(pairs.map { it.principalId }.distinct())
        val pin = activation.holdPin()
        pairs.sortedWith(compareBy({ it.principalId }, { it.tenantId })).forEach { pair ->
            work.stage(installation, pair, activation.boundaryReceiptId, pin)
        }
    }

    internal fun recordQuarantine(
        installation: BusinessInstallationRow,
        receiptId: UUID,
        restored: List<BusinessAssignmentRow>,
    ) {
        restored.mapNotNull(::pairOf).distinct().forEach { pair ->
            work.stage(installation, pair, receiptId)?.let { work.recordLink(it, receiptId) }
        }
    }

    @Suppress("TooGenericExceptionCaught") // F02 can finish its protective close while Business release is deferred.
    internal fun observeFinalization(
        transition: TransitionView,
        reads: BusinessAssignmentRecoveryReads,
    ): BusinessAssignmentScopeObservation? {
        if (!consumer.observesScope || transition.action != TransitionAction.GRANT_REMOVAL) return null
        val id = transition.closedAuthority?.takeIf { it.kind == AuthorityKind.GRANT && it.namespace == "business" }?.id
        val assignmentId = id?.let(::uuidOrNull) ?: return null
        val (installation, pair) =
            reads.read {
                enabledInstallation() to repos.grants.findAssignment(assignmentId)?.let(::pairOf)
            }
        if (installation == null || pair == null) return null
        return try {
            consumer.observeHeldScope(installation, pair)
        } catch (_: RuntimeException) {
            null
        }
    }

    internal fun <T> duringFinalization(
        scope: BusinessAssignmentScopeObservation?,
        apply: () -> T,
    ): T {
        finalization.set(scope)
        return try {
            apply()
        } finally {
            finalization.remove()
        }
    }

    /** Return true only when the existing ordinary F02 atomic release path can run. */
    internal fun releaseInFinalizer(
        grant: BusinessAssignmentRow,
        receipt: BusinessCommandReceiptRow,
    ): Boolean {
        val installation = enabledInstallation() ?: return false
        val pair = pairOf(grant) ?: return false
        if (!work.hasPending(installation.installationId, pair) && consumer.canReleaseInFinalizer(finalization.get(), installation)) {
            return true
        }
        val boundary = history.latest(installation.installationId)
        work.stage(installation, pair, boundary?.receiptId)?.let { work.recordLink(it, receipt.id) }
        return false
    }

    internal fun due(limit: Int): List<BusinessAssignmentHoldWork> = if (enabledInstallation() == null) emptyList() else work.due(limit)

    internal fun discover(
        work: BusinessAssignmentHoldWork,
        reads: BusinessAssignmentRecoveryReads,
    ): BusinessAssignmentRecoveryAttempt? =
        reads
            .read(::enabledInstallation)
            ?.takeIf { it.installationId == work.installationId }
            ?.let { consumer.discoverHeld(it, work.pair, reads) }

    /** An unavailable observer must not let this episode keep the head of the due queue. */
    internal fun deferAfterDiscoveryFailure(
        candidate: BusinessAssignmentHoldWork,
        limits: WriteRecoveryLimits,
    ) {
        val installation = repos.installation.lockInstallationForUpdate()
        if (installation.serviceState != "ENABLED" || installation.installationId != candidate.installationId) return
        repos.identity.lockPrincipalsForUpdate(listOf(candidate.pair.principalId))
        val locked = work.lock(candidate.episodeId) ?: return
        if (locked == candidate && locked.due) defer(locked, limits)
    }

    internal fun complete(
        candidate: BusinessAssignmentHoldWork,
        discovery: BusinessAssignmentRecoveryAttempt,
        transaction: TransactionStatus,
        limits: WriteRecoveryLimits,
    ) {
        consumer.lockDiscovered(discovery)
        val installation = repos.installation.lockInstallationForUpdate()
        if (installation.serviceState != "ENABLED" || installation.installationId != candidate.installationId) return
        repos.identity.lockPrincipalsForUpdate(listOf(candidate.pair.principalId))
        lockSettlementReceipts(discovery)
        val locked = work.lock(candidate.episodeId) ?: return
        if (locked != candidate || !locked.due) return
        val savepoint = transaction.createSavepoint()
        val surviving =
            if (installation.restoreEpoch == locked.restoreEpoch && consumer.settleHeld(locked, installation, discovery)) {
                repos.grants.tenantAssignments.releaseVerified(locked.pair)
            } else {
                null
            }
        if (surviving == null) {
            transaction.rollbackToSavepoint(savepoint)
            defer(locked, limits)
        } else {
            finish(locked, discovery, surviving)
        }
    }

    private fun defer(
        locked: BusinessAssignmentHoldWork,
        limits: WriteRecoveryLimits,
    ) {
        val attempts = (locked.attempts + 1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        work.defer(locked.episodeId, attempts, limits.backoffSeconds(locked.attempts))
    }

    private fun lockSettlementReceipts(discovery: BusinessAssignmentRecoveryAttempt) {
        val transitions =
            discovery.discovered.flatMap { id ->
                repos.grants.assignmentCloses
                    .closesOf(id)
                    .map { it.transitionId }
            }
        transitions.distinct().sorted().forEach { repos.installation.findCommandReceiptByTransitionForUpdate(it) }
    }

    private fun finish(
        locked: BusinessAssignmentHoldWork,
        discovery: BusinessAssignmentRecoveryAttempt,
        surviving: List<UUID>,
    ) {
        val updated = repos.installation.advanceRevision()
        val episode = locked.episodeId
        val audit =
            repos.installation.appendAuditEvent(
                correlationId = episode,
                action = "business.assignment_hold.released",
                scope = "tenant",
                outcome = AuditOutcome.ALLOWED.name,
                reasonCode = "assignment_intervals_reconciled",
                subjectPrincipalId = locked.pair.principalId,
                tenantId = locked.pair.tenantId,
                beforeRevision = updated.authorizationRevision - 1,
                afterRevision = updated.authorizationRevision,
                evidenceRef = episode.toString(),
                detailsJson = surviving.joinToString(",", "{\"surviving_assignment_ids\":[", "]}") { "\"$it\"" },
            )
        locked.boundaryReceiptId?.let { work.recordLink(episode, it) }
        val closes = repos.grants.assignmentCloses
        discovery.discovered.flatMap { id -> closes.closesOf(id).mapNotNull { it.receiptId } }.distinct().forEach { receiptId ->
            work.recordLink(episode, receiptId)
        }
        work.finish(episode, audit)
    }

    private fun enabledInstallation(): BusinessInstallationRow? =
        repos.installation.findInstallation()?.takeIf { it.serviceState == "ENABLED" }

    private fun pairOf(row: BusinessAssignmentRow): BusinessAssignmentHeldPair? =
        row.tenantId?.takeIf { row.holdAssignmentId != null }?.let { tenant -> BusinessAssignmentHeldPair(row.principalId, tenant) }
}
