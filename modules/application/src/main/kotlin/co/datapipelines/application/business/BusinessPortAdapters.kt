package co.datapipelines.application.business

import co.datapipelines.auth.business.BusinessAssignmentRow
import co.datapipelines.auth.business.BusinessGrantLookupRow
import co.datapipelines.auth.business.BusinessGrantRepository
import co.datapipelines.auth.business.BusinessIdentityRepository
import co.datapipelines.authorization.BusinessControlledAuthority
import co.datapipelines.authorization.BusinessControlledAuthorityAnswer
import co.datapipelines.authorization.BusinessControlledAuthorityKind
import co.datapipelines.authorization.BusinessDirectory
import co.datapipelines.authorization.BusinessDirectoryLookupResult
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.BusinessGrantResolution
import co.datapipelines.authorization.BusinessGrantResolveRequest
import co.datapipelines.authorization.BusinessGrantStore
import co.datapipelines.authorization.BusinessPrincipalRecord
import co.datapipelines.authorization.BusinessRoleNamespace
import co.datapipelines.authorization.BusinessServiceMappingRecord
import co.datapipelines.authorization.BusinessTenantAssignmentReader
import co.datapipelines.authorization.RoleGenerationPair
import co.datapipelines.authorization.TenantAssignmentResult
import org.springframework.dao.DataAccessException
import java.util.UUID

/** Live primary-DB adapter implementing [BusinessDirectory] over `modules/auth` JDBC repositories (#1292). */
internal class JdbcBusinessDirectory(
    private val identityRepo: BusinessIdentityRepository,
) : BusinessDirectory {
    override fun lookup(
        issuer: String,
        subject: String,
    ): BusinessDirectoryLookupResult =
        try {
            val link = identityRepo.findIdentityLinkByIssuerSubject(issuer, subject)
            val principal = link?.let { identityRepo.findPrincipal(it.principalId) }
            if (link == null || principal == null) {
                BusinessDirectoryLookupResult.NotFound
            } else {
                BusinessDirectoryLookupResult.Found(principal.toRecord(), link.toRecord())
            }
        } catch (_: DataAccessException) {
            BusinessDirectoryLookupResult.Unavailable("metadata_unavailable")
        }

    override fun findPrincipal(principalId: UUID): BusinessPrincipalRecord? = identityRepo.findPrincipal(principalId)?.toRecord()

    override fun findServiceByClient(clientId: UUID): BusinessServiceMappingRecord? =
        identityRepo.findServiceMappingByClient(clientId)?.let {
            BusinessServiceMappingRecord(
                clientId = it.clientId,
                servicePrincipalId = it.servicePrincipalId,
                revision = it.revision,
            )
        }
}

/**
 * Live primary-DB adapter implementing [BusinessGrantStore] (#1292). One statement reads everything at one database time,
 * so a resolution never mixes two states, and it works unchanged inside an admission's transaction. An assignment of
 * another principal is answered exactly like one that does not exist.
 */
