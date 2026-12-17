package co.datapipelines.application.business

import co.datapipelines.auth.business.BusinessApprovalRow
import co.datapipelines.auth.business.BusinessDigestSupport
import co.datapipelines.auth.business.BusinessPermissionPinDetail
import co.datapipelines.auth.business.BusinessSeedConstants
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessAdminProof
import co.datapipelines.authorization.BusinessClientAdmissionStatus
import co.datapipelines.authorization.BusinessCustomRoleStatus
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.BusinessMembershipStatus
import co.datapipelines.authorization.BusinessPrincipalStatus
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.BusinessScopeKind
import co.datapipelines.authorization.BusinessTenantStatus
import co.datapipelines.authorization.ValidityInterval
import java.time.Instant

/**
 * Pure policy, capability, delegation, last-admin survival, and canonical digest rules
 * for Business metadata administration (#1292 §A.3).
 */
internal object BusinessAdminPolicy {
    const val CAP_PROVIDERS = "providers.configure"
    const val CAP_CLIENTS = "clients.manage"
    const val CAP_SERVICES = "services.manage"
    const val CAP_PRINCIPALS = "principals.manage"
    const val CAP_TENANTS = "tenants.manage"
    const val CAP_ASSIGNMENTS = "assignments.manage"

    fun requiredCapability(command: BusinessAdminCommand): String =
        when (command) {
            is BusinessAdminCommand.CreateTenant,
            is BusinessAdminCommand.SetTenantStatus,
            is BusinessAdminCommand.SetMultiTenantMode,
            -> CAP_TENANTS

            is BusinessAdminCommand.CreatePrincipal,
            is BusinessAdminCommand.SetPrincipalStatus,
            is BusinessAdminCommand.CreatePendingIdentityLink,
            is BusinessAdminCommand.ActivateIdentityLink,
            is BusinessAdminCommand.RevokeIdentityLink,
            is BusinessAdminCommand.UpsertMembership,
            is BusinessAdminCommand.CreateSession,
            -> CAP_PRINCIPALS

            is BusinessAdminCommand.RegisterClient,
            is BusinessAdminCommand.SetClientEnabled,
            is BusinessAdminCommand.UpsertClientAdmission,
            -> CAP_CLIENTS

            is BusinessAdminCommand.BindServiceClient,
            is BusinessAdminCommand.UpsertDatasourceBinding,
            -> CAP_SERVICES

            is BusinessAdminCommand.CreateCustomRole,
            is BusinessAdminCommand.StageCustomRoleVersion,
            is BusinessAdminCommand.ActivateCustomRoleVersion,
            is BusinessAdminCommand.SetCustomRoleStatus,
            is BusinessAdminCommand.GrantAssignment,
            is BusinessAdminCommand.RevokeAssignment,
            is BusinessAdminCommand.DisableAssignment,
            is BusinessAdminCommand.ActivateManifest,
            is BusinessAdminCommand.EvictRoleCache,
            is BusinessAdminCommand.RetireDefinition,
            is BusinessAdminCommand.RecordApproval,
            -> CAP_ASSIGNMENTS

            is BusinessAdminCommand.RestoreQuarantine,
            is BusinessAdminCommand.PrepareDisable,
            -> CAP_PROVIDERS
        }

    fun isAuthorityReducing(command: BusinessAdminCommand): Boolean =
        when (command) {
            is BusinessAdminCommand.SetPrincipalStatus -> command.status != BusinessPrincipalStatus.ACTIVE
            is BusinessAdminCommand.RevokeIdentityLink -> true
            is BusinessAdminCommand.SetClientEnabled -> !command.enabled
            is BusinessAdminCommand.UpsertClientAdmission -> command.status == BusinessClientAdmissionStatus.REVOKED
            is BusinessAdminCommand.SetCustomRoleStatus -> command.status != BusinessCustomRoleStatus.ACTIVE
            is BusinessAdminCommand.RevokeAssignment -> true
            is BusinessAdminCommand.DisableAssignment -> true
            is BusinessAdminCommand.UpsertMembership -> command.status != BusinessMembershipStatus.ACTIVE
            is BusinessAdminCommand.SetTenantStatus -> command.status == BusinessTenantStatus.DISABLED
            else -> false
        }

    fun commandIdentityKey(
        command: BusinessAdminCommand,
        proof: BusinessAdminProof,
    ): String {
        val raw =
            listOf(
                proof.callerPrincipalId.toString(),
                proof.clientId?.toString().orEmpty(),
                proof.actorPrincipalId?.toString().orEmpty(),
                command.scope.kind.wire,
                command.scope.tenantId
                    ?.toString()
                    .orEmpty(),
                proof.retryId.trim(),
            ).joinToString("|")
        return BusinessDigestSupport.sha256Hex(raw)
    }

    fun requestDigest(command: BusinessAdminCommand): String =
        BusinessDigestSupport.sha256Hex("${command.commandKind}|${command.scope.kind.wire}|${command.scope.tenantId}|$command")

    fun scopeContains(
        callerScope: BusinessScope,
        targetScope: BusinessScope,
    ): Boolean =
        when (callerScope.kind) {
            BusinessScopeKind.BUSINESS -> true
            BusinessScopeKind.TENANT -> targetScope.kind == BusinessScopeKind.TENANT && callerScope.tenantId == targetScope.tenantId
        }

