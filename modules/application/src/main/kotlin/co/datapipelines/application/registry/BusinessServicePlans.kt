package co.datapipelines.application.registry

import co.datapipelines.application.registry.BusinessAuthRegistrySupport.Companion.ACTIVE
import co.datapipelines.application.registry.BusinessAuthRegistrySupport.Companion.NS
import co.datapipelines.application.registry.BusinessAuthRegistrySupport.Companion.REVOKED
import co.datapipelines.application.registry.BusinessClientPlans.Companion.ALREADY_REVOKED
import co.datapipelines.application.registry.BusinessClientPlans.Companion.CLIENT_NOT_FOUND
import co.datapipelines.application.registry.BusinessClientPlans.Companion.REVISION_MISMATCH
import co.datapipelines.application.registry.BusinessClientPlans.Companion.businessClosure
import co.datapipelines.application.registry.BusinessClientPlans.Companion.conflict
import co.datapipelines.application.registry.BusinessClientPlans.Companion.notFound
import co.datapipelines.application.registry.BusinessClientPlans.Companion.pin
import co.datapipelines.application.registry.BusinessClientPlans.Companion.routeOnly
import co.datapipelines.auth.business.BusinessClientRow
import co.datapipelines.auth.business.BusinessIdentityRepository
import co.datapipelines.auth.business.BusinessPrincipalRow
import co.datapipelines.auth.business.BusinessProviderRegistryRepository
import co.datapipelines.auth.business.BusinessReductionTarget
import co.datapipelines.auth.business.BusinessServiceKeyRow
import co.datapipelines.authorization.AuthorityKind
import co.datapipelines.authorization.ClosureScope
import java.util.UUID

/**
 * The Business `services` and `service_keys` commands (#1293 round 2, R2-D4). Retiring a key closes that key's binding;
 * revoking a service closes its client. Principal rows are locked before registry rows (R2-D2's lock order).
 */
