package co.datapipelines.application.registry

import co.datapipelines.application.business.BusinessRegistryAccess
import co.datapipelines.application.business.RegistryApprovalRequest
import co.datapipelines.application.registry.BusinessAuthRegistrySupport.Companion.ACTIVE
import co.datapipelines.application.registry.BusinessAuthRegistrySupport.Companion.DISABLED
import co.datapipelines.application.registry.BusinessAuthRegistrySupport.Companion.NS
import co.datapipelines.application.registry.BusinessAuthRegistrySupport.Companion.REVOKED
import co.datapipelines.application.registry.BusinessClientPlans.Companion.ALREADY_REVOKED
import co.datapipelines.application.registry.BusinessClientPlans.Companion.CLIENT_NOT_FOUND
import co.datapipelines.application.registry.BusinessClientPlans.Companion.conflict
import co.datapipelines.application.registry.BusinessClientPlans.Companion.notFound
import co.datapipelines.application.registry.BusinessClientPlans.Companion.pin
import co.datapipelines.application.registry.BusinessClientPlans.Companion.routeOnly
import co.datapipelines.application.registry.BusinessClientPlans.Companion.terminalOrStale
import co.datapipelines.auth.business.BusinessAdmissionScopeRow
import co.datapipelines.auth.business.BusinessClientAdmissionRow
import co.datapipelines.auth.business.BusinessClientRow
import co.datapipelines.auth.business.BusinessIdentityRepository
import co.datapipelines.auth.business.BusinessInstallationRepository
import co.datapipelines.auth.business.BusinessPrincipalRow
import co.datapipelines.auth.business.BusinessProviderRegistryRepository
import co.datapipelines.auth.business.BusinessReductionTarget
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.BusinessScopeKind
import co.datapipelines.authorization.ClosureScope
import co.datapipelines.authorization.ResolvedTargetScope
import co.datapipelines.authorization.WriteFenceTargets
import java.util.UUID

/** What an admission or tenant-binding plan needs to know about its command beyond its rows. */
internal class BusinessPlanContext(
    val ledger: BusinessRegistryLedger,
    val requestDigest: String,
    /** The digest an approval binds: the request without its approval id (R2-D8). */
    val changeDigest: String,
)

/**
 * The Business `admissions` and `tenant-bindings` commands (#1293 round 2, R2-D4, R2-D7, R2-D8). A change to the caller's
 * own access needs an approval another eligible person recorded for exactly this change. The engine checks authority
 * over the command's target before asking a locked plan.
 */
