package co.datapipelines.authorization

import java.time.Instant
import java.util.UUID

// ---------------------------------------------------------------------------
// 1. BusinessDirectory (#1293, #1254)
// ---------------------------------------------------------------------------

/** Exclusive issuer/subject link bound to one human principal. */
data class BusinessIdentityLinkRecord(
    val id: UUID,
    val principalId: UUID,
    val issuer: String,
    val subject: String,
    val status: BusinessIdentityLinkStatus,
    val revision: Long,
    val sourceRevision: Long,
    val revokedAt: Instant? = null,
)

/** Business principal record (human or service with active human owner). */
data class BusinessPrincipalRecord(
    val id: UUID,
    val kind: BusinessPrincipalKind,
    val status: BusinessPrincipalStatus,
    val ownerPrincipalId: UUID?,
    val revision: Long,
)

/** Confidential client bound to one service principal. */
data class BusinessServiceMappingRecord(
    val clientId: UUID,
    val servicePrincipalId: UUID,
    val revision: Long,
)

/** Typed result of looking up an upstream `(issuer, subject)` identity link. */
sealed interface BusinessDirectoryLookupResult {
    data class Found(
        val principal: BusinessPrincipalRecord,
        val link: BusinessIdentityLinkRecord,
    ) : BusinessDirectoryLookupResult

    data object NotFound : BusinessDirectoryLookupResult

    data class Unavailable(
        val reason: String,
    ) : BusinessDirectoryLookupResult
}

/** Read port for Business principals and exclusive issuer links (#1293/#1254). */
interface BusinessDirectory {
    fun lookup(
        issuer: String,
        subject: String,
    ): BusinessDirectoryLookupResult

    fun findPrincipal(principalId: UUID): BusinessPrincipalRecord?

    fun findServiceByClient(clientId: UUID): BusinessServiceMappingRecord?
}

// ---------------------------------------------------------------------------
// 2. BusinessGrantStore (#1239, #1294, #1295)
// ---------------------------------------------------------------------------

data class BusinessMembershipRecord(
    val id: UUID,
    val tenantId: UUID,
    val principalId: UUID,
    val status: BusinessMembershipStatus,
    val validity: ValidityInterval,
    val revision: Long,
)

data class BusinessClientAdmissionRecord(
    val id: UUID,
    val clientId: UUID,
    val principalId: UUID,
    val audience: String,
    val status: BusinessClientAdmissionStatus,
    val revision: Long,
)

data class BusinessAssignmentRecord(
    val id: UUID,
    val principalId: UUID,
    val roleNamespace: BusinessRoleNamespace,
    val roleId: UUID,
    val customRoleVersion: Int?,
    val scope: BusinessScope,
    val status: BusinessAssignmentStatus,
    val provenance: String,
    val grantRevision: Long,
    val sourceRevision: Long,
    val validity: ValidityInterval,
    val revokedAt: Instant? = null,
)

/** Request to resolve live effective grant, membership, client admission and role generations. */
data class BusinessGrantResolveRequest(
    val principalId: UUID,
    val clientId: UUID,
    val audience: String,
    val assignmentId: UUID,
    val actorPrincipalId: UUID? = null,
    val actorAssignmentId: UUID? = null,
) {
    init {
        require(audience.isNotBlank()) { "audience must not be blank" }
        require(actorPrincipalId == null || actorPrincipalId != principalId) {
            "actorPrincipalId must differ from principalId"
        }
    }
}

/** Live resolution for issuance (#1239), transitions (#1294) and R10 role reader (#1295). */
sealed interface BusinessGrantResolution {
    data class Resolved(
        val principal: BusinessPrincipalRecord,
        val actor: BusinessPrincipalRecord?,
        val membership: BusinessMembershipRecord?,
        val clientAdmission: BusinessClientAdmissionRecord,
        val assignment: BusinessAssignmentRecord,
        val roleNamespace: BusinessRoleNamespace,
        val roleId: UUID,
        val roleVersion: Int,
        val grantRevision: Long,
        val generations: RoleGenerationPair,
        val restoreEpoch: Long,
        val authorizationRevision: Long,
        val evaluatedAt: Instant,
    ) : BusinessGrantResolution

