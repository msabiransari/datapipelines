package co.datapipelines.application.registry

import co.datapipelines.application.registry.BusinessAuthRegistrySupport.Companion.ACTIVE
import co.datapipelines.application.registry.BusinessAuthRegistrySupport.Companion.DISABLED
import co.datapipelines.application.registry.BusinessAuthRegistrySupport.Companion.MAX_PAGE
import co.datapipelines.application.registry.BusinessAuthRegistrySupport.Companion.NS
import co.datapipelines.application.registry.BusinessAuthRegistrySupport.Companion.REVOKED
import co.datapipelines.application.transition.RegistryFenceCloseOutcome
import co.datapipelines.application.transition.RegistryFenceCoordinator
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.AuthProviderRow
import co.datapipelines.auth.BusinessBrowserPrincipal
import co.datapipelines.auth.ProviderMetadataHttpClient
import co.datapipelines.auth.business.BusinessAdmissionScopeRow
import co.datapipelines.auth.business.BusinessClientAdmissionRow
import co.datapipelines.auth.business.BusinessClientRow
import co.datapipelines.auth.business.BusinessIdentityRepository
import co.datapipelines.auth.business.BusinessInstallationRepository
import co.datapipelines.auth.business.BusinessProviderBindingRow
import co.datapipelines.auth.business.BusinessProviderRegistryRepository
import co.datapipelines.auth.business.BusinessServiceKeyRow
import co.datapipelines.auth.business.BusinessServiceMappingRow
import co.datapipelines.authorization.AuthorityKind
import co.datapipelines.authorization.BusinessClientKind
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.WriteFenceTargets
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.transaction.PlatformTransactionManager
import java.time.Instant
import java.util.UUID

// ------------------------------------------------------------------ Commands & Views

data class ProviderBindingCreateCmd(
    val providerId: UUID,
    val clientId: UUID,
    val audience: String,
    val label: String,
    val idempotencyKey: String? = null,
)

data class ProviderBindingUpdateCmd(
    val expectedRevision: Long,
    val label: String? = null,
    val state: String? = null,
    val idempotencyKey: String? = null,
)

data class ClientCreateCmd(
    val code: String,
    val displayName: String,
    val kind: String,
    val browserOrigin: String? = null,
    val defaultAudience: String? = null,
    val redirects: List<String> = emptyList(),
    val audiences: List<String> = emptyList(),
    val idempotencyKey: String? = null,
)

data class ClientUpdateCmd(
    val expectedRevision: Long,
    val displayName: String? = null,
    val state: String? = null,
    val browserOrigin: String? = null,
    val defaultAudience: String? = null,
    val redirects: List<String>? = null,
    val audiences: List<String>? = null,
    val idempotencyKey: String? = null,
)

data class ServiceKeyPinCmd(
    val kid: String,
    val keySource: String,
    val publicKeyJwkJson: String? = null,
    val managedJwksUri: String? = null,
    val approvedOrigins: List<String> = emptyList(),
    val ownerPrincipalId: UUID,
    val validFrom: Instant,
    val validUntil: Instant,
)

data class ServiceCreateCmd(
    val clientId: UUID,
    val servicePrincipalId: UUID,
    val initialKey: ServiceKeyPinCmd? = null,
    val idempotencyKey: String? = null,
)

data class ServiceUpdateCmd(
    val expectedRevision: Long,
    val servicePrincipalId: UUID? = null,
    val addKey: ServiceKeyPinCmd? = null,
    val retireKeyId: UUID? = null,
    val idempotencyKey: String? = null,
)

data class AdmissionCreateCmd(
    val clientId: UUID,
    val principalId: UUID,
    val audience: String,
    val idempotencyKey: String? = null,
)

data class AdmissionUpdateCmd(
    val expectedRevision: Long,
    val status: String,
    val idempotencyKey: String? = null,
)