internal class BusinessAdmissionPlans(
    private val installationRepo: BusinessInstallationRepository,
    private val identityRepo: BusinessIdentityRepository,
    private val registryRepo: BusinessProviderRegistryRepository,
    private val access: BusinessRegistryAccess,
) {
    // ------------------------------------------------------------------ admissions

    fun createAdmission(
        cmd: AdmissionCreateCmd,
        context: BusinessPlanContext,
        locked: Boolean,
    ): RegistryPlan<BusinessClientAdmissionRow> {
        if (!locked) return routeOnly()
        val audience = cmd.audience.trim()
        val principal = identityRepo.lockPrincipalsForUpdate(listOf(cmd.principalId)).singleOrNull()
        val client = principal?.let { registryRepo.findClientForShare(cmd.clientId) }
        return when {
            principal == null -> {
                notFound("principal_not_found")
            }

            client == null -> {
                notFound(CLIENT_NOT_FOUND)
            }

            else -> {
                admissionRefusal(cmd, principal, client, audience, context) ?: admissionCreate(cmd.approvalId, client, principal, audience)
            }
        }
    }

    private fun admissionRefusal(
        cmd: AdmissionCreateCmd,
        principal: BusinessPrincipalRow,
        client: BusinessClientRow,
        audience: String,
        context: BusinessPlanContext,
    ): RegistryPlan.Refuse? =
        when {
            !client.enabled || client.state != ACTIVE -> conflict("client_inactive")
            !registryRepo.hasApprovedAudience(client.id, audience) -> conflict("audience_not_approved")
            principal.status != ACTIVE -> conflict("principal_inactive")
            client.kind == CONFIDENTIAL && principal.kind != SERVICE -> conflict("confidential_requires_service")
            client.kind != CONFIDENTIAL && principal.kind != HUMAN -> conflict("public_requires_human")
            identityRepo.findClientAdmission(client.id, principal.id, audience) != null -> conflict("admission_exists")
            else -> approvalRefusal(cmd.approvalId, principal.id == context.ledger.callerPrincipalId, BusinessScope.BUSINESS, context)
        }

    private fun admissionCreate(
        approvalId: UUID?,
        client: BusinessClientRow,
        principal: BusinessPrincipalRow,
        audience: String,
    ): RegistryPlan<BusinessClientAdmissionRow> =
        RegistryPlan.Write(closure = null) {
            approvalId?.let(access::consume)
            val created = identityRepo.upsertClientAdmission(UUID.randomUUID(), client.id, principal.id, audience, ACTIVE)
            admissionWritten(created)
        }

    fun updateAdmission(
        id: UUID,
        cmd: AdmissionUpdateCmd,
        context: BusinessPlanContext,
        locked: Boolean,
    ): RegistryPlan<BusinessClientAdmissionRow> {
        val hint = if (cmd.status == ACTIVE) findAdmission(id, locked = false) ?: return notFound(ADMISSION_NOT_FOUND) else null
        val parentsActive = hint?.let { admissionParentsActive(it, locked) } ?: true
        // The routing pass (locked = false) takes no row lock; only the pass under the anchor does (R5-D11).
        val row = (if (locked || hint == null) findAdmission(id, locked) else hint) ?: return notFound(ADMISSION_NOT_FOUND)
        if (hint != null && !hint.sameAuthority(row)) {
            return conflict(RegistryCommandEngine.LOCK_SET_DRIFT)
        }
        return updateAdmissionPlan(row, cmd, context, parentsActive)
    }

    private fun BusinessClientAdmissionRow.sameAuthority(other: BusinessClientAdmissionRow): Boolean =
        principalId == other.principalId && clientId == other.clientId && audience == other.audience

    private fun updateAdmissionPlan(
        row: BusinessClientAdmissionRow,
        cmd: AdmissionUpdateCmd,
        context: BusinessPlanContext,
        parentsActive: Boolean,
    ): RegistryPlan<BusinessClientAdmissionRow> {
        val restoring = row.status == DISABLED && cmd.status == ACTIVE
        val stale = terminalOrStale(row.status, row.revision, cmd.expectedRevision)
        return when {
            stale != null -> {
                stale
            }

            cmd.status == row.status -> {
                RegistryPlan.Unchanged(row)
            }

            restoring && !parentsActive -> {
                conflict("parent_inactive")
            }

            restoring -> {
                val self = row.principalId == context.ledger.callerPrincipalId
                approvalRefusal(cmd.approvalId, self, BusinessScope.BUSINESS, context)
                    ?: admissionStatusWrite(row, cmd.status, cmd.approvalId)
            }

            else -> {
                admissionStatusWrite(row, cmd.status, approvalId = null)
            }
        }
    }

    /** A disable closes the audience's fence. The last active admission on the client also ends the principal's sessions. */
    private fun admissionStatusWrite(
        row: BusinessClientAdmissionRow,
        status: String,
        approvalId: UUID?,
    ): RegistryPlan<BusinessClientAdmissionRow> {
        val authority = ClosureScope.Authority.clientAdmission(NS, row.clientId, row.principalId, row.audience)
        val closure = if (row.status == ACTIVE && status == DISABLED) BusinessClientPlans.businessClosure(authority) else null
        val restoring = row.status == DISABLED && status == ACTIVE
        val reopen =
            if (restoring) setOf(WriteFenceTargets.clientAdmission(NS, row.clientId, row.principalId, row.audience)) else emptySet()
        return RegistryPlan.Write(closure, reopen) {
            approvalId?.let(access::consume)
            val updated = requireNotNull(registryRepo.updateClientAdmissionStatus(row.id, status))
            if (status == DISABLED) identityRepo.endSessionsWithoutActiveAdmission(row.principalId, row.clientId)
            admissionWritten(updated)
        }
    }

    fun revokeAdmission(
        id: UUID,
        cmd: RevokeByRevisionCmd,
        locked: Boolean,
    ): RegistryPlan<BusinessClientAdmissionRow> {
        val row = findAdmission(id, locked) ?: return notFound(ADMISSION_NOT_FOUND)
        terminalOrStale(row.status, row.revision, cmd.expectedRevision, ALREADY_REVOKED)?.let { return it }
        val authority = ClosureScope.Authority.clientAdmission(NS, row.clientId, row.principalId, row.audience)
        val closure = if (row.status == ACTIVE) BusinessClientPlans.businessClosure(authority) else null
        return RegistryPlan.Write(closure) {
            val revoked = requireNotNull(registryRepo.updateClientAdmissionStatus(id, REVOKED))
            identityRepo.endSessionsWithoutActiveAdmission(row.principalId, row.clientId)
            admissionWritten(revoked)
        }
    }

    /** Under the anchor the parents are taken FOR SHARE before the row; the routing pass reads them unlocked (R5-D11). */
    private fun admissionParentsActive(
        row: BusinessClientAdmissionRow,
        locked: Boolean,
    ): Boolean {
        val principalActive =
            if (locked) {
                registryRepo.lockActivePrincipalForShare(row.principalId)
            } else {
                identityRepo.findPrincipal(row.principalId)?.status == ACTIVE
            }
        val client = if (locked) registryRepo.findClientForShare(row.clientId) else registryRepo.findClient(row.clientId)
        return principalActive && client != null && client.enabled && client.state == ACTIVE
    }

    private fun findAdmission(
        id: UUID,
        locked: Boolean,
    ): BusinessClientAdmissionRow? = if (locked) registryRepo.findClientAdmissionForUpdate(id) else registryRepo.findClientAdmissionById(id)

    private fun admissionWritten(row: BusinessClientAdmissionRow) =
        RegistryWrite(row, pin(BusinessReductionTarget.CLIENT_ADMISSION, row.id, row.status, row.revision))

    // ------------------------------------------------------------------ tenant bindings

    fun createTenantBinding(
        cmd: TenantBindingCreateCmd,
        scope: BusinessScope,
        context: BusinessPlanContext,
        locked: Boolean,
    ): RegistryPlan<BusinessAdmissionScopeRow> {
        if (!locked) return routeOnly()
        val admission = registryRepo.findClientAdmissionForShare(cmd.admissionId) ?: return notFound(ADMISSION_NOT_FOUND)
        val self = admission.principalId == context.ledger.callerPrincipalId
        val refusal = parentsRefusal(admission, scope) ?: approvalRefusal(cmd.approvalId, self, scope, context)
        return refusal ?: RegistryPlan.Write(closure = null) {
            cmd.approvalId?.let(access::consume)
            val created = registryRepo.insertAdmissionScope(UUID.randomUUID(), admission.id, scope.kind.wire, scope.tenantId, ACTIVE)
            scopeWritten(created)
        }
    }

    private fun parentsRefusal(
        admission: BusinessClientAdmissionRow,
        scope: BusinessScope,
    ): RegistryPlan.Refuse? {
        if (admission.status != ACTIVE) return conflict("admission_inactive")
        val tenantId = scope.tenantId ?: return null
        val tenant = installationRepo.findTenant(tenantId) ?: return notFound("tenant_not_found")
        val multiTenant = installationRepo.findInstallation()?.multiTenantEnabled == true
        return when {
            tenant.status != ACTIVE -> conflict("tenant_inactive")
            !tenant.isDefault && !multiTenant -> conflict("single_tenant_mode_active")
            else -> null
        }
    }

    fun updateTenantBinding(
        id: UUID,
        cmd: TenantBindingUpdateCmd,
        context: BusinessPlanContext,
        locked: Boolean,
    ): RegistryPlan<BusinessAdmissionScopeRow> {
        val hint = if (cmd.state == ACTIVE) findScope(id, locked = false) ?: return notFound(TENANT_BINDING_NOT_FOUND) else null
        if (locked) hint?.tenantId?.let(registryRepo::lockTenantForShare)
        val admission = hint?.let { parentAdmission(it.admissionId, locked) }
        // The routing pass (locked = false) takes no row lock; only the pass under the anchor does (R5-D11).
        val row = (if (locked || hint == null) findScope(id, locked) else hint) ?: return notFound(TENANT_BINDING_NOT_FOUND)
        if (hint != null && (hint.admissionId != row.admissionId || scopeOf(hint) != scopeOf(row))) {
            return conflict(RegistryCommandEngine.LOCK_SET_DRIFT)
        }
        return updateScopePlan(row, cmd, context, admission)
    }

    private fun updateScopePlan(
        row: BusinessAdmissionScopeRow,
        cmd: TenantBindingUpdateCmd,
        context: BusinessPlanContext,
        admission: BusinessClientAdmissionRow?,
    ): RegistryPlan<BusinessAdmissionScopeRow> {
        val stale = terminalOrStale(row.state, row.revision, cmd.expectedRevision)
        val restoring = row.state == DISABLED && cmd.state == ACTIVE
        return when {
            stale != null -> stale
            cmd.state == row.state -> RegistryPlan.Unchanged(row)
            restoring -> scopeRestoreRefusal(row, admission, cmd.approvalId, context) ?: scopeStateWrite(row, cmd.state, cmd.approvalId)
            else -> scopeStateWrite(row, cmd.state, approvalId = null)
        }
    }

    /** A restore meets the create's checks: an active admission, a usable tenant, and an approval on the caller's own (R2-D8). */
    private fun scopeRestoreRefusal(
        row: BusinessAdmissionScopeRow,
        admission: BusinessClientAdmissionRow?,
        approvalId: UUID?,
        context: BusinessPlanContext,
    ): RegistryPlan.Refuse? {
        if (admission == null) return conflict("admission_inactive")
        val scope = scopeOf(row)
        return parentsRefusal(admission, scope)
            ?: approvalRefusal(approvalId, admission.principalId == context.ledger.callerPrincipalId, scope, context)
    }

    private fun scopeStateWrite(
        row: BusinessAdmissionScopeRow,
        state: String,
        approvalId: UUID?,
    ): RegistryPlan<BusinessAdmissionScopeRow> {
        val closure = if (row.state == ACTIVE && state == DISABLED) scopeClosure(row) else null
        val restoring = row.state == DISABLED && state == ACTIVE
        val reopen = if (restoring) setOf(WriteFenceTargets.admissionScope(NS, row.admissionId, scopeOf(row))) else emptySet()
        return RegistryPlan.Write(closure, reopen) {
            approvalId?.let(access::consume)
            scopeWritten(requireNotNull(registryRepo.updateAdmissionScopeState(row.id, state)))
        }
    }

    fun revokeTenantBinding(
        id: UUID,
        cmd: RevokeByRevisionCmd,
        locked: Boolean,
    ): RegistryPlan<BusinessAdmissionScopeRow> {
        val row = findScope(id, locked) ?: return notFound(TENANT_BINDING_NOT_FOUND)
        terminalOrStale(row.state, row.revision, cmd.expectedRevision, ALREADY_REVOKED)?.let { return it }
        val closure = if (row.state == ACTIVE) scopeClosure(row) else null
        return RegistryPlan.Write(closure) { scopeWritten(requireNotNull(registryRepo.updateAdmissionScopeState(id, REVOKED))) }
    }

    private fun parentAdmission(
        id: UUID,
        locked: Boolean,
    ): BusinessClientAdmissionRow? = if (locked) registryRepo.findClientAdmissionForShare(id) else registryRepo.findClientAdmissionById(id)

    private fun findScope(
        id: UUID,
        locked: Boolean,
    ): BusinessAdmissionScopeRow? = if (locked) registryRepo.findAdmissionScopeForUpdate(id) else registryRepo.findAdmissionScope(id)

    private fun scopeClosure(row: BusinessAdmissionScopeRow): RegistryClosure {
        val scope = scopeOf(row)
        val target = scope.tenantId?.let { ResolvedTargetScope.Tenant(NS, it.toString()) } ?: ResolvedTargetScope.BusinessWide(NS)
        return RegistryClosure(ClosureScope.Authority.admissionScope(NS, row.admissionId, scope), target)
    }

    private fun scopeWritten(row: BusinessAdmissionScopeRow) =
        RegistryWrite(row, pin(BusinessReductionTarget.ADMISSION_SCOPE, row.id, row.state, row.revision))

    /**
     * An approval is decided only under the anchor lock, bound to the revision read there (R2-D8). The engine's unlocked
     * routing pass reads only a plan's closure and reopen set and re-plans every write under the lock, so it defers here.
     */
    private fun approvalRefusal(
        approvalId: UUID?,
        selfChange: Boolean,
        scope: BusinessScope,
        context: BusinessPlanContext,
    ): RegistryPlan.Refuse? {
        val anchorRevision = context.ledger.anchorRevision ?: return null
        val request =
            RegistryApprovalRequest(
                approvalId = approvalId,
                callerPrincipalId = context.ledger.callerPrincipalId,
                selfChange = selfChange,
                scope = scope,
                changeDigest = context.changeDigest,
                authorizationRevision = anchorRevision,
            )
        return access.approvalRefusal(request)?.let { RegistryPlan.Refuse(BusinessRegistryErrors.of(it)) }
    }

    companion object {
        const val ADMISSION_NOT_FOUND = "admission_not_found"
        const val TENANT_BINDING_NOT_FOUND = "tenant_binding_not_found"
        private const val CONFIDENTIAL = "confidential"
        private const val SERVICE = "service"
        private const val HUMAN = "human"

        fun scopeOf(row: BusinessAdmissionScopeRow): BusinessScope =
            if (row.scope == BusinessScopeKind.TENANT.wire) BusinessScope.tenant(requireNotNull(row.tenantId)) else BusinessScope.BUSINESS
    }
}
