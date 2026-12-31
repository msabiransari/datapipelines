package co.datapipelines.application.business

import co.datapipelines.application.authority.AuthorityFenceGate
import co.datapipelines.auth.business.BusinessAssignmentHeldPair
import co.datapipelines.auth.business.BusinessAssignmentHoldWork
import co.datapipelines.auth.business.BusinessAssignmentRestoreBoundary
import co.datapipelines.auth.business.BusinessAssignmentRow
import co.datapipelines.auth.business.BusinessInstallationRow
import co.datapipelines.auth.business.BusinessReductionTarget
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.ValidityInterval
import co.datapipelines.authorization.WriteFenceTargets
import java.time.Duration
import java.util.UUID

/** Supplies short metadata reads without holding a worker transaction during independent evidence lookup. */
internal interface BusinessAssignmentRecoveryReads {
    fun <T> read(block: () -> T): T

    companion object {
        val DIRECT =
            object : BusinessAssignmentRecoveryReads {
                override fun <T> read(block: () -> T): T = block()
            }
    }
}

/** Metadata work prepared before taking fences. The provider observations stay open through the commit. */
internal class BusinessAssignmentRecoveryAttempt(
    val scope: BusinessAssignmentRecoveryScope,
    val boundary: BusinessAssignmentRestoreBoundary?,
    val scopeObservation: BusinessAssignmentScopeObservation?,
    val evidence: BusinessAssignmentEvidenceObservation?,
    val discovered: Set<UUID>,
) : AutoCloseable {
    /** An installed provider failed during discovery. Nothing may be decided from what the other one answered. */
    val unavailable: Boolean =
        BusinessAssignmentRecoveryProviders.isUnavailable(scopeObservation) || BusinessAssignmentRecoveryProviders.isUnavailable(evidence)

    override fun close() {
        try {
            evidence?.close()
        } finally {
            scopeObservation?.close()
        }
    }
}