    data class Rejected(
        val error: BusinessError,
        val reason: String,
    ) : BusinessGrantResolution
}

/** Live grant-resolution port evaluated at primary database time (#1239/#1294/#1295). */
interface BusinessGrantStore {
    fun resolve(request: BusinessGrantResolveRequest): BusinessGrantResolution
}

/** Internal authority discovery for a verified account and tenant. The caller separately checks entry and acting authority. */
fun interface BusinessTenantAssignmentReader {
    fun current(
        principalId: UUID,
        tenantId: UUID,
    ): TenantAssignmentResult
}

sealed interface TenantAssignmentResult {
    data class Resolved(
        val assignment: BusinessAssignmentRecord,
        val roleVersion: Int,
        val authorizationRevision: Long,
        val evaluatedAt: Instant,
    ) : TenantAssignmentResult

    data class Rejected(
        val error: BusinessError,
        val reason: String,
    ) : TenantAssignmentResult
}

// ---------------------------------------------------------------------------
// 3. BusinessDefinitions (#1297, #1298)
// ---------------------------------------------------------------------------

/** Request to stage a portable permission, standard role, or policy version. */
data class StageDefinitionRequest(
    val kind: BusinessDefinitionKind,
    val definitionId: UUID,
    val code: String,
    val ownerWorkspaceId: UUID,
    val version: Int,
    val status: BusinessDefinitionStatus,
    val contentJson: String,
    val contentDigest: String,
    val delegable: Boolean = false,
    val privileged: Boolean = false,
    val permissionPins: Set<PermissionVersionPin> = emptySet(),
) {
    init {
        require(code.isNotBlank() && code.length <= MAX_CODE_LENGTH) { "code must be 1..$MAX_CODE_LENGTH chars" }
        require(version >= 1) { "version must be positive" }
        require(contentJson.isNotBlank()) { "contentJson must not be blank" }
        require(SHA256_HEX.matches(contentDigest)) { "contentDigest must be 64 lowercase hex chars" }
        if (kind == BusinessDefinitionKind.PERMISSION) {
            require(permissionPins.isEmpty()) { "Permission versions cannot carry permissionPins" }
        }
    }

    private companion object {
        const val MAX_CODE_LENGTH = 96
        val SHA256_HEX = Regex("^[0-9a-f]{64}$")
    }
}

/** Immutable stored definition version returned by [BusinessDefinitions.stage] and [BusinessDefinitions.snapshot]. */
data class StagedDefinitionVersion(
    val kind: BusinessDefinitionKind,
    val definitionId: UUID,
    val code: String,
    val ownerWorkspaceId: UUID,
    val version: Int,
    val status: BusinessDefinitionStatus,
    val contentJson: String,
    val contentDigest: String,
    val delegable: Boolean,
    val privileged: Boolean,
    val permissionPins: Set<PermissionVersionPin>,
    val retired: Boolean,
)

/** Reverse references pointing at one permission version (for impact preview and per-role generation bumps). */
data class PermissionReverseReferences(
    val permissionId: UUID,
    val permissionVersion: Int?,
    val standardRoles: Set<Pair<UUID, Int>>,
    val policies: Set<Pair<UUID, Int>>,
    val customRoles: Set<Pair<UUID, Int>>,
)

/** Consistent snapshot of active and staged portable definitions at an authorization revision. */
data class BusinessDefinitionSnapshot(
    val authorizationRevision: Long,
    val restoreEpoch: Long,
    val activeSelections: Map<Pair<BusinessDefinitionKind, UUID>, Int>,
    val versions: List<StagedDefinitionVersion>,
    val reverseReferencesByPermission: Map<UUID, PermissionReverseReferences>,
)

