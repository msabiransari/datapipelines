package co.datapipelines.application.registry

import co.datapipelines.application.registry.BusinessAuthRegistrySupport.Companion.ACTIVE
import co.datapipelines.application.registry.BusinessAuthRegistrySupport.Companion.DISABLED
import co.datapipelines.application.registry.BusinessAuthRegistrySupport.Companion.MAX_PAGE
import co.datapipelines.application.registry.BusinessAuthRegistrySupport.Companion.NS
import co.datapipelines.application.registry.BusinessAuthRegistrySupport.Companion.REVOKED
import co.datapipelines.application.transition.RegistryFenceCloseOutcome
import co.datapipelines.auth.BusinessBrowserPrincipal
import co.datapipelines.auth.business.BusinessAdmissionScopeRow
import co.datapipelines.auth.business.BusinessClientAdmissionRow
import co.datapipelines.auth.business.BusinessClientRow
import co.datapipelines.auth.business.BusinessIdentityRepository
import co.datapipelines.auth.business.BusinessInstallationRepository
import co.datapipelines.auth.business.BusinessPrincipalRow
import co.datapipelines.auth.business.BusinessProviderRegistryRepository
import co.datapipelines.authorization.AuthorityKind
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.BusinessScopeKind
import co.datapipelines.authorization.BusinessSeedPins
import co.datapipelines.authorization.WriteFenceTargets
import java.util.UUID

/**
 * Operations for Business `admissions` and `tenant-bindings` (`business_auth.client_admissions`
 * and `business_auth.client_admission_scopes`), delegated from [BusinessAuthRegistryService].
 */
