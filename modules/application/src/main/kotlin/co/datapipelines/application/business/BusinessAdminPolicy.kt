package co.datapipelines.application.business

import co.datapipelines.auth.business.BusinessAssignmentRow
import co.datapipelines.auth.business.BusinessPermissionPinDetail
import co.datapipelines.auth.business.BusinessSeedConstants
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessClientAdmissionStatus
import co.datapipelines.authorization.BusinessControlledAuthorityKind
import co.datapipelines.authorization.BusinessDefinitionKind
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.BusinessMembershipStatus
import co.datapipelines.authorization.BusinessPrincipalStatus
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.BusinessScopeKind
import co.datapipelines.authorization.ValidityInterval
import java.time.Instant
import java.util.UUID

/** Where the authority for one command comes from; exactly one source per command, and none implies another. */
internal sealed interface RequiredAuthority {
    /** A stored assignment whose role pins the permission with this code. */
    data class Stored(
        val permissionCode: String,
    ) : RequiredAuthority

    /** A usable assignment of the built-in administrator role at Business scope. */
    data object BuiltInRole : RequiredAuthority

    /** The controlled authority of this kind. */
    data class Controlled(
        val kind: BusinessControlledAuthorityKind,
    ) : RequiredAuthority
}

/** The pure rules of Business administration (#1292 §A.3): no rule here reads the database or trusts the caller. */
internal object BusinessAdminPolicy {
    const val CLIENTS_MANAGE = "clients.manage"
    const val SERVICES_MANAGE = "services.manage"
    const val PRINCIPALS_MANAGE = "principals.manage"
    const val TENANTS_MANAGE = "tenants.manage"
    const val ASSIGNMENTS_MANAGE = "assignments.manage"

    /** `providers.configure` is absent on purpose: no command of this port uses it. */
    fun requiredAuthority(command: BusinessAdminCommand): RequiredAuthority =
        when (command) {
            is BusinessAdminCommand.CreateTenant,
            is BusinessAdminCommand.SetTenantStatus,
            is BusinessAdminCommand.SetMultiTenantMode,
            -> RequiredAuthority.Stored(TENANTS_MANAGE)

            is BusinessAdminCommand.CreatePrincipal,
            is BusinessAdminCommand.SetPrincipalStatus,
            is BusinessAdminCommand.CreatePendingIdentityLink,
            is BusinessAdminCommand.ActivateIdentityLink,
            is BusinessAdminCommand.RevokeIdentityLink,
            is BusinessAdminCommand.UpsertMembership,
            is BusinessAdminCommand.CreateSession,
            -> RequiredAuthority.Stored(PRINCIPALS_MANAGE)

            is BusinessAdminCommand.RegisterClient,
            is BusinessAdminCommand.SetClientEnabled,
            is BusinessAdminCommand.UpsertClientAdmission,
            -> RequiredAuthority.Stored(CLIENTS_MANAGE)

            is BusinessAdminCommand.BindServiceClient,
            is BusinessAdminCommand.UpsertDatasourceBinding,
            -> RequiredAuthority.Stored(SERVICES_MANAGE)

            is BusinessAdminCommand.GrantAssignment,
            is BusinessAdminCommand.RevokeAssignment,
            is BusinessAdminCommand.DisableAssignment,
            -> RequiredAuthority.Stored(ASSIGNMENTS_MANAGE)

            is BusinessAdminCommand.RestoreQuarantine,
            is BusinessAdminCommand.PrepareDisable,
            -> RequiredAuthority.BuiltInRole

            is BusinessAdminCommand.CreateCustomRole,
            is BusinessAdminCommand.StageCustomRoleVersion,
            is BusinessAdminCommand.ActivateCustomRoleVersion,
            is BusinessAdminCommand.SetCustomRoleStatus,
            is BusinessAdminCommand.ActivateManifest,
            is BusinessAdminCommand.RetireDefinition,
            -> RequiredAuthority.Controlled(BusinessControlledAuthorityKind.DEFINITION)

            is BusinessAdminCommand.RecordApproval,
            -> RequiredAuthority.Controlled(BusinessControlledAuthorityKind.APPROVAL)

            is BusinessAdminCommand.EvictRoleCache,
            -> RequiredAuthority.Controlled(BusinessControlledAuthorityKind.CACHE_EVICTION)
        }

