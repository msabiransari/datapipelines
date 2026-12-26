package co.datapipelines.integration

import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.ClientResolution
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.ProviderResolution
import co.datapipelines.authorization.RegistrySide
import co.datapipelines.authorization.VerifiedEntryRequest
import co.datapipelines.authorization.WriteFenceTargets
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/**
 * F6 (#1293 round 5): the fence identities the two-replica tests attach to their dependants are exactly the ones
 * `ProviderRegistry.resolve` and `ClientRegistry.resolve` return, so the closures they prove are the ones `#1239` consumes.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class FenceIdentityProviderRegistryContractTest {
    private val database by lazy { SharedE2e.scratchDatabase("provider_registry_fence_identity_1293") }
    private val harness by lazy { BusinessMetadataContractHarness(database) }

    @BeforeAll
    fun startDatabase() = harness.provisionAndMigrate()

    @Test
    @Suppress("LongMethod")
    fun `F6 - resolve returns exactly the fence identities the race support attaches, for six kinds`() {
        val exercised = mutableListOf<String>()
        RegistryDeployment.withDeployment(harness) {
            val provider = createProvider("f6-p")
            val web = createBrowserClient("f6-web")
            val aud = "aud-f6-web"
            val binding = createBinding(provider.id, web.client.id, aud)
            val shared = WriteFenceTargets.upstreamAuthority("shared", provider.id.toString())
            val (_, human) = humanDependant(web.client.id, aud, extraFences = setOf(shared))

            val business = resolvedProvider(RegistrySide.BUSINESS, provider.id)
            business shouldBe setOf(shared)
            resolvedProvider(RegistrySide.SYSTEM, provider.id) shouldBe
                setOf(shared, WriteFenceTargets.upstreamAuthority("system", provider.id.toString()))
            exercised += "provider"

            val entry = enter(web.client.id, provider.id, aud)
            val webResolved = resolvedClient(web.client.id, aud, human.principalId, entry)
            webResolved.providerBindingFenceTargets shouldBe
                mapOf(binding.id to WriteFenceTargets.providerBinding(NS, provider.id, web.client.id, aud))
            exercised += "provider_binding"

            // The dependant's own identities (client audience and admission scope) are the resolve's, minus the three
            // identities no test attaches by hand (client, principal, client admission).
            // #1338: the entry adds exactly the provider's shared trust, its approval and its own binding.
            val pins = webResolved.entry.shouldNotBeNull().pins
            val entryFences =
                setOf(
                    shared,
                    WriteFenceTargets.entryApproval(pins.approvalId.toString()),
                    WriteFenceTargets.entryBinding(NS, pins.entryId.toString()),
                )
            (webResolved.fenceTargets intersect entryFences) shouldBe entryFences
            exercised += "entry"
            ownIdentities(webResolved.fenceTargets - entryFences, web.client.id, human.principalId, aud) shouldBe
                human.extraFences - business
            exercised += listOf("client_audience", "admission_scope")

            val conf = createConfidentialClient("f6-svc")
            val (sp, _) = createService(conf.client.id, "k-f6")
            val (_, service) = serviceDependant(conf.client.id, sp, "aud-f6-svc", "k-f6")
            val svcResolved = resolvedClient(conf.client.id, "aud-f6-svc", sp)
            ownIdentities(svcResolved.fenceTargets, conf.client.id, sp, "aud-f6-svc") shouldBe service.extraFences
            (WriteFenceTargets.serviceKey(NS, conf.client.id, "k-f6") in service.extraFences) shouldBe true
            exercised += "service_key"
        }
        exercised shouldContainExactly
            listOf("provider", "provider_binding", "entry", "client_audience", "admission_scope", "service_key")
    }

    private fun RegistryDeployment.resolvedProvider(
        side: RegistrySide,
        id: UUID,
    ): Set<FenceTarget> =
        r1.providerRegistry
            .resolve(side, id)
            .shouldBeInstanceOf<ProviderResolution.Resolved>()
            .provider.fenceTargets

    private fun RegistryDeployment.resolvedClient(
        clientId: UUID,
        audience: String,
        principalId: UUID,
        entry: VerifiedEntryRequest? = null,
    ) = (
        if (entry == null) {
            r1.clientRegistry.resolve(clientId, audience, principalId, BusinessScope.BUSINESS)
        } else {
            r1.clientRegistry.resolve(clientId, audience, principalId, BusinessScope.BUSINESS, entry)
        }
    ).shouldBeInstanceOf<ClientResolution.Resolved>()
        .admission

    private fun ownIdentities(
        targets: Set<FenceTarget>,
        clientId: UUID,
        principalId: UUID,
        audience: String,
    ): Set<FenceTarget> =
        targets -
            setOf(
                WriteFenceTargets.client(NS, clientId.toString()),
                WriteFenceTargets.principal(NS, principalId.toString()),
                WriteFenceTargets.clientAdmission(NS, clientId, principalId, audience),
            )

    private companion object {
        const val NS = RegistryDeployment.NS
    }
}
