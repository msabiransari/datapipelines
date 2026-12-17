package co.datapipelines.application.business

import co.datapipelines.auth.business.BusinessAssignmentRow
import co.datapipelines.auth.business.BusinessClientAdmissionRow
import co.datapipelines.auth.business.BusinessCustomRoleRepository
import co.datapipelines.auth.business.BusinessDefinitionRepository
import co.datapipelines.auth.business.BusinessDefinitionVersionRow
import co.datapipelines.auth.business.BusinessGrantLookupRow
import co.datapipelines.auth.business.BusinessGrantRepository
import co.datapipelines.auth.business.BusinessIdentityLinkRow
import co.datapipelines.auth.business.BusinessIdentityRepository
import co.datapipelines.auth.business.BusinessInstallationRepository
import co.datapipelines.auth.business.BusinessMembershipRow
import co.datapipelines.auth.business.BusinessPrincipalRow
import co.datapipelines.authorization.BusinessAssignmentRecord
import co.datapipelines.authorization.BusinessAssignmentStatus
import co.datapipelines.authorization.BusinessClientAdmissionRecord
import co.datapipelines.authorization.BusinessClientAdmissionStatus
import co.datapipelines.authorization.BusinessDefinitionKind
import co.datapipelines.authorization.BusinessDefinitionOutcome
import co.datapipelines.authorization.BusinessDefinitionSnapshot
import co.datapipelines.authorization.BusinessDefinitionStatus
import co.datapipelines.authorization.BusinessDefinitions
import co.datapipelines.authorization.BusinessDirectory
import co.datapipelines.authorization.BusinessDirectoryLookupResult
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.BusinessGrantResolution
import co.datapipelines.authorization.BusinessGrantResolveRequest
import co.datapipelines.authorization.BusinessGrantStore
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
import co.datapipelines.authorization.BusinessServiceMappingRecord
import co.datapipelines.authorization.PermissionReverseReferences
import co.datapipelines.authorization.PermissionVersionPin
import co.datapipelines.authorization.RoleGenerationPair
import co.datapipelines.authorization.StageDefinitionRequest
import co.datapipelines.authorization.StagedDefinitionVersion
import co.datapipelines.authorization.ValidityInterval
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.util.UUID

/** Live primary-DB adapter implementing [BusinessDirectory] over `modules/auth` JDBC repositories (#1292). */
class JdbcBusinessDirectory(
    private val identityRepo: BusinessIdentityRepository,
) : BusinessDirectory {
    override fun lookup(
        issuer: String,
        subject: String,
    ): BusinessDirectoryLookupResult {
        val link = identityRepo.findIdentityLinkByIssuerSubject(issuer, subject) ?: return BusinessDirectoryLookupResult.NotFound
        val principal = identityRepo.findPrincipal(link.principalId) ?: return BusinessDirectoryLookupResult.NotFound
        return BusinessDirectoryLookupResult.Found(principal.toRecord(), link.toRecord())
    }

    override fun findPrincipal(principalId: UUID): BusinessPrincipalRecord? = identityRepo.findPrincipal(principalId)?.toRecord()

    override fun findServiceByClient(clientId: UUID): BusinessServiceMappingRecord? =
        identityRepo.findServiceMappingByClient(clientId)?.let {
            BusinessServiceMappingRecord(
                clientId = it.clientId,
                servicePrincipalId = it.servicePrincipalId,
                revision = 1L,
            )
        }
}

