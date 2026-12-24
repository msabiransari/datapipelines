package co.datapipelines.application.business

import co.datapipelines.application.business.BusinessAdminPolicy.interval
import co.datapipelines.auth.business.BusinessAssignmentRow
import co.datapipelines.auth.business.BusinessReductionTarget
import co.datapipelines.auth.business.BusinessSeedConstants
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.ValidityInterval
import java.time.Instant

/**
 * Assignments, approvals, restore quarantine and disablement (#1292). Each operation checks the locked rows and returns
 * the change it would make; nothing is written before the caller runs that change.
 */
internal class BusinessAdminGrantOps(
    private val repos: BusinessRepositories,
    private val rolePins: BusinessRolePins,
    private val identityOps: BusinessAdminIdentityOps,
    private val assignmentRecovery: BusinessAssignmentRecoveryConsumer,
) {
    private val installationRepo = repos.installation
    private val identityRepo = repos.identity
    private val grantRepo = repos.grants

    fun handle(facts: CommandFacts): OpResult? =
        when (val command = facts.attempt.command) {
            is BusinessAdminCommand.GrantAssignment -> {
                grantAssignment(command, facts)
            }

            is BusinessAdminCommand.RevokeAssignment -> {
                endAssignment(AssignmentEnd("REVOKED", command.sourceRevision, command.reason), facts)
            }

            is BusinessAdminCommand.DisableAssignment -> {
                endAssignment(AssignmentEnd("DISABLED", command.sourceRevision, command.reason), facts)
            }

            is BusinessAdminCommand.RecordApproval -> {
                recordApproval(command, facts)
            }

            is BusinessAdminCommand.RestoreQuarantine -> {
                restoreQuarantine(command, facts)
            }

            is BusinessAdminCommand.PrepareDisable -> {
                prepareDisable()
            }

            else -> {
                null
            }
        }

    private fun grantAssignment(
        cmd: BusinessAdminCommand.GrantAssignment,
        facts: CommandFacts,
    ): OpResult {
        val principal = facts.principals[cmd.principalId]
        val tenant = cmd.targetScope.tenantId?.let(installationRepo::findTenant)
        val tenantMissing = cmd.targetScope.tenantId != null && tenant == null
        val tenantRefusal = tenant?.let { identityOps.newTenantAccessRefusal(it, facts) }
        val endedAt = endedSourceRevision(cmd)
        val failure =
            when {
                principal == null -> OpResult.Fail(BusinessError.CONCEALED, BusinessAdminIdentityOps.PRINCIPAL_NOT_FOUND)
                tenantMissing -> OpResult.Fail(BusinessError.CONCEALED, "tenant_not_found")
                tenantRefusal != null -> tenantRefusal
                !facts.isActivePrincipal(principal.id) -> OpResult.Fail(BusinessError.CONFLICT, "principal_not_active")
                rolePins.ofGrant(cmd) == null -> OpResult.Fail(BusinessError.CONFLICT, "role_version_not_assignable")
                endedAt != null && cmd.sourceRevision <= endedAt -> staleSource()
                grantRepo.findAssignment(cmd.assignmentId) != null -> OpResult.Fail(BusinessError.CONFLICT, "assignment_id_taken")
                else -> grantConflict(cmd, principal.kind, facts)?.let { OpResult.Fail(BusinessError.CONFLICT, it) }
            }
        return failure ?: OpResult.Ok("assignment:${cmd.assignmentId}", subjectPrincipalId = cmd.principalId) { insert(cmd) }
    }

    private fun grantConflict(
        cmd: BusinessAdminCommand.GrantAssignment,
        principalKind: String,
        facts: CommandFacts,
    ): String? {
        val tenantId = cmd.targetScope.tenantId
        return if (principalKind == "human" && tenantId != null) {
            assignmentRecovery.grantRefusal(cmd, facts, tenantId)
        } else {
            "overlapping_active_assignment".takeIf { activeAssignments(cmd).any { it.interval().overlaps(cmd.validity) } }
        }
    }

    private fun insert(cmd: BusinessAdminCommand.GrantAssignment) {
        grantRepo.insertAssignment(
            id = cmd.assignmentId,
            principalId = cmd.principalId,
            roleNamespace = cmd.roleNamespace.wire,
            roleId = cmd.roleId,
            customRoleVersion = cmd.customRoleVersion,
            scope = cmd.targetScope.kind.wire,
            tenantId = cmd.targetScope.tenantId,
            provenance = cmd.provenance.trim(),
            validFrom = cmd.validity.validFrom,
            validUntil = cmd.validity.validUntil,
            sourceRevision = cmd.sourceRevision,
        )
    }

    private fun activeAssignments(cmd: BusinessAdminCommand.GrantAssignment): List<BusinessAssignmentRow> =
        grantRepo.listActiveAssignmentsForPrincipalRoleScope(
            cmd.principalId,
            cmd.roleNamespace.wire,
            cmd.roleId,
            cmd.targetScope.kind.wire,
            cmd.targetScope.tenantId,
        )

    /** A grant that was ended comes back only with a newer source revision: a replayed old grant never revives it. */
    private fun endedSourceRevision(cmd: BusinessAdminCommand.GrantAssignment): Long? =
        grantRepo.findHighestEndedSourceRevision(
            cmd.principalId,
            cmd.roleNamespace.wire,
            cmd.roleId,
            cmd.targetScope.kind.wire,
            cmd.targetScope.tenantId,
        )

    private data class AssignmentEnd(
        val status: String,
        val sourceRevision: Long,
        val reason: String,
    )

    private fun endAssignment(
        end: AssignmentEnd,
        facts: CommandFacts,
    ): OpResult {
        val assignment =
            facts.assignment ?: return OpResult.Fail(BusinessError.CONCEALED, BusinessCallerAuthority.ASSIGNMENT_NOT_FOUND)
        return when {
            end.sourceRevision < assignment.sourceRevision -> {
                staleSource()
            }

            assignment.status == "DISABLED" && isHumanTenantRevoke(assignment, facts) &&
                assignmentRecovery.needsProtectiveClose(assignment, facts) -> {
                assignmentRecovery.repeatReduction(assignment, facts, end.sourceRevision)
            }

            assignment.status == end.status -> {
                repeatReduction(assignment, facts, end.sourceRevision)
            }

            assignment.status == "REVOKED" -> {
                OpResult.Fail(BusinessError.CONFLICT, "revoked_assignment_is_terminal")
            }

            breaksLastAdmin(assignment, facts.now) -> {
                OpResult.Fail(BusinessError.CONFLICT, "last_admin_required")
            }

            else -> {
                OpResult.Ok(
                    "assignment:${assignment.id}:${end.status}",
                    subjectPrincipalId = assignment.principalId,
                    reductionRow = BusinessReductionTarget.ASSIGNMENT to assignment.id,
                ) {
                    grantRepo.updateAssignmentStatus(assignment.id, end.status, end.sourceRevision, end.reason.trim())
                    identityRepo.endSessionsOfAssignment(assignment.id)
                }
            }
        }
    }

    private fun repeatReduction(
        assignment: BusinessAssignmentRow,
        facts: CommandFacts,
        sourceRevision: Long,
    ): OpResult {
        if (!isHumanTenantRevoke(assignment, facts)) return OpResult.Fail(BusinessError.CONFLICT, BusinessAdminIdentityOps.ALREADY_APPLIED)
        return assignmentRecovery.repeatReduction(assignment, facts, sourceRevision)
    }

    private fun isHumanTenantRevoke(
        assignment: BusinessAssignmentRow,
        facts: CommandFacts,
    ): Boolean =
        facts.attempt.command is BusinessAdminCommand.RevokeAssignment && assignment.tenantId != null &&
            facts.principals[assignment.principalId]?.kind == "human"

    private fun breaksLastAdmin(
        assignment: BusinessAssignmentRow,
        now: Instant,
    ): Boolean {
        val isAdministrator =
            assignment.roleNamespace == "standard" &&
                assignment.roleId == BusinessSeedConstants.ADMIN_ROLE_ID &&
                assignment.scope == "business" &&
                assignment.status == "ACTIVE"
        if (!isAdministrator) return false
        val remaining: List<ValidityInterval> = grantRepo.listBuiltInAssignments().filter { it.id != assignment.id }.map { it.interval() }
        return !BusinessAdminPolicy.survivesAllKnownBoundaries(remaining, now)
    }

    private fun recordApproval(
        cmd: BusinessAdminCommand.RecordApproval,
        facts: CommandFacts,
    ): OpResult {
        val tenantId = cmd.targetScope.tenantId
        val failure =
            when {
                cmd.initiatorPrincipalId in facts.attempt.editors -> {
                    OpResult.Fail(BusinessError.DENIED, BusinessApprovalGate.SELF_APPROVAL)
                }

                !cmd.expiresAt.isAfter(facts.now) -> {
                    OpResult.Fail(BusinessError.INVALID_INPUT, "approval_expiry_in_past")
                }

                !DIGEST.matches(cmd.changeDigest) -> {
                    OpResult.Fail(BusinessError.INVALID_INPUT, "approval_digest_invalid")
                }

                BusinessApprovalGate.approvedRevision(cmd.expectedRevisionsJson) == null -> {
                    OpResult.Fail(BusinessError.INVALID_INPUT, BusinessApprovalGate.REVISIONS_INVALID)
                }

                facts.principals[cmd.initiatorPrincipalId] == null -> {
                    OpResult.Fail(BusinessError.CONCEALED, BusinessAdminIdentityOps.PRINCIPAL_NOT_FOUND)
                }

                tenantId != null && installationRepo.findTenant(tenantId) == null -> {
                    OpResult.Fail(BusinessError.CONCEALED, "tenant_not_found")
                }

                else -> {
                    null
                }
            }
        return failure ?: OpResult.Ok("approval:${cmd.approvalId}", subjectPrincipalId = cmd.initiatorPrincipalId) {
            installationRepo.insertApproval(
                id = cmd.approvalId,
                initiatorPrincipalId = cmd.initiatorPrincipalId,
                approverPrincipalId = facts.attempt.proof.callerPrincipalId,
                scope = cmd.targetScope.kind.wire,
                tenantId = tenantId,
                changeDigest = cmd.changeDigest,
                expectedRevisionsJson = cmd.expectedRevisionsJson,
                expiresAt = cmd.expiresAt,
            )
        }
    }

    /** After a restore: every session ends, every pending link waits, and the named revocations are applied again. */
    private fun restoreQuarantine(
        cmd: BusinessAdminCommand.RestoreQuarantine,
        facts: CommandFacts,
    ): OpResult =
        OpResult.Ok("restore_quarantine:epoch=${facts.installation.restoreEpoch + 1}", rotateRestoreEpoch = true) {
            val reason = cmd.reason.trim()
            // The rows and their directory keys are locked already (r4 E9): this write takes no lock of its own.
            facts.restored.assignments.forEach {
                if (it.status != "REVOKED") grantRepo.updateAssignmentStatus(it.id, "REVOKED", it.sourceRevision + 1, reason)
            }
            facts.restored.links.forEach {
                if (it.status != "REVOKED") identityOps.revokeWithDirectory(facts, it, it.sourceRevision + 1, reason)
            }
            identityRepo.quarantinePendingLinks()
            identityRepo.revokeAllActiveSessions()
        }

    private fun prepareDisable(): OpResult =
        if (installationRepo.countUnsettledBusinessWork() > 0L) {
            OpResult.Fail(BusinessError.CONFLICT, "unsettled_business_work")
        } else {
            OpResult.Ok("prepare_disable", serviceState = "DISABLED")
        }

    private fun staleSource() = OpResult.Fail(BusinessError.CONFLICT, BusinessAdminIdentityOps.STALE_SOURCE)

    private companion object {
        val DIGEST = Regex("^[0-9a-f]{64}$")
    }
}
