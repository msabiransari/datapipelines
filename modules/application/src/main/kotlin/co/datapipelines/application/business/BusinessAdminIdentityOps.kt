package co.datapipelines.application.business

import co.datapipelines.application.business.BusinessAdminPolicy.interval
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.DirectoryReservationCommand
import co.datapipelines.auth.DirectoryReservationOutcome
import co.datapipelines.auth.LoginSide
import co.datapipelines.auth.ReservationIntentKind
import co.datapipelines.auth.SharedLoginDirectoryPort
import co.datapipelines.auth.business.BusinessAssignmentUsabilityRow
import co.datapipelines.auth.business.BusinessDomainReceiptVerifier
import co.datapipelines.auth.business.BusinessIdentityLinkRow
import co.datapipelines.auth.business.BusinessPrincipalRow
import co.datapipelines.auth.business.BusinessReductionTarget
import co.datapipelines.auth.business.BusinessTenantRow
import co.datapipelines.auth.business.DomainReceiptVerificationResult
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessClientAdmissionStatus
import co.datapipelines.authorization.BusinessDomainOccupancy
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.BusinessMembershipStatus
import co.datapipelines.authorization.BusinessPrincipalKind
import co.datapipelines.authorization.BusinessPrincipalStatus
import co.datapipelines.authorization.BusinessTenantStatus
import co.datapipelines.authorization.DomainOccupancyEvidence
import co.datapipelines.authorization.SharedLoginDirectoryReasons
import co.datapipelines.authorization.WriteFenceTargets
import java.util.UUID

/**
 * Tenants, principals, identity links, memberships, clients, service bindings and sessions (#1292, #1337).
 * Each operation checks the locked rows and returns the change it would make; nothing is written before the
 * caller runs that change.
 */