internal class BusinessServicePlans(
    private val identityRepo: BusinessIdentityRepository,
    private val registryRepo: BusinessProviderRegistryRepository,
) {
    /** [keyDigest] is the managed key set digest the pre-command check computed for the initial key (R5-D6). */
    fun create(
        cmd: ServiceCreateCmd,
        locked: Boolean,
        keyDigest: String? = null,
    ): RegistryPlan<ServiceProfileView> {
        if (!locked) return routeOnly()
        val principals =
            identityRepo
                .lockPrincipalsForUpdate(listOfNotNull(cmd.servicePrincipalId, cmd.initialKey?.ownerPrincipalId).distinct().sorted())
                .associateBy { it.id }
        val client = registryRepo.findClientForUpdate(cmd.clientId) ?: return notFound(CLIENT_NOT_FOUND)
        createRefusal(client, cmd, principals)?.let { return it }
        return RegistryPlan.Write(closure = null) {
            identityRepo.bindServiceClient(client.id, cmd.servicePrincipalId)
            cmd.initialKey?.let { insertKey(client.id, it, keyDigest) }
            written(client.id)
        }
    }

    private fun createRefusal(
        client: BusinessClientRow,
        cmd: ServiceCreateCmd,
        principals: Map<UUID, BusinessPrincipalRow>,
    ): RegistryPlan.Refuse? {
        val service = principals[cmd.servicePrincipalId]
        val ownerId = service?.ownerPrincipalId
        val keyOwnerId = cmd.initialKey?.ownerPrincipalId
        return when {
            client.kind != CONFIDENTIAL -> conflict("service_client_must_be_confidential")
            !client.enabled || client.state != ACTIVE -> conflict("client_inactive")
            service == null -> notFound("service_principal_not_found")
            service.kind != SERVICE || service.status != ACTIVE -> conflict("service_principal_ineligible")
            ownerId == null -> conflict("service_owner_missing")
            !isActiveHuman(identityRepo.findPrincipal(ownerId)) -> conflict("service_owner_inactive")
            keyOwnerId != null && !isActiveHuman(principals[keyOwnerId]) -> conflict(KEY_OWNER_INACTIVE)
            else -> null
        }
    }

    fun update(
        clientId: UUID,
        cmd: ServiceUpdateCmd,
        locked: Boolean,
        keyDigest: String? = null,
    ): RegistryPlan<ServiceProfileView> {
        val keyOwnerActive = keyOwnerActive(cmd.addKey?.ownerPrincipalId, locked)
        val client = findClient(clientId, locked)
        val mapping = client?.let { identityRepo.findServiceMappingByClient(clientId) }
        return when {
            client == null -> {
                notFound(CLIENT_NOT_FOUND)
            }

            mapping == null -> {
                notFound(SERVICE_NOT_FOUND)
            }

            client.state == REVOKED -> {
                conflict("client_revoked_is_terminal")
            }

            mapping.revision != cmd.expectedRevision -> {
                conflict(REVISION_MISMATCH)
            }

            cmd.servicePrincipalId != null && cmd.servicePrincipalId != mapping.servicePrincipalId -> {
                conflict("service_principal_immutable")
            }

            cmd.addKey == null && cmd.retireKeyId == null -> {
                RegistryPlan.Unchanged(ServiceProfileView(mapping, registryRepo.listServiceKeys(clientId)))
            }

            else -> {
                keyUpdate(client, cmd, keyOwnerActive, locked, keyDigest)
            }
        }
    }

    private fun keyUpdate(
        client: BusinessClientRow,
        cmd: ServiceUpdateCmd,
        keyOwnerActive: Boolean?,
        locked: Boolean,
        keyDigest: String?,
    ): RegistryPlan<ServiceProfileView> {
        val retiring = cmd.retireKeyId?.let { retiringKey(client.id, it, locked) }
        return keyRefusal(client, cmd, keyOwnerActive, retiring) ?: keyWrite(client.id, cmd.addKey, retiring, keyDigest)
    }

    /** Null when no key is added; otherwise whether its owner is an active person, read under its row lock (R2-D2). */
    private fun keyOwnerActive(
        ownerId: UUID?,
        locked: Boolean,
    ): Boolean? {
        if (ownerId == null) return null
        val owner = if (locked) identityRepo.lockPrincipalsForUpdate(listOf(ownerId)).firstOrNull() else identityRepo.findPrincipal(ownerId)
        return isActiveHuman(owner ?: identityRepo.findPrincipal(ownerId))
    }

    private fun retiringKey(
        clientId: UUID,
        keyId: UUID,
        locked: Boolean,
    ): BusinessServiceKeyRow? = if (locked) registryRepo.findServiceKeyForUpdate(keyId) else serviceKey(clientId, keyId)

    /** [keyOwnerActive] is null when no key is added. */
    private fun keyRefusal(
        client: BusinessClientRow,
        cmd: ServiceUpdateCmd,
        keyOwnerActive: Boolean?,
        retiring: BusinessServiceKeyRow?,
    ): RegistryPlan.Refuse? =
        when {
            cmd.addKey != null && (!client.enabled || client.state != ACTIVE) -> conflict("client_inactive")
            keyOwnerActive == false -> conflict(KEY_OWNER_INACTIVE)
            cmd.retireKeyId != null && retiring?.clientId != client.id -> notFound("service_key_not_found")
            retiring != null && retiring.state != ACTIVE -> conflict("service_key_already_retired")
            else -> null
        }

    /** Adds a key, retires one, or both; a retirement closes that key's binding (R2-D4). */
    private fun keyWrite(
        clientId: UUID,
        addKey: ServiceKeyPinCmd?,
        retiring: BusinessServiceKeyRow?,
        keyDigest: String?,
    ): RegistryPlan<ServiceProfileView> {
        val closure = retiring?.let { businessClosure(ClosureScope.Authority.serviceKey(NS, clientId, it.kid)) }
        return RegistryPlan.Write(closure) {
            addKey?.let { insertKey(clientId, it, keyDigest) }
            val retired = retiring?.let { requireNotNull(registryRepo.retireServiceKey(it.id)) }
            retired?.let { RegistryWrite(profile(clientId), pin(BusinessReductionTarget.SERVICE_KEY, it.id, it.state, it.revision)) }
                ?: written(clientId)
        }
    }

    fun revoke(
        clientId: UUID,
        cmd: RevokeByRevisionCmd,
        locked: Boolean,
    ): RegistryPlan<ServiceProfileView> {
        val client = findClient(clientId, locked)
        val mapping = client?.let { identityRepo.findServiceMappingByClient(clientId) }
        return when {
            client == null || mapping == null -> notFound(SERVICE_NOT_FOUND)
            client.state == REVOKED -> conflict(ALREADY_REVOKED)
            mapping.revision != cmd.expectedRevision -> conflict(REVISION_MISMATCH)
            else -> revokeWrite(client)
        }
    }

    /** A service revoke retires every active key and revokes the client; an active client's authority closes (R2-D4). */
    private fun revokeWrite(client: BusinessClientRow): RegistryPlan<ServiceProfileView> {
        val closure =
            client.takeIf { it.state == ACTIVE }?.let {
                businessClosure(ClosureScope.Authority(NS, AuthorityKind.CLIENT, it.id.toString()))
            }
        return RegistryPlan.Write(closure) {
            registryRepo.listServiceKeys(client.id).filter { it.state == ACTIVE }.forEach { registryRepo.retireServiceKey(it.id) }
            registryRepo.updateClientProfile(client.id, client.displayName, REVOKED, null, client.defaultAudience)
            // As a client revoke: every redirect and audience ends with it, and so does every session on it.
            registryRepo.revokeClientRedirects(client.id)
            registryRepo.revokeClientAudiences(client.id)
            identityRepo.endSessionsOfClient(client.id)
            written(client.id)
        }
    }

    fun load(clientId: UUID): ServiceProfileView? =
        identityRepo.findServiceMappingByClient(clientId)?.let { ServiceProfileView(it, registryRepo.listServiceKeys(clientId)) }

    private fun serviceKey(
        clientId: UUID,
        keyId: UUID,
    ) = registryRepo.listServiceKeys(clientId).firstOrNull { it.id == keyId }

    private fun findClient(
        id: UUID,
        locked: Boolean,
    ): BusinessClientRow? = if (locked) registryRepo.findClientForUpdate(id) else registryRepo.findClient(id)

    private fun profile(clientId: UUID): ServiceProfileView = requireNotNull(load(clientId)) { "The service mapping disappeared" }

    /** A service's receipt pins its client row. */
    private fun written(clientId: UUID): RegistryWrite<ServiceProfileView> {
        val client = requireNotNull(registryRepo.findClient(clientId))
        return RegistryWrite(profile(clientId), pin(BusinessReductionTarget.CLIENT_PROFILE, client.id, client.state, client.revision))
    }

    private fun insertKey(
        clientId: UUID,
        pin: ServiceKeyPinCmd,
        managedJwksDigest: String?,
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
            managedJwksDigest = managedJwksDigest,
        )
    }

    private fun isActiveHuman(principal: BusinessPrincipalRow?): Boolean =
        principal != null && principal.kind == HUMAN && principal.status == ACTIVE

    companion object {
        const val SERVICE_NOT_FOUND = "service_not_found"
        private const val KEY_OWNER_INACTIVE = "key_owner_inactive"
        private const val CONFIDENTIAL = "confidential"
        private const val SERVICE = "service"
        private const val HUMAN = "human"
    }
}