sealed interface BusinessDefinitionOutcome<out T> {
    data class Success<T>(
        val value: T,
    ) : BusinessDefinitionOutcome<T>

    data class Rejected(
        val error: BusinessError,
        val reason: String,
    ) : BusinessDefinitionOutcome<Nothing>
}

/** Portable definition staging and snapshot port (#1297/#1298). */
interface BusinessDefinitions {
    fun stage(request: StageDefinitionRequest): BusinessDefinitionOutcome<StagedDefinitionVersion>

    fun snapshot(authorizationRevision: Long? = null): BusinessDefinitionOutcome<BusinessDefinitionSnapshot>

    fun reverseReferences(
        permissionId: UUID,
        permissionVersion: Int? = null,
    ): BusinessDefinitionOutcome<PermissionReverseReferences>
}

// ---------------------------------------------------------------------------
// 4. BusinessDomainOccupancy (single-tenant guard §A.3.1)
// ---------------------------------------------------------------------------

/** Positive evidence from domain storage about whether non-default tenants still hold domain data or work. */
sealed interface DomainOccupancyEvidence {
    data object Empty : DomainOccupancyEvidence

    data class Occupied(
        val tenantIds: Set<UUID>,
    ) : DomainOccupancyEvidence {
        init {
            require(tenantIds.isNotEmpty()) { "Occupied requires at least one tenantId" }
        }
    }

    data class Unavailable(
        val reason: String,
    ) : DomainOccupancyEvidence
}

/** Domain occupancy port; fails closed when unconfigured so single-tenant mode cannot disable active tenants. */
fun interface BusinessDomainOccupancy {
    fun checkNonDefaultTenants(nonDefaultTenantIds: Set<UUID>): DomainOccupancyEvidence

    companion object {
        val FAIL_CLOSED: BusinessDomainOccupancy =
            BusinessDomainOccupancy { DomainOccupancyEvidence.Unavailable("domain_occupancy_unconfigured") }
    }
}

// ---------------------------------------------------------------------------
// 5. BusinessControlledAuthority (authorities no seeded permission confers)
// ---------------------------------------------------------------------------

/** The authorities that no stored assignment of this schema confers; each one is asked for by name and implies no other. */
enum class BusinessControlledAuthorityKind(
    val wire: String,
) {
    /** Custom roles, manifest activation and definition retirement. */
    DEFINITION("definition"),

    /** Recording an approval, and still being eligible as its approver when it is consumed. */
    APPROVAL("approval"),

    /** Acting for another principal. */
    ACTING("acting"),

    /** Evicting one role's cached grants. */
    CACHE_EVICTION("cache_eviction"),
    ;

    /** The safe reason code answered while nobody can say who holds this authority. */
    val unconfiguredReason: String get() = "${wire}_authority_unconfigured"
}

/** What the controlled authority knows about one principal. */
sealed interface BusinessControlledAuthorityAnswer {
    data object Held : BusinessControlledAuthorityAnswer

    data object NotHeld : BusinessControlledAuthorityAnswer

    data class Unavailable(
        val reason: String,
    ) : BusinessControlledAuthorityAnswer
}

/**
 * Says whether a principal holds one controlled authority at a scope. The default answers unavailable, so a deployment
 * that configured none refuses as impaired and never permits.
 *
 * An implementation does no I/O other than reads on the calling transaction's connection, because it is asked under
 * metadata locks. It answers for exactly the kind it was asked about: holding one kind never implies another.
 */
fun interface BusinessControlledAuthority {
    fun check(
        kind: BusinessControlledAuthorityKind,
        principalId: UUID,
        scope: BusinessScope,
    ): BusinessControlledAuthorityAnswer

    companion object {
        val FAIL_CLOSED: BusinessControlledAuthority =
            BusinessControlledAuthority { kind, _, _ -> BusinessControlledAuthorityAnswer.Unavailable(kind.unconfiguredReason) }
    }
}