/** Applies restore-dependent prerequisites under the same locks as the Business authorization decision. */
internal class BusinessAssignmentRecoveryConsumer(
    private val repos: BusinessRepositories,
    private val fences: AuthorityFenceGate,
    scopeObserver: BusinessAssignmentScopeObserver?,
    evidenceProvider: BusinessAssignmentEvidenceProvider?,
) {
    private val providers = BusinessAssignmentRecoveryProviders(scopeObserver, evidenceProvider)
    private val history = repos.grants.assignmentRestore
    private val assignments = repos.grants.tenantAssignments
    private val settlements = BusinessAssignmentSettlements(repos, fences)

    fun needsOutsideEvidence(command: BusinessAdminCommand): Boolean =
        (providers.observesScope || providers.providesEvidence) &&
            (command is BusinessAdminCommand.GrantAssignment || command is BusinessAdminCommand.RevokeAssignment) &&
            command.scope.tenantId != null

    fun discover(command: BusinessAdminCommand): BusinessAssignmentRecoveryAttempt? {
        if (command.scope.tenantId == null) return null
        return when (command) {
            is BusinessAdminCommand.GrantAssignment -> discoverGrant(command)
            is BusinessAdminCommand.RevokeAssignment -> discoverRevoke(command)
            else -> null
        }
    }

    private fun discoverGrant(command: BusinessAdminCommand.GrantAssignment): BusinessAssignmentRecoveryAttempt? {
        val tenant = checkNotNull(command.targetScope.tenantId)
        if (repos.identity.findPrincipal(command.principalId)?.kind != "human") return null
        val installation = enabledInstallation() ?: return null
        val scope = BusinessAssignmentRecoveryScope(installation.installationId, command.principalId, tenant, command.validity)
        return discover(scope, installation, protectiveClose = false) { ended(scope).mapTo(mutableSetOf()) { it.id } }
    }

    private fun discoverRevoke(command: BusinessAdminCommand.RevokeAssignment): BusinessAssignmentRecoveryAttempt? {
        val row = repos.grants.findAssignment(command.assignmentId) ?: return null
        val tenant = row.tenantId ?: return null
        if (row.status == "ACTIVE" || repos.identity.findPrincipal(row.principalId)?.kind != "human") return null
        return enabledInstallation()?.let { installation ->
            val scope = BusinessAssignmentRecoveryScope(installation.installationId, row.principalId, tenant, row.interval())
            discover(scope, installation, protectiveClose = true) { setOf(row.id) }
        }
    }

    private fun enabledInstallation(): BusinessInstallationRow? =
        repos.installation.findInstallation()?.takeIf { it.serviceState == "ENABLED" }

    private fun discover(
        scope: BusinessAssignmentRecoveryScope,
        installation: BusinessInstallationRow,
        protectiveClose: Boolean,
        reads: BusinessAssignmentRecoveryReads = BusinessAssignmentRecoveryReads.DIRECT,
        findRows: () -> Set<UUID>,
    ): BusinessAssignmentRecoveryAttempt {
        val boundary = reads.read { history.latest(installation.installationId) }
        val observation = providers.observe(scope)
        var prepared = false
        try {
            val eligibility = observation?.admission
            val usable = scopeAllowed(eligibility, scope, installation, boundary)
            val discovered = if (usable || protectiveClose) reads.read(findRows) else emptySet()
            val missingIds = (eligibility as? BusinessAssignmentScopeAdmission.Reconciled)?.missingEndedAssignments.orEmpty()
            val restoredScope = boundary != null || eligibility is BusinessAssignmentScopeAdmission.Reconciled
            val needsEvidence = providers.providesEvidence && (protectiveClose || (usable && restoredScope))
            val evidence =
                if (needsEvidence && !BusinessAssignmentRecoveryProviders.isUnavailable(observation)) {
                    providers.observe(scope, reads.read { repos.installation.currentDbTime() }.plus(EVIDENCE_TIMEOUT))
                } else {
                    null
                }
            val targets = discovered + missingIds.map { it.assignmentId }
            val attempt = BusinessAssignmentRecoveryAttempt(scope, boundary, observation, evidence, targets)
            prepared = true
            return attempt
        } finally {
            if (!prepared) observation?.close()
        }
    }

    /** Lock the complete discovered set before Business rows and recheck it after locking the installation. */
    fun lockDiscovered(attempt: BusinessAssignmentRecoveryAttempt?) {
        val keys = attempt?.discovered.orEmpty().map(::grantFence)
        if (keys.isNotEmpty()) fences.lock(keys)
    }

    fun discoverHeld(
        installation: BusinessInstallationRow,
        pair: BusinessAssignmentHeldPair,
        reads: BusinessAssignmentRecoveryReads,
    ): BusinessAssignmentRecoveryAttempt {
        val scope = BusinessAssignmentRecoveryScope(installation.installationId, pair.principalId, pair.tenantId, interval = null)
        return discover(scope, installation, protectiveClose = false, reads = reads) {
            repos.grants
                .heldTenantAssignments(pair)
                .filter { it.status != "ACTIVE" }
                .mapTo(mutableSetOf()) { it.id }
        }
    }

    val observesScope: Boolean get() = providers.observesScope

    fun observeHeldScope(
        installation: BusinessInstallationRow,
        pair: BusinessAssignmentHeldPair,
    ): BusinessAssignmentScopeObservation? =
        providers.observe(
            BusinessAssignmentRecoveryScope(installation.installationId, pair.principalId, pair.tenantId, interval = null),
        )

    /** Only admitted continuous history uses the ordinary atomic F02 release path. */
    fun canReleaseInFinalizer(
        scope: BusinessAssignmentScopeObservation?,
        installation: BusinessInstallationRow,
    ): Boolean {
        if (history.latest(installation.installationId) != null) return false
        if (!observesScope) return true
        return scope?.let { it.admission == BusinessAssignmentScopeAdmission.Continuous && it.isCurrent() } == true
    }

    /** Reconcile an entire pair after a peer has locked its full canonical set of grant fences. */
    fun settleHeld(
        work: BusinessAssignmentHoldWork,
        installation: BusinessInstallationRow,
        discovery: BusinessAssignmentRecoveryAttempt,
    ): Boolean {
        val boundary = history.latest(installation.installationId)
        val observation = discovery.scopeObservation?.takeUnless { discovery.unavailable } ?: return false
        if (boundary != discovery.boundary || work.boundaryReceiptId != boundary?.receiptId) return false
        if (!scopeAllowed(observation.admission, discovery.scope, installation, boundary) || !observation.isCurrent()) return false
        val rows = repos.grants.heldTenantAssignments(work.pair)
        val recovered = observation.admission as? BusinessAssignmentScopeAdmission.Reconciled
        return (recovered == null || matchesHeldAdmission(work, recovered, rows)) &&
            checkPredecessors(discovery, rows.filter { it.status != "ACTIVE" }) == null
    }

    private fun matchesHeldAdmission(
        work: BusinessAssignmentHoldWork,
        recovered: BusinessAssignmentScopeAdmission.Reconciled,
        rows: List<BusinessAssignmentRow>,
    ): Boolean {
        val activation = recovered.activation
        val survivors = rows.filter { it.status == "ACTIVE" }.map { it.predecessor(work.pair.tenantId) }.toSet()
        return work.activation == activation.holdPin() &&
            survivors == recovered.eligibleHeldSurvivors
    }

    /** Refuses a command whose recovery provider failed, whatever the command would have needed from it. */
    fun providerRefusal(attempt: CommandAttempt): OpResult.Fail? =
        if (attempt.assignmentRecovery?.unavailable == true) pendingSettlement() else null

    fun grantRefusal(
        command: BusinessAdminCommand.GrantAssignment,
        facts: CommandFacts,
        tenantId: UUID,
    ): String? {
        val discovery = facts.attempt.assignmentRecovery
        val interval = command.validity
        val scopeStatus = grantScopeRefusal(command, facts, tenantId)
        if (assignments.conflictsWithActiveOrHeld(command.principalId, tenantId, interval.validFrom, interval.validUntil)) {
            return "overlapping_active_assignment"
        }
        return scopeStatus ?: checkPredecessors(checkNotNull(discovery), ended(discovery.scope))
    }

    fun grantScopeRefusal(
        command: BusinessAdminCommand.GrantAssignment,
        facts: CommandFacts,
        tenantId: UUID,
    ): String? {
        val scope = BusinessAssignmentRecoveryScope(facts.installation.installationId, command.principalId, tenantId, command.validity)
        val discovery = facts.attempt.assignmentRecovery ?: return SETTLEMENT_PENDING
        val boundary = history.latest(scope.installationId)
        val observation = discovery.scopeObservation
        return when {
            discovery.scope != scope || discovery.boundary != boundary -> {
                BusinessAdminCore.LOCK_SET_DRIFT
            }

            !scopeAllowed(observation?.admission, scope, facts.installation, boundary) || observation?.isCurrent() == false -> {
                SETTLEMENT_PENDING
            }

            else -> {
                null
            }
        }
    }

    private fun checkPredecessors(
        discovery: BusinessAssignmentRecoveryAttempt,
        rows: List<BusinessAssignmentRow>,
    ): String? {
        val scope = discovery.scope
        val recovered = discovery.scopeObservation?.admission as? BusinessAssignmentScopeAdmission.Reconciled
        val missing = recovered?.missingEndedAssignments.orEmpty()
        val current = (rows.map { it.id } + missing.map { it.assignmentId }).toSet()
        val needed = rows.filter { row -> requiresRestoreProof(discovery, row.id) }
        val ordinary = rows - needed.toSet()
        return when {
            current != discovery.discovered -> BusinessAdminCore.LOCK_SET_DRIFT
            !matchingMissingRows(scope, missing, rows) -> SETTLEMENT_PENDING
            ordinary.any { !assignments.settledAssignment(it.id) } -> SETTLEMENT_PENDING
            needed.isEmpty() && missing.isEmpty() -> null
            else -> settlePredecessors(discovery, recovered, needed, missing)
        }
    }

    private fun matchingMissingRows(
        scope: BusinessAssignmentRecoveryScope,
        missing: Set<BusinessAssignmentPredecessor>,
        local: List<BusinessAssignmentRow>,
    ): Boolean =
        missing.all { row ->
            row.principalId == scope.principalId && row.tenantId == scope.tenantId && row.status != "ACTIVE" &&
                scope.interval?.overlaps(row.interval) != false && local.none { it.id == row.assignmentId }
        }

    private fun settlePredecessors(
        discovery: BusinessAssignmentRecoveryAttempt,
        recovered: BusinessAssignmentScopeAdmission.Reconciled?,
        needed: List<BusinessAssignmentRow>,
        missing: Set<BusinessAssignmentPredecessor>,
    ): String? {
        val scope = discovery.scope
        val boundary = discovery.boundary
        if (boundary != null && needed.any { !history.observationMatches(scope.installationId, boundary.receiptId, it) }) {
            return SETTLEMENT_PENDING
        }
        val evidence = discovery.evidence?.takeIf { it.isCurrent() } ?: return SETTLEMENT_PENDING
        val activation = recovered?.activation ?: return SETTLEMENT_PENDING
        val predecessors = needed.map { it.predecessor(scope.tenantId) } + missing
        return if (settlements.complete(activation, evidence.settlements, predecessors)) null else SETTLEMENT_PENDING
    }

    fun needsProtectiveClose(
        assignment: BusinessAssignmentRow,
        facts: CommandFacts,
    ): Boolean {
        val boundary = history.latest(facts.installation.installationId)
        return boundary?.let { !history.bornAfter(facts.installation.installationId, assignment.id, it) }
            ?: (
                facts.attempt.assignmentRecovery
                    ?.scopeObservation
                    ?.admission is BusinessAssignmentScopeAdmission.Reconciled
            )
    }

    /** Use F02's protective close on a verified ended row and preserve its historical status and interval. */
    fun repeatReduction(
        assignment: BusinessAssignmentRow,
        facts: CommandFacts,
        sourceRevision: Long,
    ): OpResult {
        val boundary = history.latest(facts.installation.installationId)
        val tenantId = checkNotNull(assignment.tenantId)
        val discovery = facts.attempt.assignmentRecovery
        if (boundary != null && history.bornAfter(facts.installation.installationId, assignment.id, boundary)) {
            return OpResult.Fail(BusinessError.CONFLICT, "already_applied")
        }
        val predecessor = assignment.predecessor(tenantId)
        val matched = verifiedContinuation(discovery, boundary, facts.installation.restoreEpoch, predecessor)
        val restoreObserved =
            when (discovery?.scopeObservation?.admission) {
                null, BusinessAssignmentScopeAdmission.Continuous -> boundary != null || matched != null
                else -> true
            }
        return when {
            !restoreObserved -> {
                OpResult.Fail(BusinessError.CONFLICT, "already_applied")
            }

            matched == null || sourceRevision != predecessor.sourceRevision || settlements.hasLiveOrCompletedClose(predecessor) -> {
                pendingSettlement()
            }

            boundary != null && !history.observationMatches(facts.installation.installationId, boundary.receiptId, assignment) -> {
                pendingSettlement()
            }

            else -> {
                OpResult.Ok(
                    resultRef = "assignment:${assignment.id}:${assignment.status}",
                    subjectPrincipalId = assignment.principalId,
                    reductionRow = BusinessReductionTarget.ASSIGNMENT to assignment.id,
                    continuation = matched,
                )
            }
        }
    }

    private fun verifiedContinuation(
        discovery: BusinessAssignmentRecoveryAttempt?,
        boundary: BusinessAssignmentRestoreBoundary?,
        restoreEpoch: Long,
        predecessor: BusinessAssignmentPredecessor,
    ): BusinessAssignmentContinuationEvidence? {
        val evidence = discovery?.evidence?.takeIf { discovery.boundary == boundary && it.isCurrent() }
        return evidence
            ?.continuations
            ?.singleOrNull {
                it.boundaryReceiptId == boundary?.receiptId && it.restoreEpoch == restoreEpoch &&
                    it.predecessor == predecessor && it.historyReference.isNotBlank()
            }?.takeIf { agreesWithObservation(it, discovery.scopeObservation) }
    }

    /** The continuation's identifiers are stored, so a reconciled observation must still hold and name the same ones. */
    private fun agreesWithObservation(
        evidence: BusinessAssignmentContinuationEvidence,
        observation: BusinessAssignmentScopeObservation?,
    ): Boolean {
        val activation = (observation?.admission as? BusinessAssignmentScopeAdmission.Reconciled)?.activation ?: return true
        return evidence.allocationId == activation.allocationId && evidence.recoveryEpochId == activation.epochId &&
            evidence.restoreEpoch == activation.restoreEpoch && evidence.boundaryReceiptId == activation.boundaryReceiptId &&
            observation.isCurrent()
    }

    private fun requiresRestoreProof(
        discovery: BusinessAssignmentRecoveryAttempt,
        assignmentId: UUID,
    ): Boolean =
        discovery.boundary?.let { !history.bornAfter(discovery.scope.installationId, assignmentId, it) }
            ?: (discovery.scopeObservation?.admission is BusinessAssignmentScopeAdmission.Reconciled)

    private fun ended(scope: BusinessAssignmentRecoveryScope): List<BusinessAssignmentRow> {
        val interval = checkNotNull(scope.interval)
        return repos.grants.overlappingEndedTenantAssignments(scope.principalId, scope.tenantId, interval.validFrom, interval.validUntil)
    }

    companion object {
        const val SETTLEMENT_PENDING = "settlement_pending"
        private val EVIDENCE_TIMEOUT = Duration.ofSeconds(2)

        fun grantFence(assignmentId: UUID) = WriteFenceTargets.grant(BusinessReductions.BUSINESS_NAMESPACE, assignmentId.toString())

        fun pendingSettlement() = OpResult.Fail(BusinessError.CONFLICT, SETTLEMENT_PENDING)

        private fun scopeAllowed(
            admission: BusinessAssignmentScopeAdmission?,
            scope: BusinessAssignmentRecoveryScope,
            installation: BusinessInstallationRow,
            boundary: BusinessAssignmentRestoreBoundary?,
        ): Boolean =
            when (admission) {
                BusinessAssignmentScopeAdmission.Held, BusinessAssignmentScopeAdmission.Unknown -> {
                    false
                }

                BusinessAssignmentScopeAdmission.Continuous, null -> {
                    boundary == null
                }

                is BusinessAssignmentScopeAdmission.Reconciled -> {
                    admission.scope == scope &&
                        admission.activation.boundaryReceiptId == boundary?.receiptId &&
                        admission.activation.restoreEpoch == installation.restoreEpoch && admission.activation.releaseRevision > 0 &&
                        admission.activation.historyEnd.isNotBlank()
                }
            }

        fun BusinessAssignmentRow.interval() = ValidityInterval(validFrom, validUntil)

        fun BusinessAssignmentRow.predecessor(tenantId: UUID) =
            BusinessAssignmentPredecessor(id, principalId, tenantId, status, sourceRevision, grantRevision, interval(), provenance)
    }
}