/** Live primary-DB adapter implementing [BusinessGrantStore] evaluated at database time (#1292). */
class JdbcBusinessGrantStore(
    private val grantRepo: BusinessGrantRepository,
    private val identityRepo: BusinessIdentityRepository,
) : BusinessGrantStore {
    override fun resolve(request: BusinessGrantResolveRequest): BusinessGrantResolution {
        val snap =
            grantRepo.lookupGrantSnapshot(
                principalId = request.principalId,
                clientId = request.clientId,
                audience = request.audience,
                assignmentId = request.assignmentId,
                actorPrincipalId = request.actorPrincipalId,
                actorAssignmentId = request.actorAssignmentId,
            ) ?: return BusinessGrantResolution.Rejected(BusinessError.IMPAIRED, "business_not_installed")
        return evaluateSnapshot(snap, request)
    }

    private fun evaluateSnapshot(
        snap: BusinessGrantLookupRow,
        request: BusinessGrantResolveRequest,
    ): BusinessGrantResolution {
        val refusal = checkInstallationAndPrincipals(snap, request) ?: checkClientAndGrant(snap)
        if (refusal != null) return refusal
        val principal = requireNotNull(snap.principal)
        val admission = requireNotNull(snap.admission)
        val assignment = requireNotNull(snap.assignment)
        val roleVersion = requireNotNull(snap.roleActiveVersion)
        val generations =
            snap.generations ?: RoleGenerationPair(
                BusinessRoleNamespace.fromWire(assignment.roleNamespace),
                assignment.roleId,
                1L,
                1L,
            ).let { return toResolved(snap, principal, admission, assignment, roleVersion, it) }
        return toResolved(
            snap,
            principal,
            admission,
            assignment,
            roleVersion,
            RoleGenerationPair(
                BusinessRoleNamespace.fromWire(generations.roleNamespace),
                generations.roleId,
                generations.perRoleGeneration,
                generations.evictionGeneration,
            ),
        )
    }

    private fun checkInstallationAndPrincipals(
        snap: BusinessGrantLookupRow,
        request: BusinessGrantResolveRequest,
    ): BusinessGrantResolution.Rejected? {
        val principal = snap.principal
        val ownerId = principal?.ownerPrincipalId
        val ownerInactive =
            principal != null &&
                principal.kind == "service" &&
                (ownerId == null || identityRepo.findPrincipal(ownerId)?.status != "ACTIVE")
        return when {
            snap.installation.serviceState != "ENABLED" -> {
                BusinessGrantResolution.Rejected(BusinessError.IMPAIRED, "business_disabled")
            }

            principal == null || principal.status != "ACTIVE" -> {
                BusinessGrantResolution.Rejected(BusinessError.DENIED, "principal_inactive")
            }

            ownerInactive -> {
                BusinessGrantResolution.Rejected(BusinessError.DENIED, "service_owner_inactive")
            }

            request.actorPrincipalId != null -> {
                checkActor(snap)
            }

            else -> {
                null
            }
        }
    }

    private fun checkActor(snap: BusinessGrantLookupRow): BusinessGrantResolution.Rejected? {
        val actor = snap.actor
        val actorAssignment = snap.actorAssignment
        val actorAssignmentActive =
            actorAssignment != null &&
                actorAssignment.status == "ACTIVE" &&
                isActiveAt(actorAssignment.validFrom, actorAssignment.validUntil, snap.evaluatedAt)
        return when {
            actor == null || actor.kind != "human" || actor.status != "ACTIVE" -> {
                BusinessGrantResolution.Rejected(BusinessError.DENIED, "actor_inactive")
            }

            !actorAssignmentActive -> {
                BusinessGrantResolution.Rejected(BusinessError.DENIED, "actor_assignment_inactive")
            }

            else -> {
                null
            }
        }
    }

    private fun checkClientAndGrant(snap: BusinessGrantLookupRow): BusinessGrantResolution.Rejected? =
        checkClient(snap) ?: checkAssignmentAndMembership(snap)

    private fun checkClient(snap: BusinessGrantLookupRow): BusinessGrantResolution.Rejected? {
        val client = snap.client
        val admission = snap.admission
        return when {
            client == null || !client.enabled -> {
                BusinessGrantResolution.Rejected(BusinessError.DENIED, "client_disabled")
            }

            admission == null || admission.status != "ACTIVE" -> {
                BusinessGrantResolution.Rejected(BusinessError.DENIED, "client_not_admitted")
            }

            else -> {
                null
            }
        }
    }

    private fun checkAssignmentAndMembership(snap: BusinessGrantLookupRow): BusinessGrantResolution.Rejected? {
        val assignment = snap.assignment
        val assignmentActive =
            assignment != null &&
                assignment.status == "ACTIVE" &&
                isActiveAt(assignment.validFrom, assignment.validUntil, snap.evaluatedAt)
        val membershipInvalid =
            assignment?.scope == "tenant" && !isMembershipActive(snap.membership, snap.evaluatedAt)
        val roleInactive =
            snap.roleActiveVersion == null || (assignment?.roleNamespace == "custom" && snap.customRoleStatus != "ACTIVE")
        return when {
            !assignmentActive -> BusinessGrantResolution.Rejected(BusinessError.DENIED, "assignment_inactive")
            membershipInvalid -> BusinessGrantResolution.Rejected(BusinessError.DENIED, "membership_inactive")
            roleInactive -> BusinessGrantResolution.Rejected(BusinessError.DENIED, "role_inactive")
            else -> null
        }
    }

    private fun isMembershipActive(
        membership: BusinessMembershipRow?,
        at: Instant,
    ): Boolean = membership != null && membership.status == "ACTIVE" && isActiveAt(membership.validFrom, membership.validUntil, at)

    @Suppress("LongParameterList")
    private fun toResolved(
        snap: BusinessGrantLookupRow,
        principal: BusinessPrincipalRow,
        admission: BusinessClientAdmissionRow,
        assignment: BusinessAssignmentRow,
        roleVersion: Int,
        generations: RoleGenerationPair,
    ): BusinessGrantResolution.Resolved =
        BusinessGrantResolution.Resolved(
            principal = principal.toRecord(),
            actor = snap.actor?.toRecord(),
            membership = snap.membership?.toRecord(),
            clientAdmission = admission.toRecord(),
            assignment = assignment.toRecord(),
            roleNamespace = BusinessRoleNamespace.fromWire(assignment.roleNamespace),
            roleId = assignment.roleId,
            roleVersion = roleVersion,
            grantRevision = assignment.grantRevision,
            generations = generations,
            restoreEpoch = snap.installation.restoreEpoch,
            authorizationRevision = snap.installation.authorizationRevision,
            evaluatedAt = snap.evaluatedAt,
        )

    private fun isActiveAt(
        validFrom: Instant,
        validUntil: Instant?,
        at: Instant,
    ): Boolean = !at.isBefore(validFrom) && (validUntil == null || at.isBefore(validUntil))
}