// ---------------------------------------------------------------------------
// 6. BusinessAdministration (§A.2, §A.3)
// ---------------------------------------------------------------------------

/**
 * Who is asking for one [BusinessAdministration.apply] call. It carries identity and retry facts only: what the caller
 * may do is re-derived from stored rows on the metadata primary under the command's locks, never read from here.
 *
 * [verifiedProofDigest] and [clientId] are required for the commands that close a write fence.
 */
data class BusinessAdminProof(
    val callerPrincipalId: UUID,
    val clientId: UUID? = null,
    val actorPrincipalId: UUID? = null,
    val retryId: String,
    val correlationId: UUID = UUID.randomUUID(),
    val approvalId: UUID? = null,
    val verifiedProofDigest: Digest32? = null,
) {
    init {
        require(retryId.isNotBlank() && retryId.length <= MAX_RETRY_ID) { "retryId must be 1..$MAX_RETRY_ID chars" }
        require(actorPrincipalId == null || actorPrincipalId != callerPrincipalId) {
            "actorPrincipalId must differ from callerPrincipalId"
        }
    }

    private companion object {
        const val MAX_RETRY_ID = 256
    }
}

/** Typed administrative commands applied under lock order and expected revision (§A.3). */
sealed interface BusinessAdminCommand {
    val scope: BusinessScope
    val commandKind: String

    data class CreateTenant(
        val tenantId: UUID,
        val code: String,
        val displayName: String,
    ) : BusinessAdminCommand {
        override val scope: BusinessScope = BusinessScope.BUSINESS
        override val commandKind: String = "tenant.create"
    }

    data class SetTenantStatus(
        val tenantId: UUID,
        val status: BusinessTenantStatus,
    ) : BusinessAdminCommand {
        override val scope: BusinessScope = BusinessScope.BUSINESS
        override val commandKind: String = "tenant.set_status"
    }

    data class SetMultiTenantMode(
        val enabled: Boolean,
    ) : BusinessAdminCommand {
        override val scope: BusinessScope = BusinessScope.BUSINESS
        override val commandKind: String = "installation.set_multi_tenant"
    }

    data class CreatePrincipal(
        val principalId: UUID,
        val kind: BusinessPrincipalKind,
        val ownerPrincipalId: UUID? = null,
    ) : BusinessAdminCommand {
        override val scope: BusinessScope = BusinessScope.BUSINESS
        override val commandKind: String = "principal.create"
    }

    data class SetPrincipalStatus(
        val principalId: UUID,
        val status: BusinessPrincipalStatus,
        val reason: String,
    ) : BusinessAdminCommand {
        override val scope: BusinessScope = BusinessScope.BUSINESS
        override val commandKind: String = "principal.set_status"
    }

    data class CreatePendingIdentityLink(
        val linkId: UUID,
        val principalId: UUID,
        val issuer: String,
        val subject: String,
        val sourceRevision: Long = 1L,
    ) : BusinessAdminCommand {
        override val scope: BusinessScope = BusinessScope.BUSINESS
        override val commandKind: String = "identity_link.create_pending"
    }

    data class ActivateIdentityLink(
        val linkId: UUID,
        val sourceRevision: Long,
    ) : BusinessAdminCommand {
        override val scope: BusinessScope = BusinessScope.BUSINESS
        override val commandKind: String = "identity_link.activate"
    }

    data class RevokeIdentityLink(
        val linkId: UUID,
        val sourceRevision: Long,
        val reason: String,
    ) : BusinessAdminCommand {
        override val scope: BusinessScope = BusinessScope.BUSINESS
        override val commandKind: String = "identity_link.revoke"
    }

    data class UpsertMembership(
        val membershipId: UUID,
        val tenantId: UUID,
        val principalId: UUID,
        val status: BusinessMembershipStatus,
        val validity: ValidityInterval,
    ) : BusinessAdminCommand {
        override val scope: BusinessScope = BusinessScope.tenant(tenantId)
        override val commandKind: String = "membership.upsert"
    }