data class TenantBindingCreateCmd(
    val admissionId: UUID,
    val scope: String,
    val tenantId: UUID? = null,
    val idempotencyKey: String? = null,
)

data class TenantBindingUpdateCmd(
    val expectedRevision: Long,
    val state: String,
    val idempotencyKey: String? = null,
)

data class RevokeByRevisionCmd(
    val expectedRevision: Long,
    val reason: String,
    val idempotencyKey: String? = null,
)

data class ClientProfileView(
    val client: BusinessClientRow,
    val redirects: List<String>,
    val audiences: List<String>,
)

data class ServiceProfileView(
    val mapping: BusinessServiceMappingRow,
    val keys: List<BusinessServiceKeyRow>,
)

/**
 * Business-side administration service for the five registry collections (#1293 A01b & #1325):
 * `provider-bindings`, `clients`, `services` (with `service_keys`), `admissions`, and `tenant-bindings`.
 *
 * Enforces deterministic lock ordering (`public.auth_providers FOR SHARE` -> `business_auth.installation
 * FOR UPDATE` -> parent rows -> child rows), strict cross-row counts before enablement, expected-revision
 * CAS, exact idempotency replay, narrow F02 closures, post-settlement reactivation under fresh epochs,
 * and append-only `business_auth.audit_events`.
 */