    /**
     * The commands that end one authority a write fence names: they run only through the transition service. A disabled
     * tenant or custom role is no fence, so those two commands are not among them.
     */
    fun isAuthorityReducing(command: BusinessAdminCommand): Boolean =
        when (command) {
            is BusinessAdminCommand.RevokeAssignment,
            is BusinessAdminCommand.DisableAssignment,
            is BusinessAdminCommand.RevokeIdentityLink,
            -> true

            is BusinessAdminCommand.SetPrincipalStatus -> command.status != BusinessPrincipalStatus.ACTIVE

            is BusinessAdminCommand.UpsertMembership -> command.status != BusinessMembershipStatus.ACTIVE

            is BusinessAdminCommand.UpsertClientAdmission -> command.status == BusinessClientAdmissionStatus.REVOKED

            is BusinessAdminCommand.SetClientEnabled -> !command.enabled

            else -> false
        }

    /** The source revision a command carries; null for a command that has none. */
    fun sourceRevision(command: BusinessAdminCommand): Long? =
        when (command) {
            is BusinessAdminCommand.GrantAssignment -> command.sourceRevision
            is BusinessAdminCommand.RevokeAssignment -> command.sourceRevision
            is BusinessAdminCommand.DisableAssignment -> command.sourceRevision
            is BusinessAdminCommand.CreatePendingIdentityLink -> command.sourceRevision
            is BusinessAdminCommand.ActivateIdentityLink -> command.sourceRevision
            is BusinessAdminCommand.RevokeIdentityLink -> command.sourceRevision
            else -> null
        }

    /** Refuses text outside its stored bounds and a source revision below one, before any row is read for the change. */
    fun inputRefusal(command: BusinessAdminCommand): OpResult.Fail? =
        when {
            boundedTexts(command).any { (text, max) -> text.isBlank() || text.trim().length > max } -> {
                OpResult.Fail(BusinessError.INVALID_INPUT, "text_out_of_bounds")
            }

            (sourceRevision(command) ?: 1L) < 1L -> {
                OpResult.Fail(BusinessError.INVALID_INPUT, "source_revision_invalid")
            }

            else -> {
                null
            }
        }

    private fun boundedTexts(command: BusinessAdminCommand): List<Pair<String, Int>> =
        when (command) {
            is BusinessAdminCommand.CreateTenant -> listOf(command.code to MAX_CODE, command.displayName to MAX_NAME)
            is BusinessAdminCommand.CreatePendingIdentityLink -> listOf(command.issuer to MAX_TEXT, command.subject to MAX_TEXT)
            is BusinessAdminCommand.RegisterClient -> listOf(command.code to MAX_CODE)
            is BusinessAdminCommand.UpsertClientAdmission -> listOf(command.audience to MAX_TEXT)
            is BusinessAdminCommand.GrantAssignment -> listOf(command.provenance to MAX_LABEL)
            is BusinessAdminCommand.UpsertDatasourceBinding -> bindingTexts(command)
            else -> reasonOf(command)?.let { listOf(it to MAX_TEXT) }.orEmpty()
        }

    private fun bindingTexts(command: BusinessAdminCommand.UpsertDatasourceBinding): List<Pair<String, Int>> =
        listOf(command.logicalName to MAX_LABEL, command.physicalDatasourceName to MAX_LABEL)

    private fun reasonOf(command: BusinessAdminCommand): String? =
        when (command) {
            is BusinessAdminCommand.SetPrincipalStatus -> command.reason
            is BusinessAdminCommand.RevokeIdentityLink -> command.reason
            is BusinessAdminCommand.SetClientEnabled -> command.reason
            is BusinessAdminCommand.SetCustomRoleStatus -> command.reason
            is BusinessAdminCommand.RevokeAssignment -> command.reason
            is BusinessAdminCommand.DisableAssignment -> command.reason
            is BusinessAdminCommand.EvictRoleCache -> command.reason
            is BusinessAdminCommand.RetireDefinition -> command.reason
            is BusinessAdminCommand.RestoreQuarantine -> command.reason
            is BusinessAdminCommand.PrepareDisable -> command.reason
            else -> null
        }

