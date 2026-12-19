package co.datapipelines.application.registry

import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.EligibilityEvidence
import co.datapipelines.authorization.EligibilityVerdict
import co.datapipelines.authorization.TransitionCommand
import co.datapipelines.authorization.TransitionEligibility
import co.datapipelines.authorization.TransitionOutcome
import co.datapipelines.authorization.TransitionService
import co.datapipelines.authorization.TransitionView
import co.datapipelines.authorization.VerifiedTransitionContext
import co.datapipelines.authorization.WriteFenceTargets
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.time.Instant
import java.util.UUID

/** Synchronous terminal outcomes and recovery of a pending receipt on real PostgreSQL. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RegistryTerminalOutcomeIntegrationTest {
    private val rig = RegistryRig()

    @BeforeEach
    fun reset() = rig.reset()

    @AfterAll
    fun close() = rig.close()

    @Test
    fun `C3 a - synchronous finalization failure settles a rejected receipt`() {
        rig.bed.withSystemAuthority(eligibility = { overrideRecheck(it, EligibilityVerdict.Changed("fixture_changed")) }) { authority ->
            assertFailedClosure(rig.systemOver(authority))
            rig.text("SELECT state FROM public.write_transitions") shouldBe "failed"
        }
    }

    @Test
    fun `C3 a - termination after the locked write settles a rejected receipt`() {
        rig.bed.withSystemAuthority(
            eligibility = { overrideRecheck(it, EligibilityVerdict.Unavailable("fixture_unavailable")) },
            decorate = { service ->
                object : TransitionService by service {
                    override fun begin(
                        command: TransitionCommand,
                        verifiedContext: VerifiedTransitionContext,
                    ): TransitionOutcome {
                        val pending = service.begin(command, verifiedContext).shouldBeInstanceOf<TransitionOutcome.Pending>()
                        return TransitionOutcome.Terminated(pending.transitionId)
                    }
                }
            },
        ) { authority -> assertFailedClosure(rig.systemOver(authority)) }
    }

    @Test
    fun `C3 b - a completed transition repairs its pending receipt exactly once`() {
        val admin = rig.superAdmin()
        val provider = rig.createProvider(admin)
        val command = disable(provider)
        rig.system.updateProvider(admin, provider.id, command).shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        val original = requireNotNull(rig.text("SELECT result_ref FROM public.auth_registry_commands"))
        rig.bed.migrator.update("UPDATE public.auth_registry_commands SET state = 'PENDING'") shouldBe 1

        val replay = rig.system.updateProvider(admin, provider.id, command).shouldBeInstanceOf<RegistryCommandOutcome.Replayed>()
        replay.status shouldBe RegistryCommandOutcome.HTTP_OK
        replay.result shouldBe ReceiptResult(provider.id, "DISABLED", provider.revision + 1)
        rig.text("SELECT state || '|' || result_ref FROM public.auth_registry_commands") shouldBe "APPLIED|$original"
        val settled = rig.text("SELECT row_to_json(r)::text FROM public.auth_registry_commands r")
        rig.system.updateProvider(admin, provider.id, command) shouldBe replay
        rig.text("SELECT row_to_json(r)::text FROM public.auth_registry_commands r") shouldBe settled
        rig.count("public.write_transitions") shouldBe 1L
    }

    private fun assertFailedClosure(system: SystemAuthProviderService) {
        val admin = rig.superAdmin()
        val provider = rig.createProvider(admin)
        val command = disable(provider)
        val first = system.updateProvider(admin, provider.id, command).shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
        first.status shouldBe HTTP_CONFLICT
        first.reason shouldBe "transition_failed"
        val id = requireNotNull(first.transitionId)
        rig.text("SELECT state || '|' || result_ref FROM public.auth_registry_commands WHERE transition_id = ?", id) shouldBe
            "REJECTED|rejected:transition_failed"
        rig.providerRow(provider.id).substringBeforeLast('|') shouldBe "DISABLED|true|${provider.revision + 1}"
        rig.fence(WriteFenceTargets.upstreamAuthority("shared", provider.id.toString())).closed shouldBe true

        val replay = system.updateProvider(admin, provider.id, command).shouldBeInstanceOf<RegistryCommandOutcome.Replayed>()
        replay.status shouldBe HTTP_CONFLICT
        replay.reason shouldBe "transition_failed"
        replay.transitionId shouldBe id
        replay.result shouldBe null
        rig.count("public.auth_registry_audit", "provider_id = ? AND action = 'provider.update'", provider.id) shouldBe 3L
        rig.count("public.auth_registry_audit", "provider_id = ? AND reason_code = 'transition_failed'", provider.id) shouldBe 1L
        rig.count("public.auth_registry_audit", "provider_id = ? AND outcome = 'REPEATED'", provider.id) shouldBe 1L
    }

    private fun disable(provider: ProviderView): ProviderUpdateCommand =
        ProviderUpdateCommand(provider.revision, state = "DISABLED", idempotencyKey = "terminal-outcome")

    private fun overrideRecheck(
        real: TransitionEligibility,
        verdict: EligibilityVerdict,
    ): TransitionEligibility =
        object : TransitionEligibility by real {
            override fun recheck(
                transition: TransitionView,
                evidence: EligibilityEvidence,
                lockedEpochs: Map<Digest32, Long>,
                now: Instant,
            ): EligibilityVerdict {
                real.recheck(transition, evidence, lockedEpochs, now) shouldBe EligibilityVerdict.Eligible
                return verdict
            }
        }

    private companion object {
        const val HTTP_CONFLICT = 409
    }
}
