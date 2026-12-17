package co.datapipelines.auth.business

import java.time.Instant
import java.util.UUID

/** Immutable V1 seed identifiers shared inside `modules/auth` (mirrors `V1__business_metadata.sql`). */
object BusinessSeedConstants {
    val DEFAULT_TENANT_ID: UUID = UUID.fromString("00000000-0000-4000-8000-00000000b001")
    const val DEFAULT_TENANT_CODE: String = "default"
    val ADMIN_ROLE_ID: UUID = UUID.fromString("00000000-0000-4000-8000-00000000b100")
    const val ADMIN_ROLE_CODE: String = "business.admin"
    const val ADMIN_ROLE_VERSION: Int = 1
    val BUILTIN_OWNER_WORKSPACE_ID: UUID = UUID.fromString("00000000-0000-4000-8000-00000000b000")
    const val INSTALLATION_SINGLETON_KEY: Short = 1
    const val PROOF_TTL_MINUTES: Long = 10L
    const val RESERVED_IMPERSONATE_PERMISSION: String = "principal.impersonate"
}

data class BusinessInstallationRow(
    val singletonKey: Short,
    val installationId: UUID,
    val restoreEpoch: Long,
    val authorizationRevision: Long,
    val multiTenantEnabled: Boolean,
    val defaultTenantId: UUID,
    val setupCompleted: Boolean,
    val setupCompletedAt: Instant?,
    val serviceState: String,
    val updatedAt: Instant,
)

data class BusinessTenantRow(
    val id: UUID,
    val code: String,
    val displayName: String,
    val isDefault: Boolean,
    val status: String,
    val revision: Long,
)

data class BusinessPrincipalRow(
    val id: UUID,
    val kind: String,
    val status: String,
    val ownerPrincipalId: UUID?,
    val revision: Long,
)

data class BusinessIdentityLinkRow(
    val id: UUID,
    val principalId: UUID,
    val issuer: String,
    val subject: String,
    val status: String,
    val revision: Long,
    val sourceRevision: Long,
    val revokedAt: Instant?,
)

data class BusinessMembershipRow(
    val id: UUID,
    val tenantId: UUID,
    val principalId: UUID,
    val status: String,
    val validFrom: Instant,
    val validUntil: Instant?,
    val revision: Long,
)

data class BusinessClientRow(
    val id: UUID,
    val code: String,
    val kind: String,
    val enabled: Boolean,
    val revision: Long,
)

data class BusinessClientAdmissionRow(
    val id: UUID,
    val clientId: UUID,
    val principalId: UUID,
    val audience: String,
    val status: String,
    val revision: Long,
)

data class BusinessServiceMappingRow(
    val clientId: UUID,
    val servicePrincipalId: UUID,
    val clientCode: String,
    val clientEnabled: Boolean,
    val principalStatus: String,
    val ownerPrincipalId: UUID?,
)

data class BusinessDatasourceBindingRow(
    val id: UUID,
    val workspaceId: UUID,
    val logicalName: String,
    val physicalDatasourceName: String,
    val status: String,
    val revision: Long,
)

data class BusinessDefinitionVersionRow(
    val kind: String,
    val definitionId: UUID,
    val code: String,
    val ownerWorkspaceId: UUID,
    val version: Int,
    val status: String,
    val contentJson: String,
    val contentDigest: String,
    val delegable: Boolean,
    val privileged: Boolean,
    val retired: Boolean,
    val permissionPins: Set<Pair<UUID, Int>>,
)

data class BusinessActiveManifestRow(
    val kind: String,
    val definitionId: UUID,
    val selectedVersion: Int,
    val authorizationRevision: Long,
)

data class BusinessRoleGenerationRow(
    val roleNamespace: String,
    val roleId: UUID,
    val perRoleGeneration: Long,
    val evictionGeneration: Long,
)

data class BusinessCustomRoleRow(
    val id: UUID,
    val code: String,
    val status: String,
    val activeVersion: Int?,
    val revision: Long,
)

data class BusinessCustomRoleVersionRow(
    val customRoleId: UUID,
    val version: Int,
    val status: String,
    val contentJson: String,
    val contentDigest: String,
    val permissionPins: Set<Pair<UUID, Int>>,
)

data class BusinessAssignmentRow(
    val id: UUID,
    val principalId: UUID,
    val roleNamespace: String,
    val roleId: UUID,
    val customRoleVersion: Int?,
    val scope: String,
    val tenantId: UUID?,
    val status: String,
    val provenance: String,
    val grantRevision: Long,
    val sourceRevision: Long,
    val validFrom: Instant,
    val validUntil: Instant?,
    val revokedAt: Instant?,
)

