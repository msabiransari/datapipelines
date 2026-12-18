package co.datapipelines.application.business

import co.datapipelines.application.business.BusinessAdminPolicy.contains
import co.datapipelines.application.business.BusinessAdminPolicy.interval
import co.datapipelines.application.business.BusinessAdminPolicy.storedScope
import co.datapipelines.auth.business.BusinessApprovalRow
import co.datapipelines.auth.business.BusinessAssignmentRow
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessControlledAuthorityKind
import co.datapipelines.authorization.BusinessCustomRoleStatus
import co.datapipelines.authorization.BusinessDefinitionKind
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.BusinessRoleNamespace
import com.fasterxml.jackson.core.JacksonException
import com.fasterxml.jackson.core.StreamReadFeature
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.json.JsonMapper
import java.util.UUID

/**
 * Dual control (#1292 §A.3): decides whether a change needs another person's approval, and whether the approval it
 * brings is one for exactly this change, by somebody who gains nothing from it and may still approve.
 *
 * An approval that is presented is always checked, also when the change would not have needed one.
 */
internal class BusinessApprovalGate(
    private val repos: BusinessRepositories,
    private val rolePins: BusinessRolePins,
    private val callers: BusinessCallerAuthority,
) {
    /** Whether an approval is required, and the principals whose access the change increases. */
    private data class Need(
        val required: Boolean,
        val beneficiaries: Set<UUID>,
    )

    fun check(
        facts: CommandFacts,
        conferring: List<BusinessAssignmentRow>,
    ): OpResult.Fail? {
        val command = facts.attempt.command
        if (command is BusinessAdminCommand.GrantAssignment) {
            grantBoundsRefusal(command, conferring)?.let { return it }
        }
        val need = needOf(facts)
        return when {
            facts.attempt.proof.approvalId != null -> approvalRefusal(facts, need.beneficiaries)
            need.required -> OpResult.Fail(BusinessError.DENIED, "approval_required")
            else -> null
        }
    }

    /** One conferring assignment must contain both the granted scope and the granted interval. */
    private fun grantBoundsRefusal(
        command: BusinessAdminCommand.GrantAssignment,
        conferring: List<BusinessAssignmentRow>,
    ): OpResult.Fail? {
        val inScope = conferring.filter { it.storedScope().covers(command.targetScope) }
        val isCustom = command.roleNamespace == BusinessRoleNamespace.CUSTOM
        val customPins = if (isCustom) customVersionPins(command.roleId, command.customRoleVersion) else null
        return when {
            inScope.isEmpty() -> {
                OpResult.Fail(BusinessError.DENIED, "scope_escalation_refused")
            }

            inScope.none { it.interval().contains(command.validity) } -> {
                OpResult.Fail(BusinessError.DENIED, "grant_exceeds_caller_validity")
            }

            else -> {
                customPins?.let { BusinessAdminPolicy.customRolePinRefusal(it.size, rolePins.details(it)) }
            }
        }
    }

    private fun customVersionPins(
        roleId: UUID,
        version: Int?,
    ): Set<Pair<UUID, Int>>? = version?.let { repos.customRoles.findCustomRoleVersion(roleId, it)?.permissionPins }

    private fun needOf(facts: CommandFacts): Need {
        val editors = facts.attempt.editors
        return when (val command = facts.attempt.command) {
            is BusinessAdminCommand.GrantAssignment -> {
                val privileged = rolePins.ofGrant(command).orEmpty().any { !it.isOrdinary() }
                Need(privileged || command.principalId in editors, setOf(command.principalId))
            }

            is BusinessAdminCommand.ActivateCustomRoleVersion -> {
                customRoleNeed(command.customRoleId, editors)
            }

            is BusinessAdminCommand.SetCustomRoleStatus -> {
                if (command.status == BusinessCustomRoleStatus.ACTIVE) customRoleNeed(command.customRoleId, editors) else NONE
            }

            is BusinessAdminCommand.ActivateManifest -> {
                manifestNeed(command, editors)
            }

            is BusinessAdminCommand.ActivateIdentityLink -> {
                facts.link?.principalId?.let(::loginNeed) ?: NONE
            }

            is BusinessAdminCommand.CreateSession -> {
                loginNeed(command.subjectPrincipalId)
            }

            else -> {
                NONE
            }
        }
    }

    private fun loginNeed(principalId: UUID): Need = Need(repos.grants.isPrivilegedPrincipal(principalId), setOf(principalId))

    private fun customRoleNeed(
        roleId: UUID,
        editors: Set<UUID>,
    ): Need {
        val holders = holdersOf("custom", roleId)
        return Need(holders.any { it in editors }, holders)
    }

    /** Only a standard role whose pinned permission set really changes matters; selecting the same set alters nobody. */
    private fun manifestNeed(
        command: BusinessAdminCommand.ActivateManifest,
        editors: Set<UUID>,
    ): Need {
        val perRole =
            command.selections
                .filterKeys { it.first == BusinessDefinitionKind.STANDARD_ROLE }
                .map { (key, version) -> standardRoleNeed(key.second, version, editors) }
        return Need(perRole.any(Need::required), perRole.flatMap(Need::beneficiaries).toSet())
    }

    private fun standardRoleNeed(
        roleId: UUID,
        newVersion: Int,
        editors: Set<UUID>,
    ): Need {
        val before = rolePins.standardVersion(roleId, repos.definitions.findSelectedVersion("standard_role", roleId))
        val after = rolePins.standardVersion(roleId, newVersion)
        if (before == after) return NONE
        val holders = holdersOf("standard", roleId)
        val addsPrivileged = rolePins.details(after - before).any { !it.isOrdinary() }
        return Need(holders.any { it in editors } || (addsPrivileged && holders.isNotEmpty()), holders)
    }

    private fun holdersOf(
        namespace: String,
        roleId: UUID,
    ): Set<UUID> =
        repos.grants
            .listActiveAssignmentsByRole(namespace, roleId)
            .map { it.principalId }
            .toSet()

    private fun approvalRefusal(
        facts: CommandFacts,
        beneficiaries: Set<UUID>,
    ): OpResult.Fail? {
        // An approval that does not exist is answered like one that belongs to somebody else.
        val approval = facts.approval?.takeIf { it.initiatorPrincipalId == facts.attempt.proof.callerPrincipalId }
        return when {
            approval == null -> {
                OpResult.Fail(BusinessError.DENIED, "approval_initiator_mismatch")
            }

            approval.status != "APPROVED" || approval.consumedAt != null -> {
                OpResult.Fail(BusinessError.CONFLICT, "approval_already_used")
            }

            !approval.expiresAt.isAfter(facts.now) -> {
                OpResult.Fail(BusinessError.CONFLICT, "approval_expired")
            }

            approval.approverPrincipalId in beneficiaries + facts.attempt.editors -> {
                OpResult.Fail(BusinessError.DENIED, SELF_APPROVAL)
            }

            else -> {
                approverRefusal(facts, approval) ?: bindingRefusal(facts, approval)
            }
        }
    }

    private fun approverRefusal(
        facts: CommandFacts,
        approval: BusinessApprovalRow,
    ): OpResult.Fail? =
        if (facts.isActivePrincipal(approval.approverPrincipalId)) {
            callers.controlledRefusal(
                kind = BusinessControlledAuthorityKind.APPROVAL,
                principalId = approval.approverPrincipalId,
                scope = facts.attempt.command.scope,
                notHeld = "approver_not_eligible",
            )
        } else {
            OpResult.Fail(BusinessError.DENIED, "approver_not_eligible")
        }

    private fun bindingRefusal(
        facts: CommandFacts,
        approval: BusinessApprovalRow,
    ): OpResult.Fail? {
        val scope = facts.attempt.command.scope
        val approved = approvedRevision(approval.expectedRevisionsJson)
        return when {
            approval.scope != scope.kind.wire || approval.tenantId != scope.tenantId -> {
                OpResult.Fail(BusinessError.CONFLICT, "approval_scope_mismatch")
            }

            approval.changeDigest != facts.attempt.digest -> {
                OpResult.Fail(BusinessError.CONFLICT, "approval_digest_mismatch")
            }

            approved == null -> {
                OpResult.Fail(BusinessError.INVALID_INPUT, REVISIONS_INVALID)
            }

            approved != facts.attempt.expectedRevision -> {
                OpResult.Fail(BusinessError.CONFLICT, "approval_revision_mismatch")
            }

            else -> {
                null
            }
        }
    }

    companion object {
        const val SELF_APPROVAL = "self_approval_refused"
        const val REVISIONS_INVALID = "approval_revisions_invalid"
        private const val AUTHORIZATION_REVISION = "authorization_revision"
        private const val MAX_REVISIONS_CHARS = 4096
        private val NONE = Need(required = false, beneficiaries = emptySet())
        private val mapper: JsonMapper =
            JsonMapper
                .builder()
                .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .build()

        /** The authorization revision an approval was given for; null unless the JSON is an object that holds it as an integer. */
        fun approvedRevision(json: String): Long? {
            if (json.length > MAX_REVISIONS_CHARS) return null
            val node =
                try {
                    mapper.readTree(json)
                } catch (_: JacksonException) {
                    null
                }
            val revision = node?.takeIf { it.isObject }?.get(AUTHORIZATION_REVISION)
            return revision?.takeIf { it.isIntegralNumber && it.canConvertToLong() && it.longValue() >= 1L }?.longValue()
        }
    }
}
