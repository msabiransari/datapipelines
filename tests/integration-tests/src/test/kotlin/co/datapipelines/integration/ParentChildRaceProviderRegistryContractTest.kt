package co.datapipelines.integration

import co.datapipelines.application.registry.AdmissionCreateCmd
import co.datapipelines.application.registry.ClientUpdateCmd
import co.datapipelines.application.registry.ProviderBindingCreateCmd
import co.datapipelines.application.registry.ProviderUpdateCommand
import co.datapipelines.application.registry.RegistryCommandOutcome
import co.datapipelines.application.registry.ServiceUpdateCmd
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.ClientRegistry
import co.datapipelines.authorization.ClientResolution
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteFenceTargets
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/**
 * Two-replica parent/child races (#1293 round 4: A5 a, A5 b, A5 c — 5 parent/child pairs × both orders = 10 races).
 * Every race runs through [RegistryDeployment.race] (asserting `wait_event_type=Lock`) and finishes with an unaffected
 * control succeeding on replica 2.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ParentChildRaceProviderRegistryContractTest {
    private val database by lazy { SharedE2e.scratchDatabase("provider_registry_parent_child_1293") }
    private val harness by lazy { BusinessMetadataContractHarness(database) }

    @BeforeAll
    fun startDatabase() = harness.provisionAndMigrate()

    @Test
    fun `A5 a - provider trust disabled vs provider binding created in both orders`() {
        // Order 1: parent (provider disable) commits first -> binding is refused and no row exists.
        RegistryDeployment.withDeployment(harness) {
            val provider = createProvider("a5a-parent")
            val client = createBrowserClient("a5a-p").client
            val aud = "aud-a5a-p"
            val disableCmd = ProviderUpdateCommand(provider.revision, state = "DISABLED")
            val bindCmd = ProviderBindingCreateCmd(provider.id, client.id, aud, "SSO")

            val (disabled, bound) =
                race(
                    providerLockSql(provider.id),
                    first = { r1.systemService.updateProvider(superAdmin, provider.id, disableCmd) },
                    second = { r2.businessService.createProviderBinding(caller, bindCmd) },
                )

            disabled.shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            bound.shouldBeRefused(409, "provider_not_eligible")
            count("business_auth.provider_bindings", "provider_id = ?", provider.id) shouldBe 0L
            assertControlBindingOnR2("a5a-p-ctrl")
        }

        // Order 2: child (provider binding) commits first -> binding created, then closed with provider; dependant Denied.
        RegistryDeployment.withDeployment(harness) {
            val provider = createProvider("a5a-child")
            val client = createBrowserClient("a5a-c").client
            val aud = "aud-a5a-c"
            val sharedFence = WriteFenceTargets.upstreamAuthority(SHARED_NS, provider.id.toString())
            val (_, dep) = humanDependant(client.id, aud, extraFences = setOf(sharedFence))
            val ctrlClient = createBrowserClient("a5a-c-ctrl").client
            val (_, ctrlDep) = humanDependant(ctrlClient.id, "aud-a5a-c-ctrl")
            val bindCmd = ProviderBindingCreateCmd(provider.id, client.id, aud, "SSO")
            val disableCmd = ProviderUpdateCommand(provider.revision, state = "DISABLED")

            val (bound, disabled) =
                race(
                    providerLockSql(provider.id),
                    first = { r1.businessService.createProviderBinding(caller, bindCmd) },
                    second = { r2.systemService.updateProvider(superAdmin, provider.id, disableCmd) },
                )

            bound.shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            disabled.shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            count("business_auth.provider_bindings", "provider_id = ?", provider.id) shouldBe 1L
            admit(dep, r2).shouldBeInstanceOf<WriteAdmissionOutcome.Denied>().reason shouldBe FENCE_CLOSED
            admit(ctrlDep, r2).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
        }
    }

    @Test
    fun `A5 b - provider trust disabled vs write admission depending on it in both orders`() {
        // Order 1: parent (provider disable) commits first -> write admission is Denied(fence_closed), no row.
        RegistryDeployment.withDeployment(harness) {
            val provider = createProvider("a5b-parent")
            val client = createBrowserClient("a5b-p").client
            val sharedFence = WriteFenceTargets.upstreamAuthority(SHARED_NS, provider.id.toString())
            val (_, dep) = humanDependant(client.id, "aud-a5b-p", extraFences = setOf(sharedFence))
            val ctrlClient = createBrowserClient("a5b-p-ctrl").client
            val (_, ctrlDep) = humanDependant(ctrlClient.id, "aud-a5b-p-ctrl")
            val writeCmd = writeCommand(dep, r2)
            r2.baseReplica.admissionStore.provisionFences(writeCmd.fenceTargets.map(harness.digests::fenceKey))
            val disableCmd = ProviderUpdateCommand(provider.revision, state = "DISABLED")

            val (disabled, admitted) =
                race(
                    fenceLockSql(sharedFence),
                    first = { r1.systemService.updateProvider(superAdmin, provider.id, disableCmd) },
                    second = { r2.baseReplica.admissionStore.admit(writeCmd) },
                )

            disabled.shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            admitted.shouldBeInstanceOf<WriteAdmissionOutcome.Denied>().reason shouldBe FENCE_CLOSED
            count("public.write_admissions") shouldBe 0L
            admit(ctrlDep, r2).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
        }

        // Order 2: child (write admission) commits first -> Admitted, and provider disable answers 202 Pending.
        RegistryDeployment.withDeployment(harness) {
            val provider = createProvider("a5b-child")
            val client = createBrowserClient("a5b-c").client
            val sharedFence = WriteFenceTargets.upstreamAuthority(SHARED_NS, provider.id.toString())
            val (_, dep) = humanDependant(client.id, "aud-a5b-c", extraFences = setOf(sharedFence))
            val ctrlClient = createBrowserClient("a5b-c-ctrl").client
            val (_, ctrlDep) = humanDependant(ctrlClient.id, "aud-a5b-c-ctrl")
            val writeCmd = writeCommand(dep, r1)
            r1.baseReplica.admissionStore.provisionFences(writeCmd.fenceTargets.map(harness.digests::fenceKey))
            val disableCmd = ProviderUpdateCommand(provider.revision, state = "DISABLED")

            val (admitted, disabled) =
                race(
                    fenceLockSql(sharedFence),
                    first = { r1.baseReplica.admissionStore.admit(writeCmd) },
                    second = { r2.systemService.updateProvider(superAdmin, provider.id, disableCmd) },
                )

            admitted.shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
            disabled.shouldBeInstanceOf<RegistryCommandOutcome.Pending>()
            admit(ctrlDep, r2).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
        }
    }

    @Test
    fun `A5 c - client disabled vs provider binding created in both orders`() {
        // Parent first -> binding refused, no row.
        RegistryDeployment.withDeployment(harness) {
            val client = createBrowserClient("a5c-bind-p").client
            val disableCmd = ClientUpdateCmd(client.revision, state = "DISABLED")
            val bindCmd = ProviderBindingCreateCmd(RegistryDeployment.SEEDED_PROVIDER, client.id, "aud-a5c-bind-p", "SSO")

            val (disabled, bound) =
                race(
                    RegistryDeployment.LOCK_INSTALLATION,
                    first = { r1.businessService.updateClient(caller, client.id, disableCmd) },
                    second = { r2.businessService.createProviderBinding(caller, bindCmd) },
                )

            disabled.shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            bound.shouldBeRefused(409, "client_inactive")
            count("business_auth.provider_bindings", "client_id = ?", client.id) shouldBe 0L
            assertControlBindingOnR2("a5c-bind-p-ctrl")
        }

        // Child first -> binding exists, and ClientRegistry.resolve is Denied on r2.
        RegistryDeployment.withDeployment(harness) {
            val client = createBrowserClient("a5c-bind-c").client
            val aud = "aud-a5c-bind-c"
            val (_, dep) = humanDependant(client.id, aud)
            val bindCmd = ProviderBindingCreateCmd(RegistryDeployment.SEEDED_PROVIDER, client.id, aud, "SSO")
            val disableCmd = ClientUpdateCmd(client.revision, state = "DISABLED")

            val (bound, disabled) =
                race(
                    RegistryDeployment.LOCK_INSTALLATION,
                    first = { r1.businessService.createProviderBinding(caller, bindCmd) },
                    second = { r2.businessService.updateClient(caller, client.id, disableCmd) },
                )

            bound.shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            disabled.shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            count("business_auth.provider_bindings", "client_id = ?", client.id) shouldBe 1L
            r2.clientRegistry
                .resolve(client.id, aud, dep.principalId, BusinessScope.BUSINESS)
                .shouldBeInstanceOf<ClientResolution.Denied>()
                .reason shouldNotBe ClientRegistry.ENTRY_SELECTION_REQUIRED
            assertControlBindingOnR2("a5c-bind-c-ctrl")
        }
    }

    @Test
    fun `A5 c - client disabled vs service key added in both orders`() {
        // Parent first -> service key add refused, no new key row.
        RegistryDeployment.withDeployment(harness) {
            val client = createConfidentialClient("a5c-key-p").client
            val (_, svc) = createService(client.id, "k-init-p")
            val disableCmd = ClientUpdateCmd(client.revision, state = "DISABLED")
            val addKeyCmd = ServiceUpdateCmd(svc.mapping.revision, addKey = keyPin("k-raced-p"))

            val (disabled, added) =
                race(
                    RegistryDeployment.LOCK_INSTALLATION,
                    first = { r1.businessService.updateClient(caller, client.id, disableCmd) },
                    second = { r2.businessService.updateService(caller, client.id, addKeyCmd) },
                )

            disabled.shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            added.shouldBeRefused(409, "client_inactive")
            count("business_auth.service_keys", "client_id = ? AND kid = ?", client.id, "k-raced-p") shouldBe 0L
            assertControlBindingOnR2("a5c-key-p-ctrl")
        }

        // Child first -> key exists, client disabled, ClientRegistry.resolve is Denied on r2.
        RegistryDeployment.withDeployment(harness) {
            val client = createConfidentialClient("a5c-key-c").client
            val aud = "aud-a5c-key-c"
            val (svcPrincipal, svc) = createService(client.id, "k-init-c")
            serviceDependant(client.id, svcPrincipal, aud, "k-init-c")
            val addKeyCmd = ServiceUpdateCmd(svc.mapping.revision, addKey = keyPin("k-raced-c"))
            val disableCmd = ClientUpdateCmd(client.revision, state = "DISABLED")

            val (added, disabled) =
                race(
                    RegistryDeployment.LOCK_INSTALLATION,
                    first = { r1.businessService.updateService(caller, client.id, addKeyCmd) },
                    second = { r2.businessService.updateClient(caller, client.id, disableCmd) },
                )

            added.shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            disabled.shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            count("business_auth.service_keys", "client_id = ? AND kid = ?", client.id, "k-raced-c") shouldBe 1L
            r2.clientRegistry
                .resolve(client.id, aud, svcPrincipal, BusinessScope.BUSINESS)
                .shouldBeInstanceOf<ClientResolution.Denied>()
            assertControlBindingOnR2("a5c-key-c-ctrl")
        }
    }

    @Test
    fun `A5 c - client disabled vs admission created in both orders`() {
        // Parent first -> admission refused, no row.
        RegistryDeployment.withDeployment(harness) {
            val client = createBrowserClient("a5c-adm-p").client
            val person = biz.human(admin)
            val disableCmd = ClientUpdateCmd(client.revision, state = "DISABLED")
            val admitCmd = AdmissionCreateCmd(client.id, person, "aud-a5c-adm-p")

            val (disabled, created) =
                race(
                    RegistryDeployment.LOCK_INSTALLATION,
                    first = { r1.businessService.updateClient(caller, client.id, disableCmd) },
                    second = { r2.businessService.createAdmission(caller, admitCmd) },
                )

            disabled.shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            created.shouldBeRefused(409, "client_inactive")
            count("business_auth.client_admissions", "client_id = ? AND principal_id = ?", client.id, person) shouldBe 0L
            assertControlBindingOnR2("a5c-adm-p-ctrl")
        }

        // Child first -> admission exists, client disabled, ClientRegistry.resolve is Denied on r2.
        RegistryDeployment.withDeployment(harness) {
            val client = createBrowserClient("a5c-adm-c").client
            val aud = "aud-a5c-adm-c"
            val person = biz.human(admin)
            val admitCmd = AdmissionCreateCmd(client.id, person, aud)
            val disableCmd = ClientUpdateCmd(client.revision, state = "DISABLED")

            val (created, disabled) =
                race(
                    RegistryDeployment.LOCK_INSTALLATION,
                    first = { r1.businessService.createAdmission(caller, admitCmd) },
                    second = { r2.businessService.updateClient(caller, client.id, disableCmd) },
                )

            created.shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            disabled.shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            count("business_auth.client_admissions", "client_id = ? AND principal_id = ?", client.id, person) shouldBe 1L
            r2.clientRegistry
                .resolve(client.id, aud, person, BusinessScope.BUSINESS)
                .shouldBeInstanceOf<ClientResolution.Denied>()
                .reason shouldNotBe ClientRegistry.ENTRY_SELECTION_REQUIRED
            assertControlBindingOnR2("a5c-adm-c-ctrl")
        }
    }

    private fun RegistryDeployment.assertControlBindingOnR2(slug: String) {
        val ctrl = createBrowserClient(slug, on = r2).client
        createBinding(RegistryDeployment.SEEDED_PROVIDER, ctrl.id, "aud-$slug", on = r2)
    }

    private fun providerLockSql(id: UUID): String = "SELECT id FROM public.auth_providers WHERE id = '$id' FOR UPDATE"

    private companion object {
        const val SHARED_NS = "shared"
        const val FENCE_CLOSED = "fence_closed"
    }
}
