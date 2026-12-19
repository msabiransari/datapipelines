package co.datapipelines.integration

import co.datapipelines.application.registry.ClientCreateCmd
import co.datapipelines.application.registry.ProviderBindingUpdateCmd
import co.datapipelines.application.registry.RegistryCommandOutcome
import co.datapipelines.application.registry.RevokeByRevisionCmd
import co.datapipelines.application.registry.ServiceProfileView
import co.datapipelines.application.registry.ServiceUpdateCmd
import co.datapipelines.auth.BusinessBrowserPrincipal
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.ClientResolution
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteFenceTargets
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldNotBeInstanceOf
import java.util.UUID

/** One binding of the rehearsal and the human admitted through it, with the binding's fence. */
internal data class RehearsalBinding(
    val id: UUID,
    val clientId: UUID,
    val audience: String,
    val principalId: UUID,
    val fence: FenceTarget,
)

/** The rehearsal's service: its client, its service principal and audience, and the ids of keys K1 and K2. */
internal data class RehearsalService(
    val clientId: UUID,
    val principalId: UUID,
    val audience: String,
    val k1: UUID,
    val k2: UUID,
)

/** What the checkpoint holds (#1293 r5 U7): B1 revoked, B2 disabled and settled, K1 retired and K2 active, S1 active. */
internal data class RehearsalCheckpoint(
    val file: String,
    val encKey: String,
    val admin: UUID,
    val s1: BusinessBrowserPrincipal,
    val b1: RehearsalBinding,
    val b2: RehearsalBinding,
    val b2ClosingEpoch: Long,
    val service: RehearsalService,
)

/**
 * U7 (#1293 round 5): a backup taken from a registry with a revoked binding, a disabled one, a retired key and a live
 * session; changes after it; the backup restored with the quarantine step of `RestoreBusinessMetadataContractTest`.
 */
internal object RegistryRestoreRehearsal {
    private const val K1 = "u7-k1"
    private const val K2 = "u7-k2"
    private const val K3 = "u7-k3"
    private const val HTTP_CONFLICT = 409
    private const val HTTP_FORBIDDEN = 403

