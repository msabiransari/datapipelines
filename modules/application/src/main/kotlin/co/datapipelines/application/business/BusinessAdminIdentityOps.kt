package co.datapipelines.application.business

import co.datapipelines.auth.business.BusinessCustomRoleRepository
import co.datapipelines.auth.business.BusinessGrantRepository
import co.datapipelines.auth.business.BusinessIdentityRepository
import co.datapipelines.auth.business.BusinessInstallationRepository
import co.datapipelines.auth.business.BusinessInstallationRow
import co.datapipelines.auth.business.BusinessSeedConstants
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessDomainOccupancy
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.BusinessPrincipalKind
import co.datapipelines.authorization.BusinessPrincipalStatus
import co.datapipelines.authorization.BusinessTenantStatus
import co.datapipelines.authorization.DomainOccupancyEvidence
import co.datapipelines.authorization.ValidityInterval
import java.time.Instant
import java.util.UUID

internal sealed interface OpResult {
    data class Ok(
        val resultRef: String,
        val subjectPrincipalId: UUID? = null,
        val multiTenantEnabled: Boolean? = null,
        val rotateRestoreEpoch: Boolean = false,
        val serviceState: String? = null,
        val detailsJson: String = "{}",
    ) : OpResult

    data class Fail(
        val error: BusinessError,
        val reason: String,
    ) : OpResult
}