@Suppress("LongParameterList", "TooManyFunctions")
class BusinessAuthRegistryService(
    private val authProviderRepo: AuthProviderRepository,
    private val installationRepo: BusinessInstallationRepository,
    private val identityRepo: BusinessIdentityRepository,
    private val registryRepo: BusinessProviderRegistryRepository,
    metadataHttpClient: ProviderMetadataHttpClient,
    objectMapper: ObjectMapper,
    transactionManager: PlatformTransactionManager,
    private val fenceCoordinator: RegistryFenceCoordinator? = null,
    private val clock: () -> Instant = Instant::now,
) {
    private val support =
        BusinessAuthRegistrySupport(
            installationRepo = installationRepo,
            registryRepo = registryRepo,
            metadataHttpClient = metadataHttpClient,
            objectMapper = objectMapper,
            transactionManager = transactionManager,
            fenceCoordinator = fenceCoordinator,
        )
    private val serviceOps = BusinessAuthRegistryServiceOps(installationRepo, identityRepo, registryRepo, support)
    private val admissionOps = BusinessAuthRegistryAdmissionOps(installationRepo, identityRepo, registryRepo, support)

    // ------------------------------------------------------------------ 1. provider-bindings

    fun listProviderBindings(
        limit: Int = 50,
        offset: Int = 0,
    ): RegistryCommandOutcome<List<BusinessProviderBindingRow>> =
        support.readListGuarded { registryRepo.listProviderBindings(limit.coerceIn(1, MAX_PAGE), offset.coerceAtLeast(0)) }

    fun getProviderBinding(id: UUID): RegistryCommandOutcome<BusinessProviderBindingRow> =
        support.readGuarded { registryRepo.findProviderBinding(id) } ?: support.notFound("provider_binding_not_found")

    fun createProviderBinding(
        caller: BusinessBrowserPrincipal,
        cmd: ProviderBindingCreateCmd,
    ): RegistryCommandOutcome<BusinessProviderBindingRow> {
        val audience = cmd.audience.trim()
        val label = cmd.label.trim()
        if (audience.isEmpty() || label.isEmpty()) return support.invalid("invalid_binding", "audience and label are required")
        return support.writeGuarded {
            val provider =
                authProviderRepo.findProviderByIdForShare(cmd.providerId) ?: return@writeGuarded support.notFound("provider_not_found")
            val inst = support.lockEnabledInstallation() ?: return@writeGuarded support.unavailable("business_disabled")
            val reqDigest = support.digest("pb.create", cmd.providerId, cmd.clientId, audience, label)
            support.replayCheck(cmd.idempotencyKey, reqDigest) { registryRepo.findProviderBinding(it) }?.let { return@writeGuarded it }
            val client = registryRepo.findClientForShare(cmd.clientId) ?: return@writeGuarded support.notFound("client_not_found")
            validateProviderBindingCreate(provider, client, audience)?.let { return@writeGuarded it }
            val created = registryRepo.insertProviderBinding(UUID.randomUUID(), provider.id, client.id, audience, label, ACTIVE)
            val newRev = installationRepo.advanceRevision().authorizationRevision
            support.recordReceiptAndAudit(
                caller,
                cmd.idempotencyKey,
                "provider_binding.create",
                reqDigest,
                created.id,
                created.revision,
                inst.authorizationRevision,
                newRev,
            )
            RegistryCommandOutcome.Applied(created)
        }
    }

    private fun validateProviderBindingCreate(
        provider: AuthProviderRow,
        client: BusinessClientRow,
        audience: String,
    ): RegistryCommandOutcome.Rejected? =
        when {
            !provider.isEligibleForBusiness(clock()) -> {
                support.conflict("provider_not_eligible", "Provider must be active, non-expired OIDC")
            }

            !client.enabled || client.state != ACTIVE -> {
                support.conflict("client_inactive", "Client must be active")
            }

            client.kind == "confidential" -> {
                support.conflict("confidential_client_no_provider_binding", "Confidential clients do not bind human IdPs")
            }

            !registryRepo.hasApprovedAudience(client.id, audience) -> {
                support.conflict("audience_not_approved", "Audience is not approved on this client")
            }

            else -> {
                null
            }
        }

    fun updateProviderBinding(
        caller: BusinessBrowserPrincipal,
        id: UUID,
        cmd: ProviderBindingUpdateCmd,
    ): RegistryCommandOutcome<BusinessProviderBindingRow> {
        if (cmd.expectedRevision < 1L) return support.invalid("invalid_revision", "expected_revision must be positive")
        if (cmd.state != null && cmd.state !in setOf(ACTIVE, DISABLED)) {
            return support.invalid("invalid_state", "state must be ACTIVE or DISABLED")
        }
        return support.writeGuarded {
            val current = registryRepo.findProviderBinding(id) ?: return@writeGuarded support.notFound("provider_binding_not_found")
            val bindingFence = setOf(WriteFenceTargets.providerBinding(NS, current.providerId, current.clientId, current.audience))
            if (cmd.state == ACTIVE || cmd.state == DISABLED) fenceCoordinator?.lockFencesForUpdate(bindingFence)
            val provider = authProviderRepo.findProviderByIdForShare(current.providerId)
            val inst = support.lockEnabledInstallation() ?: return@writeGuarded support.unavailable("business_disabled")
            val reqDigest = support.digest("pb.update", id, cmd.expectedRevision, cmd.label, cmd.state)
            support.replayCheck(cmd.idempotencyKey, reqDigest) { registryRepo.findProviderBinding(it) }?.let { return@writeGuarded it }
            val locked = registryRepo.findProviderBindingForUpdate(id) ?: return@writeGuarded support.notFound("provider_binding_not_found")
            val targetState = cmd.state ?: locked.state
            validateProviderBindingUpdate(locked, cmd.expectedRevision, targetState, provider, bindingFence)?.let { return@writeGuarded it }
            val closeOutcome =
                closeIfDisabling(
                    caller,
                    "provider_binding:$id",
                    locked.state,
                    targetState,
                    locked.revision,
                    AuthorityKind.BINDING,
                    id,
                    bindingFence,
                )
            if (closeOutcome is RegistryFenceCloseOutcome.Conflict) {
                return@writeGuarded support.conflict(
                    closeOutcome.reason,
                    "Fence close conflict",
                )
            }
            val updated =
                requireNotNull(
                    registryRepo.updateProviderBinding(id, cmd.label?.trim()?.ifEmpty { locked.label } ?: locked.label, targetState),
                )
            val newRev = installationRepo.advanceRevision().authorizationRevision
            val pendingId = (closeOutcome as? RegistryFenceCloseOutcome.PendingSettlement)?.transitionId
            support.recordReceiptAndAudit(
                caller,
                cmd.idempotencyKey,
                "provider_binding.update",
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

    private fun validateProviderBindingUpdate(
        locked: BusinessProviderBindingRow,
        expectedRevision: Long,
        targetState: String,
        provider: AuthProviderRow?,
        bindingFence: Set<FenceTarget>,
    ): RegistryCommandOutcome.Rejected? {
        val stateError =
            when {
                locked.state == REVOKED -> support.conflict("binding_revoked_is_terminal", "Revoked binding cannot be changed")
                locked.revision != expectedRevision -> support.conflict("revision_mismatch", "Revision mismatch")
                else -> null
            }
        if (stateError != null) return stateError
        if (locked.state != DISABLED || targetState != ACTIVE) return null
        val client = registryRepo.findClientForShare(locked.clientId)
        return when {
            provider == null || !provider.isEligibleForBusiness(clock()) -> {
                support.conflict("provider_not_eligible", "Parent provider is not active OIDC")
            }

            client == null || !client.enabled || client.state != ACTIVE -> {
                support.conflict("client_inactive", "Parent client is not active")
            }

            else -> {
                support.reactivateFences(bindingFence)
            }
        }
    }

    fun revokeProviderBinding(
        caller: BusinessBrowserPrincipal,
        id: UUID,
        cmd: RevokeByRevisionCmd,
    ): RegistryCommandOutcome<BusinessProviderBindingRow> {
        if (cmd.expectedRevision < 1L || cmd.reason.isBlank()) {
            return support.invalid("invalid_revoke", "expected_revision and reason required")
        }
        return support.writeGuarded {
            val current = registryRepo.findProviderBinding(id) ?: return@writeGuarded support.notFound("provider_binding_not_found")
            val bindingFence = setOf(WriteFenceTargets.providerBinding(NS, current.providerId, current.clientId, current.audience))
            fenceCoordinator?.lockFencesForUpdate(bindingFence)
            val inst = support.lockEnabledInstallation() ?: return@writeGuarded support.unavailable("business_disabled")
            val reqDigest = support.digest("pb.revoke", id, cmd.expectedRevision, cmd.reason.trim())
            support.replayCheck(cmd.idempotencyKey, reqDigest) { registryRepo.findProviderBinding(it) }?.let { return@writeGuarded it }
            val locked = registryRepo.findProviderBindingForUpdate(id) ?: return@writeGuarded support.notFound("provider_binding_not_found")
            validateRevokeState(locked.state, locked.revision, cmd.expectedRevision, "Binding")?.let { return@writeGuarded it }
            val closeOutcome =
                support.closeBusinessFences(
                    caller,
                    "provider_binding:$id",
                    locked.revision,
                    AuthorityKind.BINDING,
                    id.toString(),
                    bindingFence,
                )
            if (closeOutcome is RegistryFenceCloseOutcome.Conflict) {
                return@writeGuarded support.conflict(
                    closeOutcome.reason,
                    "Fence close conflict",
                )
            }
            val revoked = requireNotNull(registryRepo.updateProviderBinding(id, locked.label, REVOKED))
            val newRev = installationRepo.advanceRevision().authorizationRevision
            val pendingId = (closeOutcome as? RegistryFenceCloseOutcome.PendingSettlement)?.transitionId
            support.recordReceiptAndAudit(
                caller,
                cmd.idempotencyKey,
                "provider_binding.revoke",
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

    // ------------------------------------------------------------------ 2. clients

    fun listClients(
        limit: Int = 50,
        offset: Int = 0,
    ): RegistryCommandOutcome<List<ClientProfileView>> =
        support.readListGuarded {
            registryRepo.listClients(limit.coerceIn(1, MAX_PAGE), offset.coerceAtLeast(0)).map(support::clientProfileOf)
        }

    fun getClient(id: UUID): RegistryCommandOutcome<ClientProfileView> =
        support.readGuarded { registryRepo.findClient(id)?.let(support::clientProfileOf) } ?: support.notFound("client_not_found")

    fun createClient(
        caller: BusinessBrowserPrincipal,
        cmd: ClientCreateCmd,
    ): RegistryCommandOutcome<ClientProfileView> {
        val code = cmd.code.trim()
        val displayName = cmd.displayName.trim()
        val kind =
            runCatching { BusinessClientKind.fromWire(cmd.kind.trim()) }.getOrNull()
                ?: return support.invalid("invalid_client_kind", "kind must be browser, native, or confidential")
        val audiences = trimDistinct(cmd.audiences)
        val redirects = trimDistinct(cmd.redirects)
        support.validateClientProfile(code, displayName, kind, cmd.browserOrigin?.trim(), redirects, audiences)?.let { return it }
        return support.writeGuarded {
            val inst = support.lockEnabledInstallation() ?: return@writeGuarded support.unavailable("business_disabled")
            val reqDigest = support.digest("client.create", code, kind.wire, displayName, audiences, redirects)
            support
                .replayCheck(cmd.idempotencyKey, reqDigest) { registryRepo.findClient(it)?.let(support::clientProfileOf) }
                ?.let { return@writeGuarded it }
            val created =
                registryRepo.insertClientProfile(
                    id = UUID.randomUUID(),
                    code = code,
                    displayName = displayName,
                    kind = kind.wire,
                    state = ACTIVE,
                    pkceMethod = if (kind == BusinessClientKind.CONFIDENTIAL) null else "S256",
                    tokenEndpointAuthMethod = if (kind == BusinessClientKind.CONFIDENTIAL) "private_key_jwt" else "none",
                    browserOrigin = if (kind == BusinessClientKind.BROWSER) cmd.browserOrigin?.trim() else null,
                    defaultAudience = cmd.defaultAudience?.trim()?.takeIf { it.isNotEmpty() } ?: audiences.firstOrNull(),
                )
            if (redirects.isNotEmpty()) registryRepo.replaceClientRedirects(created.id, kind.wire, redirects)
            registryRepo.replaceClientAudiences(created.id, audiences)
            val newRev = installationRepo.advanceRevision().authorizationRevision
            support.recordReceiptAndAudit(
                caller,
                cmd.idempotencyKey,
                "client.create",
                reqDigest,
                created.id,
                created.revision,
                inst.authorizationRevision,
                newRev,
            )
            RegistryCommandOutcome.Applied(support.clientProfileOf(created))
        }
    }

    fun updateClient(
        caller: BusinessBrowserPrincipal,
        id: UUID,
        cmd: ClientUpdateCmd,
    ): RegistryCommandOutcome<ClientProfileView> {
        if (cmd.expectedRevision < 1L) return support.invalid("invalid_revision", "expected_revision must be positive")
        if (cmd.state != null && cmd.state !in setOf(ACTIVE, DISABLED)) {
            return support.invalid("invalid_state", "state must be ACTIVE or DISABLED")
        }
        return support.writeGuarded {
            val clientFence = setOf(WriteFenceTargets.client(NS, id.toString()))
            if (cmd.state == ACTIVE || cmd.state == DISABLED) fenceCoordinator?.lockFencesForUpdate(clientFence)
            val inst = support.lockEnabledInstallation() ?: return@writeGuarded support.unavailable("business_disabled")
            val reqDigest =
                support.digest("client.update", id, cmd.expectedRevision, cmd.displayName, cmd.state, cmd.audiences, cmd.redirects)
            support
                .replayCheck(cmd.idempotencyKey, reqDigest) { registryRepo.findClient(it)?.let(support::clientProfileOf) }
                ?.let { return@writeGuarded it }
            val locked = registryRepo.findClientForUpdate(id) ?: return@writeGuarded support.notFound("client_not_found")
            val prepared = prepareClientUpdate(locked, cmd, clientFence)
            prepared.error?.let { return@writeGuarded it }
            val plan = requireNotNull(prepared.plan)
            val closeOutcome =
                closeIfDisabling(
                    caller,
                    "client:$id",
                    locked.state,
                    plan.targetState,
                    locked.revision,
                    AuthorityKind.CLIENT,
                    id,
                    clientFence,
                )
            if (closeOutcome is RegistryFenceCloseOutcome.Conflict) {
                return@writeGuarded support.conflict(closeOutcome.reason, "Fence close conflict")
            }
            val updated = applyClientUpdate(id, locked, cmd, plan)
            val newRev = installationRepo.advanceRevision().authorizationRevision
            val pendingId = (closeOutcome as? RegistryFenceCloseOutcome.PendingSettlement)?.transitionId
            support.recordReceiptAndAudit(
                caller,
                cmd.idempotencyKey,
                "client.update",
                reqDigest,
                updated.id,
                updated.revision,
                inst.authorizationRevision,
                newRev,
                pendingId,
            )
            support.outcomeOf(support.clientProfileOf(updated), pendingId)
        }
    }

    private data class ClientUpdatePlan(
        val kind: BusinessClientKind,
        val targetState: String,
        val displayName: String,
        val browserOrigin: String?,
        val audiences: List<String>,
        val redirects: List<String>,
    )

    private data class ClientUpdatePrep(
        val plan: ClientUpdatePlan? = null,
        val error: RegistryCommandOutcome.Rejected? = null,
    )

    private fun prepareClientUpdate(
        locked: BusinessClientRow,
        cmd: ClientUpdateCmd,
        clientFence: Set<FenceTarget>,
    ): ClientUpdatePrep {
        val stateError =
            when {
                locked.state == REVOKED -> support.conflict("client_revoked_is_terminal", "Revoked client cannot be changed")
                locked.revision != cmd.expectedRevision -> support.conflict("revision_mismatch", "Revision mismatch")
                else -> null
            }
        if (stateError != null) return ClientUpdatePrep(error = stateError)
        val plan = buildClientUpdatePlan(locked, cmd)
        val validationError =
            support.validateClientProfile(locked.code, plan.displayName, plan.kind, plan.browserOrigin, plan.redirects, plan.audiences)
                ?: if (locked.state == DISABLED && plan.targetState == ACTIVE) support.reactivateFences(clientFence) else null
        return if (validationError != null) ClientUpdatePrep(error = validationError) else ClientUpdatePrep(plan = plan)
    }

    private fun buildClientUpdatePlan(
        locked: BusinessClientRow,
        cmd: ClientUpdateCmd,
    ): ClientUpdatePlan {
        val kind = BusinessClientKind.fromWire(locked.kind)
        val targetState = cmd.state ?: locked.state
        val audiences = cmd.audiences?.let(::trimDistinct) ?: registryRepo.listActiveClientAudiences(locked.id).map { it.audience }
        val redirects = cmd.redirects?.let(::trimDistinct) ?: registryRepo.listActiveClientRedirects(locked.id).map { it.exactUri }
        val browserOrigin = if (kind == BusinessClientKind.BROWSER) (cmd.browserOrigin?.trim() ?: locked.browserOrigin) else null
        val displayName = cmd.displayName?.trim()?.takeIf { it.isNotEmpty() } ?: locked.displayName
        return ClientUpdatePlan(kind, targetState, displayName, browserOrigin, audiences, redirects)
    }

    private fun applyClientUpdate(
        id: UUID,
        locked: BusinessClientRow,
        cmd: ClientUpdateCmd,
        plan: ClientUpdatePlan,
    ): BusinessClientRow {
        val updated =
            requireNotNull(
                registryRepo.updateClientProfile(
                    id = id,
                    displayName = plan.displayName,
                    state = plan.targetState,
                    browserOrigin = plan.browserOrigin,
                    defaultAudience = cmd.defaultAudience?.trim()?.takeIf { it.isNotEmpty() } ?: locked.defaultAudience,
                ),
            )
        if (cmd.redirects != null && plan.kind != BusinessClientKind.CONFIDENTIAL) {
            registryRepo.replaceClientRedirects(id, plan.kind.wire, plan.redirects)
        }
        if (cmd.audiences != null) registryRepo.replaceClientAudiences(id, plan.audiences)
        if (plan.targetState == DISABLED) identityRepo.endSessionsOfClient(id)
        return updated
    }

    fun revokeClient(
        caller: BusinessBrowserPrincipal,
        id: UUID,
        cmd: RevokeByRevisionCmd,
    ): RegistryCommandOutcome<ClientProfileView> {
        if (cmd.expectedRevision < 1L || cmd.reason.isBlank()) {
            return support.invalid("invalid_revoke", "expected_revision and reason required")
        }
        return support.writeGuarded {
            val clientFence = setOf(WriteFenceTargets.client(NS, id.toString()))
            fenceCoordinator?.lockFencesForUpdate(clientFence)
            val inst = support.lockEnabledInstallation() ?: return@writeGuarded support.unavailable("business_disabled")
            val reqDigest = support.digest("client.revoke", id, cmd.expectedRevision, cmd.reason.trim())
            support
                .replayCheck(cmd.idempotencyKey, reqDigest) { registryRepo.findClient(it)?.let(support::clientProfileOf) }
                ?.let { return@writeGuarded it }
            val locked = registryRepo.findClientForUpdate(id) ?: return@writeGuarded support.notFound("client_not_found")
            validateRevokeState(locked.state, locked.revision, cmd.expectedRevision, "Client")?.let { return@writeGuarded it }
            val closeOutcome =
                support.closeBusinessFences(
                    caller,
                    "client:$id",
                    locked.revision,
                    AuthorityKind.CLIENT,
                    id.toString(),
                    clientFence,
                )
            if (closeOutcome is RegistryFenceCloseOutcome.Conflict) {
                return@writeGuarded support.conflict(
                    closeOutcome.reason,
                    "Fence close conflict",
                )
            }
            val revoked =
                requireNotNull(
                    registryRepo.updateClientProfile(id, locked.displayName, REVOKED, locked.browserOrigin, locked.defaultAudience),
                )
            identityRepo.endSessionsOfClient(id)
            val newRev = installationRepo.advanceRevision().authorizationRevision
            val pendingId = (closeOutcome as? RegistryFenceCloseOutcome.PendingSettlement)?.transitionId
            support.recordReceiptAndAudit(
                caller,
                cmd.idempotencyKey,
                "client.revoke",
                reqDigest,
                revoked.id,
                revoked.revision,
                inst.authorizationRevision,
                newRev,
                pendingId,
            )
            support.outcomeOf(support.clientProfileOf(revoked), pendingId)
        }
    }

    // ------------------------------------------------------------------ 3. services & service_keys

    fun listServices(
        limit: Int = 50,
        offset: Int = 0,
    ): RegistryCommandOutcome<List<ServiceProfileView>> = serviceOps.listServices(limit, offset)

    fun getService(clientId: UUID): RegistryCommandOutcome<ServiceProfileView> = serviceOps.getService(clientId)

    fun createService(
        caller: BusinessBrowserPrincipal,
        cmd: ServiceCreateCmd,
    ): RegistryCommandOutcome<ServiceProfileView> = serviceOps.createService(caller, cmd)

    fun updateService(
        caller: BusinessBrowserPrincipal,
        clientId: UUID,
        cmd: ServiceUpdateCmd,
    ): RegistryCommandOutcome<ServiceProfileView> = serviceOps.updateService(caller, clientId, cmd)

    fun revokeService(
        caller: BusinessBrowserPrincipal,
        clientId: UUID,
        cmd: RevokeByRevisionCmd,
    ): RegistryCommandOutcome<ServiceProfileView> = serviceOps.revokeService(caller, clientId, cmd)

    // ------------------------------------------------------------------ 4 & 5. admissions & tenant-bindings

    fun listAdmissions(
        limit: Int = 50,
        offset: Int = 0,
    ): RegistryCommandOutcome<List<BusinessClientAdmissionRow>> = admissionOps.listAdmissions(limit, offset)

    fun getAdmission(id: UUID): RegistryCommandOutcome<BusinessClientAdmissionRow> = admissionOps.getAdmission(id)

    fun createAdmission(
        caller: BusinessBrowserPrincipal,
        cmd: AdmissionCreateCmd,
    ): RegistryCommandOutcome<BusinessClientAdmissionRow> = admissionOps.createAdmission(caller, cmd)

    fun updateAdmission(
        caller: BusinessBrowserPrincipal,
        id: UUID,
        cmd: AdmissionUpdateCmd,
    ): RegistryCommandOutcome<BusinessClientAdmissionRow> = admissionOps.updateAdmission(caller, id, cmd)

    fun revokeAdmission(
        caller: BusinessBrowserPrincipal,
        id: UUID,
        cmd: RevokeByRevisionCmd,
    ): RegistryCommandOutcome<BusinessClientAdmissionRow> = admissionOps.revokeAdmission(caller, id, cmd)

    fun listTenantBindings(
        admissionId: UUID? = null,
        limit: Int = 50,
        offset: Int = 0,
    ): RegistryCommandOutcome<List<BusinessAdmissionScopeRow>> = admissionOps.listTenantBindings(admissionId, limit, offset)

    fun getTenantBinding(id: UUID): RegistryCommandOutcome<BusinessAdmissionScopeRow> = admissionOps.getTenantBinding(id)

    fun createTenantBinding(
        caller: BusinessBrowserPrincipal,
        cmd: TenantBindingCreateCmd,
    ): RegistryCommandOutcome<BusinessAdmissionScopeRow> = admissionOps.createTenantBinding(caller, cmd)

    fun updateTenantBinding(
        caller: BusinessBrowserPrincipal,
        id: UUID,
        cmd: TenantBindingUpdateCmd,
    ): RegistryCommandOutcome<BusinessAdmissionScopeRow> = admissionOps.updateTenantBinding(caller, id, cmd)

    fun revokeTenantBinding(
        caller: BusinessBrowserPrincipal,
        id: UUID,
        cmd: RevokeByRevisionCmd,
    ): RegistryCommandOutcome<BusinessAdmissionScopeRow> = admissionOps.revokeTenantBinding(caller, id, cmd)

    // ------------------------------------------------------------------ Small private helpers

    private fun trimDistinct(values: List<String>): List<String> = values.map(String::trim).filter { it.isNotEmpty() }.distinct()

    private fun validateRevokeState(
        state: String,
        currentRevision: Long,
        expectedRevision: Long,
        label: String,
    ): RegistryCommandOutcome.Rejected? =
        when {
            state == REVOKED -> support.conflict("already_revoked", "$label already revoked")
            currentRevision != expectedRevision -> support.conflict("revision_mismatch", "Revision mismatch")
            else -> null
        }

    @Suppress("LongParameterList")
    private fun closeIfDisabling(
        caller: BusinessBrowserPrincipal,
        targetRef: String,
        currentState: String,
        targetState: String,
        revision: Long,
        kind: AuthorityKind,
        authorityId: UUID,
        fence: Set<FenceTarget>,
    ): RegistryFenceCloseOutcome? =
        if (currentState == ACTIVE && targetState == DISABLED) {
            support.closeBusinessFences(caller, targetRef, revision, kind, authorityId.toString(), fence)
        } else {
            null
        }
}