internal class JdbcBusinessGrantStore(
    private val grantRepo: BusinessGrantRepository,
    private val controlled: BusinessControlledAuthority,
) : BusinessGrantStore {
    override fun resolve(request: BusinessGrantResolveRequest): BusinessGrantResolution {
        val seen =
            try {
                grantRepo.lookupGrantSnapshot(
                    principalId = request.principalId,
                    clientId = request.clientId,
                    audience = request.audience,
                    assignmentId = request.assignmentId,
                    actorPrincipalId = request.actorPrincipalId,
                    actorAssignmentId = request.actorAssignmentId,
                )
            } catch (_: DataAccessException) {
                return impaired(TENANT_ASSIGNMENT_UNAVAILABLE)
            } ?: return impaired("business_not_installed")
        return principalRefusal(seen, request) ?: clientRefusal(seen) ?: assignmentRefusal(seen)
            ?: actingRefusal(seen, request) ?: resolved(seen)
    }

    private fun principalRefusal(
        seen: BusinessGrantLookupRow,
        request: BusinessGrantResolveRequest,
    ): BusinessGrantResolution? {
        val principal = seen.principal
        return when {
            seen.serviceState != "ENABLED" -> {
                impaired(BusinessAdminCore.BUSINESS_DISABLED)
            }

            principal == null || principal.status != ACTIVE -> {
                denied("principal_inactive")
            }

            principal.kind == "service" && !seen.ownerActive -> {
                denied("service_owner_inactive")
            }

            request.actorPrincipalId != null -> {
                actorRefusal(seen)
            }

            else -> {
                null
            }
        }
    }

    private fun actorRefusal(seen: BusinessGrantLookupRow): BusinessGrantResolution? {
        val actor = seen.actor
        return when {
            actor == null || actor.kind != "human" || actor.status != ACTIVE -> denied("actor_inactive")
            seen.actorTenantAssignmentConflict || seen.tenantAssignmentConflict -> null
            !seen.actorAssignmentUsable -> denied("actor_assignment_inactive")
            else -> null
        }
    }

    private fun clientRefusal(seen: BusinessGrantLookupRow): BusinessGrantResolution? =
        when {
            !seen.clientEnabled -> denied("client_disabled")
            seen.admission?.status != ACTIVE -> denied("client_not_admitted")
            else -> null
        }

    private fun assignmentRefusal(seen: BusinessGrantLookupRow): BusinessGrantResolution? {
        val tenantScoped = seen.assignment?.scope == "tenant"
        return when {
            seen.tenantAssignmentConflict || seen.actorTenantAssignmentConflict -> denied(TENANT_ASSIGNMENT_CONFLICT)
            seen.assignment == null || !seen.assignmentCurrent -> denied("assignment_inactive")
            tenantScoped && !seen.tenantActive -> denied("tenant_disabled")
            tenantScoped && !seen.membershipCurrent -> denied("membership_inactive")
            seen.usableRoleVersion == null -> denied("role_inactive")
            seen.perRoleGeneration == null || seen.evictionGeneration == null -> impaired(BusinessAdminDefinitionOps.GENERATION_MISSING)
            else -> null
        }
    }

    /** Asked last: the actor may act only where the grant itself would have worked, and at that grant's own scope. */
    private fun actingRefusal(
        seen: BusinessGrantLookupRow,
        request: BusinessGrantResolveRequest,
    ): BusinessGrantResolution? {
        val actorId = request.actorPrincipalId ?: return null
        val scope = requireNotNull(seen.assignment).toRecord().scope
        return when (controlled.check(BusinessControlledAuthorityKind.ACTING, actorId, scope)) {
            BusinessControlledAuthorityAnswer.Held -> null
            BusinessControlledAuthorityAnswer.NotHeld -> denied("acting_not_allowed")
            is BusinessControlledAuthorityAnswer.Unavailable -> impaired(BusinessControlledAuthorityKind.ACTING.unconfiguredReason)
        }
    }

    private fun resolved(seen: BusinessGrantLookupRow): BusinessGrantResolution {
        val assignment = requireNotNull(seen.assignment)
        return BusinessGrantResolution.Resolved(
            principal = requireNotNull(seen.principal).toRecord(),
            actor = seen.actor?.toRecord(),
            membership = seen.membership?.toRecord(),
            clientAdmission = requireNotNull(seen.admission).toRecord(),
            assignment = assignment.toRecord(),
            roleNamespace = BusinessRoleNamespace.fromWire(assignment.roleNamespace),
            roleId = assignment.roleId,
            roleVersion = requireNotNull(seen.usableRoleVersion),
            grantRevision = assignment.grantRevision,
            generations = generationsOf(seen, assignment),
            restoreEpoch = seen.restoreEpoch,
            authorizationRevision = seen.authorizationRevision,
            evaluatedAt = seen.evaluatedAt,
        )
    }

    private fun generationsOf(
        seen: BusinessGrantLookupRow,
        assignment: BusinessAssignmentRow,
    ) = RoleGenerationPair(
        roleNamespace = BusinessRoleNamespace.fromWire(assignment.roleNamespace),
        roleId = assignment.roleId,
        perRoleGeneration = requireNotNull(seen.perRoleGeneration),
        evictionGeneration = requireNotNull(seen.evictionGeneration),
    )

    private fun denied(reason: String) = BusinessGrantResolution.Rejected(BusinessError.DENIED, reason)

    private fun impaired(reason: String) = BusinessGrantResolution.Rejected(BusinessError.IMPAIRED, reason)

    private companion object {
        const val ACTIVE = "ACTIVE"
    }
}

/** Primary tenant scope discovery, including loginless humans. This is independent of any client's admission. */
internal class JdbcBusinessTenantAssignmentReader(
    private val grants: BusinessGrantRepository,
) : BusinessTenantAssignmentReader {
    override fun current(
        principalId: UUID,
        tenantId: UUID,
    ): TenantAssignmentResult {
        val snapshot =
            try {
                grants.lookupTenantAssignment(principalId, tenantId)
            } catch (_: DataAccessException) {
                null
            }
        return when {
            snapshot == null -> {
                TenantAssignmentResult.Rejected(BusinessError.IMPAIRED, TENANT_ASSIGNMENT_UNAVAILABLE)
            }

            snapshot.serviceState != "ENABLED" -> {
                TenantAssignmentResult.Rejected(BusinessError.IMPAIRED, BusinessAdminCore.BUSINESS_DISABLED)
            }

            snapshot.conflict -> {
                TenantAssignmentResult.Rejected(BusinessError.DENIED, TENANT_ASSIGNMENT_CONFLICT)
            }

            snapshot.assignment == null || snapshot.roleVersion == null -> {
                TenantAssignmentResult.Rejected(BusinessError.DENIED, "assignment_inactive")
            }

            else -> {
                TenantAssignmentResult.Resolved(
                    requireNotNull(snapshot.assignment).toRecord(),
                    requireNotNull(snapshot.roleVersion),
                    snapshot.authorizationRevision,
                    snapshot.evaluatedAt,
                )
            }
        }
    }
}

internal const val TENANT_ASSIGNMENT_CONFLICT = "tenant_assignment_conflict"
internal const val TENANT_ASSIGNMENT_UNAVAILABLE = "tenant_assignment_unavailable"