    data class RegisterClient(
        val clientId: UUID,
        val code: String,
        val kind: BusinessClientKind,
        val enabled: Boolean = true,
    ) : BusinessAdminCommand {
        override val scope: BusinessScope = BusinessScope.BUSINESS
        override val commandKind: String = "client.register"
    }

    data class SetClientEnabled(
        val clientId: UUID,
        val enabled: Boolean,
        val reason: String,
    ) : BusinessAdminCommand {
        override val scope: BusinessScope = BusinessScope.BUSINESS
        override val commandKind: String = "client.set_enabled"
    }

    data class UpsertClientAdmission(
        val admissionId: UUID,
        val clientId: UUID,
        val principalId: UUID,
        val audience: String,
        val status: BusinessClientAdmissionStatus,
    ) : BusinessAdminCommand {
        override val scope: BusinessScope = BusinessScope.BUSINESS
        override val commandKind: String = "client_admission.upsert"
    }

    data class BindServiceClient(
        val clientId: UUID,
        val servicePrincipalId: UUID,
    ) : BusinessAdminCommand {
        override val scope: BusinessScope = BusinessScope.BUSINESS
        override val commandKind: String = "service_mapping.bind"
    }

    data class UpsertDatasourceBinding(
        val bindingId: UUID,
        val workspaceId: UUID,
        val logicalName: String,
        val physicalDatasourceName: String,
        val active: Boolean = true,
    ) : BusinessAdminCommand {
        override val scope: BusinessScope = BusinessScope.BUSINESS
        override val commandKind: String = "datasource_binding.upsert"
    }

    data class CreateCustomRole(
        val customRoleId: UUID,
        val code: String,
    ) : BusinessAdminCommand {
        override val scope: BusinessScope = BusinessScope.BUSINESS
        override val commandKind: String = "custom_role.create"
    }

    data class StageCustomRoleVersion(
        val customRoleId: UUID,
        val version: Int,
        val status: BusinessDefinitionStatus,
        val contentJson: String,
        val contentDigest: String,
        val permissionPins: Set<PermissionVersionPin>,
    ) : BusinessAdminCommand {
        override val scope: BusinessScope = BusinessScope.BUSINESS
        override val commandKind: String = "custom_role.stage_version"
    }

    data class ActivateCustomRoleVersion(
        val customRoleId: UUID,
        val version: Int,
    ) : BusinessAdminCommand {
        override val scope: BusinessScope = BusinessScope.BUSINESS
        override val commandKind: String = "custom_role.activate_version"
    }

    data class SetCustomRoleStatus(
        val customRoleId: UUID,
        val status: BusinessCustomRoleStatus,
        val reason: String,
    ) : BusinessAdminCommand {
        override val scope: BusinessScope = BusinessScope.BUSINESS
        override val commandKind: String = "custom_role.set_status"
    }

    data class GrantAssignment(
        val assignmentId: UUID,
        val principalId: UUID,
        val roleNamespace: BusinessRoleNamespace,
        val roleId: UUID,
        val customRoleVersion: Int? = null,
        val targetScope: BusinessScope,
        val provenance: String,
        val validity: ValidityInterval,
        val sourceRevision: Long = 1L,
    ) : BusinessAdminCommand {
        override val scope: BusinessScope get() = targetScope
        override val commandKind: String = "assignment.grant"
    }

    data class RevokeAssignment(
        val assignmentId: UUID,
        val targetScope: BusinessScope,
        val sourceRevision: Long,
        val reason: String,
    ) : BusinessAdminCommand {
        override val scope: BusinessScope get() = targetScope
        override val commandKind: String = "assignment.revoke"
    }

