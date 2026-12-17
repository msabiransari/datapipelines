package co.datapipelines.application.business

import co.datapipelines.auth.business.BusinessPermissionPinDetail
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessRoleNamespace
import java.util.UUID

/** Reads which permissions a role confers, for the approval rules and for the assignment itself. */
internal class BusinessRolePins(
    private val repos: BusinessRepositories,
) {
    /** The permissions the granted role confers now; null when it cannot be assigned. */
    fun ofGrant(command: BusinessAdminCommand.GrantAssignment): List<BusinessPermissionPinDetail>? =
        when (command.roleNamespace) {
            BusinessRoleNamespace.STANDARD -> ofSelectedStandardRole(command.roleId)
            BusinessRoleNamespace.CUSTOM -> ofCustomRole(command.roleId, command.customRoleVersion)
        }

    /** The raw pins of one standard role version; empty when the version is unknown. */
    fun standardVersion(
        roleId: UUID,
        version: Int?,
    ): Set<Pair<UUID, Int>> = version?.let { repos.definitions.findStandardRoleVersion(roleId, it)?.permissionPins }.orEmpty()

    fun details(pins: Set<Pair<UUID, Int>>): List<BusinessPermissionPinDetail> = repos.definitions.loadPermissionPinDetails(pins)

    private fun ofSelectedStandardRole(roleId: UUID): List<BusinessPermissionPinDetail>? {
        val selected = repos.definitions.findSelectedVersion("standard_role", roleId)
        val version = selected?.let { repos.definitions.findStandardRoleVersion(roleId, it) }
        return if (version == null || version.status != "RELEASED" || version.retired) null else details(version.permissionPins)
    }

    private fun ofCustomRole(
        roleId: UUID,
        version: Int?,
    ): List<BusinessPermissionPinDetail>? {
        val active = repos.customRoles.findCustomRole(roleId)?.takeIf { it.status == "ACTIVE" }
        val stored = if (active != null && version != null) repos.customRoles.findCustomRoleVersion(roleId, version) else null
        return if (stored == null || stored.status != "RELEASED") null else details(stored.permissionPins)
    }
}