    /** Builds the synthetic state, takes the checkpoint, then restores B2 and adds K3 after it. */
    fun checkpointed(harness: BusinessMetadataContractHarness): RehearsalCheckpoint {
        val encKey = RegistryContractReplica.newKeyBase64()
        var taken: RehearsalCheckpoint? = null
        RegistryDeployment.withDeployment(harness, encKey = encKey) {
            val provider = createProvider("u7-idp")
            val b1 = binding(provider.id, "u7-b1")
            r1.businessService
                .revokeProviderBinding(caller, b1.id, RevokeByRevisionCmd(bindingRevision(b1.id), "u7"))
                .shouldNotBeInstanceOf<RegistryCommandOutcome.Rejected>()
            val b2 = binding(provider.id, "u7-b2")
            r1.businessService
                .updateProviderBinding(caller, b2.id, ProviderBindingUpdateCmd(bindingRevision(b2.id), state = "DISABLED"))
                .shouldNotBeInstanceOf<RegistryCommandOutcome.Rejected>()
            val service = serviceWithRetiredKey()
            biz.sweep(r2.baseReplica)
            val closing = fence(b2.fence).also { it.closed shouldBe true }
            listOf(bindingState(b1.id), bindingState(b2.id)) shouldContainExactly listOf("REVOKED", "DISABLED")
            listOf(keyState(service.k1), keyState(service.k2)) shouldContainExactly listOf("RETIRED", "ACTIVE")
            biz.sessionState(caller.sessionId) shouldBe "ACTIVE"
            val file = harness.checkpoint()

            r1.businessService
                .updateProviderBinding(caller, b2.id, ProviderBindingUpdateCmd(bindingRevision(b2.id), state = "ACTIVE"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            r1.businessService
                .updateService(caller, service.clientId, ServiceUpdateCmd(mappingRevision(service.clientId, caller), addKey = keyPin(K3)))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            count("business_auth.service_keys", "kid = ?", K3) shouldBe 1L
            taken = RehearsalCheckpoint(file, encKey, admin, caller, b1, b2, requireNotNull(closing.epoch), service)
        }
        return requireNotNull(taken) { "the rehearsal took no checkpoint" }
    }

    /** Restores [checkpoint], runs the quarantine, and asserts what the backup brings back and what it does not. */
    fun restoredAndQuarantined(
        harness: BusinessMetadataContractHarness,
        checkpoint: RehearsalCheckpoint,
    ) {
        harness.restore(checkpoint.file)
        RegistryDeployment.withDeployment(harness, encKey = checkpoint.encKey, reopen = checkpoint.admin) {
            biz.applied(BusinessAdminCommand.RestoreQuarantine(reason = "restored registry checkpoint (U7)"), admin)
            val fresh = RegistryContractFixtures.businessAdminCaller(biz, admin)
            assertBindings(checkpoint, fresh)
            assertKeys(checkpoint.service, fresh)
            assertOldSessionRefused(checkpoint.s1, fresh)
        }
    }

    private fun RegistryDeployment.assertBindings(
        cp: RehearsalCheckpoint,
        fresh: BusinessBrowserPrincipal,
    ) {
        bindingState(cp.b1.id) shouldBe "REVOKED"
        r1.businessService
            .updateProviderBinding(fresh, cp.b1.id, ProviderBindingUpdateCmd(bindingRevision(cp.b1.id), state = "ACTIVE"))
            .shouldBeRefused(HTTP_CONFLICT, "revoked_is_terminal")
        r2.clientRegistry
            .resolve(cp.b1.clientId, cp.b1.audience, cp.b1.principalId, BusinessScope.BUSINESS)
            .shouldBeInstanceOf<ClientResolution.Denied>()
            .reason shouldBe "provider_binding_required"

        bindingState(cp.b2.id) shouldBe "DISABLED"
        fence(cp.b2.fence) shouldBe ContractFenceRead(cp.b2ClosingEpoch, closed = true)
        r1.businessService
            .updateProviderBinding(fresh, cp.b2.id, ProviderBindingUpdateCmd(bindingRevision(cp.b2.id), state = "ACTIVE"))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        fence(cp.b2.fence) shouldBe ContractFenceRead(cp.b2ClosingEpoch + 1L, closed = false)
    }

    private fun RegistryDeployment.assertKeys(
        svc: RehearsalService,
        fresh: BusinessBrowserPrincipal,
    ) {
        val resolved =
            r2.clientRegistry
                .resolve(svc.clientId, svc.audience, svc.principalId, BusinessScope.BUSINESS)
                .shouldBeInstanceOf<ClientResolution.Resolved>()
        resolved.admission.serviceKeys.map { it.kid } shouldContainExactly listOf(K2)
        r1.businessService
            .updateService(fresh, svc.clientId, ServiceUpdateCmd(mappingRevision(svc.clientId, fresh), addKey = keyPin(K1)))
            .shouldBeRefused(HTTP_CONFLICT, "constraint_conflict")
        count("business_auth.service_keys", "kid = ?", K3) shouldBe 0L
        count("business_auth.service_keys", "id = ? AND state = 'ACTIVE'", svc.k2) shouldBe 1L
    }

    private fun RegistryDeployment.assertOldSessionRefused(
        s1: BusinessBrowserPrincipal,
        fresh: BusinessBrowserPrincipal,
    ) {
        biz.sessionState(s1.sessionId) shouldBe "REVOKED"
        val create = ClientCreateCmd("u7-after", "After restore", "confidential", audiences = listOf("aud-u7-after"))
        val written = writes()
        // The registry's caller check (BusinessRegistryAccess.sessionCurrent) refuses a session that is not ACTIVE or from
        // an older restore epoch as an unauthorized caller; the fresh session below, same person and client, is admitted.
        r1.businessService.createClient(s1, create).shouldBeRefused(HTTP_FORBIDDEN, "caller_not_authorized")
        writes() shouldBe written
        r1.businessService.createClient(fresh, create).shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        count("business_auth.clients", "code = ?", "u7-after") shouldBe 1L
    }

    /** A browser client, a binding of [providerId] to it, and an admitted human whose first write provisions the fence. */
    private fun RegistryDeployment.binding(
        providerId: UUID,
        code: String,
    ): RehearsalBinding {
        val client = createBrowserClient(code)
        val audience = "aud-$code"
        val row = createBinding(providerId, client.client.id, audience)
        val fence = WriteFenceTargets.providerBinding(NS, providerId, client.client.id, audience)
        val dep = humanDependant(client.client.id, audience, extraFences = setOf(fence)).second
        admit(dep, r1).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
        return RehearsalBinding(row.id, client.client.id, audience, dep.principalId, fence)
    }

    /** A confidential service created with K1, admitted for its audience, then K2 added and K1 retired in one command. */
    private fun RegistryDeployment.serviceWithRetiredKey(): RehearsalService {
        val client = createConfidentialClient("u7-svc")
        val audience = "aud-u7-svc"
        val (principal, view) = createService(client.client.id, K1)
        val k1 = view.keys.single().id
        serviceDependant(client.client.id, principal, audience, K1)
        r1.businessService
            .updateService(caller, client.client.id, ServiceUpdateCmd(view.mapping.revision, addKey = keyPin(K2), retireKeyId = k1))
            .shouldNotBeInstanceOf<RegistryCommandOutcome.Rejected>()
        val k2 = UUID.fromString(requireNotNull(biz.text("SELECT id::text FROM business_auth.service_keys WHERE kid = ?", K2)))
        return RehearsalService(client.client.id, principal, audience, k1, k2)
    }

    private fun RegistryDeployment.writes(): List<Long> =
        listOf(
            count("business_auth.clients"),
            count("public.auth_registry_commands"),
            count("public.write_admissions"),
        )

    private fun RegistryDeployment.bindingState(id: UUID): String? =
        biz.text("SELECT state FROM business_auth.provider_bindings WHERE id = ?", id)

    private fun RegistryDeployment.bindingRevision(id: UUID): Long =
        requireNotNull(biz.text("SELECT revision::text FROM business_auth.provider_bindings WHERE id = ?", id)).toLong()

    private fun RegistryDeployment.keyState(id: UUID): String? = biz.text("SELECT state FROM business_auth.service_keys WHERE id = ?", id)

    private fun RegistryDeployment.mappingRevision(
        clientId: UUID,
        reader: BusinessBrowserPrincipal,
    ): Long =
        r1.businessService
            .getService(reader, clientId)
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ServiceProfileView>>()
            .value.mapping.revision

    private const val NS = RegistryDeployment.NS
}
