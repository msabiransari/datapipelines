package co.datapipelines.application.business

import co.datapipelines.auth.business.BusinessAssignmentRow
import co.datapipelines.auth.business.BusinessClientAdmissionRow
import co.datapipelines.auth.business.BusinessDefinitionVersionRow
import co.datapipelines.auth.business.BusinessIdentityLinkRow
import co.datapipelines.auth.business.BusinessMembershipRow
import co.datapipelines.auth.business.BusinessPrincipalRow
import co.datapipelines.authorization.BusinessAssignmentRecord
import co.datapipelines.authorization.BusinessAssignmentStatus
import co.datapipelines.authorization.BusinessClientAdmissionRecord
import co.datapipelines.authorization.BusinessClientAdmissionStatus
import co.datapipelines.authorization.BusinessDefinitionKind
import co.datapipelines.authorization.BusinessDefinitionStatus
import co.datapipelines.authorization.BusinessIdentityLinkRecord
import co.datapipelines.authorization.BusinessIdentityLinkStatus
import co.datapipelines.authorization.BusinessMembershipRecord
import co.datapipelines.authorization.BusinessMembershipStatus
import co.datapipelines.authorization.BusinessPrincipalKind
import co.datapipelines.authorization.BusinessPrincipalRecord
import co.datapipelines.authorization.BusinessPrincipalStatus
import co.datapipelines.authorization.BusinessRoleNamespace
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.BusinessScopeKind
import co.datapipelines.authorization.PermissionVersionPin
import co.datapipelines.authorization.StagedDefinitionVersion
import co.datapipelines.authorization.ValidityInterval

internal fun BusinessPrincipalRow.toRecord(): BusinessPrincipalRecord =
    BusinessPrincipalRecord(
        id = id,
        kind = BusinessPrincipalKind.fromWire(kind),
        status = BusinessPrincipalStatus.fromWire(status),
        ownerPrincipalId = ownerPrincipalId,
        revision = revision,
    )

internal fun BusinessIdentityLinkRow.toRecord(): BusinessIdentityLinkRecord =
    BusinessIdentityLinkRecord(
        id = id,
        principalId = principalId,
        issuer = issuer,
        subject = subject,
        status = BusinessIdentityLinkStatus.fromWire(status),
        revision = revision,
        sourceRevision = sourceRevision,
        revokedAt = revokedAt,
    )

internal fun BusinessMembershipRow.toRecord(): BusinessMembershipRecord =
    BusinessMembershipRecord(
        id = id,
        tenantId = tenantId,
        principalId = principalId,
        status = BusinessMembershipStatus.fromWire(status),
        validity = ValidityInterval(validFrom, validUntil),
        revision = revision,
    )

internal fun BusinessClientAdmissionRow.toRecord(): BusinessClientAdmissionRecord =
    BusinessClientAdmissionRecord(
        id = id,
        clientId = clientId,
        principalId = principalId,
        audience = audience,
        status = BusinessClientAdmissionStatus.fromWire(status),
        revision = revision,
    )

internal fun BusinessAssignmentRow.toRecord(): BusinessAssignmentRecord =
    BusinessAssignmentRecord(
        id = id,
        principalId = principalId,
        roleNamespace = BusinessRoleNamespace.fromWire(roleNamespace),
        roleId = roleId,
        customRoleVersion = customRoleVersion,
        scope = BusinessScope(BusinessScopeKind.fromWire(scope), tenantId),
        status = BusinessAssignmentStatus.fromWire(status),
        provenance = provenance,
        grantRevision = grantRevision,
        sourceRevision = sourceRevision,
        validity = ValidityInterval(validFrom, validUntil),
        revokedAt = revokedAt,
    )

internal fun BusinessDefinitionVersionRow.toStagedVersion(): StagedDefinitionVersion =
    StagedDefinitionVersion(
        kind = BusinessDefinitionKind.fromWire(kind),
        definitionId = definitionId,
        code = code,
        ownerWorkspaceId = ownerWorkspaceId,
        version = version,
        status = BusinessDefinitionStatus.fromWire(status),
        contentJson = contentJson,
        contentDigest = contentDigest,
        delegable = delegable,
        privileged = privileged,
        permissionPins = permissionPins.map { PermissionVersionPin(it.first, it.second) }.toSet(),
        retired = retired,
    )