/** Handles tenant, principal, identity link, membership, client, service binding, and session mutations (#1292). */
internal class BusinessAdminIdentityOps(
    private val installationRepo: BusinessInstallationRepository,
    private val identityRepo: BusinessIdentityRepository,
    private val grantRepo: BusinessGrantRepository,
    private val domainOccupancy: BusinessDomainOccupancy,
) {
    fun handle(
        command: BusinessAdminCommand,
        installation: BusinessInstallationRow,
        now: Instant,
    ): OpResult = handleTenantOrPrincipal(command, installation, now) ?: handleClientOrSession(command, installation, now)

    private fun handleTenantOrPrincipal(
        command: BusinessAdminCommand,
        installation: BusinessInstallationRow,
        now: Instant,
    ): OpResult? =
        when (command) {
            is BusinessAdminCommand.CreateTenant -> createTenant(command, installation)
            is BusinessAdminCommand.SetTenantStatus -> setTenantStatus(command)
            is BusinessAdminCommand.SetMultiTenantMode -> setMultiTenantMode(command)
            is BusinessAdminCommand.CreatePrincipal -> createPrincipal(command)
            is BusinessAdminCommand.SetPrincipalStatus -> setPrincipalStatus(command, now)
            is BusinessAdminCommand.CreatePendingIdentityLink -> createPendingLink(command)
            is BusinessAdminCommand.ActivateIdentityLink -> activateLink(command)
            is BusinessAdminCommand.RevokeIdentityLink -> revokeLink(command)
            is BusinessAdminCommand.UpsertMembership -> upsertMembership(command)
            else -> null
        }

    private fun handleClientOrSession(
        command: BusinessAdminCommand,
        installation: BusinessInstallationRow,
        now: Instant,
    ): OpResult =
        when (command) {
            is BusinessAdminCommand.RegisterClient -> registerClient(command)
            is BusinessAdminCommand.SetClientEnabled -> setClientEnabled(command)
            is BusinessAdminCommand.UpsertClientAdmission -> upsertClientAdmission(command)
            is BusinessAdminCommand.BindServiceClient -> bindServiceClient(command)
            is BusinessAdminCommand.UpsertDatasourceBinding -> upsertDatasourceBinding(command)
            is BusinessAdminCommand.CreateSession -> createSession(command, installation, now)
            else -> OpResult.Fail(BusinessError.INVALID_INPUT, "unsupported_identity_command")
        }

    private fun createTenant(
        cmd: BusinessAdminCommand.CreateTenant,
        installation: BusinessInstallationRow,
    ): OpResult {
        if (!installation.multiTenantEnabled) {
            return OpResult.Fail(BusinessError.CONFLICT, "single_tenant_mode_active")
        }
        val row = installationRepo.insertTenant(cmd.tenantId, cmd.code.trim(), cmd.displayName.trim())
        return OpResult.Ok("tenant:${row.id}")
    }

    private fun setTenantStatus(cmd: BusinessAdminCommand.SetTenantStatus): OpResult {
        val tenant =
            installationRepo.findTenant(cmd.tenantId)
                ?: return OpResult.Fail(BusinessError.CONCEALED, "tenant_not_found")
        if (tenant.isDefault && cmd.status == BusinessTenantStatus.DISABLED) {
            return OpResult.Fail(BusinessError.CONFLICT, "default_tenant_cannot_be_disabled")
        }
        installationRepo.updateTenantStatus(cmd.tenantId, cmd.status.wire)
        return OpResult.Ok("tenant:${cmd.tenantId}:${cmd.status.wire}")
    }

    private fun setMultiTenantMode(cmd: BusinessAdminCommand.SetMultiTenantMode): OpResult {
        if (!cmd.enabled) {
            val nonDefault = installationRepo.listNonDefaultTenants()
            val activeMemberships = identityRepo.countActiveMembershipsInNonDefaultTenants()
            val activeAssignments = grantRepo.countActiveAssignmentsInNonDefaultTenants()
            if (activeMemberships > 0L || activeAssignments > 0L) {
                return OpResult.Fail(BusinessError.CONFLICT, "non_default_tenants_have_active_access")
            }
            if (nonDefault.isNotEmpty()) {
                when (val occupancy = domainOccupancy.checkNonDefaultTenants(nonDefault.map { it.id }.toSet())) {
                    DomainOccupancyEvidence.Empty -> {
                        // Positive empty domain evidence permits single-tenant switch.
                    }

                    is DomainOccupancyEvidence.Occupied -> {
                        return OpResult.Fail(BusinessError.CONFLICT, "non_default_tenants_occupied")
                    }

                    is DomainOccupancyEvidence.Unavailable -> {
                        return OpResult.Fail(BusinessError.IMPAIRED, occupancy.reason)
                    }
                }
            }
        }
        return OpResult.Ok("mode:multi_tenant=${cmd.enabled}", multiTenantEnabled = cmd.enabled)
    }

    private fun createPrincipal(cmd: BusinessAdminCommand.CreatePrincipal): OpResult {
        if (cmd.kind == BusinessPrincipalKind.SERVICE) {
            val ownerId = cmd.ownerPrincipalId ?: return OpResult.Fail(BusinessError.INVALID_INPUT, "service_owner_required")
            val owner =
                identityRepo.lockPrincipalsForUpdate(listOf(ownerId)).singleOrNull()
                    ?: return OpResult.Fail(BusinessError.CONCEALED, "service_owner_not_found")
            if (owner.kind != "human" || owner.status != "ACTIVE") {
                return OpResult.Fail(BusinessError.CONFLICT, "service_owner_inactive_or_non_human")
            }
        }
        val row = identityRepo.insertPrincipal(cmd.principalId, cmd.kind.wire, cmd.ownerPrincipalId)
        return OpResult.Ok("principal:${row.id}", subjectPrincipalId = row.id)
    }

    private fun setPrincipalStatus(
        cmd: BusinessAdminCommand.SetPrincipalStatus,
        now: Instant,
    ): OpResult {
        val principal =
            identityRepo.lockPrincipalsForUpdate(listOf(cmd.principalId)).singleOrNull()
                ?: return OpResult.Fail(BusinessError.CONCEALED, "principal_not_found")
        if (principal.status == "REVOKED" && cmd.status != BusinessPrincipalStatus.REVOKED) {
            return OpResult.Fail(BusinessError.CONFLICT, "revoked_principal_is_terminal")
        }
        if (cmd.status != BusinessPrincipalStatus.ACTIVE) {
            val remaining =
                grantRepo
                    .listActiveBusinessAdminAssignments()
                    .filter { it.principalId != cmd.principalId }
                    .map { ValidityInterval(it.validFrom, it.validUntil) }
            if (grantRepo.listActiveBusinessAdminAssignments().any { it.principalId == cmd.principalId } &&
                !BusinessAdminPolicy.survivesAllKnownBoundaries(remaining, now)
            ) {
                return OpResult.Fail(BusinessError.CONFLICT, "last_admin_required")
            }
        }
        identityRepo.updatePrincipalStatus(cmd.principalId, cmd.status.wire)
        if (cmd.status != BusinessPrincipalStatus.ACTIVE) {
            val affectedSids = identityRepo.listActiveSessionsBySubjectOrActor(cmd.principalId).map { it.sid }
            identityRepo.revokeSessionsByIds(affectedSids)
        }
        return OpResult.Ok("principal:${cmd.principalId}:${cmd.status.wire}", subjectPrincipalId = cmd.principalId)
    }

    private fun createPendingLink(cmd: BusinessAdminCommand.CreatePendingIdentityLink): OpResult {
        val principal =
            identityRepo.lockPrincipalsForUpdate(listOf(cmd.principalId)).singleOrNull()
                ?: return OpResult.Fail(BusinessError.CONCEALED, "principal_not_found")
        if (principal.kind != "human" || principal.status == "REVOKED") {
            return OpResult.Fail(BusinessError.CONFLICT, "principal_ineligible_for_link")
        }
        val existing = identityRepo.findIdentityLinkByIssuerSubject(cmd.issuer.trim(), cmd.subject.trim())
        if (existing != null) {
            return OpResult.Fail(BusinessError.CONFLICT, "identity_link_already_claimed")
        }
        val row = identityRepo.insertIdentityLink(cmd.linkId, cmd.principalId, cmd.issuer.trim(), cmd.subject.trim(), "PENDING")
        return OpResult.Ok("identity_link:${row.id}", subjectPrincipalId = cmd.principalId)
    }

    private fun activateLink(cmd: BusinessAdminCommand.ActivateIdentityLink): OpResult {
        val link =
            identityRepo.findIdentityLinkForUpdate(cmd.linkId)
                ?: return OpResult.Fail(BusinessError.CONCEALED, "identity_link_not_found")
        if (link.status == "REVOKED") {
            return OpResult.Fail(BusinessError.CONFLICT, "revoked_link_cannot_be_reactivated")
        }
        if (cmd.sourceRevision < link.sourceRevision) {
            return OpResult.Fail(BusinessError.CONFLICT, "stale_source_revision")
        }
        identityRepo.lockPrincipalsForUpdate(listOf(link.principalId))
        identityRepo.activateIdentityLink(cmd.linkId, cmd.sourceRevision)
        return OpResult.Ok("identity_link:${cmd.linkId}:ACTIVE", subjectPrincipalId = link.principalId)
    }

    private fun revokeLink(cmd: BusinessAdminCommand.RevokeIdentityLink): OpResult {
        val link =
            identityRepo.findIdentityLinkForUpdate(cmd.linkId)
                ?: return OpResult.Fail(BusinessError.CONCEALED, "identity_link_not_found")
        if (cmd.sourceRevision < link.sourceRevision) {
            return OpResult.Fail(BusinessError.CONFLICT, "stale_source_revision")
        }
        identityRepo.lockPrincipalsForUpdate(listOf(link.principalId))
        identityRepo.revokeIdentityLink(cmd.linkId, cmd.sourceRevision, cmd.reason)
        return OpResult.Ok("identity_link:${cmd.linkId}:REVOKED", subjectPrincipalId = link.principalId)
    }

    private fun upsertMembership(cmd: BusinessAdminCommand.UpsertMembership): OpResult {
        val tenant =
            installationRepo.findTenant(cmd.tenantId)
                ?: return OpResult.Fail(BusinessError.CONCEALED, "tenant_not_found")
        if (tenant.status != "ACTIVE" && cmd.status.wire == "ACTIVE") {
            return OpResult.Fail(BusinessError.CONFLICT, "tenant_disabled")
        }
        identityRepo.lockPrincipalsForUpdate(listOf(cmd.principalId)).singleOrNull()
            ?: return OpResult.Fail(BusinessError.CONCEALED, "principal_not_found")
        val row =
            identityRepo.upsertMembership(
                cmd.membershipId,
                cmd.tenantId,
                cmd.principalId,
                cmd.status.wire,
                cmd.validity.validFrom,
                cmd.validity.validUntil,
            )
        return OpResult.Ok("membership:${row.id}", subjectPrincipalId = cmd.principalId)
    }

    private fun registerClient(cmd: BusinessAdminCommand.RegisterClient): OpResult {
        val row = identityRepo.insertClient(cmd.clientId, cmd.code.trim(), cmd.kind.wire)
        return OpResult.Ok("client:${row.id}")
    }

    private fun setClientEnabled(cmd: BusinessAdminCommand.SetClientEnabled): OpResult {
        identityRepo.findClient(cmd.clientId) ?: return OpResult.Fail(BusinessError.CONCEALED, "client_not_found")
        identityRepo.updateClientEnabled(cmd.clientId, cmd.enabled)
        if (!cmd.enabled) {
            val sids = identityRepo.listActiveSessionsByClient(cmd.clientId).map { it.sid }
            identityRepo.revokeSessionsByIds(sids)
        }
        return OpResult.Ok("client:${cmd.clientId}:enabled=${cmd.enabled}")
    }

    private fun upsertClientAdmission(cmd: BusinessAdminCommand.UpsertClientAdmission): OpResult {
        identityRepo.findClient(cmd.clientId) ?: return OpResult.Fail(BusinessError.CONCEALED, "client_not_found")
        identityRepo.lockPrincipalsForUpdate(listOf(cmd.principalId)).singleOrNull()
            ?: return OpResult.Fail(BusinessError.CONCEALED, "principal_not_found")
        val row = identityRepo.upsertClientAdmission(cmd.admissionId, cmd.clientId, cmd.principalId, cmd.audience.trim(), cmd.status.wire)
        return OpResult.Ok("client_admission:${row.id}", subjectPrincipalId = cmd.principalId)
    }

    private fun bindServiceClient(cmd: BusinessAdminCommand.BindServiceClient): OpResult {
        val client = identityRepo.findClient(cmd.clientId)
        val service = identityRepo.lockPrincipalsForUpdate(listOf(cmd.servicePrincipalId)).singleOrNull()
        val failure =
            when {
                client == null -> {
                    OpResult.Fail(BusinessError.CONCEALED, "client_not_found")
                }

                client.kind != "confidential" -> {
                    OpResult.Fail(BusinessError.CONFLICT, "service_client_must_be_confidential")
                }

                service == null -> {
                    OpResult.Fail(BusinessError.CONCEALED, "service_principal_not_found")
                }

                service.kind != "service" || service.status != "ACTIVE" -> {
                    OpResult.Fail(BusinessError.CONFLICT, "service_principal_ineligible")
                }

                else -> {
                    null
                }
            }
        if (failure != null) return failure
        identityRepo.bindServiceClient(cmd.clientId, cmd.servicePrincipalId)
        return OpResult.Ok("service_mapping:${cmd.clientId}", subjectPrincipalId = cmd.servicePrincipalId)
    }

    private fun upsertDatasourceBinding(cmd: BusinessAdminCommand.UpsertDatasourceBinding): OpResult {
        val row =
            identityRepo.upsertDatasourceBinding(
                cmd.bindingId,
                cmd.workspaceId,
                cmd.logicalName.trim(),
                cmd.physicalDatasourceName.trim(),
            )
        return OpResult.Ok("datasource_binding:${row.id}")
    }

    private fun createSession(
        cmd: BusinessAdminCommand.CreateSession,
        installation: BusinessInstallationRow,
        now: Instant,
    ): OpResult {
        val locked = identityRepo.lockPrincipalsForUpdate(listOfNotNull(cmd.subjectPrincipalId, cmd.actorPrincipalId)).associateBy { it.id }
        val failure = validateSessionRequest(cmd, locked, now)
        if (failure != null) return failure
        val row =
            identityRepo.insertSession(
                cmd.sid,
                cmd.clientId,
                cmd.subjectPrincipalId,
                cmd.actorPrincipalId,
                cmd.selectedAssignmentId,
                installation.restoreEpoch,
                cmd.expiresAt,
            )
        return OpResult.Ok("session:${row.sid}", subjectPrincipalId = cmd.subjectPrincipalId)
    }

    private fun validateSessionRequest(
        cmd: BusinessAdminCommand.CreateSession,
        locked: Map<UUID, co.datapipelines.auth.business.BusinessPrincipalRow>,
        now: Instant,
    ): OpResult.Fail? {
        val subject = locked[cmd.subjectPrincipalId]
        val actor = cmd.actorPrincipalId?.let { locked[it] }
        val subjectOk = subject != null && subject.kind == "human" && subject.status == "ACTIVE"
        val actorOk = cmd.actorPrincipalId == null || (actor != null && actor.kind == "human" && actor.status == "ACTIVE")
        return when {
            !cmd.expiresAt.isAfter(now) -> OpResult.Fail(BusinessError.INVALID_INPUT, "session_expiry_in_past")
            subject == null -> OpResult.Fail(BusinessError.CONCEALED, "subject_not_found")
            cmd.actorPrincipalId != null && actor == null -> OpResult.Fail(BusinessError.CONCEALED, "actor_not_found")
            !subjectOk || !actorOk -> OpResult.Fail(BusinessError.CONFLICT, "session_principal_ineligible")
            else -> null
        }
    }
}