    /**
     * Proves continuous `business.admin` coverage over `[now, +infinity)` across every known future expiry boundary.
     *
     * Because validity intervals are half-open `[validFrom, validUntil)`, checking every boundary point
     * `p in {now} U {r.validUntil | r.validUntil != null && !r.validUntil.isBefore(now)}` guarantees both:
     * 1. No gap exists at `now` or when any bounded admin assignment expires.
     * 2. At least one unbounded active admin covers after the maximum finite `validUntil`.
     */
    fun survivesAllKnownBoundaries(
        remaining: List<ValidityInterval>,
        now: Instant,
    ): Boolean {
        if (remaining.isEmpty()) return false
        val checkpoints =
            buildList {
                add(now)
                remaining
                    .mapNotNull { it.validUntil }
                    .filter { !it.isBefore(now) }
                    .sorted()
                    .forEach(::add)
            }
        return checkpoints.all { point -> remaining.any { it.isActiveAt(point) } }
    }

    fun validateCustomRoleCode(code: String): String? {
        val trimmed = code.trim()
        return when {
            trimmed.isEmpty() || trimmed.length > MAX_CODE_LEN -> "custom_role_code_invalid"
            '*' in trimmed || trimmed.any(Char::isWhitespace) -> "custom_role_code_wildcard_or_space"
            trimmed.startsWith("business.") -> "custom_role_code_reserved_prefix"
            else -> null
        }
    }

    fun validateCustomRolePins(
        requestedPinCount: Int,
        resolvedPins: List<BusinessPermissionPinDetail>,
    ): Pair<BusinessError, String>? =
        when {
            requestedPinCount == 0 -> {
                BusinessError.INVALID_INPUT to "custom_role_empty_permissions"
            }

            resolvedPins.size != requestedPinCount -> {
                BusinessError.CONFLICT to "permission_pin_unresolved"
            }

            resolvedPins.any { it.retired } -> {
                BusinessError.CONFLICT to "permission_retired"
            }

            resolvedPins.any { it.code == BusinessSeedConstants.RESERVED_IMPERSONATE_PERMISSION } -> {
                BusinessError.DENIED to "custom_role_cannot_grant_impersonation"
            }

            resolvedPins.any { '*' in it.code } -> {
                BusinessError.INVALID_INPUT to "custom_role_wildcard_permission_forbidden"
            }

            else -> {
                null
            }
        }

    fun validateGrantorAuthority(
        proof: BusinessAdminProof,
        targetScope: BusinessScope,
        targetValidity: ValidityInterval,
        rolePins: List<BusinessPermissionPinDetail>,
    ): Pair<BusinessError, String>? {
        if (!scopeContains(proof.callerScope, targetScope)) {
            return BusinessError.DENIED to "scope_escalation_refused"
        }
        if (CAP_ASSIGNMENTS in proof.capabilities && proof.callerScope.kind == BusinessScopeKind.BUSINESS) {
            return null
        }
        val allDelegable = rolePins.isNotEmpty() && rolePins.all { it.delegable && !it.privileged }
        val subsetOfCaller = rolePins.all { it.code in proof.delegablePermissions }
        val withinTime = targetValidity.withinBound(proof.callerValidUntil)
        return when {
            !allDelegable -> BusinessError.DENIED to "permission_not_delegable"
            !subsetOfCaller -> BusinessError.DENIED to "grant_exceeds_delegable_subset"
            !withinTime -> BusinessError.DENIED to "grant_exceeds_caller_validity"
            else -> null
        }
    }

    fun validateApproval(
        approval: BusinessApprovalRow?,
        proof: BusinessAdminProof,
        commandScope: BusinessScope,
        requestDigest: String,
        expectedRevision: Long,
        now: Instant,
    ): Pair<BusinessError, String>? =
        when {
            approval == null -> {
                BusinessError.CONCEALED to "approval_not_found"
            }

            approval.status != "APPROVED" || approval.consumedAt != null -> {
                BusinessError.CONFLICT to "approval_already_used"
            }

            !approval.expiresAt.isAfter(now) -> {
                BusinessError.CONFLICT to "approval_expired"
            }

            approval.approverPrincipalId == proof.callerPrincipalId -> {
                BusinessError.DENIED to "self_approval_refused"
            }

            approval.scope != commandScope.kind.wire || approval.tenantId != commandScope.tenantId -> {
                BusinessError.CONFLICT to "approval_scope_mismatch"
            }

            approval.changeDigest != requestDigest -> {
                BusinessError.CONFLICT to "approval_digest_mismatch"
            }

            !matchesExpectedRevision(approval.expectedRevisionsJson, expectedRevision) -> {
                BusinessError.CONFLICT to "approval_revision_mismatch"
            }

            else -> {
                null
            }
        }

    private fun matchesExpectedRevision(
        expectedRevisionsJson: String,
        expectedRevision: Long,
    ): Boolean {
        val compact = expectedRevisionsJson.replace(Regex("""\s+"""), "")
        return compact == "{}" ||
            compact.contains("\"authorization_revision\":$expectedRevision") ||
            compact.contains("\"authorizationRevision\":$expectedRevision")
    }

    private const val MAX_CODE_LEN = 96
}