internal class BusinessAuthRegistryAdmissionOps(
    private val installationRepo: BusinessInstallationRepository,
    private val identityRepo: BusinessIdentityRepository,
    private val registryRepo: BusinessProviderRegistryRepository,
    private val support: BusinessAuthRegistrySupport,
) {
    // ------------------------------------------------------------------ 4. admissions

    fun listAdmissions(
        limit: Int,
        offset: Int,
    ): RegistryCommandOutcome<List<BusinessClientAdmissionRow>> =
        support.readListGuarded { registryRepo.listClientAdmissions(limit.coerceIn(1, MAX_PAGE), offset.coerceAtLeast(0)) }

    fun getAdmission(id: UUID): RegistryCommandOutcome<BusinessClientAdmissionRow> =
        support.readGuarded { registryRepo.findClientAdmissionById(id) } ?: support.notFound("admission_not_found")

    fun createAdmission(
        caller: BusinessBrowserPrincipal,
        cmd: AdmissionCreateCmd,
    ): RegistryCommandOutcome<BusinessClientAdmissionRow> {
        val audience = cmd.audience.trim()
        if (audience.isEmpty()) return support.invalid("invalid_audience", "audience is required")
        return support.writeGuarded {
            val inst = support.lockEnabledInstallation() ?: return@writeGuarded support.unavailable("business_disabled")
            val reqDigest = support.digest("admission.create", cmd.clientId, cmd.principalId, audience)
            support.replayCheck(cmd.idempotencyKey, reqDigest) { registryRepo.findClientAdmissionById(it) }?.let { return@writeGuarded it }
            val client = registryRepo.findClientForShare(cmd.clientId) ?: return@writeGuarded support.notFound("client_not_found")
            val principal =
                identityRepo.lockPrincipalsForUpdate(listOf(cmd.principalId)).singleOrNull()
                    ?: return@writeGuarded support.notFound("principal_not_found")
            validateAdmissionCreate(caller, client, principal, audience)?.let { return@writeGuarded it }
            val created = identityRepo.upsertClientAdmission(UUID.randomUUID(), client.id, principal.id, audience, ACTIVE)
            val newRev = installationRepo.advanceRevision().authorizationRevision
            support.recordReceiptAndAudit(
                caller,
                cmd.idempotencyKey,
                "admission.create",
                reqDigest,
                created.id,
                created.revision,
                inst.authorizationRevision,
                newRev,
            )
            RegistryCommandOutcome.Applied(created)
        }
    }

    private fun validateAdmissionCreate(
        caller: BusinessBrowserPrincipal,
        client: BusinessClientRow,
        principal: BusinessPrincipalRow,
        audience: String,
    ): RegistryCommandOutcome.Rejected? =
        when {
            !client.enabled || client.state != ACTIVE -> {
                support.conflict("client_inactive", "Client must be active")
            }

            !registryRepo.hasApprovedAudience(client.id, audience) -> {
                support.conflict("audience_not_approved", "Audience not approved on client")
            }

            principal.status != ACTIVE -> {
                support.conflict("principal_inactive", "Principal must be active")
            }

            client.kind == "confidential" && principal.kind != "service" -> {
                support.conflict("confidential_requires_service", "Confidential client admits service principals only")
            }

            principal.kind == "service" && BusinessSeedPins.SERVICES_MANAGE_CODE !in caller.grantedPermissions -> {
                support.forbidden("services_manage_required", "Admitting a service principal requires services.manage")
            }

            client.kind != "confidential" && principal.kind != "human" -> {
                support.conflict("public_requires_human", "Public client admits human principals only")
            }

            identityRepo.findClientAdmission(client.id, principal.id, audience) != null -> {
                support.conflict("admission_exists", "Client admission already exists")
            }

            else -> {
                null
            }
        }

    fun updateAdmission(
        caller: BusinessBrowserPrincipal,
        id: UUID,
        cmd: AdmissionUpdateCmd,
    ): RegistryCommandOutcome<BusinessClientAdmissionRow> {
        if (cmd.expectedRevision < 1L) return support.invalid("invalid_revision", "expected_revision must be positive")
        if (cmd.status !in setOf(ACTIVE, DISABLED)) return support.invalid("invalid_status", "status must be ACTIVE or DISABLED")
        return support.writeGuarded {
            val existing = registryRepo.findClientAdmissionById(id) ?: return@writeGuarded support.notFound("admission_not_found")
            val admFence = setOf(WriteFenceTargets.clientAdmission(NS, existing.clientId, existing.principalId, existing.audience))
            support.fenceCoordinator?.lockFencesForUpdate(admFence)
            val inst = support.lockEnabledInstallation() ?: return@writeGuarded support.unavailable("business_disabled")
            val reqDigest = support.digest("admission.update", id, cmd.expectedRevision, cmd.status)
            support.replayCheck(cmd.idempotencyKey, reqDigest) { registryRepo.findClientAdmissionById(it) }?.let { return@writeGuarded it }
            val locked = registryRepo.findClientAdmissionForUpdate(id) ?: return@writeGuarded support.notFound("admission_not_found")
            validateAdmissionUpdate(caller, locked, cmd, admFence)?.let { return@writeGuarded it }
            val closeOutcome =
                if (locked.status == ACTIVE && cmd.status == DISABLED) {
                    support.closeBusinessFences(caller, "admission:$id", locked.revision, AuthorityKind.BINDING, id.toString(), admFence)
                } else {
                    null
                }
            if (closeOutcome is RegistryFenceCloseOutcome.Conflict) {
                return@writeGuarded support.conflict(closeOutcome.reason, "Fence close conflict")
            }
            val updated = requireNotNull(registryRepo.updateClientAdmissionStatus(id, cmd.status))
            if (cmd.status == DISABLED) identityRepo.endSessionsOfPrincipalOnClient(locked.principalId, locked.clientId)
            val newRev = installationRepo.advanceRevision().authorizationRevision
            val pendingId = (closeOutcome as? RegistryFenceCloseOutcome.PendingSettlement)?.transitionId
            support.recordReceiptAndAudit(
                caller,
                cmd.idempotencyKey,
                "admission.update",
                reqDigest,
                updated.id,
                updated.revision,
                inst.authorizationRevision,
                newRev,
                pendingId,
            )
            support.outcomeOf(updated, pendingId)
        }
    }

    private fun validateAdmissionUpdate(
        caller: BusinessBrowserPrincipal,
        locked: BusinessClientAdmissionRow,
        cmd: AdmissionUpdateCmd,
        admFence: Set<co.datapipelines.authorization.FenceTarget>,
    ): RegistryCommandOutcome.Rejected? {
        val principal = identityRepo.findPrincipal(locked.principalId)
        val stateError =
            when {
                principal?.kind == "service" && BusinessSeedPins.SERVICES_MANAGE_CODE !in caller.grantedPermissions -> {
                    support.forbidden("services_manage_required", "Managing a service admission requires services.manage")
                }

                locked.status == REVOKED -> {
                    support.conflict("admission_revoked_is_terminal", "Revoked admission cannot be changed")
                }

                locked.revision != cmd.expectedRevision -> {
                    support.conflict("revision_mismatch", "Revision mismatch")
                }

                else -> {
                    null
                }
            }
        if (stateError != null) return stateError
        return if (locked.status == DISABLED && cmd.status == ACTIVE) {
            validateAdmissionReactivation(locked, principal, admFence)
        } else {
            null
        }
    }

    private fun validateAdmissionReactivation(
        locked: BusinessClientAdmissionRow,
        principal: BusinessPrincipalRow?,
        admFence: Set<co.datapipelines.authorization.FenceTarget>,
    ): RegistryCommandOutcome.Rejected? {
        val client = registryRepo.findClientForShare(locked.clientId)
        val clientActive = client != null && client.enabled && client.state == ACTIVE
        val principalActive = principal != null && principal.status == ACTIVE
        return if (!clientActive || !principalActive) {
            support.conflict("parent_inactive", "Parent client and principal must be active")
        } else {
            support.reactivateFences(admFence)
        }
    }

    fun revokeAdmission(
        caller: BusinessBrowserPrincipal,
        id: UUID,
        cmd: RevokeByRevisionCmd,
    ): RegistryCommandOutcome<BusinessClientAdmissionRow> {
        if (cmd.expectedRevision < 1L || cmd.reason.isBlank()) {
            return support.invalid("invalid_revoke", "expected_revision and reason required")
        }
        return support.writeGuarded {
            val existing = registryRepo.findClientAdmissionById(id) ?: return@writeGuarded support.notFound("admission_not_found")
            val admFence = setOf(WriteFenceTargets.clientAdmission(NS, existing.clientId, existing.principalId, existing.audience))
            support.fenceCoordinator?.lockFencesForUpdate(admFence)
            val inst = support.lockEnabledInstallation() ?: return@writeGuarded support.unavailable("business_disabled")
            val reqDigest = support.digest("admission.revoke", id, cmd.expectedRevision, cmd.reason.trim())
            support.replayCheck(cmd.idempotencyKey, reqDigest) { registryRepo.findClientAdmissionById(it) }?.let { return@writeGuarded it }
            val locked = registryRepo.findClientAdmissionForUpdate(id) ?: return@writeGuarded support.notFound("admission_not_found")
            validateAdmissionRevoke(caller, locked, cmd.expectedRevision)?.let { return@writeGuarded it }
            val closeOutcome =
                support.closeBusinessFences(caller, "admission:$id", locked.revision, AuthorityKind.BINDING, id.toString(), admFence)
            if (closeOutcome is RegistryFenceCloseOutcome.Conflict) {
                return@writeGuarded support.conflict(closeOutcome.reason, "Fence close conflict")
            }
            val revoked = requireNotNull(registryRepo.updateClientAdmissionStatus(id, REVOKED))
            identityRepo.endSessionsOfPrincipalOnClient(locked.principalId, locked.clientId)
            val newRev = installationRepo.advanceRevision().authorizationRevision
            val pendingId = (closeOutcome as? RegistryFenceCloseOutcome.PendingSettlement)?.transitionId
            support.recordReceiptAndAudit(
                caller,
                cmd.idempotencyKey,
                "admission.revoke",
                reqDigest,
                revoked.id,
                revoked.revision,
                inst.authorizationRevision,
                newRev,
                pendingId,
            )
            support.outcomeOf(revoked, pendingId)
        }
    }

    private fun validateAdmissionRevoke(
        caller: BusinessBrowserPrincipal,
        locked: BusinessClientAdmissionRow,
        expectedRevision: Long,
    ): RegistryCommandOutcome.Rejected? {
        val principal = identityRepo.findPrincipal(locked.principalId)
        return when {
            principal?.kind == "service" && BusinessSeedPins.SERVICES_MANAGE_CODE !in caller.grantedPermissions -> {
                support.forbidden("services_manage_required", "Revoking a service admission requires services.manage")
            }

            locked.status == REVOKED -> {
                support.conflict("already_revoked", "Admission already revoked")
            }

            locked.revision != expectedRevision -> {
                support.conflict("revision_mismatch", "Revision mismatch")
            }

            else -> {
                null
            }
        }
    }

    // ------------------------------------------------------------------ 5. tenant-bindings

    fun listTenantBindings(
        admissionId: UUID?,
        limit: Int,
        offset: Int,
    ): RegistryCommandOutcome<List<BusinessAdmissionScopeRow>> =
        support.readListGuarded { registryRepo.listAdmissionScopes(admissionId, limit.coerceIn(1, MAX_PAGE), offset.coerceAtLeast(0)) }

    fun getTenantBinding(id: UUID): RegistryCommandOutcome<BusinessAdmissionScopeRow> =
        support.readGuarded { registryRepo.findAdmissionScope(id) } ?: support.notFound("tenant_binding_not_found")

    fun createTenantBinding(
        caller: BusinessBrowserPrincipal,
        cmd: TenantBindingCreateCmd,
    ): RegistryCommandOutcome<BusinessAdmissionScopeRow> {
        val scopeKind =
            runCatching { BusinessScopeKind.fromWire(cmd.scope.trim()) }.getOrNull()
                ?: return support.invalid("invalid_scope", "scope must be tenant or business")
        if ((scopeKind == BusinessScopeKind.TENANT) != (cmd.tenantId != null)) {
            return support.invalid("invalid_scope_tenant", "tenant_id is required iff scope is tenant")
        }
        if (!support.coversTargetScope(caller, scopeKind, cmd.tenantId)) {
            return support.forbidden("scope_not_covered", "Caller lacks authority over the target scope")
        }
        return support.writeGuarded {
            val inst = support.lockEnabledInstallation() ?: return@writeGuarded support.unavailable("business_disabled")
            val reqDigest = support.digest("tb.create", cmd.admissionId, scopeKind.wire, cmd.tenantId)
            support.replayCheck(cmd.idempotencyKey, reqDigest) { registryRepo.findAdmissionScope(it) }?.let { return@writeGuarded it }
            val admission =
                registryRepo.findClientAdmissionForShare(cmd.admissionId)
                    ?: return@writeGuarded support.notFound("admission_not_found")
            validateTenantBindingParents(admission, scopeKind, cmd.tenantId, inst.multiTenantEnabled)?.let { return@writeGuarded it }
            val created = registryRepo.insertAdmissionScope(UUID.randomUUID(), admission.id, scopeKind.wire, cmd.tenantId, ACTIVE)
            val newRev = installationRepo.advanceRevision().authorizationRevision
            support.recordReceiptAndAudit(
                caller,
                cmd.idempotencyKey,
                "tenant_binding.create",
                reqDigest,
                created.id,
                created.revision,
                inst.authorizationRevision,
                newRev,
            )
            RegistryCommandOutcome.Applied(created)
        }
    }

    private fun validateTenantBindingParents(
        admission: BusinessClientAdmissionRow,
        scopeKind: BusinessScopeKind,
        tenantId: UUID?,
        multiTenantEnabled: Boolean,
    ): RegistryCommandOutcome.Rejected? {
        if (admission.status != ACTIVE) return support.conflict("admission_inactive", "Admission must be active")
        if (scopeKind != BusinessScopeKind.TENANT) return null
        val tenant = installationRepo.findTenant(requireNotNull(tenantId)) ?: return support.notFound("tenant_not_found")
        return when {
            tenant.status != ACTIVE -> support.conflict("tenant_inactive", "Tenant must be active")
            !tenant.isDefault && !multiTenantEnabled -> support.conflict("single_tenant_mode_active", "Multi-tenant mode is disabled")
            else -> null
        }
    }

    fun updateTenantBinding(
        caller: BusinessBrowserPrincipal,
        id: UUID,
        cmd: TenantBindingUpdateCmd,
    ): RegistryCommandOutcome<BusinessAdmissionScopeRow> {
        if (cmd.expectedRevision < 1L) return support.invalid("invalid_revision", "expected_revision must be positive")
        if (cmd.state !in setOf(ACTIVE, DISABLED)) return support.invalid("invalid_state", "state must be ACTIVE or DISABLED")
        return support.writeGuarded {
            val existing = registryRepo.findAdmissionScope(id) ?: return@writeGuarded support.notFound("tenant_binding_not_found")
            val scopeFence = setOf(WriteFenceTargets.admissionScope(NS, existing.admissionId, scopeOf(existing)))
            support.fenceCoordinator?.lockFencesForUpdate(scopeFence)
            val inst = support.lockEnabledInstallation() ?: return@writeGuarded support.unavailable("business_disabled")
            val reqDigest = support.digest("tb.update", id, cmd.expectedRevision, cmd.state)
            support.replayCheck(cmd.idempotencyKey, reqDigest) { registryRepo.findAdmissionScope(it) }?.let { return@writeGuarded it }
            val locked = registryRepo.findAdmissionScopeForUpdate(id) ?: return@writeGuarded support.notFound("tenant_binding_not_found")
            validateTenantBindingUpdate(caller, locked, cmd, scopeFence)?.let { return@writeGuarded it }
            val closeOutcome =
                if (locked.state == ACTIVE && cmd.state == DISABLED) {
                    support.closeBusinessFences(
                        caller,
                        "tenant_binding:$id",
                        locked.revision,
                        AuthorityKind.BINDING,
                        id.toString(),
                        scopeFence,
                    )
                } else {
                    null
                }
            if (closeOutcome is RegistryFenceCloseOutcome.Conflict) {
                return@writeGuarded support.conflict(closeOutcome.reason, "Fence close conflict")
            }
            val updated = requireNotNull(registryRepo.updateAdmissionScopeState(id, cmd.state))
            val newRev = installationRepo.advanceRevision().authorizationRevision
            val pendingId = (closeOutcome as? RegistryFenceCloseOutcome.PendingSettlement)?.transitionId
            support.recordReceiptAndAudit(
                caller,
                cmd.idempotencyKey,
                "tenant_binding.update",
                reqDigest,
                updated.id,
                updated.revision,
                inst.authorizationRevision,
                newRev,
                pendingId,
            )
            support.outcomeOf(updated, pendingId)
        }
    }

    private fun validateTenantBindingUpdate(
        caller: BusinessBrowserPrincipal,
        locked: BusinessAdmissionScopeRow,
        cmd: TenantBindingUpdateCmd,
        scopeFence: Set<co.datapipelines.authorization.FenceTarget>,
    ): RegistryCommandOutcome.Rejected? {
        val targetKind = BusinessScopeKind.fromWire(locked.scope)
        val basicError =
            when {
                !support.coversTargetScope(caller, targetKind, locked.tenantId) -> {
                    support.forbidden("scope_not_covered", "Caller lacks authority over the target scope")
                }

                locked.state == REVOKED -> {
                    support.conflict("binding_revoked_is_terminal", "Revoked binding cannot be changed")
                }

                locked.revision != cmd.expectedRevision -> {
                    support.conflict("revision_mismatch", "Revision mismatch")
                }

                else -> {
                    null
                }
            }
        if (basicError != null) return basicError
        if (locked.state == DISABLED && cmd.state == ACTIVE) {
            val adm = registryRepo.findClientAdmissionForShare(locked.admissionId)
            if (adm == null || adm.status != ACTIVE) return support.conflict("admission_inactive", "Parent admission is inactive")
            return support.reactivateFences(scopeFence)
        }
        return null
    }

    fun revokeTenantBinding(
        caller: BusinessBrowserPrincipal,
        id: UUID,
        cmd: RevokeByRevisionCmd,
    ): RegistryCommandOutcome<BusinessAdmissionScopeRow> {
        if (cmd.expectedRevision < 1L || cmd.reason.isBlank()) {
            return support.invalid("invalid_revoke", "expected_revision and reason required")
        }
        return support.writeGuarded {
            val existing = registryRepo.findAdmissionScope(id) ?: return@writeGuarded support.notFound("tenant_binding_not_found")
            val scopeFence = setOf(WriteFenceTargets.admissionScope(NS, existing.admissionId, scopeOf(existing)))
            support.fenceCoordinator?.lockFencesForUpdate(scopeFence)
            val inst = support.lockEnabledInstallation() ?: return@writeGuarded support.unavailable("business_disabled")
            val reqDigest = support.digest("tb.revoke", id, cmd.expectedRevision, cmd.reason.trim())
            support.replayCheck(cmd.idempotencyKey, reqDigest) { registryRepo.findAdmissionScope(it) }?.let { return@writeGuarded it }
            val locked = registryRepo.findAdmissionScopeForUpdate(id) ?: return@writeGuarded support.notFound("tenant_binding_not_found")
            validateTenantBindingRevoke(caller, locked, cmd.expectedRevision)?.let { return@writeGuarded it }
            val closeOutcome =
                support.closeBusinessFences(caller, "tenant_binding:$id", locked.revision, AuthorityKind.BINDING, id.toString(), scopeFence)
            if (closeOutcome is RegistryFenceCloseOutcome.Conflict) {
                return@writeGuarded support.conflict(closeOutcome.reason, "Fence close conflict")
            }
            val revoked = requireNotNull(registryRepo.updateAdmissionScopeState(id, REVOKED))
            val newRev = installationRepo.advanceRevision().authorizationRevision
            val pendingId = (closeOutcome as? RegistryFenceCloseOutcome.PendingSettlement)?.transitionId
            support.recordReceiptAndAudit(
                caller,
                cmd.idempotencyKey,
                "tenant_binding.revoke",
                reqDigest,
                revoked.id,
                revoked.revision,
                inst.authorizationRevision,
                newRev,
                pendingId,
            )
            support.outcomeOf(revoked, pendingId)
        }
    }

    private fun validateTenantBindingRevoke(
        caller: BusinessBrowserPrincipal,
        locked: BusinessAdmissionScopeRow,
        expectedRevision: Long,
    ): RegistryCommandOutcome.Rejected? =
        when {
            !support.coversTargetScope(caller, BusinessScopeKind.fromWire(locked.scope), locked.tenantId) -> {
                support.forbidden("scope_not_covered", "Caller lacks authority over the target scope")
            }

            locked.state == REVOKED -> {
                support.conflict("already_revoked", "Tenant binding already revoked")
            }

            locked.revision != expectedRevision -> {
                support.conflict("revision_mismatch", "Revision mismatch")
            }

            else -> {
                null
            }
        }

    private fun scopeOf(row: BusinessAdmissionScopeRow): BusinessScope =
        if (row.scope == "tenant") BusinessScope.tenant(requireNotNull(row.tenantId)) else BusinessScope.BUSINESS
}
