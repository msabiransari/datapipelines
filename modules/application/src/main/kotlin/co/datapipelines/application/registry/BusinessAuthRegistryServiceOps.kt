package co.datapipelines.application.registry

import co.datapipelines.application.registry.BusinessAuthRegistrySupport.Companion.ACTIVE
import co.datapipelines.application.registry.BusinessAuthRegistrySupport.Companion.MAX_PAGE
import co.datapipelines.application.registry.BusinessAuthRegistrySupport.Companion.NS
import co.datapipelines.application.registry.BusinessAuthRegistrySupport.Companion.REVOKED
import co.datapipelines.application.transition.RegistryFenceCloseOutcome
import co.datapipelines.auth.BusinessBrowserPrincipal
import co.datapipelines.auth.business.BusinessClientRow
import co.datapipelines.auth.business.BusinessIdentityRepository
import co.datapipelines.auth.business.BusinessInstallationRepository
import co.datapipelines.auth.business.BusinessPrincipalRow
import co.datapipelines.auth.business.BusinessProviderRegistryRepository
import co.datapipelines.authorization.AuthorityKind
import co.datapipelines.authorization.WriteFenceTargets
import java.util.UUID

/**
 * Operations for Business `services` and `service_keys` (`business_auth.service_client_mappings`
 * and `business_auth.service_keys`), delegated from [BusinessAuthRegistryService].
 */