data class BusinessApprovalRow(
    val id: UUID,
    val initiatorPrincipalId: UUID,
    val approverPrincipalId: UUID,
    val scope: String,
    val tenantId: UUID?,
    val changeDigest: String,
    val expectedRevisionsJson: String,
    val status: String,
    val expiresAt: Instant,
    val consumedAt: Instant?,
)

data class BusinessSessionRow(
    val sid: UUID,
    val clientId: UUID,
    val subjectPrincipalId: UUID,
    val actorPrincipalId: UUID?,
    val selectedAssignmentId: UUID?,
    val sessionRevision: Long,
    val contextRevision: Long,
    val restoreEpoch: Long,
    val state: String,
    val expiresAt: Instant,
)

data class BusinessCommandReceiptRow(
    val id: UUID,
    val commandIdentityKey: String,
    val callerPrincipalId: UUID,
    val clientId: UUID?,
    val actorPrincipalId: UUID?,
    val scope: String,
    val tenantId: UUID?,
    val commandKind: String,
    val requestDigest: String,
    val state: String,
    val transitionId: UUID?,
    val resultRef: String?,
    val resultRevision: Long?,
    val correlationId: UUID,
)

data class BusinessSetupProofRow(
    val id: UUID,
    val proofDigest: String,
    val purpose: String,
    val targetPrincipalId: UUID,
    val operatorId: String,
    val reviewerId: String?,
    val evidenceRef: String,
    val reasonCode: String,
    val expectedRevision: Long,
    val restoreEpoch: Long,
    val status: String,
    val expiresAt: Instant,
    val consumedAt: Instant?,
)

data class BusinessPermissionPinDetail(
    val permissionId: UUID,
    val permissionVersion: Int,
    val code: String,
    val delegable: Boolean,
    val privileged: Boolean,
    val retired: Boolean,
)

data class BusinessReverseRefsRow(
    val permissionId: UUID,
    val permissionVersion: Int?,
    val standardRoles: Set<Pair<UUID, Int>>,
    val policies: Set<Pair<UUID, Int>>,
    val customRoles: Set<Pair<UUID, Int>>,
)

data class BusinessGrantLookupRow(
    val installation: BusinessInstallationRow,
    val principal: BusinessPrincipalRow?,
    val actor: BusinessPrincipalRow?,
    val actorAssignment: BusinessAssignmentRow?,
    val membership: BusinessMembershipRow?,
    val client: BusinessClientRow?,
    val admission: BusinessClientAdmissionRow?,
    val assignment: BusinessAssignmentRow?,
    val roleActiveVersion: Int?,
    val customRoleStatus: String?,
    val generations: BusinessRoleGenerationRow?,
    val evaluatedAt: Instant,
)

data class BusinessSetupIssueRequest(
    val targetPrincipalId: UUID,
    val operatorId: String,
    val reviewerId: String? = null,
    val evidenceRef: String,
    val reasonCode: String,
    val expectedRevision: Long? = null,
    val correlationId: UUID = UUID.randomUUID(),
)

data class BusinessSetupIssueResult(
    val proofId: UUID,
    val purpose: String,
    val targetPrincipalId: UUID,
    val proofToken: String,
    val expectedRevision: Long,
    val restoreEpoch: Long,
    val expiresAt: Instant,
    val correlationId: UUID,
) {
    /** Never print the one-time proof token in logs or exceptions. */
    override fun toString(): String =
        "BusinessSetupIssueResult(proofId=$proofId, purpose=$purpose, targetPrincipalId=$targetPrincipalId, " +
            "proofToken=<redacted>, expectedRevision=$expectedRevision, restoreEpoch=$restoreEpoch, " +
            "expiresAt=$expiresAt, correlationId=$correlationId)"
}

data class BusinessSetupConfirmRequest(
    val proofToken: String,
    val targetPrincipalId: UUID,
    val issuer: String? = null,
    val subject: String? = null,
    val operatorId: String? = null,
    val evidenceRef: String? = null,
    val expectedRevision: Long? = null,
    val correlationId: UUID = UUID.randomUUID(),
) {
    override fun toString(): String =
        "BusinessSetupConfirmRequest(proofToken=<redacted>, targetPrincipalId=$targetPrincipalId, " +
            "expectedRevision=$expectedRevision, operatorId=$operatorId, correlationId=$correlationId)"
}

data class BusinessSetupConfirmResult(
    val purpose: String,
    val principalId: UUID,
    val identityLinkId: UUID?,
    val assignmentId: UUID,
    val resultingRevision: Long,
    val correlationId: UUID,
)

/** Typed failure thrown by [BusinessSetupService] with safe reason codes and never containing raw proofs. */
class BusinessSetupException(
    val code: String,
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)
