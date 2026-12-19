package co.datapipelines.integration

import co.datapipelines.application.registry.ProviderBindingUpdateCmd
import co.datapipelines.application.registry.ProviderUpdateCommand
import co.datapipelines.application.registry.RegistryCommandOutcome
import co.datapipelines.application.registry.RegistryDigests
import co.datapipelines.application.registry.RevokeByRevisionCmd
import co.datapipelines.auth.AuthProviderRow
import co.datapipelines.authorization.ProviderResolution
import co.datapipelines.authorization.RegistrySide
import co.datapipelines.authorization.TransitionAudience
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteFenceTargets
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/**
 * Two-replica pending settlement, proof redaction, drift refusal, pending replay, and secret log redaction
 * (#1293 round 4: A1 f, A1 g, A1 h, A3 e, A3 g).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PendingProviderRegistryContractTest {
    private val database by lazy { SharedE2e.scratchDatabase("provider_registry_pending_1293") }
    private val harness by lazy { BusinessMetadataContractHarness(database) }

    @BeforeAll
    fun startDatabase() = harness.provisionAndMigrate()

    @Test
    fun `A1 f and A1 g - pending provider disable blocks replica 2, hides proof from logs and audit, and replays 200 after sweep`() {
        RegistryDeployment.withDeployment(harness) {
            val providerA = createProvider("pend-a")
            val providerB = createProvider("pend-b")
            val client = createBrowserClient("pend-web")
            val aud = "aud-pend-web"
            createBinding(providerA.id, client.client.id, aud, "A")
            createBinding(providerB.id, client.client.id, aud, "B")
            val depA = humanDependant(client.client.id, aud, extraFences = setOf(sharedFence(providerA.id))).second
            val depB = humanDependant(client.client.id, aud, extraFences = setOf(sharedFence(providerB.id))).second
            admit(depA, r1).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()

            val disable = ProviderUpdateCommand(providerA.revision, state = AuthProviderRow.STATE_DISABLED, idempotencyKey = "a1f-dis")
            val (firstOutcome, logs) =
                RegistryDeployment.captureRootLogs { r1.systemService.updateProvider(superAdmin, providerA.id, disable) }
            val pending = firstOutcome.shouldBeInstanceOf<RegistryCommandOutcome.Pending>()
            val proof = pending.proof.shouldNotBeNull()
            pending.statusUrl shouldBe TransitionAudience.SYSTEM.statusUrl(pending.transitionId)
            val receiptRow =
                biz.text(
                    "SELECT state || '|' || transition_id FROM public.auth_registry_commands WHERE transition_id = ?",
                    pending.transitionId,
                )
            receiptRow shouldBe "PENDING|${pending.transitionId}"

            // A1 g: proof is absent from captured root logs (non-empty floor), both audit tables, and non-proof body fields.
            logs.size shouldBeGreaterThan 0
            logs.joinToString("\n") shouldNotContain proof
            auditDump("public.auth_registry_audit") shouldNotContain proof
            auditDump("business_auth.audit_events") shouldNotContain proof
            pending.statusUrl shouldNotContain proof
            pending.transitionId.toString() shouldNotContain proof

            // Replica 2 immediately denies providerA and dependants on providerA, while providerB stays admitted.
            r2.providerRegistry.resolve(RegistrySide.BUSINESS, providerA.id).shouldBeInstanceOf<ProviderResolution.Denied>()
            admit(depA, r2) shouldBe WriteAdmissionOutcome.Denied(reason = "fence_closed")
            admit(depB, r2).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()

            // Settle and sweep: identical retry replays 200 APPLIED with null proof.
            biz.sweep(r2.baseReplica)
            val replayed =
                r2.systemService
                    .updateProvider(superAdmin, providerA.id, disable)
                    .shouldBeInstanceOf<RegistryCommandOutcome.Replayed>()
            replayed.status shouldBe RegistryCommandOutcome.HTTP_OK
            replayed.state shouldBe "APPLIED"
            replayed.pending shouldBe null
            biz.text("SELECT state FROM public.auth_registry_commands WHERE transition_id = ?", pending.transitionId) shouldBe "APPLIED"
            biz.text("SELECT state FROM public.write_transitions WHERE transition_id = ?", pending.transitionId) shouldBe "completed"
        }
    }

    @Test
    fun `A1 h - revoking a binding while its disable is pending prevents finalization and settles REJECTED`() {
        RegistryDeployment.withDeployment(harness) {
            val provider = createProvider("a1h-idp")
            val client = createBrowserClient("a1h-web")
            val aud = "aud-a1h-web"
            val binding = createBinding(provider.id, client.client.id, aud)
            val bindingFence = WriteFenceTargets.providerBinding(RegistryDeployment.NS, provider.id, client.client.id, aud)
            val dep = humanDependant(client.client.id, aud, extraFences = setOf(bindingFence)).second
            admit(dep, r1).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()

            val disable = ProviderBindingUpdateCmd(binding.revision, state = "DISABLED", idempotencyKey = "a1h-dis")
            val pending =
                r1.businessService
                    .updateProviderBinding(caller, binding.id, disable)
                    .shouldBeInstanceOf<RegistryCommandOutcome.Pending>()
            r2.businessService
                .revokeProviderBinding(caller, binding.id, RevokeByRevisionCmd(binding.revision + 1, "revoked while pending"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()

            biz.sweep(r2.baseReplica)
            val retry =
                r2.businessService
                    .updateProviderBinding(caller, binding.id, disable)
                    .shouldBeInstanceOf<RegistryCommandOutcome.Replayed>()
            retry.status shouldBe HTTP_CONFLICT
            retry.state shouldBe "REJECTED"
            retry.reason shouldBe "transition_failed"
            biz.text(
                "SELECT state || '|' || result_ref FROM business_auth.command_receipts WHERE transition_id = ?",
                pending.transitionId,
            ) shouldBe "REJECTED|rejected:transition_failed"
            fence(bindingFence).closed.shouldBeTrue()
        }
    }

    @Test
    fun `A1 h control - an untouched disabled binding settles APPLIED after sweep`() {
        RegistryDeployment.withDeployment(harness) {
            val provider = createProvider("a1h-ctrl")
            val client = createBrowserClient("a1h-cweb")
            val aud = "aud-a1h-cweb"
            val binding = createBinding(provider.id, client.client.id, aud)
            val bindingFence = WriteFenceTargets.providerBinding(RegistryDeployment.NS, provider.id, client.client.id, aud)
            val dep = humanDependant(client.client.id, aud, extraFences = setOf(bindingFence)).second
            admit(dep, r1).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()

            val disable = ProviderBindingUpdateCmd(binding.revision, state = "DISABLED", idempotencyKey = "a1h-ctrl-dis")
            val pending =
                r1.businessService
                    .updateProviderBinding(caller, binding.id, disable)
                    .shouldBeInstanceOf<RegistryCommandOutcome.Pending>()
            biz.sweep(r2.baseReplica)
            val retry =
                r2.businessService
                    .updateProviderBinding(caller, binding.id, disable)
                    .shouldBeInstanceOf<RegistryCommandOutcome.Replayed>()
            retry.status shouldBe RegistryCommandOutcome.HTTP_OK
            retry.state shouldBe "APPLIED"
            biz.text("SELECT state FROM business_auth.command_receipts WHERE transition_id = ?", pending.transitionId) shouldBe "APPLIED"
        }
    }

    @Test
    fun `A3 e - pending repeat answers 202, settled repeat answers 200, and drifted repeat answers 409 with one effect`() {
        RegistryDeployment.withDeployment(harness) {
            val provider = createProvider("a3e-ok")
            val client = createBrowserClient("a3e-web")
            val aud = "aud-a3e-web"
            createBinding(provider.id, client.client.id, aud)
            val dep = humanDependant(client.client.id, aud, extraFences = setOf(sharedFence(provider.id))).second
            admit(dep, r1).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()

            val disable = ProviderUpdateCommand(provider.revision, state = AuthProviderRow.STATE_DISABLED, idempotencyKey = "a3e-1")
            val pending =
                r1.systemService
                    .updateProvider(superAdmin, provider.id, disable)
                    .shouldBeInstanceOf<RegistryCommandOutcome.Pending>()
            val transitionsBefore = count("public.write_transitions")
            val whilePending =
                r2.systemService
                    .updateProvider(superAdmin, provider.id, disable)
                    .shouldBeInstanceOf<RegistryCommandOutcome.Replayed>()
            whilePending.status shouldBe RegistryCommandOutcome.HTTP_ACCEPTED
            whilePending.transitionId shouldBe pending.transitionId
            whilePending.pending.shouldNotBeNull().proof shouldBe null
            count("public.write_transitions") shouldBe transitionsBefore

            biz.sweep(r2.baseReplica)
            val afterSettle =
                r2.systemService
                    .updateProvider(superAdmin, provider.id, disable)
                    .shouldBeInstanceOf<RegistryCommandOutcome.Replayed>()
            afterSettle.status shouldBe RegistryCommandOutcome.HTTP_OK
            afterSettle.state shouldBe "APPLIED"
            val appliedAudits =
                count(
                    "public.auth_registry_audit",
                    "provider_id = ? AND action = 'provider.update' AND outcome IN ('ALLOWED','PENDING')",
                    provider.id,
                )
            appliedAudits shouldBe 1L
            val expectedRev = (provider.revision + 1).toString()
            biz.text("SELECT revision::text FROM public.auth_providers WHERE id = ?", provider.id) shouldBe expectedRev

            // Second pending command whose transition fails on drift.
            assertDriftedPendingRepeatFails(client.client.id, aud)
        }
    }

    private fun RegistryDeployment.assertDriftedPendingRepeatFails(
        clientId: UUID,
        aud: String,
    ) {
        val provider2 = createProvider("a3e-fail")
        val dep2 = humanDependant(clientId, aud, extraFences = setOf(sharedFence(provider2.id))).second
        admit(dep2, r1).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
        val disable2 = ProviderUpdateCommand(provider2.revision, state = AuthProviderRow.STATE_DISABLED, idempotencyKey = "a3e-2")
        val pending2 =
            r1.systemService
                .updateProvider(superAdmin, provider2.id, disable2)
                .shouldBeInstanceOf<RegistryCommandOutcome.Pending>()
        r2.systemService
            .updateProvider(superAdmin, provider2.id, ProviderUpdateCommand(provider2.revision + 1, displayName = "Drifted"))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        biz.sweep(r2.baseReplica)
        val failed =
            r2.systemService
                .updateProvider(superAdmin, provider2.id, disable2)
                .shouldBeInstanceOf<RegistryCommandOutcome.Replayed>()
        failed.status shouldBe HTTP_CONFLICT
        failed.reason shouldBe "transition_failed"
        biz.text("SELECT state FROM public.auth_registry_commands WHERE transition_id = ?", pending2.transitionId) shouldBe "REJECTED"
        val pendingAudits =
            count(
                "public.auth_registry_audit",
                "provider_id = ? AND action = 'provider.update' AND outcome = 'PENDING'",
                provider2.id,
            )
        pendingAudits shouldBe 1L
    }

    @Test
    fun `A3 g - client_secret and its SHA-256 hex never appear in captured root logs`() {
        RegistryDeployment.withDeployment(harness) {
            val provider = createProvider("a3g-log")
            val secret = "raw-client-secret-${UUID.randomUUID()}"
            val (_, logs) =
                RegistryDeployment.captureRootLogs {
                    r1.systemService
                        .updateProvider(
                            superAdmin,
                            provider.id,
                            ProviderUpdateCommand(provider.revision, clientSecret = secret, idempotencyKey = "a3g-log-k"),
                        ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
                }
            logs.size shouldBeGreaterThan 0
            val joined = logs.joinToString("\n")
            joined shouldNotContain secret
            joined shouldNotContain RegistryDigests.sha256Hex(secret)
        }
    }

    private fun sharedFence(providerId: UUID) = WriteFenceTargets.upstreamAuthority("shared", providerId.toString())

    private fun auditDump(table: String): String =
        harness.migrator.queryForList("SELECT row_to_json(a)::text FROM $table a", String::class.java).joinToString("\n")

    private companion object {
        const val HTTP_CONFLICT = 409
    }
}