internal class BusinessAdminIdentityOps(
    private val repos: BusinessRepositories,
    private val domainOccupancy: BusinessDomainOccupancy,
    private val sharedLoginDirectory: SharedLoginDirectoryPort? = null,
    private val providerRepository: AuthProviderRepository? = null,
    private val receiptVerifier: BusinessDomainReceiptVerifier = BusinessDomainReceiptVerifier.FAIL_CLOSED,
) {
    private val installationRepo = repos.installation
    private val identityRepo = repos.identity
    private val grantRepo = repos.grants

    fun handle(facts: CommandFacts): OpResult? = tenantOrPrincipal(facts) ?: clientOrSession(facts)

    private fun tenantOrPrincipal(facts: CommandFacts): OpResult? =
        when (val command = facts.attempt.command) {
            is BusinessAdminCommand.CreateTenant -> createTenant(command, facts)
            is BusinessAdminCommand.SetTenantStatus -> setTenantStatus(command, facts)
            is BusinessAdminCommand.SetMultiTenantMode -> setMultiTenantMode(command)
            is BusinessAdminCommand.CreatePrincipal -> createPrincipal(command, facts)
            is BusinessAdminCommand.SetPrincipalStatus -> setPrincipalStatus(command, facts)
            is BusinessAdminCommand.CreatePendingIdentityLink -> createPendingLink(command, facts)
            is BusinessAdminCommand.ActivateIdentityLink -> activateLink(command, facts)
            is BusinessAdminCommand.RevokeIdentityLink -> revokeLink(command, facts)
            is BusinessAdminCommand.UpsertMembership -> upsertMembership(command, facts)
            else -> null
        }

    private fun clientOrSession(facts: CommandFacts): OpResult? =
        when (val command = facts.attempt.command) {
            is BusinessAdminCommand.RegisterClient -> registerClient(command)
            is BusinessAdminCommand.SetClientEnabled -> setClientEnabled(command)
            is BusinessAdminCommand.UpsertClientAdmission -> upsertClientAdmission(command, facts)
            is BusinessAdminCommand.BindServiceClient -> bindServiceClient(command, facts)
            is BusinessAdminCommand.UpsertDatasourceBinding -> upsertDatasourceBinding(command)
            is BusinessAdminCommand.CreateSession -> createSession(command, facts)
            else -> null
        }

    private fun createTenant(
        cmd: BusinessAdminCommand.CreateTenant,
        facts: CommandFacts,
    ): OpResult {
        if (!facts.installation.multiTenantEnabled) return conflict(SINGLE_TENANT)
        return OpResult.Ok("tenant:${cmd.tenantId}") {
            installationRepo.insertTenant(cmd.tenantId, cmd.code.trim(), cmd.displayName.trim())
        }
    }

    private fun setTenantStatus(
        cmd: BusinessAdminCommand.SetTenantStatus,
        facts: CommandFacts,
    ): OpResult {
        val tenant = installationRepo.findTenant(cmd.tenantId) ?: return concealed("tenant_not_found")
        val disabling = cmd.status == BusinessTenantStatus.DISABLED
        return when {
            tenant.isDefault && disabling -> {
                conflict("default_tenant_cannot_be_disabled")
            }

            !disabling && !isUsableMode(tenant, facts) -> {
                conflict(SINGLE_TENANT)
            }

            else -> {
                OpResult.Ok("tenant:${cmd.tenantId}:${cmd.status.wire}") {
                    installationRepo.updateTenantStatus(cmd.tenantId, cmd.status.wire)
                    if (disabling) identityRepo.endSessionsInTenant(cmd.tenantId)
                }
            }
        }
    }

    /** In single-tenant mode only the default tenant takes new access. */
    private fun isUsableMode(
        tenant: BusinessTenantRow,
        facts: CommandFacts,
    ): Boolean = tenant.isDefault || facts.installation.multiTenantEnabled

    private fun setMultiTenantMode(cmd: BusinessAdminCommand.SetMultiTenantMode): OpResult {
        val refusal = if (cmd.enabled) null else singleTenantRefusal()
        return refusal ?: OpResult.Ok("mode:multi_tenant=${cmd.enabled}", multiTenantEnabled = cmd.enabled)
    }

    private fun singleTenantRefusal(): OpResult.Fail? {
        val hasAccess =
            identityRepo.countActiveMembershipsInNonDefaultTenants() > 0L || grantRepo.countActiveAssignmentsInNonDefaultTenants() > 0L
        if (hasAccess) return conflict("non_default_tenants_have_active_access")
        val others = installationRepo.listNonDefaultTenants().map { it.id }.toSet()
        if (others.isEmpty()) return null
        return when (val occupancy = domainOccupancy.checkNonDefaultTenants(others)) {
            DomainOccupancyEvidence.Empty -> null
            is DomainOccupancyEvidence.Occupied -> conflict("non_default_tenants_occupied")
            is DomainOccupancyEvidence.Unavailable -> OpResult.Fail(BusinessError.IMPAIRED, occupancy.reason)
        }
    }

    private fun createPrincipal(
        cmd: BusinessAdminCommand.CreatePrincipal,
        facts: CommandFacts,
    ): OpResult {
        val ownerId = cmd.ownerPrincipalId
        val failure =
            when (cmd.kind) {
                BusinessPrincipalKind.HUMAN -> {
                    if (ownerId == null) null else OpResult.Fail(BusinessError.INVALID_INPUT, "human_owner_forbidden")
                }

                BusinessPrincipalKind.SERVICE -> {
                    when {
                        ownerId == null -> OpResult.Fail(BusinessError.INVALID_INPUT, "service_owner_required")
                        facts.principals[ownerId] == null -> concealed("service_owner_not_found")
                        !facts.isActiveHuman(ownerId) -> conflict("service_owner_inactive_or_non_human")
                        else -> null
                    }
                }
            }
        return failure ?: OpResult.Ok("principal:${cmd.principalId}", subjectPrincipalId = cmd.principalId) {
            identityRepo.insertPrincipal(cmd.principalId, cmd.kind.wire, ownerId)
        }
    }

    private fun setPrincipalStatus(
        cmd: BusinessAdminCommand.SetPrincipalStatus,
        facts: CommandFacts,
    ): OpResult {
        val principal = facts.principals[cmd.principalId] ?: return concealed(PRINCIPAL_NOT_FOUND)
        val ending = cmd.status != BusinessPrincipalStatus.ACTIVE
        return when {
            principal.status == REVOKED && cmd.status != BusinessPrincipalStatus.REVOKED -> {
                conflict("revoked_principal_is_terminal")
            }

            ending && principal.status == cmd.status.wire -> {
                conflict(ALREADY_APPLIED)
            }

            ending && endsLastAdministrator(principal, facts) -> {
                conflict("last_admin_required")
            }

            else -> {
                val reactivating = principal.status == DISABLED && cmd.status == BusinessPrincipalStatus.ACTIVE
                OpResult.Ok(
                    "principal:${principal.id}:${cmd.status.wire}",
                    subjectPrincipalId = principal.id,
                    reductionRow = if (ending) BusinessReductionTarget.PRINCIPAL to principal.id else null,
                    reactivateFences =
                        if (reactivating) {
                            setOf(WriteFenceTargets.principal(BusinessReductions.BUSINESS_NAMESPACE, principal.id.toString()))
                        } else {
                            emptySet()
                        },
                ) {
                    val syncStatus: () -> Unit = {
                        identityRepo.updatePrincipalStatus(principal.id, cmd.status.wire)
                        if (ending) identityRepo.endSessionsOfPrincipal(principal.id)
                    }
                    val dir = sharedLoginDirectory
                    if (dir != null && principal.kind == "human" && cmd.status != BusinessPrincipalStatus.REVOKED) {
                        val outcome =
                            dir.execute(
                                DirectoryReservationCommand(
                                    intentKind = ReservationIntentKind.BUSINESS_PRINCIPAL_STATE_CHANGE,
                                    correlationId = facts.attempt.proof.correlationId,
                                    actorSide = "business",
                                    actorId = facts.attempt.proof.callerPrincipalId.toString(),
                                    side = LoginSide.BUSINESS,
                                    localAccountId = principal.id,
                                    desiredActive = (cmd.status == BusinessPrincipalStatus.ACTIVE),
                                ) { syncStatus() },
                            )
                        if (outcome !is DirectoryReservationOutcome.Owned) {
                            error("Shared directory principal status synchronization failed: $outcome")
                        }
                    } else {
                        syncStatus()
                    }
                }
            }
        }
    }

    private fun endsLastAdministrator(
        principal: BusinessPrincipalRow,
        facts: CommandFacts,
    ): Boolean {
        val (held, others) = grantRepo.listBuiltInAssignments().partition { it.principalId == principal.id }
        return held.isNotEmpty() && !BusinessAdminPolicy.survivesAllKnownBoundaries(others.map { it.interval() }, facts.now)
    }

    /**
     * #1337 §A.2: `CreatePendingIdentityLink` records an authorized, non-authenticating target intent
     * in `business_auth.identity_link_intents` only. Raw fields never occupy a proved credential in
     * `public.auth_identity_bindings` or activate a link.
     */
    private fun createPendingLink(
        cmd: BusinessAdminCommand.CreatePendingIdentityLink,
        facts: CommandFacts,
    ): OpResult {
        val principal = facts.principals[cmd.principalId] ?: return concealed(PRINCIPAL_NOT_FOUND)
        return when {
            principal.kind != "human" || principal.status == REVOKED -> {
                conflict("principal_ineligible_for_link")
            }

            else -> {
                OpResult.Ok("identity_link_intent:${cmd.linkId}", subjectPrincipalId = principal.id) {
                    identityRepo.insertIdentityLinkIntent(
                        id = cmd.linkId,
                        principalId = principal.id,
                        issuer = cmd.issuer.trim(),
                        subject = cmd.subject.trim(),
                        sourceRevision = cmd.sourceRevision,
                    )
                }
            }
        }
    }

    /**
     * #1337 §A.2: activates a bound Business link only when backed by a staged, confirmed #1254/#1300
     * enrollment attempt whose committed receipt and provider/namespace pins re-verify live. Refuses
     * raw pending intents, unconfirmed attempts, changed pins or missing production verifiers BEFORE
     * consuming approval or creating any effect.
     */
    private fun activateLink(
        cmd: BusinessAdminCommand.ActivateIdentityLink,
        facts: CommandFacts,
    ): OpResult {
        val link = facts.link
        if (link == null) {
            val rawIntent = identityRepo.findIdentityLinkIntent(cmd.linkId)
            return if (rawIntent != null) {
                conflict(SharedLoginDirectoryReasons.RAW_LINK_INTENT_UNVERIFIED)
            } else {
                concealed("identity_link_not_found")
            }
        }
        val basicRefusal = basicLinkActivationRefusal(cmd, link, facts)
        if (basicRefusal != null) return basicRefusal
        val attempt = identityRepo.findIdentityLinkAttemptByLinkIdForUpdate(link.id)
            ?: return conflict(SharedLoginDirectoryReasons.RAW_LINK_INTENT_UNVERIFIED)
        val attemptRefusal = verifyStagedAttemptForActivation(link, attempt)
        if (attemptRefusal != null) return attemptRefusal
        val dir = sharedLoginDirectory ?: return OpResult.Fail(BusinessError.IMPAIRED, SharedLoginDirectoryReasons.DIRECTORY_UNAVAILABLE)
        return OpResult.Ok("identity_link:${link.id}:ACTIVE", subjectPrincipalId = link.principalId) {
            val outcome =
                dir.execute(
                    DirectoryReservationCommand(
                        intentKind = ReservationIntentKind.BUSINESS_ENROLLMENT_ACTIVATE,
                        intentId = attempt.attemptId,
                        correlationId = facts.attempt.proof.correlationId,
                        actorSide = "business",
                        actorId = facts.attempt.proof.callerPrincipalId.toString(),
                        side = LoginSide.BUSINESS,
                        localAccountId = link.principalId,
                        targetBindingId = attempt.authBindingId,
                        targetIdentityId = attempt.authIdentityId,
                        expectedGeneration = attempt.generation,
                    ) {
                        identityRepo.activateIdentityLink(link.id, cmd.sourceRevision)
                        identityRepo.activateIdentityLinkAttempt(attempt.attemptId)
                    },
                )
            if (outcome !is DirectoryReservationOutcome.Owned) {
                error("Shared directory link activation failed: $outcome")
            }
        }
    }

    private fun basicLinkActivationRefusal(
        cmd: BusinessAdminCommand.ActivateIdentityLink,
        link: BusinessIdentityLinkRow,
        facts: CommandFacts,
    ): OpResult.Fail? =
        when {
            link.status == REVOKED -> conflict("revoked_link_cannot_be_reactivated")
            cmd.sourceRevision < link.sourceRevision -> conflict(STALE_SOURCE)
            link.status == ACTIVE -> conflict("identity_link_already_active")
            link.status == "QUARANTINED" -> conflict(SharedLoginDirectoryReasons.BINDING_QUARANTINED)
            !facts.isActiveHuman(link.principalId) -> conflict("principal_ineligible_for_link")
            else -> null
        }

    private fun verifyStagedAttemptForActivation(
        link: BusinessIdentityLinkRow,
        attempt: co.datapipelines.auth.business.BusinessIdentityLinkAttemptRow,
    ): OpResult.Fail? {
        val receiptId = attempt.domainReceiptId
        val repo = providerRepository
        val provider = repo?.findProviderByIdForShare(attempt.providerId)
        val ns = provider?.let { repo.findProviderNamespace(it.id, it.revision) }
        val pinsIntact =
            provider != null &&
                provider.isActive &&
                provider.revision == attempt.providerRevision &&
                ns != null &&
                ns.isVerified &&
                ns.namespaceValue == link.issuer &&
                link.authBindingId == attempt.authBindingId
        return when {
            attempt.state != "CONFIRMED" || receiptId.isNullOrBlank() -> {
                conflict(SharedLoginDirectoryReasons.DOMAIN_RECEIPT_UNCONFIRMED)
            }

            !pinsIntact -> {
                conflict("provider_pin_mismatch")
            }

            else -> {
                when (val checked = receiptVerifier.verifyCommittedReceipt(attempt, receiptId)) {
                    DomainReceiptVerificationResult.Confirmed -> null
                    is DomainReceiptVerificationResult.Refused -> conflict(checked.reasonCode)
                }
            }
        }
    }

    private fun revokeLink(
        cmd: BusinessAdminCommand.RevokeIdentityLink,
        facts: CommandFacts,
    ): OpResult {
        val link = facts.link ?: return concealed("identity_link_not_found")
        return when {
            cmd.sourceRevision < link.sourceRevision -> {
                conflict(STALE_SOURCE)
            }

            link.status == REVOKED -> {
                conflict(ALREADY_APPLIED)
            }

            else -> {
                OpResult.Ok(
                    "identity_link:${link.id}:REVOKED",
                    subjectPrincipalId = link.principalId,
                    reductionRow = BusinessReductionTarget.IDENTITY_LINK to link.id,
                ) {
                    val revokeLocal: () -> Unit = {
                        identityRepo.revokeIdentityLink(link.id, cmd.sourceRevision, cmd.reason.trim())
                        identityRepo.endSessionsOfPrincipal(link.principalId)
                    }
                    val dir = sharedLoginDirectory
                    val bindingId = link.authBindingId
                    if (dir != null && bindingId != null) {
                        val outcome =
                            dir.execute(
                                DirectoryReservationCommand(
                                    intentKind = ReservationIntentKind.BUSINESS_LINK_REVOKE,
                                    correlationId = facts.attempt.proof.correlationId,
                                    actorSide = "business",
                                    actorId = facts.attempt.proof.callerPrincipalId.toString(),
                                    side = LoginSide.BUSINESS,
                                    localAccountId = link.principalId,
                                    targetBindingId = bindingId,
                                ) { revokeLocal() },
                            )
                        if (outcome !is DirectoryReservationOutcome.Owned) {
                            error("Shared directory link revocation failed: $outcome")
                        }
                    } else {
                        revokeLocal()
                    }
                }
            }
        }
    }

    private fun upsertMembership(
        cmd: BusinessAdminCommand.UpsertMembership,
        facts: CommandFacts,
    ): OpResult {
        val tenant = installationRepo.findTenant(cmd.tenantId) ?: return concealed("tenant_not_found")
        if (facts.principals[cmd.principalId] == null) return concealed(PRINCIPAL_NOT_FOUND)
        val existing = identityRepo.findMembership(cmd.tenantId, cmd.principalId)
        val ending = cmd.status != BusinessMembershipStatus.ACTIVE
        val failure =
            if (ending) {
                when (existing?.status) {
                    null -> concealed("membership_not_found")
                    cmd.status.wire -> conflict(ALREADY_APPLIED)
                    else -> null
                }
            } else {
                newTenantAccessRefusal(tenant, facts)
            }
        val membershipId = existing?.id ?: cmd.membershipId
        val reactivating = existing?.status == DISABLED && cmd.status == BusinessMembershipStatus.ACTIVE
        return failure ?: OpResult.Ok(
            "membership:$membershipId:${cmd.status.wire}",
            subjectPrincipalId = cmd.principalId,
            reductionRow = if (ending) BusinessReductionTarget.MEMBERSHIP to membershipId else null,
            reactivateFences =
                if (reactivating) {
                    setOf(WriteFenceTargets.membership(BusinessReductions.BUSINESS_NAMESPACE, cmd.principalId, cmd.tenantId))
                } else {
                    emptySet()
                },
        ) {
            identityRepo.upsertMembership(
                membershipId,
                cmd.tenantId,
                cmd.principalId,
                cmd.status.wire,
                cmd.validity.validFrom,
                cmd.validity.validUntil,
            )
            if (ending) identityRepo.endSessionsOfPrincipalInTenant(cmd.principalId, cmd.tenantId)
        }
    }

    /** Why [tenant] takes no new membership or grant now; null when it does. */
    fun newTenantAccessRefusal(
        tenant: BusinessTenantRow,
        facts: CommandFacts,
    ): OpResult.Fail? =
        when {
            !isUsableMode(tenant, facts) -> conflict(SINGLE_TENANT)
            tenant.status != ACTIVE -> conflict("tenant_disabled")
            else -> null
        }

    private fun registerClient(cmd: BusinessAdminCommand.RegisterClient): OpResult =
        OpResult.Ok("client:${cmd.clientId}") {
            identityRepo.insertClient(cmd.clientId, cmd.code.trim(), cmd.kind.wire, cmd.enabled)
        }

    private fun setClientEnabled(cmd: BusinessAdminCommand.SetClientEnabled): OpResult {
        val client = identityRepo.findClient(cmd.clientId) ?: return concealed(CLIENT_NOT_FOUND)
        if (client.state == REVOKED && cmd.enabled) return conflict("revoked_client_is_terminal")
        if (!cmd.enabled && !client.enabled) return conflict(ALREADY_APPLIED)
        val reactivating = !client.enabled && cmd.enabled
        return OpResult.Ok(
            "client:${client.id}:${if (cmd.enabled) "ENABLED" else "DISABLED"}",
            reductionRow = if (cmd.enabled) null else BusinessReductionTarget.CLIENT to client.id,
            reactivateFences =
                if (reactivating) {
                    setOf(WriteFenceTargets.client(BusinessReductions.BUSINESS_NAMESPACE, client.id.toString()))
                } else {
                    emptySet()
                },
        ) {
            identityRepo.updateClientEnabled(client.id, cmd.enabled)
            if (!cmd.enabled) identityRepo.endSessionsOfClient(client.id)
        }
    }

    private fun upsertClientAdmission(
        cmd: BusinessAdminCommand.UpsertClientAdmission,
        facts: CommandFacts,
    ): OpResult {
        val audience = cmd.audience.trim()
        val existing = identityRepo.findClientAdmission(cmd.clientId, cmd.principalId, audience)
        val ending = cmd.status != BusinessClientAdmissionStatus.ACTIVE
        val failure = validateClientAdmissionUpsert(cmd, facts, existing, ending)
        val admissionId = existing?.id ?: cmd.admissionId
        val reactivateFences = clientAdmissionReactivationTargets(cmd, existing, audience)
        return failure ?: OpResult.Ok(
            "client_admission:$admissionId:${cmd.status.wire}",
            subjectPrincipalId = cmd.principalId,
            reductionRow = if (ending) BusinessReductionTarget.CLIENT_ADMISSION to admissionId else null,
            reactivateFences = reactivateFences,
        ) {
            identityRepo.upsertClientAdmission(admissionId, cmd.clientId, cmd.principalId, audience, cmd.status.wire)
            if (ending) identityRepo.endSessionsWithoutActiveAdmission(cmd.principalId, cmd.clientId)
        }
    }

    private fun validateClientAdmissionUpsert(
        cmd: BusinessAdminCommand.UpsertClientAdmission,
        facts: CommandFacts,
        existing: co.datapipelines.auth.business.BusinessClientAdmissionRow?,
        ending: Boolean,
    ): OpResult? =
        when {
            identityRepo.findClient(cmd.clientId) == null -> {
                concealed(CLIENT_NOT_FOUND)
            }

            facts.principals[cmd.principalId] == null -> {
                concealed(PRINCIPAL_NOT_FOUND)
            }

            existing?.status == REVOKED && cmd.status != BusinessClientAdmissionStatus.REVOKED -> {
                conflict("revoked_client_admission_is_terminal")
            }

            ending && existing == null -> {
                concealed("client_admission_not_found")
            }

            ending && existing?.status == cmd.status.wire -> {
                conflict(ALREADY_APPLIED)
            }

            else -> {
                null
            }
        }

    private fun clientAdmissionReactivationTargets(
        cmd: BusinessAdminCommand.UpsertClientAdmission,
        existing: co.datapipelines.auth.business.BusinessClientAdmissionRow?,
        audience: String,
    ) = if (existing?.status == DISABLED && cmd.status == BusinessClientAdmissionStatus.ACTIVE) {
        setOf(WriteFenceTargets.clientAdmission(BusinessReductions.BUSINESS_NAMESPACE, cmd.clientId, cmd.principalId, audience))
    } else {
        emptySet()
    }

    private fun bindServiceClient(
        cmd: BusinessAdminCommand.BindServiceClient,
        facts: CommandFacts,
    ): OpResult {
        val client = identityRepo.findClient(cmd.clientId)
        val service = facts.principals[cmd.servicePrincipalId]
        val failure =
            when {
                client == null -> concealed(CLIENT_NOT_FOUND)
                client.kind != "confidential" -> conflict("service_client_must_be_confidential")
                service == null -> concealed("service_principal_not_found")
                service.kind != "service" || !facts.isActivePrincipal(service.id) -> conflict("service_principal_ineligible")
                else -> null
            }
        return failure ?: OpResult.Ok("service_mapping:${cmd.clientId}", subjectPrincipalId = cmd.servicePrincipalId) {
            identityRepo.bindServiceClient(cmd.clientId, cmd.servicePrincipalId)
        }
    }

    private fun upsertDatasourceBinding(cmd: BusinessAdminCommand.UpsertDatasourceBinding): OpResult =
        OpResult.Ok("datasource_binding:${cmd.workspaceId}:${cmd.logicalName.trim()}") {
            identityRepo.upsertDatasourceBinding(
                cmd.bindingId,
                cmd.workspaceId,
                cmd.logicalName.trim(),
                cmd.physicalDatasourceName.trim(),
                if (cmd.active) ACTIVE else "DISABLED",
            )
        }

    private fun createSession(
        cmd: BusinessAdminCommand.CreateSession,
        facts: CommandFacts,
    ): OpResult {
        val failure =
            sessionPrincipalRefusal(cmd, facts)
                ?: sessionClientRefusal(cmd)
                ?: cmd.selectedAssignmentId?.let { sessionAssignmentRefusal(it, cmd.subjectPrincipalId) }
        return failure ?: OpResult.Ok("session:${cmd.sid}", subjectPrincipalId = cmd.subjectPrincipalId) {
            identityRepo.insertSession(
                cmd.sid,
                cmd.clientId,
                cmd.subjectPrincipalId,
                cmd.actorPrincipalId,
                cmd.selectedAssignmentId,
                facts.installation.restoreEpoch,
                cmd.expiresAt,
            )
        }
    }

    private fun sessionPrincipalRefusal(
        cmd: BusinessAdminCommand.CreateSession,
        facts: CommandFacts,
    ): OpResult.Fail? {
        val actorId = cmd.actorPrincipalId
        return when {
            !cmd.expiresAt.isAfter(facts.now) -> OpResult.Fail(BusinessError.INVALID_INPUT, "session_expiry_in_past")
            actorId == cmd.subjectPrincipalId -> OpResult.Fail(BusinessError.INVALID_INPUT, "session_actor_is_subject")
            facts.principals[cmd.subjectPrincipalId] == null -> concealed("subject_not_found")
            actorId != null && facts.principals[actorId] == null -> concealed("actor_not_found")
            !facts.isActiveHuman(cmd.subjectPrincipalId) -> conflict(SESSION_INELIGIBLE)
            actorId != null && !facts.isActiveHuman(actorId) -> conflict(SESSION_INELIGIBLE)
            else -> null
        }
    }

    private fun sessionClientRefusal(cmd: BusinessAdminCommand.CreateSession): OpResult.Fail? {
        val client = identityRepo.findClient(cmd.clientId)
        return when {
            client == null -> concealed(CLIENT_NOT_FOUND)
            !client.enabled -> conflict("client_disabled")
            !identityRepo.hasActiveClientAdmission(client.id, cmd.subjectPrincipalId) -> conflict("client_not_admitted")
            else -> null
        }
    }

    /** Another principal's assignment is answered like one that does not exist. */
    private fun sessionAssignmentRefusal(
        assignmentId: UUID,
        subjectId: UUID,
    ): OpResult.Fail? {
        val own =
            grantRepo.findAssignmentUsability(assignmentId)?.takeIf { it.assignment.principalId == subjectId }
                ?: return concealed(BusinessCallerAuthority.ASSIGNMENT_NOT_FOUND)
        return unusableReason(own)?.let(::conflict)
    }

    private fun unusableReason(own: BusinessAssignmentUsabilityRow): String? =
        when {
            own.assignment.status == REVOKED -> "assignment_revoked"
            own.assignment.status != ACTIVE -> "assignment_disabled"
            !own.started -> "assignment_not_started"
            own.ended -> "assignment_expired"
            !own.tenantActive -> "tenant_disabled"
            !own.membershipCurrent -> "membership_inactive"
            !own.roleUsable -> "role_inactive"
            else -> null
        }

    private fun conflict(reason: String) = OpResult.Fail(BusinessError.CONFLICT, reason)

    private fun concealed(reason: String) = OpResult.Fail(BusinessError.CONCEALED, reason)

    companion object {
        const val ALREADY_APPLIED = "reduction_already_applied"
        const val STALE_SOURCE = "stale_source_revision"
        const val PRINCIPAL_NOT_FOUND = "principal_not_found"
        private const val SINGLE_TENANT = "single_tenant_mode_active"
        private const val CLIENT_NOT_FOUND = "client_not_found"
        private const val SESSION_INELIGIBLE = "session_principal_ineligible"
        private const val ACTIVE = "ACTIVE"
        private const val DISABLED = "DISABLED"
        private const val REVOKED = "REVOKED"
    }
}