    data class DisableAssignment(
        val assignmentId: UUID,
        val targetScope: BusinessScope,
        val sourceRevision: Long,
        val reason: String,
    ) : BusinessAdminCommand {
        override val scope: BusinessScope get() = targetScope
        override val commandKind: String = "assignment.disable"
    }

    data class ActivateManifest(
        val selections: Map<Pair<BusinessDefinitionKind, UUID>, Int>,
    ) : BusinessAdminCommand {
        override val scope: BusinessScope = BusinessScope.BUSINESS
        override val commandKind: String = "manifest.activate"
    }

    data class EvictRoleCache(
        val roleNamespace: BusinessRoleNamespace,
        val roleId: UUID,
        val reason: String,
    ) : BusinessAdminCommand {
        override val scope: BusinessScope = BusinessScope.BUSINESS
        override val commandKind: String = "role.evict_cache"
    }

    data class RetireDefinition(
        val kind: BusinessDefinitionKind,
        val definitionId: UUID,
        val reason: String,
    ) : BusinessAdminCommand {
        override val scope: BusinessScope = BusinessScope.BUSINESS
        override val commandKind: String = "definition.retire"
    }

    data class RecordApproval(
        val approvalId: UUID,
        val initiatorPrincipalId: UUID,
        val targetScope: BusinessScope,
        val changeDigest: String,
        val expectedRevisionsJson: String,
        val expiresAt: Instant,
    ) : BusinessAdminCommand {
        override val scope: BusinessScope get() = targetScope
        override val commandKind: String = "approval.record"
    }

    data class CreateSession(
        val sid: UUID,
        val clientId: UUID,
        val subjectPrincipalId: UUID,
        val actorPrincipalId: UUID? = null,
        val selectedAssignmentId: UUID? = null,
        val expiresAt: Instant,
    ) : BusinessAdminCommand {
        override val scope: BusinessScope = BusinessScope.BUSINESS
        override val commandKind: String = "session.create"
    }

    data class RestoreQuarantine(
        val revokedLinkIds: Set<UUID> = emptySet(),
        val revokedAssignmentIds: Set<UUID> = emptySet(),
        val reason: String,
    ) : BusinessAdminCommand {
        override val scope: BusinessScope = BusinessScope.BUSINESS
        override val commandKind: String = "installation.restore_quarantine"
    }

    data class PrepareDisable(
        val reason: String,
    ) : BusinessAdminCommand {
        override val scope: BusinessScope = BusinessScope.BUSINESS
        override val commandKind: String = "installation.prepare_disable"
    }
}

/** Safe terminal or pending receipt returned by [BusinessAdministration.apply]. */
data class BusinessAdminReceipt(
    val receiptId: UUID,
    val commandKind: String,
    val resultRef: String,
    val resultingRevision: Long,
    val correlationId: UUID,
    val replayed: Boolean = false,
    val transitionId: UUID? = null,
)

/** Outcome of [BusinessAdministration.apply]. */
sealed interface BusinessAdminOutcome {
    data class Applied(
        val receipt: BusinessAdminReceipt,
    ) : BusinessAdminOutcome

    data class Pending(
        val receipt: BusinessAdminReceipt,
        val transitionId: UUID,
        val statusUrl: String,
    ) : BusinessAdminOutcome

    data class Rejected(
        val error: BusinessError,
        val reason: String,
        val correlationId: UUID,
    ) : BusinessAdminOutcome
}

/**
 * Administrative write port for `business_auth` metadata (#1292 §A.2–§A.3).
 *
 * `Applied` and `Pending` mean the change is committed; for a command that ends one authority they also mean the write
 * fence of that authority is closed. `Rejected` means no Business row and no fence changed, with one exception: an
 * identical retry after the transition of a committed reduction failed answers `Rejected` with the stored reason, and
 * the reduction stays in force.
 */
interface BusinessAdministration {
    fun apply(
        command: BusinessAdminCommand,
        expectedRevision: Long,
        proof: BusinessAdminProof,
    ): BusinessAdminOutcome
}