    /** The built-in role and its six permissions are never retired and never selected at another version. */
    fun builtInRefusal(command: BusinessAdminCommand): OpResult.Fail? {
        val touched =
            when (command) {
                is BusinessAdminCommand.RetireDefinition -> {
                    isBuiltIn(command.kind, command.definitionId)
                }

                is BusinessAdminCommand.ActivateManifest -> {
                    command.selections.any { (key, version) ->
                        isBuiltIn(key.first, key.second) && version != BusinessSeedConstants.BUILT_IN_VERSION
                    }
                }

                else -> {
                    false
                }
            }
        return if (touched) OpResult.Fail(BusinessError.CONFLICT, BUILT_IN_IMMUTABLE) else null
    }

    fun isBuiltIn(
        kind: BusinessDefinitionKind,
        definitionId: UUID,
    ): Boolean =
        when (kind) {
            BusinessDefinitionKind.STANDARD_ROLE -> definitionId == BusinessSeedConstants.ADMIN_ROLE_ID
            BusinessDefinitionKind.PERMISSION -> definitionId in BusinessSeedConstants.BUILT_IN_PERMISSION_IDS
            BusinessDefinitionKind.POLICY -> false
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
        val checkpoints = listOf(now) + remaining.mapNotNull { it.validUntil }.filter { !it.isBefore(now) }
        return checkpoints.all { point -> remaining.any { it.isActiveAt(point) } }
    }

    fun validateCustomRoleCode(code: String): String? {
        val trimmed = code.trim()
        return when {
            trimmed.isEmpty() || trimmed.length > MAX_CODE -> "custom_role_code_invalid"
            '*' in trimmed || trimmed.any(Char::isWhitespace) -> "custom_role_code_wildcard_or_space"
            trimmed.startsWith("business.") -> "custom_role_code_reserved_prefix"
            else -> null
        }
    }

    /**
     * A custom role pins only the selected version of a permission in use that may be delegated and is not privileged.
     * [resolved] lacks every pin that names no released permission version.
     */
    fun customRolePinRefusal(
        requested: Int,
        resolved: List<BusinessPermissionPinDetail>,
    ): OpResult.Fail? =
        when {
            requested == 0 -> {
                OpResult.Fail(BusinessError.INVALID_INPUT, "custom_role_empty_permissions")
            }

            resolved.size != requested || !resolved.all(::isCustomRolePin) -> {
                OpResult.Fail(BusinessError.DENIED, "permission_not_delegable")
            }

            else -> {
                null
            }
        }

    private fun isCustomRolePin(pin: BusinessPermissionPinDetail): Boolean =
        pin.selected && !pin.retired && pin.isOrdinary() &&
            '*' !in pin.code && pin.code != BusinessSeedConstants.RESERVED_IMPERSONATE_PERMISSION

    fun BusinessAssignmentRow.storedScope(): BusinessScope = BusinessScope(BusinessScopeKind.fromWire(scope), tenantId)

    fun BusinessAssignmentRow.interval(): ValidityInterval = ValidityInterval(validFrom, validUntil)

    /** True when [inner] neither starts before nor ends after this interval. */
    fun ValidityInterval.contains(inner: ValidityInterval): Boolean = !inner.validFrom.isBefore(validFrom) && inner.withinBound(validUntil)

    const val BUILT_IN_IMMUTABLE = "built_in_definition_immutable"
    private const val MAX_CODE = 96
    private const val MAX_LABEL = 128
    private const val MAX_NAME = 256
    private const val MAX_TEXT = 512
}

/** Delegable and not privileged: what a grantor may hand on without an approval. */
internal fun BusinessPermissionPinDetail.isOrdinary(): Boolean = delegable && !privileged
