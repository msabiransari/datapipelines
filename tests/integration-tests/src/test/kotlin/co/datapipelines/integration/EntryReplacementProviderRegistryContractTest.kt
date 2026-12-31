package co.datapipelines.integration

import co.datapipelines.application.registry.EntryApprovalView
import co.datapipelines.application.registry.EntryApproveCommand
import co.datapipelines.application.registry.EntryPage
import co.datapipelines.application.registry.EntryWithdrawCommand
import co.datapipelines.application.registry.ProviderUpdateCommand
import co.datapipelines.application.registry.RegistryCommandOutcome
import co.datapipelines.authorization.WriteFenceTargets
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/** Replacement and approval serialize on the provider row, with the registry singleton still in use. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EntryReplacementProviderRegistryContractTest {
    private val database by lazy { SharedE2e.scratchDatabase("provider_registry_entry_replacement_1338") }
    private val harness by lazy { BusinessMetadataContractHarness(database) }

    @BeforeAll
    fun startDatabase() = harness.provisionAndMigrate()

    @Test
    fun `replacement waits for the provider SELECT FOR UPDATE`() {
        RegistryDeployment.withDeployment(harness) {
            val provider = createProvider("ep-update-lock")
            val update = ProviderUpdateCommand(provider.revision, clientId = "replacement-lock")
            harness
                .whileProviderRowHeld(hold(provider.id, "FOR SHARE"), { assertProviderSelect(it, "FOR UPDATE") }) {
                    r1.systemService.updateProvider(superAdmin, provider.id, update)
                }.shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            val row = requireNotNull(r2.providerRepo.findProviderById(provider.id))
            row.clientId shouldBe update.clientId
            row.trustRevision shouldBe 2L
        }
    }

    @Test
    fun `approval waits for the provider SELECT FOR SHARE`() {
        RegistryDeployment.withDeployment(harness) {
            val provider = createProvider("ep-share-lock")
            val command = approval(provider.revision)
            val result =
                harness
                    .whileProviderRowHeld(hold(provider.id, "FOR NO KEY UPDATE"), { assertProviderSelect(it, "FOR SHARE") }) {
                        r1.systemService.approveEntry(superAdmin, provider.id, command)
                    }.shouldBeInstanceOf<RegistryCommandOutcome.Applied<EntryApprovalView>>()
            count("public.auth_entry_approvals", "approval_id = ? AND provider_revision = 1", result.value.approvalId) shouldBe 1L
        }
    }

    @Test
    fun `an approval committed first blocks replacement, including replacement combined with disable`() {
        RegistryDeployment.withDeployment(harness) {
            val provider = createProvider("ep-approval-first")
            val update = ProviderUpdateCommand(provider.revision, clientId = "replacement-both", state = "DISABLED")
            val before = r2.providerRepo.findProviderById(provider.id)
            val (approved, refused) =
                race(
                    hold(provider.id, "FOR NO KEY UPDATE"),
                    first = { r1.systemService.approveEntry(superAdmin, provider.id, approval(provider.revision)) },
                    second = { r2.systemService.updateProvider(superAdmin, provider.id, update) },
                )
            val row = approved.shouldBeInstanceOf<RegistryCommandOutcome.Applied<EntryApprovalView>>().value
            refused.shouldBeRefused(409, WITHDRAW_FIRST)
            r2.providerRepo.findProviderById(provider.id) shouldBe before
            count("public.write_transitions") shouldBe 0L

            val withdraw = EntryWithdrawCommand(provider.revision, row.approvalId, row.approvalRevision, "Replace", "ep-first-withdraw")
            r2.systemService.withdrawEntry(superAdmin, provider.id, withdraw).shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            r1.systemService.updateProvider(superAdmin, provider.id, update).shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            val replaced = requireNotNull(r2.providerRepo.findProviderById(provider.id))
            replaced.state shouldBe "DISABLED"
            replaced.trustRevision shouldBe row.providerRevision + 1L
            fence(WriteFenceTargets.upstreamAuthority(WriteFenceTargets.SHARED_NAMESPACE, provider.id.toString())).closed shouldBe true
            count("public.write_transitions") shouldBe 2L
        }
    }

    @Test
    fun `replacement committed first makes a waiting approval stale and a fresh approval pins new trust`() {
        RegistryDeployment.withDeployment(harness) {
            val provider = createProvider("ep-replace-first")
            val update = ProviderUpdateCommand(provider.revision, clientId = "replacement-first")
            val approve = approval(provider.revision)
            val (replaced, stale) =
                race(
                    hold(provider.id, "FOR SHARE"),
                    first = { r1.systemService.updateProvider(superAdmin, provider.id, update) },
                    second = { r2.systemService.approveEntry(superAdmin, provider.id, approve) },
                )
            replaced.shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            stale.shouldBeRefused(409, "revision_mismatch")
            count("public.auth_entry_approvals", "provider_id = ?", provider.id) shouldBe 0L
            val current = requireNotNull(r2.providerRepo.findProviderById(provider.id))
            val fresh = r2.systemService.approveEntry(superAdmin, provider.id, approval(current.revision))
            fresh.shouldBeInstanceOf<RegistryCommandOutcome.Applied<EntryApprovalView>>().value.providerRevision shouldBe
                current.trustRevision
            current.trustRevision shouldBe 2L
        }
    }

    @Test
    fun `a terminal approval without a recorded settlement still blocks a replacement`() {
        RegistryDeployment.withDeployment(harness) {
            val provider = createProvider("ep-no-evidence")
            val granted = approveSystem(provider.id, provider.revision)
            harness.migrator.update(
                "UPDATE public.auth_entry_approvals SET state = 'WITHDRAWN', approval_revision = 2, ended_at = NOW() WHERE approval_id = ?",
                granted.approvalId,
            ) shouldBe 1
            val before = r2.providerRepo.findProviderById(provider.id)
            r1.systemService
                .updateProvider(superAdmin, provider.id, ProviderUpdateCommand(provider.revision, clientId = "ep-refused"))
                .shouldBeRefused(409, WITHDRAW_FIRST)
            r2.providerRepo.findProviderById(provider.id) shouldBe before
            count("public.auth_registry_commands", "command_kind = 'entry.withdraw'") shouldBe 0L
            count("public.write_transitions") shouldBe 0L
        }
    }

    @Test
    fun `the only outstanding approval can be on another side beyond the first page`() {
        RegistryDeployment.withDeployment(harness) {
            val provider = createProvider("ep-page")
            val approvals =
                (1..51)
                    .map { n ->
                        val origin = "https://ep-page-$n.example.test"
                        val command = EntryApproveCommand(provider.revision, "business", "browser", origin, "$origin/cb")
                        r1.systemService
                            .approveEntry(superAdmin, provider.id, command)
                            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<EntryApprovalView>>()
                            .value
                    }.sortedBy { it.approvalId.toString() }
            approvals.dropLast(1).forEach { withdrawForReplacement(provider.id, provider.revision, it) }
            val page =
                r2.systemService
                    .listEntryApprovals(superAdmin, provider.id, null)
                    .shouldBeInstanceOf<RegistryCommandOutcome.Applied<EntryPage<EntryApprovalView>>>()
                    .value
            page.items.size shouldBe 50
            page.items.all { it.state == "WITHDRAWN" } shouldBe true
            page.nextCursor.shouldNotBeNull()

            val update = ProviderUpdateCommand(provider.revision, clientId = "ep-page-next")
            r2.systemService.updateProvider(superAdmin, provider.id, update).shouldBeRefused(409, WITHDRAW_FIRST)
            requireNotNull(r2.providerRepo.findProviderById(provider.id)).trustRevision shouldBe 1L
            count("public.auth_entry_approvals", "provider_id = ? AND state = 'ACTIVE'", provider.id) shouldBe 1L
            withdrawForReplacement(provider.id, provider.revision, approvals.last())
            r2.systemService.updateProvider(superAdmin, provider.id, update).shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            requireNotNull(r1.providerRepo.findProviderById(provider.id)).trustRevision shouldBe 2L
        }
    }

    @Test
    fun `an applied withdrawal receipt cannot stand in for a completed transition`() {
        RegistryDeployment.withDeployment(harness) {
            val provider = createProvider("ep-failed-transition")
            val granted = approveSystem(provider.id, provider.revision)
            withdrawForReplacement(provider.id, provider.revision, granted)
            val transition = transitionOf(granted.approvalId.toString())
            harness.migrator.update(
                "UPDATE public.write_transitions SET state = 'failed', active_revision = expected_revision WHERE transition_id = ?",
                transition,
            ) shouldBe 1
            val update = ProviderUpdateCommand(provider.revision, clientId = "ep-failed-transition-next")
            val before = r2.providerRepo.findProviderById(provider.id)
            r1.systemService.updateProvider(superAdmin, provider.id, update).shouldBeRefused(409, WITHDRAW_FIRST)
            r2.providerRepo.findProviderById(provider.id) shouldBe before

            harness.migrator.update(
                "UPDATE public.write_transitions SET state = 'completed', active_revision = pending_revision WHERE transition_id = ?",
                transition,
            ) shouldBe 1
            r2.systemService.updateProvider(superAdmin, provider.id, update).shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            requireNotNull(r1.providerRepo.findProviderById(provider.id)).trustRevision shouldBe 2L
        }
    }

    private fun RegistryDeployment.withdrawForReplacement(
        provider: UUID,
        revision: Long,
        approval: EntryApprovalView,
    ) {
        val command = EntryWithdrawCommand(revision, approval.approvalId, approval.approvalRevision, "Replace", "ep-${approval.approvalId}")
        r1.systemService.withdrawEntry(superAdmin, provider, command).shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
    }

    private fun hold(
        provider: UUID,
        lock: String,
    ): String = "SELECT id FROM public.auth_providers WHERE id = '$provider' $lock"

    private fun assertProviderSelect(
        statement: String,
        lock: String,
    ) {
        statement.trimStart() shouldStartWith "SELECT "
        statement shouldContain "FROM public.auth_providers WHERE id = "
        statement.trimEnd() shouldEndWith lock
    }

    private fun approval(revision: Long) = EntryApproveCommand(revision, "system", "browser", ORIGIN, "$ORIGIN/cb")

    private companion object {
        const val ORIGIN = "https://entry-replacement.example.test"
        const val WITHDRAW_FIRST = "entry_approvals_must_be_withdrawn"
    }
}
