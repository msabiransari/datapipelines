package co.datapipelines.integration

import co.datapipelines.application.registry.AdmissionUpdateCmd
import co.datapipelines.application.registry.ClientUpdateCmd
import co.datapipelines.application.registry.RegistryCommandOutcome
import co.datapipelines.application.registry.TenantBindingCreateCmd
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.ClientRegistry
import co.datapipelines.authorization.ClientResolution
import co.datapipelines.authorization.WriteFenceTargets
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Two-replica parent/child and same-row conflict races (#1293 round 4: A5 d, A5 e, A5 f).
 * Every race runs through [RegistryDeployment.race] (asserting `wait_event_type=Lock`) and finishes with an unaffected
 * control succeeding on replica 2.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ConflictRaceProviderRegistryContractTest {
    private val database by lazy { SharedE2e.scratchDatabase("provider_registry_conflict_races_1293") }
    private val harness by lazy { BusinessMetadataContractHarness(database) }

    @BeforeAll
    fun startDatabase() = harness.provisionAndMigrate()

    @Test
    fun `A5 d - admission disabled vs tenant binding created in both orders`() {
        // Parent first -> tenant binding refused, no row.
        RegistryDeployment.withDeployment(harness) {
            biz.applied(BusinessAdminCommand.SetMultiTenantMode(true), admin)
            val t1 = biz.tenant(admin)
            val client = createBrowserClient("a5d-p").client
            val person = biz.human(admin)
            val adm = createAdmission(client.id, person, "aud-a5d-p")
            val disableCmd = AdmissionUpdateCmd(adm.revision, status = "DISABLED")
            val bindCmd = TenantBindingCreateCmd(adm.id, "tenant", t1)

            val (disabled, bound) =
                race(
                    RegistryDeployment.LOCK_INSTALLATION,
                    first = { r1.businessService.updateAdmission(caller, adm.id, disableCmd) },
                    second = { r2.businessService.createTenantBinding(caller, bindCmd) },
                )

            disabled.shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            bound.shouldBeRefused(409, "admission_inactive")
            count("business_auth.admission_scopes", "admission_id = ? AND tenant_id = ?", adm.id, t1) shouldBe 0L
            assertControlClientOnR2("a5d-p-ctrl")
        }

        // Child first -> tenant binding exists, admission disabled, resolution on r2 is Denied.
        RegistryDeployment.withDeployment(harness) {
            biz.applied(BusinessAdminCommand.SetMultiTenantMode(true), admin)
            val t1 = biz.tenant(admin)
            val client = createBrowserClient("a5d-c").client
            val aud = "aud-a5d-c"
            val person = biz.human(admin)
            val adm = createAdmission(client.id, person, aud)
            val bindCmd = TenantBindingCreateCmd(adm.id, "tenant", t1)
            val disableCmd = AdmissionUpdateCmd(adm.revision, status = "DISABLED")

            val (bound, disabled) =
                race(
                    RegistryDeployment.LOCK_INSTALLATION,
                    first = { r1.businessService.createTenantBinding(caller, bindCmd) },
                    second = { r2.businessService.updateAdmission(caller, adm.id, disableCmd) },
                )

            bound.shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            disabled.shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            count("business_auth.admission_scopes", "admission_id = ? AND tenant_id = ?", adm.id, t1) shouldBe 1L
            r2.clientRegistry
                .resolve(client.id, aud, person, BusinessScope.tenant(t1))
                .shouldBeInstanceOf<ClientResolution.Denied>()
                .reason shouldNotBe ClientRegistry.ENTRY_SELECTION_REQUIRED
            assertControlClientOnR2("a5d-c-ctrl")
        }
    }

    @Test
    fun `A5 e - same row disabled twice at once applies once and rejects second with 409 revision_mismatch`() {
        RegistryDeployment.withDeployment(harness) {
            val client = createBrowserClient("a5e").client
            val clientFence = WriteFenceTargets.client(RegistryDeployment.NS, client.id.toString())
            r1.baseReplica.admissionStore.provisionFences(listOf(harness.digests.fenceKey(clientFence)))
            val fenceBefore = fence(clientFence)
            val cmd1 = ClientUpdateCmd(client.revision, state = "DISABLED", idempotencyKey = "a5e-k1")
            val cmd2 = ClientUpdateCmd(client.revision, state = "DISABLED", idempotencyKey = "a5e-k2")

            val (firstOutcome, secondOutcome) =
                race(
                    RegistryDeployment.LOCK_INSTALLATION,
                    first = { r1.businessService.updateClient(caller, client.id, cmd1) },
                    second = { r2.businessService.updateClient(caller, client.id, cmd2) },
                )

            firstOutcome.shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            val refused = secondOutcome.shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
            refused.status shouldBe HTTP_CONFLICT
            refused.reason shouldBe REVISION_MISMATCH
            count("public.write_transitions", "authority_id = ?", client.id.toString()) shouldBe 1L
            val fenceAfter = fence(clientFence)
            fenceAfter.closed shouldBe true
            fenceAfter.epoch shouldBe (fenceBefore.epoch ?: 0L) + 1L
            assertControlClientOnR2("a5e-ctrl")
        }
    }

    @Test
    fun `A5 f - same row disable against restore rejects second 409 and never leaves fence open with row disabled`() {
        // Order 1: disable commits first (rev 1 -> 2), concurrent restore on rev 1 answers 409 revision_mismatch.
        RegistryDeployment.withDeployment(harness) {
            val client = createBrowserClient("a5f-dis").client
            val clientFence = WriteFenceTargets.client(RegistryDeployment.NS, client.id.toString())
            r1.baseReplica.admissionStore.provisionFences(listOf(harness.digests.fenceKey(clientFence)))
            val disableCmd = ClientUpdateCmd(client.revision, state = "DISABLED", idempotencyKey = "a5f-d1")
            val restoreCmd = ClientUpdateCmd(client.revision, state = "ACTIVE", idempotencyKey = "a5f-r1")

            val (disabled, restored, violations) =
                raceWhileObservingClientFence(client.id, clientFence) {
                    race(
                        RegistryDeployment.LOCK_INSTALLATION,
                        first = { r1.businessService.updateClient(caller, client.id, disableCmd) },
                        second = { r2.businessService.updateClient(caller, client.id, restoreCmd) },
                    )
                }

            disabled.shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            val refused = restored.shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
            refused.status shouldBe HTTP_CONFLICT
            refused.reason shouldBe REVISION_MISMATCH
            violations shouldBe 0
            clientState(client.id) shouldBe "DISABLED"
            fence(clientFence).closed shouldBe true
            assertControlClientOnR2("a5f-dis-ctrl")
        }

        // Order 2: restore commits first (rev 2 -> 3), concurrent disable on rev 2 answers 409 revision_mismatch.
        RegistryDeployment.withDeployment(harness) {
            val client = createBrowserClient("a5f-res").client
            val clientFence = WriteFenceTargets.client(RegistryDeployment.NS, client.id.toString())
            r1.baseReplica.admissionStore.provisionFences(listOf(harness.digests.fenceKey(clientFence)))
            r1.businessService
                .updateClient(caller, client.id, ClientUpdateCmd(client.revision, state = "DISABLED"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            val disabledRev = client.revision + 1
            val restoreCmd = ClientUpdateCmd(disabledRev, state = "ACTIVE", idempotencyKey = "a5f-r2")
            val disableCmd = ClientUpdateCmd(disabledRev, state = "DISABLED", idempotencyKey = "a5f-d2")

            val (restored, disabled, violations) =
                raceWhileObservingClientFence(client.id, clientFence) {
                    race(
                        RegistryDeployment.LOCK_INSTALLATION,
                        first = { r1.businessService.updateClient(caller, client.id, restoreCmd) },
                        second = { r2.businessService.updateClient(caller, client.id, disableCmd) },
                    )
                }

            restored.shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            val refused = disabled.shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
            refused.status shouldBe HTTP_CONFLICT
            refused.reason shouldBe REVISION_MISMATCH
            violations shouldBe 0
            clientState(client.id) shouldBe "ACTIVE"
            fence(clientFence).closed shouldBe false
            assertControlClientOnR2("a5f-res-ctrl")
        }
    }

    private fun <A, B> RegistryDeployment.raceWhileObservingClientFence(
        clientId: UUID,
        target: co.datapipelines.authorization.FenceTarget,
        runRace: () -> Pair<A, B>,
    ): Triple<A, B, Int> {
        val stop = AtomicBoolean(false)
        val violations = AtomicInteger(0)
        val watcher =
            CompletableFuture.runAsync {
                while (!stop.get()) {
                    if (isDisabledWithOpenFence(clientId, target)) violations.incrementAndGet()
                    Thread.sleep(POLL_MS)
                }
            }
        return try {
            val (a, b) = runRace()
            if (isDisabledWithOpenFence(clientId, target)) violations.incrementAndGet()
            Triple(a, b, violations.get())
        } finally {
            stop.set(true)
            watcher.join()
        }
    }

    private fun RegistryDeployment.isDisabledWithOpenFence(
        clientId: UUID,
        target: co.datapipelines.authorization.FenceTarget,
    ): Boolean =
        r2.jdbc.queryForObject(
            """
            SELECT EXISTS (
                SELECT 1
                  FROM business_auth.clients c
                  JOIN public.write_fences f ON f.fence_key = ?
                 WHERE c.id = ? AND c.state = 'DISABLED' AND f.closed = FALSE
            )
            """.trimIndent(),
            Boolean::class.java,
            harness.digests.fenceKey(target).bytes(),
            clientId,
        ) == true

    private fun RegistryDeployment.clientState(id: UUID): String =
        requireNotNull(biz.text("SELECT state FROM business_auth.clients WHERE id = ?", id))

    private fun RegistryDeployment.assertControlClientOnR2(slug: String) {
        createBrowserClient(slug, on = r2)
    }

    private companion object {
        const val HTTP_CONFLICT = 409
        const val REVISION_MISMATCH = "revision_mismatch"
        const val POLL_MS = 2L
    }
}