internal class BusinessAuthRegistryServiceOps(
    private val installationRepo: BusinessInstallationRepository,
    private val identityRepo: BusinessIdentityRepository,
    private val registryRepo: BusinessProviderRegistryRepository,
    private val support: BusinessAuthRegistrySupport,
) {
    fun listServices(
        limit: Int,
        offset: Int,
    ): RegistryCommandOutcome<List<ServiceProfileView>> =
        support.readListGuarded {
            registryRepo.listServiceMappings(limit.coerceIn(1, MAX_PAGE), offset.coerceAtLeast(0)).map {
                ServiceProfileView(it, registryRepo.listServiceKeys(it.clientId))
            }
        }

    fun getService(clientId: UUID): RegistryCommandOutcome<ServiceProfileView> =
        support.readGuarded { loadServiceProfile(clientId) } ?: support.notFound("service_not_found")

    fun createService(
        caller: BusinessBrowserPrincipal,
        cmd: ServiceCreateCmd,
    ): RegistryCommandOutcome<ServiceProfileView> {
        cmd.initialKey?.let { support.validateServiceKeyPin(it)?.let { err -> return err } }
        return support.writeGuarded {
            val inst = support.lockEnabledInstallation() ?: return@writeGuarded support.unavailable("business_disabled")
            val reqDigest = support.digest("service.create", cmd.clientId, cmd.servicePrincipalId, cmd.initialKey?.kid)
            support.replayCheck(cmd.idempotencyKey, reqDigest, ::loadServiceProfile)?.let { return@writeGuarded it }
            val client = registryRepo.findClientForUpdate(cmd.clientId) ?: return@writeGuarded support.notFound("client_not_found")
            val principals =
                identityRepo
                    .lockPrincipalsForUpdate(listOfNotNull(cmd.servicePrincipalId, cmd.initialKey?.ownerPrincipalId))
                    .associateBy { it.id }
            validateServiceCreate(client, cmd, principals)?.let { return@writeGuarded it }
            identityRepo.bindServiceClient(client.id, cmd.servicePrincipalId)
            cmd.initialKey?.let { insertServiceKey(client.id, it) }
            val mapping = requireNotNull(identityRepo.findServiceMappingByClient(client.id))
            val newRev = installationRepo.advanceRevision().authorizationRevision
            support.recordReceiptAndAudit(
                caller,
                cmd.idempotencyKey,
                "service.create",
                reqDigest,
                client.id,
                mapping.revision,
                inst.authorizationRevision,
                newRev,
            )
            RegistryCommandOutcome.Applied(ServiceProfileView(mapping, registryRepo.listServiceKeys(client.id)))
        }
    }

    private fun validateServiceCreate(
        client: BusinessClientRow,
        cmd: ServiceCreateCmd,
        principals: Map<UUID, BusinessPrincipalRow>,
    ): RegistryCommandOutcome.Rejected? {
        val service = principals[cmd.servicePrincipalId]
        val ownerId = service?.ownerPrincipalId
        val keyOwnerId = cmd.initialKey?.ownerPrincipalId
        return when {
            client.kind != "confidential" -> {
                support.conflict("service_client_must_be_confidential", "Client must be confidential")
            }

            !client.enabled || client.state != ACTIVE -> {
                support.conflict("client_inactive", "Client must be active")
            }

            service == null -> {
                support.notFound("service_principal_not_found")
            }

            service.kind != "service" || service.status != ACTIVE -> {
                support.conflict("service_principal_ineligible", "Service principal must be active")
            }

            ownerId == null -> {
                support.conflict("service_owner_missing", "Service principal lacks owner")
            }

            !isActiveHuman(identityRepo.findPrincipal(ownerId)) -> {
                support.conflict("service_owner_inactive", "Service owner must be an active human")
            }

            keyOwnerId != null && !isActiveHuman(principals[keyOwnerId]) -> {
                support.conflict("key_owner_inactive", "Service key owner must be an active human")
            }

            else -> {
                null
            }
        }
    }

    fun updateService(
        caller: BusinessBrowserPrincipal,
        clientId: UUID,
        cmd: ServiceUpdateCmd,
    ): RegistryCommandOutcome<ServiceProfileView> {
        if (cmd.expectedRevision < 1L) return support.invalid("invalid_revision", "expected_revision must be positive")
        cmd.addKey?.let { support.validateServiceKeyPin(it)?.let { err -> return err } }
        return support.writeGuarded {
            lockServiceRetireFence(clientId, cmd.retireKeyId)
            val inst = support.lockEnabledInstallation() ?: return@writeGuarded support.unavailable("business_disabled")
            val reqDigest =
                support.digest("service.update", clientId, cmd.expectedRevision, cmd.servicePrincipalId, cmd.addKey?.kid, cmd.retireKeyId)
            support.replayCheck(cmd.idempotencyKey, reqDigest, ::loadServiceProfile)?.let { return@writeGuarded it }
            validateServiceUpdateTarget(clientId, cmd.expectedRevision)?.let { return@writeGuarded it }
            cmd.addKey?.let { pin ->
                if (!isActiveHuman(identityRepo.findPrincipal(pin.ownerPrincipalId))) {
                    return@writeGuarded support.conflict("key_owner_inactive", "Service key owner must be an active human")
                }
                insertServiceKey(clientId, pin)
            }
            val retireOutcome = cmd.retireKeyId?.let { retireServiceKeyInTx(caller, clientId, it) }
            if (retireOutcome?.error != null) return@writeGuarded retireOutcome.error
            val refreshed = requireNotNull(identityRepo.findServiceMappingByClient(clientId))
            val newRev = installationRepo.advanceRevision().authorizationRevision
            val pendingId = (retireOutcome?.closeOutcome as? RegistryFenceCloseOutcome.PendingSettlement)?.transitionId
            support.recordReceiptAndAudit(
                caller,
                cmd.idempotencyKey,
                "service.update",
                reqDigest,
                clientId,
                refreshed.revision,
                inst.authorizationRevision,
                newRev,
                pendingId,
            )
            support.outcomeOf(ServiceProfileView(refreshed, registryRepo.listServiceKeys(clientId)), pendingId)
        }
    }

    fun revokeService(
        caller: BusinessBrowserPrincipal,
        clientId: UUID,
        cmd: RevokeByRevisionCmd,
    ): RegistryCommandOutcome<ServiceProfileView> {
        if (cmd.expectedRevision < 1L || cmd.reason.isBlank()) {
            return support.invalid("invalid_revoke", "expected_revision and reason required")
        }
        return support.writeGuarded {
            val activeKeys = registryRepo.listServiceKeys(clientId).filter { it.state == ACTIVE }
            val targets =
                buildSet {
                    add(WriteFenceTargets.client(NS, clientId.toString()))
                    activeKeys.forEach { add(WriteFenceTargets.serviceKey(NS, clientId, it.kid)) }
                }
            support.fenceCoordinator?.lockFencesForUpdate(targets)
            val inst = support.lockEnabledInstallation() ?: return@writeGuarded support.unavailable("business_disabled")
            val reqDigest = support.digest("service.revoke", clientId, cmd.expectedRevision, cmd.reason.trim())
            support.replayCheck(cmd.idempotencyKey, reqDigest, ::loadServiceProfile)?.let { return@writeGuarded it }
            val mapping = identityRepo.findServiceMappingByClient(clientId) ?: return@writeGuarded support.notFound("service_not_found")
            if (mapping.revision != cmd.expectedRevision) return@writeGuarded support.conflict("revision_mismatch", "Revision mismatch")
            val closeOutcome =
                support.closeBusinessFences(
                    caller,
                    "service:$clientId",
                    mapping.revision,
                    AuthorityKind.CLIENT,
                    clientId.toString(),
                    targets,
                )
            if (closeOutcome is RegistryFenceCloseOutcome.Conflict) {
                return@writeGuarded support.conflict(closeOutcome.reason, "Fence close conflict")
            }
            registryRepo.listServiceKeys(clientId).filter { it.state == ACTIVE }.forEach { registryRepo.retireServiceKey(it.id) }
            val lockedClient = requireNotNull(registryRepo.findClientForUpdate(clientId))
            if (lockedClient.state != REVOKED) {
                registryRepo.updateClientProfile(clientId, lockedClient.displayName, REVOKED, null, lockedClient.defaultAudience)
            }
            val refreshed = requireNotNull(identityRepo.findServiceMappingByClient(clientId))
            val newRev = installationRepo.advanceRevision().authorizationRevision
            val pendingId = (closeOutcome as? RegistryFenceCloseOutcome.PendingSettlement)?.transitionId
            support.recordReceiptAndAudit(
                caller,
                cmd.idempotencyKey,
                "service.revoke",
                reqDigest,
                clientId,
                refreshed.revision,
                inst.authorizationRevision,
                newRev,
                pendingId,
            )
            support.outcomeOf(ServiceProfileView(refreshed, registryRepo.listServiceKeys(clientId)), pendingId)
        }
    }

    private data class KeyRetireResult(
        val closeOutcome: RegistryFenceCloseOutcome? = null,
        val error: RegistryCommandOutcome.Rejected? = null,
    )

    private fun lockServiceRetireFence(
        clientId: UUID,
        retireKeyId: UUID?,
    ) {
        val target =
            retireKeyId?.let { keyId ->
                registryRepo.listServiceKeys(clientId).firstOrNull { it.id == keyId }?.let {
                    setOf(WriteFenceTargets.serviceKey(NS, clientId, it.kid))
                }
            }
        target?.let { support.fenceCoordinator?.lockFencesForUpdate(it) }
    }

    private fun validateServiceUpdateTarget(
        clientId: UUID,
        expectedRevision: Long,
    ): RegistryCommandOutcome.Rejected? {
        val client = registryRepo.findClientForUpdate(clientId) ?: return support.notFound("client_not_found")
        if (client.state == REVOKED) return support.conflict("client_revoked_is_terminal", "Client is revoked")
        val mapping = identityRepo.findServiceMappingByClient(clientId) ?: return support.notFound("service_not_found")
        return if (mapping.revision != expectedRevision) support.conflict("revision_mismatch", "Revision mismatch") else null
    }

    private fun retireServiceKeyInTx(
        caller: BusinessBrowserPrincipal,
        clientId: UUID,
        keyId: UUID,
    ): KeyRetireResult {
        val key = registryRepo.findServiceKeyForUpdate(keyId)
        if (key == null || key.clientId != clientId) return KeyRetireResult(error = support.notFound("service_key_not_found"))
        if (key.state == "RETIRED") {
            return KeyRetireResult(error = support.conflict("service_key_already_retired", "Service key already retired"))
        }
        val keyFence = setOf(WriteFenceTargets.serviceKey(NS, clientId, key.kid))
        val close =
            support.closeBusinessFences(caller, "service_key:$keyId", key.revision, AuthorityKind.BINDING, keyId.toString(), keyFence)
        if (close is RegistryFenceCloseOutcome.Conflict) {
            return KeyRetireResult(error = support.conflict(close.reason, "Fence close conflict"))
        }
        registryRepo.retireServiceKey(keyId)
        return KeyRetireResult(closeOutcome = close)
    }

    private fun loadServiceProfile(clientId: UUID): ServiceProfileView? =
        identityRepo.findServiceMappingByClient(clientId)?.let { ServiceProfileView(it, registryRepo.listServiceKeys(clientId)) }

    private fun insertServiceKey(
        clientId: UUID,
        pin: ServiceKeyPinCmd,
    ) {
        registryRepo.insertServiceKey(
            id = UUID.randomUUID(),
            clientId = clientId,
            kid = pin.kid.trim(),
            keySource = pin.keySource,
            publicKeyJwkJson = pin.publicKeyJwkJson,
            managedJwksUri = pin.managedJwksUri?.trim(),
            ownerPrincipalId = pin.ownerPrincipalId,
            validFrom = pin.validFrom,
            validUntil = pin.validUntil,
        )
    }

    private fun isActiveHuman(principal: BusinessPrincipalRow?): Boolean =
        principal != null && principal.kind == "human" && principal.status == ACTIVE
}
