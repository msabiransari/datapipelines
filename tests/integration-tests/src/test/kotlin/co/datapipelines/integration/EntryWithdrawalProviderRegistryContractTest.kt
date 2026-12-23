package co.datapipelines.integration

import co.datapipelines.application.registry.EntryWithdrawCommand
import co.datapipelines.application.registry.RegistryCommandOutcome
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.authorization.WriteAdmissionOutcome
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/** #1338: the withdrawal of one entry approval against admitted writes, repeats and crashes, on two replicas. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EntryWithdrawalProviderRegistryContractTest {
    private val database by lazy { SharedE2e.scratchDatabase("provider_registry_entry_withdrawal_1338") }
    private val harness by lazy { BusinessMetadataContractHarness(database) }

    @BeforeAll
    fun startDatabase() = harness.provisionAndMigrate()

    @Test
    fun `a withdrawal that commits first denies the write waiting on its fence and leaves the sibling admitted`() {
        RegistryDeployment.withDeployment(harness) {
            val provider = createProvider("ew-first").id
            val one = lineage(provider, "ew-first-1")
            val two = lineage(provider, "ew-first-2")
            val command = one.withdrawCommand()
            val write = writeCommand(one.dependant, r2)
            r2.baseReplica.admissionStore.provisionFences(write.fenceTargets.map(harness.digests::fenceKey))

            val (withdrawn, admission) =
                race(
                    fenceLockSql(one.approvalFence),
                    first = { r1.systemService.withdrawEntry(superAdmin, provider, command) },
                    second = { r2.baseReplica.admissionStore.admit(write) },
                )

            withdrawn.shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>().status shouldBe RegistryCommandOutcome.HTTP_OK
            admission shouldBe WriteAdmissionOutcome.Denied(reason = FENCE_CLOSED)
            count("public.write_admissions") shouldBe 0L
            admitLineage(two, r2)
            assertRepeatsChangeNothing(one, two, command)
        }
    }

    @Test
    fun `a write admitted first leaves the withdrawal pending until its receipt settles, and one repeat applies nothing twice`() {
        RegistryDeployment.withDeployment(harness) {
            val provider = createProvider("ew-second").id
            val one = lineage(provider, "ew-second-1")
            val two = lineage(provider, "ew-second-2")
            val command = one.withdrawCommand()
            val write = writeCommand(one.dependant, r1)
            r1.baseReplica.admissionStore.provisionFences(write.fenceTargets.map(harness.digests::fenceKey))

            val (admission, withdrawal) =
                race(
                    fenceLockSql(one.approvalFence),
                    first = { r1.baseReplica.admissionStore.admit(write) },
                    second = { r2.systemService.withdrawEntry(superAdmin, provider, command) },
                )

            val open = admission.shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>().record
            val pending = withdrawal.shouldBeInstanceOf<RegistryCommandOutcome.Pending>()
            // The launch proof travels in a response header only: no rendering of the result carries it.
            pending.toString().contains(pending.proof.shouldNotBeNull()) shouldBe false
            admit(one.dependant, r1) shouldBe WriteAdmissionOutcome.Denied(reason = FENCE_CLOSED)
            admitLineage(two, r1)
            val waiting =
                r1.systemService
                    .withdrawEntry(superAdmin, provider, command)
                    .shouldBeInstanceOf<RegistryCommandOutcome.Replayed>()
            Triple(waiting.status, waiting.state, waiting.transitionId) shouldBe
                Triple(RegistryCommandOutcome.HTTP_ACCEPTED, "PENDING", pending.transitionId)
            waiting.pending.shouldNotBeNull().proof shouldBe null

            settleLineageWrite(open, r2)

            r1.systemService.withdrawEntry(superAdmin, provider, command).shouldReplay(pending.transitionId)
            assertRepeatsChangeNothing(one, two, command)
        }
    }

    @Test
    fun `a replica that resolved the entry before the withdrawal refuses its next recheck and resolve`() {
        RegistryDeployment.withDeployment(harness) {
            val provider = createProvider("ew-warm").id
            val one = lineage(provider, "ew-warm-1")
            val two = lineage(provider, "ew-warm-2")
            listOf(one.resolveOn(r2), one.recheckOn(r2)) shouldBe listOf(RESOLVED, RESOLVED)

            r1.systemService
                .withdrawEntry(superAdmin, provider, one.withdrawCommand())
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()

            listOf(one.recheckOn(r2), one.resolveOn(r2)) shouldBe listOf(WITHDRAWN, WITHDRAWN)
            listOf(two.recheckOn(r2), two.resolveOn(r2)) shouldBe listOf(RESOLVED, RESOLVED)
        }
    }

    @Test
    fun `a withdrawal whose connection dies before the commit leaves nothing and its retry applies once`() {
        RegistryDeployment.withDeployment(harness) {
            val provider = createProvider("ew-crash").id
            val one = lineage(provider, "ew-crash-1")
            val two = lineage(provider, "ew-crash-2")
            val command = one.withdrawCommand()
            listOf(one, two).forEach { settleLineageWrite(admitLineage(it, r1), r1) }
            val before = fence(one.approvalFence)

            val lost =
                harness.crashWhileWaiting(fenceLockSql(one.approvalFence)) {
                    r1.systemService.withdrawEntry(superAdmin, provider, command)
                }

            lost.shouldBeRefused(HTTP_UNAVAILABLE, "metadata_unavailable")
            biz.text("SELECT state FROM public.auth_entry_approvals WHERE approval_id = ?", one.pins.approvalId) shouldBe "ACTIVE"
            count("public.write_transitions") shouldBe 0L
            count("public.auth_registry_commands", "command_kind = 'entry.withdraw'") shouldBe 0L
            successfulWithdrawals() shouldBe emptyList()
            fence(one.approvalFence) shouldBe before
            before.closed shouldBe false
            one.recheckOn(r2) shouldBe RESOLVED

            r2.systemService
                .withdrawEntry(superAdmin, provider, command)
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            assertRepeatsChangeNothing(one, two, command)
        }
    }

    @Test
    fun `an answer lost after the commit is repeated by a fresh replica with the same transition`() {
        RegistryDeployment.withDeployment(harness) {
            val provider = createProvider("ew-lost").id
            val one = lineage(provider, "ew-lost-1")
            val two = lineage(provider, "ew-lost-2")
            val command = one.withdrawCommand()
            settleLineageWrite(admitLineage(two, r1), r1)
            r1.systemService.withdrawEntry(superAdmin, provider, command)
            val transition = transitionOf(one.pins.approvalId.toString())

            harness.openReplica().use { base ->
                RegistryContractReplica(base, harness.digests, RegistryContractReplica.newKeyBase64()).use { fresh ->
                    fresh.systemService.withdrawEntry(superAdmin, provider, command).shouldReplay(transition)
                }
            }
            assertRepeatsChangeNothing(one, two, command)
        }
    }

    @Test
    fun `a withdrawal pending at a restart settles on the new replicas with one receipt`() {
        var before: Restarted? = null
        RegistryDeployment.withDeployment(harness) {
            val provider = createProvider("ew-restart").id
            val one = lineage(provider, "ew-restart-1")
            val two = lineage(provider, "ew-restart-2")
            val command = one.withdrawCommand()
            admitLineage(two, r1)
            admitLineage(one, r1)
            val pending =
                r1.systemService
                    .withdrawEntry(superAdmin, provider, command)
                    .shouldBeInstanceOf<RegistryCommandOutcome.Pending>()
            before = Restarted(admin, superAdmin, one, two, command, pending.transitionId)
        }
        val stopped = requireNotNull(before)
        RegistryDeployment.withDeployment(harness, reopen = stopped.admin) {
            val one = stopped.one
            biz.text("SELECT state FROM public.write_transitions WHERE transition_id = ?", stopped.transition) shouldBe "pending"
            one.recheckOn(r1) shouldBe WITHDRAWN

            biz.sweep(r2.baseReplica)

            r1.systemService.withdrawEntry(stopped.caller, one.providerId, stopped.command).shouldReplay(stopped.transition)
            assertWithdrawnOnce(one, stopped.two)
        }
    }

    /** The same command twice more, once on each replica: the same transition, and the counts of one withdrawal. */
    private fun RegistryDeployment.assertRepeatsChangeNothing(
        one: EntryLineage,
        two: EntryLineage,
        command: EntryWithdrawCommand,
    ) {
        assertWithdrawnOnce(one, two)
        val transition = transitionOf(one.pins.approvalId.toString())
        listOf(r1, r2).forEach { replica ->
            replica.systemService.withdrawEntry(superAdmin, one.providerId, command).shouldReplay(transition)
            assertWithdrawnOnce(one, two)
        }
    }

    private class Restarted(
        val admin: UUID,
        val caller: AuthenticatedPrincipal,
        val one: EntryLineage,
        val two: EntryLineage,
        val command: EntryWithdrawCommand,
        val transition: UUID,
    )

    private companion object {
        const val FENCE_CLOSED = "fence_closed"
        const val WITHDRAWN = "entry_approval_withdrawn"
        const val HTTP_UNAVAILABLE = 503
    }
}
