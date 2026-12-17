package co.datapipelines.application.business

import co.datapipelines.auth.business.BusinessAssignmentRow
import co.datapipelines.auth.business.BusinessCustomRoleRepository
import co.datapipelines.auth.business.BusinessDefinitionRepository
import co.datapipelines.auth.business.BusinessGrantRepository
import co.datapipelines.auth.business.BusinessIdentityRepository
import co.datapipelines.auth.business.BusinessInstallationRepository
import co.datapipelines.auth.business.BusinessSeedConstants
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessAdminProof
import co.datapipelines.authorization.BusinessDefinitionKind
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.BusinessRoleNamespace
import co.datapipelines.authorization.ValidityInterval
import java.time.Instant
import java.util.UUID

/** Handles custom roles, assignments, manifest activation, cache eviction, approvals, and restore quarantine (#1292). */
internal class BusinessAdminGrantOps(
    private val installationRepo: BusinessInstallationRepository,
    private val identityRepo: BusinessIdentityRepository,
    private val definitionRepo: BusinessDefinitionRepository,
    private val customRoleRepo: BusinessCustomRoleRepository,
    private val grantRepo: BusinessGrantRepository,
) {
    fun handle(
        command: BusinessAdminCommand,
        proof: BusinessAdminProof,
        nextRevision: Long,
        now: Instant,
    ): OpResult = handleRoleOrGrant(command, proof, now) ?: handleLifecycle(command, proof, nextRevision, now)

    private fun handleRoleOrGrant(
        command: BusinessAdminCommand,
        proof: BusinessAdminProof,
        now: Instant,
    ): OpResult? =
        when (command) {
            is BusinessAdminCommand.CreateCustomRole -> {
                createCustomRole(command)
            }

            is BusinessAdminCommand.StageCustomRoleVersion -> {
                stageCustomRoleVersion(command)
            }

            is BusinessAdminCommand.ActivateCustomRoleVersion -> {
                activateCustomRoleVersion(command)
            }

            is BusinessAdminCommand.SetCustomRoleStatus -> {
                setCustomRoleStatus(command)
            }

            is BusinessAdminCommand.GrantAssignment -> {
                grantAssignment(command, proof)
            }

            is BusinessAdminCommand.RevokeAssignment -> {
                changeAssignmentStatus(command.assignmentId, "REVOKED", command.sourceRevision, command.reason, now)
            }

            is BusinessAdminCommand.DisableAssignment -> {
                changeAssignmentStatus(command.assignmentId, "DISABLED", command.sourceRevision, command.reason, now)
            }

            else -> {
                null
            }
        }

    private fun handleLifecycle(
        command: BusinessAdminCommand,
        proof: BusinessAdminProof,
        nextRevision: Long,
        now: Instant,
    ): OpResult =
        when (command) {
            is BusinessAdminCommand.ActivateManifest -> activateManifest(command, nextRevision)
            is BusinessAdminCommand.EvictRoleCache -> evictRoleCache(command)
            is BusinessAdminCommand.RetireDefinition -> retireDefinition(command)
            is BusinessAdminCommand.RecordApproval -> recordApproval(command, proof, now)
            is BusinessAdminCommand.RestoreQuarantine -> restoreQuarantine(command)
            is BusinessAdminCommand.PrepareDisable -> prepareDisable(command)
            else -> OpResult.Fail(BusinessError.INVALID_INPUT, "unsupported_grant_command")
        }

    private fun createCustomRole(cmd: BusinessAdminCommand.CreateCustomRole): OpResult {
        val codeError = BusinessAdminPolicy.validateCustomRoleCode(cmd.code)
        if (codeError != null) return OpResult.Fail(BusinessError.INVALID_INPUT, codeError)
        val trimmed = cmd.code.trim()
        customRoleRepo.lockRoleCodesForUpdate(listOf(trimmed))
        if (customRoleRepo.roleCodeOwner(trimmed) != null) {
            return OpResult.Fail(BusinessError.CONFLICT, "role_code_already_reserved")
        }
        val row = customRoleRepo.createCustomRole(cmd.customRoleId, trimmed)
        return OpResult.Ok("custom_role:${row.id}")
    }

    private fun stageCustomRoleVersion(cmd: BusinessAdminCommand.StageCustomRoleVersion): OpResult {
        customRoleRepo.findCustomRoleForUpdate(cmd.customRoleId)
            ?: return OpResult.Fail(BusinessError.CONCEALED, "custom_role_not_found")
        val existing = customRoleRepo.findCustomRoleVersion(cmd.customRoleId, cmd.version)
        if (existing != null) {
            return if (existing.contentDigest == cmd.contentDigest) {
                OpResult.Ok("custom_role:${cmd.customRoleId}:v${cmd.version}")
            } else {
                OpResult.Fail(BusinessError.CONFLICT, "version_digest_conflict")
            }
        }
        val rawPins = cmd.permissionPins.map { it.permissionId to it.permissionVersion }.toSet()
        val resolved = definitionRepo.loadPermissionPinDetails(rawPins)
        val pinError = BusinessAdminPolicy.validateCustomRolePins(rawPins.size, resolved)
        if (pinError != null) return OpResult.Fail(pinError.first, pinError.second)
        customRoleRepo.insertCustomRoleVersion(
            cmd.customRoleId,
            cmd.version,
            cmd.status.wire,
            cmd.contentJson,
            cmd.contentDigest,
            rawPins,
        )
        return OpResult.Ok("custom_role:${cmd.customRoleId}:v${cmd.version}")
    }

    private fun activateCustomRoleVersion(cmd: BusinessAdminCommand.ActivateCustomRoleVersion): OpResult {
        val role = customRoleRepo.findCustomRoleForUpdate(cmd.customRoleId)
        val ver = if (role != null) customRoleRepo.findCustomRoleVersion(cmd.customRoleId, cmd.version) else null
        val pinError =
            ver?.let {
                BusinessAdminPolicy.validateCustomRolePins(
                    it.permissionPins.size,
                    definitionRepo.loadPermissionPinDetails(it.permissionPins),
                )
            }
        val failure =
            when {
                role == null -> OpResult.Fail(BusinessError.CONCEALED, "custom_role_not_found")
                role.status != "ACTIVE" -> OpResult.Fail(BusinessError.CONFLICT, "custom_role_not_active")
                ver == null -> OpResult.Fail(BusinessError.CONCEALED, "custom_role_version_not_found")
                ver.status != "RELEASED" -> OpResult.Fail(BusinessError.CONFLICT, "custom_role_version_not_released")
                pinError != null -> OpResult.Fail(pinError.first, pinError.second)
                else -> null
            }
        if (failure != null) return failure
        customRoleRepo.activateCustomRoleVersion(cmd.customRoleId, cmd.version)
        customRoleRepo.bumpPerRoleGeneration("custom", cmd.customRoleId)
        return OpResult.Ok("custom_role:${cmd.customRoleId}:active=${cmd.version}")
    }

    private fun setCustomRoleStatus(cmd: BusinessAdminCommand.SetCustomRoleStatus): OpResult {
        customRoleRepo.findCustomRoleForUpdate(cmd.customRoleId)
            ?: return OpResult.Fail(BusinessError.CONCEALED, "custom_role_not_found")
        customRoleRepo.updateCustomRoleStatus(cmd.customRoleId, cmd.status.wire)
        customRoleRepo.bumpPerRoleGeneration("custom", cmd.customRoleId)
        return OpResult.Ok("custom_role:${cmd.customRoleId}:${cmd.status.wire}")
    }

    private fun grantAssignment(
        cmd: BusinessAdminCommand.GrantAssignment,
        proof: BusinessAdminProof,
    ): OpResult {
        val principal = identityRepo.lockPrincipalsForUpdate(listOf(cmd.principalId)).singleOrNull()
        val rolePins = if (principal?.status == "ACTIVE") resolveAssignableRolePins(cmd) else null
        val grantorError = rolePins?.let { BusinessAdminPolicy.validateGrantorAuthority(proof, cmd.scope, cmd.validity, it) }
        val overlaps =
            if (grantorError == null && rolePins != null) {
                grantRepo
                    .listActiveAssignmentsForPrincipalRoleScope(
                        cmd.principalId,
                        cmd.roleNamespace.wire,
                        cmd.roleId,
                        cmd.scope.kind.wire,
                        cmd.scope.tenantId,
                    ).any { ValidityInterval(it.validFrom, it.validUntil).overlaps(cmd.validity) }
            } else {
                false
            }
        val failure =
            when {
                principal == null -> OpResult.Fail(BusinessError.CONCEALED, "principal_not_found")
                principal.status != "ACTIVE" -> OpResult.Fail(BusinessError.CONFLICT, "principal_not_active")
                rolePins == null -> OpResult.Fail(BusinessError.CONFLICT, "role_version_not_assignable")
                grantorError != null -> OpResult.Fail(grantorError.first, grantorError.second)
                overlaps -> OpResult.Fail(BusinessError.CONFLICT, "overlapping_active_assignment")
                else -> null
            }
        if (failure != null) return failure
        val row =
            grantRepo.insertAssignment(
                id = cmd.assignmentId,
                principalId = cmd.principalId,
                roleNamespace = cmd.roleNamespace.wire,
                roleId = cmd.roleId,
                customRoleVersion = cmd.customRoleVersion,
                scope = cmd.scope.kind.wire,
                tenantId = cmd.scope.tenantId,
                provenance = cmd.provenance.trim(),
                validFrom = cmd.validity.validFrom,
                validUntil = cmd.validity.validUntil,
            )
        return OpResult.Ok("assignment:${row.id}", subjectPrincipalId = cmd.principalId)
    }

    private fun resolveAssignableRolePins(cmd: BusinessAdminCommand.GrantAssignment) =
        if (cmd.roleNamespace == BusinessRoleNamespace.STANDARD) {
            val activeVersion =
                definitionRepo
                    .listActiveManifest()
                    .firstOrNull { it.kind == "standard_role" && it.definitionId == cmd.roleId }
                    ?.selectedVersion
            activeVersion?.let { ver ->
                val roleVer = definitionRepo.findStandardRoleVersion(cmd.roleId, ver)
                if (roleVer == null || roleVer.status != "RELEASED" || roleVer.retired) {
                    null
                } else {
                    definitionRepo.loadPermissionPinDetails(roleVer.permissionPins)
                }
            }
        } else {
            val role = customRoleRepo.findCustomRoleForUpdate(cmd.roleId)
            val verNum = cmd.customRoleVersion
            val ver =
                if (role != null && role.status == "ACTIVE" && verNum != null) {
                    customRoleRepo.findCustomRoleVersion(cmd.roleId, verNum)
                } else {
                    null
                }
            if (ver == null || ver.status != "RELEASED") {
                null
            } else {
                val pins = definitionRepo.loadPermissionPinDetails(ver.permissionPins)
                if (BusinessAdminPolicy.validateCustomRolePins(ver.permissionPins.size, pins) != null) null else pins
            }
        }

    private fun changeAssignmentStatus(
        assignmentId: UUID,
        newStatus: String,
        sourceRevision: Long,
        reason: String,
        now: Instant,
    ): OpResult {
        val assignment = grantRepo.findAssignmentForUpdate(assignmentId)
        val failure =
            when {
                assignment == null -> {
                    OpResult.Fail(BusinessError.CONCEALED, "assignment_not_found")
                }

                sourceRevision < assignment.sourceRevision -> {
                    OpResult.Fail(BusinessError.CONFLICT, "stale_source_revision")
                }

                assignment.status == "REVOKED" && newStatus != "REVOKED" -> {
                    OpResult.Fail(BusinessError.CONFLICT, "revoked_assignment_is_terminal")
                }

                breaksLastAdmin(assignment, now) -> {
                    OpResult.Fail(BusinessError.CONFLICT, "last_admin_required")
                }

                else -> {
                    null
                }
            }
        if (failure != null) return failure
        val target = requireNotNull(assignment)
        identityRepo.lockPrincipalsForUpdate(listOf(target.principalId))
        grantRepo.updateAssignmentStatus(assignmentId, newStatus, sourceRevision, reason)
        val affectedSids = identityRepo.listActiveSessionsByAssignment(assignmentId).map { it.sid }
        identityRepo.revokeSessionsByIds(affectedSids)
        return OpResult.Ok("assignment:$assignmentId:$newStatus", subjectPrincipalId = target.principalId)
    }

    private fun breaksLastAdmin(
        assignment: BusinessAssignmentRow,
        now: Instant,
    ): Boolean {
        val isActiveAdmin =
            assignment.roleNamespace == "standard" &&
                assignment.roleId == BusinessSeedConstants.ADMIN_ROLE_ID &&
                assignment.scope == "business" &&
                assignment.status == "ACTIVE"
        if (!isActiveAdmin) return false
        val remaining =
            grantRepo
                .listActiveBusinessAdminAssignments()
                .filter { it.id != assignment.id }
                .map { ValidityInterval(it.validFrom, it.validUntil) }
        return !BusinessAdminPolicy.survivesAllKnownBoundaries(remaining, now)
    }

    private fun activateManifest(
        cmd: BusinessAdminCommand.ActivateManifest,
        nextRevision: Long,
    ): OpResult {
        val current = definitionRepo.listActiveManifest().associate { (it.kind to it.definitionId) to it.selectedVersion }
        val changedRoles = linkedSetOf<Pair<String, UUID>>()
        cmd.selections.forEach { (key, version) ->
            val (kind, defId) = key
            val staged =
                definitionRepo.findDefinitionVersion(kind.wire, defId, version)
                    ?: return OpResult.Fail(BusinessError.CONCEALED, "definition_version_not_found")
            if (staged.status != "RELEASED" || staged.retired) {
                return OpResult.Fail(BusinessError.CONFLICT, "definition_not_releasable")
            }
            if (current[kind.wire to defId] != version) {
                definitionRepo.upsertActiveManifestEntry(kind.wire, defId, version, nextRevision)
                collectAffectedRolesForChange(kind, defId, changedRoles)
            }
        }
        changedRoles.sortedBy { "${it.first}:${it.second}" }.forEach { (ns, roleId) ->
            customRoleRepo.bumpPerRoleGeneration(ns, roleId)
        }
        return OpResult.Ok("manifest:rev=$nextRevision:roles_bumped=${changedRoles.size}")
    }

    private fun collectAffectedRolesForChange(
        kind: BusinessDefinitionKind,
        defId: UUID,
        changedRoles: MutableSet<Pair<String, UUID>>,
    ) {
        when (kind) {
            BusinessDefinitionKind.STANDARD_ROLE -> {
                changedRoles += "standard" to defId
            }

            BusinessDefinitionKind.PERMISSION -> {
                val refs = definitionRepo.findReverseReferences(defId, null)
                refs.standardRoles.forEach { (roleId, _) -> changedRoles += "standard" to roleId }
                refs.customRoles.forEach { (roleId, _) -> changedRoles += "custom" to roleId }
            }

            BusinessDefinitionKind.POLICY -> {
                // Policy changes do not alter role permission sets.
            }
        }
    }

    private fun evictRoleCache(cmd: BusinessAdminCommand.EvictRoleCache): OpResult {
        val updated = customRoleRepo.bumpEvictionGeneration(cmd.roleNamespace.wire, cmd.roleId)
        return OpResult.Ok("role_cache_evicted:${cmd.roleNamespace.wire}:${cmd.roleId}:${updated.evictionGeneration}")
    }

    private fun retireDefinition(cmd: BusinessAdminCommand.RetireDefinition): OpResult {
        val updated = definitionRepo.retireDefinition(cmd.kind.wire, cmd.definitionId, cmd.reason)
        if (updated == 0) return OpResult.Fail(BusinessError.CONCEALED, "definition_not_found")
        return OpResult.Ok("definition_retired:${cmd.kind.wire}:${cmd.definitionId}")
    }

    private fun recordApproval(
        cmd: BusinessAdminCommand.RecordApproval,
        proof: BusinessAdminProof,
        now: Instant,
    ): OpResult {
        if (cmd.initiatorPrincipalId == proof.callerPrincipalId) {
            return OpResult.Fail(BusinessError.DENIED, "self_approval_refused")
        }
        if (!cmd.expiresAt.isAfter(now)) {
            return OpResult.Fail(BusinessError.INVALID_INPUT, "approval_expiry_in_past")
        }
        identityRepo.lockPrincipalsForUpdate(listOf(cmd.initiatorPrincipalId, proof.callerPrincipalId))
        val row =
            installationRepo.insertApproval(
                id = cmd.approvalId,
                initiatorPrincipalId = cmd.initiatorPrincipalId,
                approverPrincipalId = proof.callerPrincipalId,
                scope = cmd.scope.kind.wire,
                tenantId = cmd.scope.tenantId,
                changeDigest = cmd.changeDigest,
                expectedRevisionsJson = cmd.expectedRevisionsJson,
                expiresAt = cmd.expiresAt,
            )
        return OpResult.Ok("approval:${row.id}")
    }

    private fun restoreQuarantine(cmd: BusinessAdminCommand.RestoreQuarantine): OpResult {
        identityRepo.revokeAllActiveSessions()
        identityRepo.quarantinePendingLinks()
        cmd.revokedLinkIds.sortedBy { it.toString() }.forEach { linkId ->
            val existing = identityRepo.findIdentityLinkForUpdate(linkId)
            if (existing != null && existing.status != "REVOKED") {
                identityRepo.revokeIdentityLink(linkId, existing.sourceRevision + 1, cmd.reason)
            }
        }
        cmd.revokedAssignmentIds.sortedBy { it.toString() }.forEach { assignmentId ->
            val existing = grantRepo.findAssignmentForUpdate(assignmentId)
            if (existing != null && existing.status != "REVOKED") {
                grantRepo.updateAssignmentStatus(assignmentId, "REVOKED", existing.sourceRevision + 1, cmd.reason)
            }
        }
        return OpResult.Ok("restore_quarantine:${cmd.reason}", rotateRestoreEpoch = true)
    }

    private fun prepareDisable(cmd: BusinessAdminCommand.PrepareDisable): OpResult {
        val unsettled = installationRepo.countUnsettledBusinessWork()
        if (unsettled > 0L) {
            return OpResult.Fail(BusinessError.CONFLICT, "unsettled_business_work")
        }
        return OpResult.Ok("prepare_disable:${cmd.reason}", serviceState = "DISABLED")
    }
}