/** Transactional primary-DB adapter implementing [BusinessDefinitions] (#1292). */
open class JdbcBusinessDefinitions(
    private val installationRepo: BusinessInstallationRepository,
    private val definitionRepo: BusinessDefinitionRepository,
    private val customRoleRepo: BusinessCustomRoleRepository,
) : BusinessDefinitions {
    @Transactional("metadataTransactionManager")
    override fun stage(request: StageDefinitionRequest): BusinessDefinitionOutcome<StagedDefinitionVersion> {
        val installation = installationRepo.lockInstallationForUpdate()
        if (installation.serviceState != "ENABLED") {
            return BusinessDefinitionOutcome.Rejected(BusinessError.IMPAIRED, "business_disabled")
        }
        val existingOwner = definitionRepo.findDefinitionOwner(request.kind.wire, request.definitionId)
        if (existingOwner != null && existingOwner != request.ownerWorkspaceId) {
            return BusinessDefinitionOutcome.Rejected(BusinessError.CONFLICT, "owner_workspace_mismatch")
        }
        val existing = definitionRepo.findDefinitionVersion(request.kind.wire, request.definitionId, request.version)
        if (existing != null) {
            return if (existing.contentDigest == request.contentDigest) {
                BusinessDefinitionOutcome.Success(existing.toStagedVersion())
            } else {
                BusinessDefinitionOutcome.Rejected(BusinessError.CONFLICT, "version_digest_conflict")
            }
        }
        return persistNewVersion(request)
    }

    override fun snapshot(authorizationRevision: Long?): BusinessDefinitionOutcome<BusinessDefinitionSnapshot> {
        val installation =
            installationRepo.findInstallation()
                ?: return BusinessDefinitionOutcome.Rejected(BusinessError.IMPAIRED, "business_not_installed")
        if (authorizationRevision != null && authorizationRevision != installation.authorizationRevision) {
            return BusinessDefinitionOutcome.Rejected(BusinessError.CONFLICT, "authorization_revision_mismatch")
        }
        val versions = definitionRepo.listAllDefinitionVersions().map { it.toStagedVersion() }
        val active =
            definitionRepo.listActiveManifest().associate {
                (BusinessDefinitionKind.fromWire(it.kind) to it.definitionId) to it.selectedVersion
            }
        val reverseByPerm =
            versions
                .filter { it.kind == BusinessDefinitionKind.PERMISSION }
                .map { it.definitionId }
                .distinct()
                .associateWith { permId ->
                    val refs = definitionRepo.findReverseReferences(permId, null)
                    PermissionReverseReferences(permId, null, refs.standardRoles, refs.policies, refs.customRoles)
                }
        return BusinessDefinitionOutcome.Success(
            BusinessDefinitionSnapshot(
                authorizationRevision = installation.authorizationRevision,
                restoreEpoch = installation.restoreEpoch,
                activeSelections = active,
                versions = versions,
                reverseReferencesByPermission = reverseByPerm,
            ),
        )
    }

    override fun reverseReferences(
        permissionId: UUID,
        permissionVersion: Int?,
    ): BusinessDefinitionOutcome<PermissionReverseReferences> {
        val refs = definitionRepo.findReverseReferences(permissionId, permissionVersion)
        return BusinessDefinitionOutcome.Success(
            PermissionReverseReferences(
                permissionId = refs.permissionId,
                permissionVersion = refs.permissionVersion,
                standardRoles = refs.standardRoles,
                policies = refs.policies,
                customRoles = refs.customRoles,
            ),
        )
    }

    private fun persistNewVersion(request: StageDefinitionRequest): BusinessDefinitionOutcome<StagedDefinitionVersion> {
        val pins = request.permissionPins.map { it.permissionId to it.permissionVersion }.toSet()
        if (request.kind == BusinessDefinitionKind.STANDARD_ROLE) {
            val codeOwner = customRoleRepo.roleCodeOwner(request.code)
            if (codeOwner != null && (codeOwner.first != "standard" || codeOwner.second != request.definitionId)) {
                return BusinessDefinitionOutcome.Rejected(BusinessError.CONFLICT, "role_code_collision")
            }
        }
        if (pins.isNotEmpty()) {
            val resolved = definitionRepo.loadPermissionPinDetails(pins)
            if (resolved.size != pins.size || resolved.any { it.retired }) {
                return BusinessDefinitionOutcome.Rejected(BusinessError.CONFLICT, "permission_pin_unresolved")
            }
        }
        val row =
            when (request.kind) {
                BusinessDefinitionKind.PERMISSION -> {
                    definitionRepo.insertPermissionVersion(
                        request.definitionId,
                        request.code,
                        request.ownerWorkspaceId,
                        request.version,
                        request.status.wire,
                        request.contentJson,
                        request.contentDigest,
                        request.delegable,
                        request.privileged,
                    )
                }

                BusinessDefinitionKind.STANDARD_ROLE -> {
                    definitionRepo.insertStandardRoleVersion(
                        request.definitionId,
                        request.code,
                        request.ownerWorkspaceId,
                        request.version,
                        request.status.wire,
                        request.contentJson,
                        request.contentDigest,
                        pins,
                    )
                }

                BusinessDefinitionKind.POLICY -> {
                    definitionRepo.insertPolicyVersion(
                        request.definitionId,
                        request.code,
                        request.ownerWorkspaceId,
                        request.version,
                        request.status.wire,
                        request.contentJson,
                        request.contentDigest,
                        pins,
                    )
                }
            }
        return BusinessDefinitionOutcome.Success(row.toStagedVersion())
    }
}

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
